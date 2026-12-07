using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.ListChats;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;

using Grpc.Core;

namespace BarkFluff.Messages.Tests.Features.ListChats;

public class ListChatsCommandHandlerTests
{
    private readonly TestHelper _h = new();
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient;
    private readonly Mock<FilesServerApi.FilesServerApiClient> _filesClient;
    private readonly Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache> _cacheMock;
    private readonly ChatCache _chatCache;

    public ListChatsCommandHandlerTests()
    {
        _usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        _filesClient = new Mock<FilesServerApi.FilesServerApiClient>();
        _cacheMock = new Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache>();
        _chatCache = new ChatCache(_cacheMock.Object, TestHelper.CreateLogger<ChatCache>());
        _usersClient
            .Setup(client => client.GetMutedChatIdsAsync(
                It.IsAny<GetMutedChatIdsRequest>(),
                null,
                null,
                It.IsAny<CancellationToken>()))
            .Returns(CreateAsyncCall(new GetMutedChatIdsResponse()));
        SetupUsersByIds();
    }

    private ListChatsCommandHandler CreateHandler(long userId)
    {
        return new ListChatsCommandHandler(
            _h.CreateUserContext(userId),
            _h.ChatsStorage,
            Mock.Of<Microsoft.Extensions.Caching.Distributed.IDistributedCache>(),
            _chatCache,
            _h.ChatDraftsStorage,
            _usersClient.Object,
            _filesClient.Object,
            _h.ChatListState,
            TestHelper.CreateLogger<ListChatsCommandHandler>());
    }

    [Fact]
    public async Task Handle_NoChats_ReturnsEmptyList()
    {
        var handler = CreateHandler(1);

        var result = await handler.Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_WithChats_UsesFreshPeerProfileInsteadOfCachedName()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        await _h.SeedMessage(chat.Id, userId, "hello");
        SetupCacheValue($"chat_name_{chat.Id}_{userId}", "Test User");
        SetupCacheValue($"chat_image_{chat.Id}_{userId}", "pic.png");
        SetupUsersByIds(new User { Id = 2, FirstName = "Fresh", LastName = "Profile", ProfilePicture = "fresh.png" });
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().HaveCount(1);
        result.Chats[0].Title.Should().Be("Fresh Profile");
        result.Chats[0].Picture.Should().Be("fresh.png");
    }

    [Fact]
    public async Task Handle_RestrictedPeerDoesNotReturnCachedProfile()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        await _h.SeedMessage(chat.Id, 1, "hello");
        SetupCacheValue($"chat_name_{chat.Id}_1", "Old private name");
        SetupCacheValue($"chat_image_{chat.Id}_1", "old-private-picture.png");
        SetupUsersByIds(new User
        {
            Id = 2,
            FirstName = "Old private name",
            LastName = "",
            Username = "old_username",
            ProfilePicture = "old-private-picture.png",
            AccountStatus = AccountStatus.Blocked,
        });

        var result = await CreateHandler(1).Handle(
            new ListChatsCommand { Skip = 0, Size = 10 },
            CancellationToken.None);

        result.Chats.Should().ContainSingle();
        result.Chats[0].Title.Should().Be("Пользователь недоступен");
        result.Chats[0].Picture.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_MarksOnlyCurrentUsersRegularChatWithDraft()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        await _h.SeedMessage(chat.Id, 1, "hello");
        await _h.ChatDraftsStorage.UpsertAsync(chat.Id, 1, "Черновик", null);
        await _h.ChatDraftsStorage.UpsertAsync(chat.Id, 2, "Чужой черновик", null);

        var result = await CreateHandler(1).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().ContainSingle().Which.HasDraft.Should().BeTrue();
    }

    [Fact]
    public async Task Handle_SizeOver50_ClampedTo50()
    {
        var userId = 1L;
        var handler = CreateHandler(userId);
        var command = new ListChatsCommand { Skip = 0, Size = 100 };

        await handler.Handle(command, CancellationToken.None);

        command.Size.Should().Be(50);
    }

    [Fact]
    public async Task Handle_GroupChatClearsMembers()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(isGroupChat: true, title: "Group", memberUserIds: [userId, 2, 3]);
        await _h.SeedMessage(chat.Id, userId, "hello");
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().ContainSingle();
        result.Chats[0].Members.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_EmptyChatsBeforeNonEmptyChats_DoNotConsumePage()
    {
        var userId = 1L;
        for (var i = 0; i < 60; i++)
        {
            await _h.SeedChat(isGroupChat: true, title: $"Empty {i}", memberUserIds: [userId, 2]);
        }

        var chat = await _h.SeedChat(isGroupChat: true, title: "Non Empty", memberUserIds: [userId, 2]);
        await _h.SeedMessage(chat.Id, userId, "hello");
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().ContainSingle();
        result.Chats[0].Id.Should().Be(chat.Id.ToString());
        result.TotalCount.Should().Be(1);
    }

    [Fact]
    public async Task Handle_PageIsSortedByLastMessageBeforePagination()
    {
        var userId = 1L;
        var olderChat = await _h.SeedChat(isGroupChat: true, title: "Older", memberUserIds: [userId, 2]);
        await _h.SeedMessage(olderChat.Id, userId, "older", sentAt: DateTime.UtcNow.AddDays(-1));
        var newerChat = await _h.SeedChat(isGroupChat: true, title: "Newer", memberUserIds: [userId, 2]);
        await _h.SeedMessage(newerChat.Id, userId, "newer", sentAt: DateTime.UtcNow);
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new ListChatsCommand { Skip = 0, Size = 1 }, CancellationToken.None);

        result.Chats.Should().ContainSingle();
        result.Chats[0].Id.Should().Be(newerChat.Id.ToString());
        result.TotalCount.Should().Be(2);
    }

    [Fact]
    public async Task Handle_MuteServiceUnavailable_ReturnsChatsAsUnmuted()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(isGroupChat: true, title: "Group", memberUserIds: [userId, 2]);
        await _h.SeedMessage(chat.Id, userId, "hello");
        _usersClient
            .Setup(client => client.GetMutedChatIdsAsync(
                It.IsAny<GetMutedChatIdsRequest>(),
                null,
                null,
                It.IsAny<CancellationToken>()))
            .Throws(new RpcException(new Status(StatusCode.Unavailable, "Error connecting to subchannel")));
        var handler = CreateHandler(userId);

        var result = await handler.Handle(
            new ListChatsCommand { Skip = 0, Size = 10 },
            CancellationToken.None);

        result.Chats.Should().ContainSingle();
        result.Chats[0].Muted.Should().BeFalse();
    }

    [Fact]
    public async Task Handle_HiddenChat_IsExcluded()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(isGroupChat: true, title: "Hidden", memberUserIds: [userId, 2]);
        await _h.SeedMessage(chat.Id, userId, "hello", sentAt: DateTime.UtcNow.AddMinutes(-10));
        await _h.ChatsStorage.HideChatForUsers(chat.Id, [userId], DateTime.UtcNow);
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().BeEmpty();
        result.TotalCount.Should().Be(0);
    }

    [Fact]
    public async Task Handle_HiddenChat_ResurfacesAfterNewMessage()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(isGroupChat: true, title: "Resurfaced", memberUserIds: [userId, 2]);
        await _h.SeedMessage(chat.Id, userId, "old", sentAt: DateTime.UtcNow.AddMinutes(-10));
        await _h.ChatsStorage.HideChatForUsers(chat.Id, [userId], DateTime.UtcNow.AddMinutes(-5));
        await _h.SeedMessage(chat.Id, 2, "new after hide", sentAt: DateTime.UtcNow);
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().ContainSingle().Which.Id.Should().Be(chat.Id.ToString());
    }

    [Fact]
    public async Task Handle_HiddenChat_StaysHiddenForOtherMember()
    {
        var hiderId = 1L;
        var peerId = 2L;
        var chat = await _h.SeedChat(isGroupChat: true, title: "Peer visible", memberUserIds: [hiderId, peerId]);
        await _h.SeedMessage(chat.Id, hiderId, "hello", sentAt: DateTime.UtcNow.AddMinutes(-10));
        await _h.ChatsStorage.HideChatForUsers(chat.Id, [hiderId], DateTime.UtcNow);

        var result = await CreateHandler(peerId).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Should().ContainSingle();
    }

    private void SetupCacheValue(string key, string? value)
    {
        _cacheMock.Setup(c => c.GetAsync(key, It.IsAny<CancellationToken>()))
            .ReturnsAsync(value != null ? System.Text.Encoding.UTF8.GetBytes(value) : null);
    }

    private void SetupUsersByIds(params User[] users)
    {
        _usersClient.Setup(client => client.ListByIdsAsync(
                It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(CreateAsyncCall(new ListByIdsResponse { Users = { users } }));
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
