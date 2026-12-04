using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.GetChatInfo;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;

using Grpc.Core;

namespace BarkFluff.Messages.Tests.Features.GetChatInfo;

public class GetChatInfoCommandHandlerTests
{
    private readonly TestHelper _h = new();
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient;
    private readonly Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache> _cacheMock;
    private readonly ChatCache _chatCache;

    public GetChatInfoCommandHandlerTests()
    {
        _usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        _cacheMock = new Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache>();
        _chatCache = new ChatCache(_cacheMock.Object, TestHelper.CreateLogger<ChatCache>());
        _usersClient
            .Setup(client => client.GetMutedChatIdsAsync(
                It.IsAny<GetMutedChatIdsRequest>(),
                null,
                null,
                It.IsAny<CancellationToken>()))
            .Returns(CreateAsyncCall(new GetMutedChatIdsResponse()));
    }

    private GetChatInfoCommandHandler CreateHandler(long userId)
    {
        return new GetChatInfoCommandHandler(
            _h.ChatsStorage,
            _chatCache,
            _h.CreateUserContext(userId),
            _usersClient.Object,
            TestHelper.CreateLogger<GetChatInfoCommandHandler>());
    }

    [Fact]
    public async Task Handle_GroupChat_ReturnsInfo()
    {
        var chat = await _h.SeedChat(isGroupChat: true, title: "Test Group", memberUserIds: [1, 2]);
        await _h.SeedMessage(chat.Id, 1, "hello");
        var handler = CreateHandler(1);

        var result = await handler.Handle(new GetChatInfoCommand { ChatId = chat.Id }, CancellationToken.None);

        result.Should().NotBeNull();
        result.IsGroupChat.Should().BeTrue();
        result.Title.Should().Be("Test Group");
    }

    [Fact]
    public async Task Handle_NoAccess_ThrowsNoAccessToChatException()
    {
        var chat = await _h.SeedChat(memberUserIds: [99, 100]);
        await _h.SeedMessage(chat.Id, 99, "hello");
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new GetChatInfoCommand { ChatId = chat.Id }, CancellationToken.None);

        await act.Should().ThrowAsync<NoAccessToChatException>();
    }

    [Fact]
    public async Task Handle_ChatNotFound_ThrowsNoAccessToChatException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new GetChatInfoCommand { ChatId = Guid.NewGuid() }, CancellationToken.None);

        await act.Should().ThrowAsync<NoAccessToChatException>();
    }

    [Fact]
    public async Task Handle_PrivateChat_UsesFreshProfileInsteadOfCachedTitle()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        await _h.SeedMessage(chat.Id, 1, "hello");
        SetupCacheValue($"chat_name_{chat.Id}_1", "Cached Name");
        SetupCacheValue($"chat_image_{chat.Id}_1", "Cached Pic");
        SetupUsersClient(2);
        var handler = CreateHandler(1);

        var result = await handler.Handle(new GetChatInfoCommand { ChatId = chat.Id }, CancellationToken.None);

        result.Title.Should().Be("Test User");
        result.Picture.Should().Be("fresh.png");
    }

    [Fact]
    public async Task Handle_PrivateChatRestrictedProfileDoesNotReturnCachedNameOrPicture()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        await _h.SeedMessage(chat.Id, 1, "hello");
        SetupCacheValue($"chat_name_{chat.Id}_1", "Old private name");
        SetupCacheValue($"chat_image_{chat.Id}_1", "old-private-picture.png");
        SetupUsersClient(2, AccountStatus.Blocked, "Old private name", "Old surname", "old-private-picture.png");
        var handler = CreateHandler(1);

        var result = await handler.Handle(new GetChatInfoCommand { ChatId = chat.Id }, CancellationToken.None);

        result.Title.Should().Be("Пользователь недоступен");
        result.Picture.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_PrivateChatMissingPeerProfileDoesNotReturnCachedName()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        await _h.SeedMessage(chat.Id, 1, "hello");
        SetupCacheValue($"chat_name_{chat.Id}_1", "Draft profile name");
        SetupCacheValue($"chat_image_{chat.Id}_1", "draft-profile-picture.png");
        _usersClient.Setup(client => client.ListByIdsAsync(
                It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(CreateAsyncCall(new ListByIdsResponse()));

        var result = await CreateHandler(1).Handle(new GetChatInfoCommand { ChatId = chat.Id }, CancellationToken.None);

        result.Title.Should().Be("Пользователь недоступен");
        result.Picture.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_PrivateChatNoCache_LoadsFromUsersApi()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        await _h.SeedMessage(chat.Id, 1, "hello");
        SetupCacheValue($"chat_name_{chat.Id}_1", null);
        SetupUsersClient(2);
        var handler = CreateHandler(1);

        var result = await handler.Handle(new GetChatInfoCommand { ChatId = chat.Id }, CancellationToken.None);

        result.Title.Should().Be("Test User");
    }

    private void SetupUsersClient(
        long userId,
        AccountStatus accountStatus = AccountStatus.Active,
        string firstName = "Test",
        string lastName = "User",
        string profilePicture = "fresh.png")
    {
        var response = new ListByIdsResponse
        {
            Users =
            {
                new User
                {
                    Id = userId,
                    FirstName = firstName,
                    LastName = lastName,
                    ProfilePicture = profilePicture,
                    AccountStatus = accountStatus,
                }
            }
        };
        _usersClient.Setup(client => client.ListByIdsAsync(
                It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(CreateAsyncCall(response));
    }

    private void SetupCacheValue(string key, string? value)
    {
        _cacheMock.Setup(c => c.GetAsync(key, It.IsAny<CancellationToken>()))
            .ReturnsAsync(value != null ? System.Text.Encoding.UTF8.GetBytes(value) : null);
    }

    private static AsyncUnaryCall<TResponse> CreateAsyncCall<TResponse>(TResponse response)
    {
        return new AsyncUnaryCall<TResponse>(
            Task.FromResult(response),
            Task.FromResult(new Metadata()),
            () => Status.DefaultSuccess,
            () => new Metadata(),
            () => { });
    }
}
