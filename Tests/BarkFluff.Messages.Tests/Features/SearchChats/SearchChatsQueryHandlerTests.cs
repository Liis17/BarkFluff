using BarkFluff.Messages.Features.SearchChats;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using Grpc.Core;

namespace BarkFluff.Messages.Tests.Features.SearchChats;

public class SearchChatsQueryHandlerTests
{
    [Fact]
    public async Task SearchChats_EmptyAndOversizedQueriesAreHandledBeforeStorageAccess()
    {
        var helper = new TestHelper();
        var handler = CreateHandler(helper);

        var empty = await handler.Handle(new SearchChatsQuery { Query = "  \t " }, CancellationToken.None);
        var tooLong = () => handler.Handle(
            new SearchChatsQuery { Query = new string('x', 201) }, CancellationToken.None);

        empty.Chats.Should().BeEmpty();
        empty.NextCursor.Should().BeEmpty();
        var error = await tooLong.Should().ThrowAsync<RpcException>();
        error.Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
    }

    [Fact]
    public async Task SearchChats_RejectsMalformedCursorBeforeCallingDependencies()
    {
        var helper = new TestHelper();
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        var handler = CreateHandler(helper, users.Object);

        var act = () => handler.Handle(new SearchChatsQuery
        {
            Query = "needle",
            Cursor = "not-a-cursor",
        }, CancellationToken.None);

        var error = await act.Should().ThrowAsync<RpcException>();
        error.Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        users.VerifyNoOtherCalls();
    }

    [Fact]
    public async Task SearchChats_MapsMissingUsersMatcherToUpdateNeededWithoutPartialResults()
    {
        var helper = new TestHelper();
        var chat = await helper.SeedChat(memberUserIds: [1, 2]);
        await helper.SeedMessage(chat.Id, 2);
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        users.Setup(client => client.MatchChatPeersAsync(
                It.IsAny<MatchChatPeersRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Throws(new RpcException(new Status(StatusCode.Unimplemented, "old Users")));
        var handler = CreateHandler(helper, users.Object);

        var act = () => handler.Handle(new SearchChatsQuery { Query = "peer" }, CancellationToken.None);

        var error = await act.Should().ThrowAsync<RpcException>();
        error.Which.StatusCode.Should().Be(StatusCode.FailedPrecondition);
        error.Which.Status.Detail.Should().Be("users_match_chat_peers_required");
        users.Verify(client => client.MatchChatPeersAsync(
            It.Is<MatchChatPeersRequest>(request => request.LocalUserIds.Contains(2)),
            null, null, It.IsAny<CancellationToken>()), Times.Once);
    }

    [Fact]
    public async Task SearchChats_ForwardsCancellationToUsersMatcher()
    {
        var helper = new TestHelper();
        var chat = await helper.SeedChat(memberUserIds: [1, 2]);
        await helper.SeedMessage(chat.Id, 2);
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        CancellationToken receivedToken = default;
        users.Setup(client => client.MatchChatPeersAsync(
                It.IsAny<MatchChatPeersRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Callback<MatchChatPeersRequest, Metadata?, DateTime?, CancellationToken>(
                (_, _, _, token) => receivedToken = token)
            .Returns(TestHelper.CreateAsyncCall(new MatchChatPeersResponse()));
        var handler = CreateHandler(helper, users.Object);
        using var cancellation = new CancellationTokenSource();

        await handler.Handle(new SearchChatsQuery { Query = "peer" }, cancellation.Token);

        receivedToken.Should().Be(cancellation.Token);
    }

    [Fact]
    public async Task SearchChats_CursorIsBoundToQuerySavedFlagAndCaller()
    {
        var helper = new TestHelper();
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        var handler = CreateHandler(helper, users.Object);
        var cursor = CreateCursor(1, "NEEDLE", false, Guid.NewGuid());

        var wrongQuery = () => handler.Handle(new SearchChatsQuery
        {
            Query = "other", PageSize = 1, Cursor = cursor,
        }, CancellationToken.None);
        var wrongSavedFlag = () => handler.Handle(new SearchChatsQuery
        {
            Query = "needle", PageSize = 1, Cursor = cursor, IncludeSavedMessages = true,
        }, CancellationToken.None);
        var anotherCaller = new SearchChatsQueryHandler(
            helper.CreateUserContext(2), helper.ChatsStorage, helper.ChatDraftsStorage,
            users.Object, new Mock<FilesServerApi.FilesServerApiClient>().Object, helper.ChatListState);
        var wrongCaller = () => anotherCaller.Handle(new SearchChatsQuery
        {
            Query = "needle", PageSize = 1, Cursor = cursor,
        }, CancellationToken.None);

        (await wrongQuery.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        (await wrongSavedFlag.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        (await wrongCaller.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        users.VerifyNoOtherCalls();
    }

    private static string CreateCursor(long userId, string query, bool includeSavedMessages, Guid lastChatId)
    {
        var json = System.Text.Json.JsonSerializer.Serialize(new
        {
            Version = 1,
            UserId = userId,
            Query = query,
            IncludeSavedMessages = includeSavedMessages,
            LastChatId = lastChatId,
        });
        return Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes(json))
            .TrimEnd('=')
            .Replace('+', '-')
            .Replace('/', '_');
    }

    private static SearchChatsQueryHandler CreateHandler(
        TestHelper helper,
        UsersServerApi.UsersServerApiClient? users = null)
    {
        return new SearchChatsQueryHandler(
            helper.CreateUserContext(1), helper.ChatsStorage, helper.ChatDraftsStorage,
            users ?? new Mock<UsersServerApi.UsersServerApiClient>().Object,
            new Mock<FilesServerApi.FilesServerApiClient>().Object, helper.ChatListState);
    }
}
