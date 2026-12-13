using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.ListChats;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;
using Grpc.Core;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.Tests.Features.ChatListState;

public class ListChatsChatListStateTests
{
    private const long UserId = 1;
    private const long PeerId = 2;

    private readonly TestHelper _h = new();
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient = new();
    private readonly Mock<FilesServerApi.FilesServerApiClient> _filesClient = new();
    private readonly ChatCache _chatCache;

    public ListChatsChatListStateTests()
    {
        var cacheMock = new Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache>();
        _chatCache = new ChatCache(cacheMock.Object, TestHelper.CreateLogger<ChatCache>());
        SetupMutedChats(Array.Empty<Guid>());
        _usersClient
            .Setup(client => client.ListByIdsAsync(It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new ListByIdsResponse()));
    }

    private void SetupMutedChats(IEnumerable<Guid> muted)
    {
        var response = new GetMutedChatIdsResponse();
        response.MutedChatIds.AddRange(muted.Select(id => id.ToString()));
        _usersClient
            .Setup(client => client.GetMutedChatIdsAsync(It.IsAny<GetMutedChatIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(response));
    }

    private void SetupMutedChatsUnavailable()
    {
        _usersClient
            .Setup(client => client.GetMutedChatIdsAsync(It.IsAny<GetMutedChatIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Throws(new RpcException(new Status(StatusCode.Unavailable, "users is down")));
    }

    private ListChatsCommandHandler CreateHandler(long userId) => new(
        _h.CreateUserContext(userId),
        _h.ChatsStorage,
        Mock.Of<Microsoft.Extensions.Caching.Distributed.IDistributedCache>(),
        _chatCache,
        _h.ChatDraftsStorage,
        _usersClient.Object,
        _filesClient.Object,
        _h.ChatListState,
        TestHelper.CreateLogger<ListChatsCommandHandler>());

    private async Task<Chat> SeedChatWithLastMessageAt(DateTime sentAt)
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        await _h.SeedMessage(chat.Id, PeerId, "hi", sentAt: sentAt);
        return chat;
    }

    private async Task SetMember(Guid chatId, Action<ChatMember> change)
    {
        var chat = await _h.DbContext.Chats.Include(c => c.Members).FirstAsync(c => c.Id == chatId);
        change(chat.Members!.First(m => m.UserId == UserId));
        await _h.DbContext.SaveChangesAsync();
    }

    private async Task<ChatMember> ReadMember(Guid chatId)
    {
        var chat = await _h.DbContext.Chats.AsNoTracking().Include(c => c.Members).FirstAsync(c => c.Id == chatId);
        return chat.Members!.First(m => m.UserId == UserId);
    }

    [Fact]
    public async Task Handle_PinnedChatsComeFirstOrderedByPinnedAtDesc()
    {
        var now = DateTime.UtcNow;
        var newest = await SeedChatWithLastMessageAt(now.AddMinutes(-1));
        var older = await SeedChatWithLastMessageAt(now.AddHours(-3));
        var pinnedEarlier = await SeedChatWithLastMessageAt(now.AddHours(-5));
        var pinnedLater = await SeedChatWithLastMessageAt(now.AddHours(-6));
        await SetMember(pinnedEarlier.Id, m => m.PinnedAt = now.AddMinutes(-20));
        await SetMember(pinnedLater.Id, m => m.PinnedAt = now.AddMinutes(-10));

        var result = await CreateHandler(UserId).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Select(c => c.Id).Should().Equal(
            pinnedLater.Id.ToString(), pinnedEarlier.Id.ToString(), newest.Id.ToString(), older.Id.ToString());
        result.Chats[0].Pinned.Should().BeTrue();
        result.Chats[0].PinnedAt.Should().NotBeNull();
        result.Chats[2].Pinned.Should().BeFalse();
    }

    [Fact]
    public async Task Handle_PagesDoNotSkipOrRepeatChatsWhenPinnedChatsExist()
    {
        var now = DateTime.UtcNow;
        var a = await SeedChatWithLastMessageAt(now.AddHours(-4));
        var b = await SeedChatWithLastMessageAt(now.AddMinutes(-1));
        var c = await SeedChatWithLastMessageAt(now.AddHours(-2));
        await SetMember(a.Id, m => m.PinnedAt = now);
        var handler = CreateHandler(UserId);

        var pages = new List<string>();
        for (var skip = 0; skip < 3; skip++)
        {
            var page = await handler.Handle(new ListChatsCommand { Skip = skip, Size = 1 }, CancellationToken.None);
            pages.Add(page.Chats.Single().Id);
        }

        pages.Should().Equal(a.Id.ToString(), b.Id.ToString(), c.Id.ToString());
    }

    [Fact]
    public async Task Handle_ArchivedChatWithNewerMessageAndNotMuted_ReturnsToListAndWritesStateToOutbox()
    {
        var now = DateTime.UtcNow;
        var chat = await SeedChatWithLastMessageAt(now);
        await SetMember(chat.Id, m => m.ArchivedAt = now.AddHours(-1));

        var result = await CreateHandler(UserId).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Single().Archived.Should().BeFalse();
        (await ReadMember(chat.Id)).ArchivedAt.Should().BeNull();
        (await _h.ChatListStateOutbox()).Should().ContainSingle(e =>
            e.UserId == UserId && e.ChatId == chat.Id && !e.Archived);
    }

    [Fact]
    public async Task Handle_ArchivedChatWithOnlyOwnNewerMessage_StaysArchived()
    {
        var now = DateTime.UtcNow;
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        await _h.SeedMessage(chat.Id, PeerId, "old", sentAt: now.AddHours(-2));
        await SetMember(chat.Id, m => m.ArchivedAt = now.AddHours(-1));
        await _h.SeedMessage(chat.Id, UserId, "own", sentAt: now);

        var result = await CreateHandler(UserId).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Single().Archived.Should().BeTrue();
        (await ReadMember(chat.Id)).ArchivedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task Handle_ArchivedChatWithNewerMessageButMuted_StaysArchived()
    {
        var now = DateTime.UtcNow;
        var chat = await SeedChatWithLastMessageAt(now);
        await SetMember(chat.Id, m => m.ArchivedAt = now.AddHours(-1));
        SetupMutedChats([chat.Id]);

        var result = await CreateHandler(UserId).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Single().Archived.Should().BeTrue();
        result.Chats.Single().Muted.Should().BeTrue();
        (await ReadMember(chat.Id)).ArchivedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task Handle_ArchivedChatWithoutNewerMessage_IsArchived()
    {
        var now = DateTime.UtcNow;
        var chat = await SeedChatWithLastMessageAt(now.AddMinutes(-5));
        await SetMember(chat.Id, m => m.ArchivedAt = now);

        var result = await CreateHandler(UserId).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Single().Archived.Should().BeTrue();
        (await ReadMember(chat.Id)).ArchivedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task Handle_MuteStatusUnavailable_ShowsNotArchivedButKeepsArchivedAt()
    {
        var now = DateTime.UtcNow;
        var chat = await SeedChatWithLastMessageAt(now);
        await SetMember(chat.Id, m => m.ArchivedAt = now.AddHours(-1));
        SetupMutedChatsUnavailable();

        var result = await CreateHandler(UserId).Handle(new ListChatsCommand { Skip = 0, Size = 10 }, CancellationToken.None);

        result.Chats.Single().Archived.Should().BeFalse();
        result.Chats.Single().Muted.Should().BeFalse();
        (await ReadMember(chat.Id)).ArchivedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task ResetArchivedAt_NewerArchivedAt_LeavesRowAndWritesNoOutbox()
    {
        var now = DateTime.UtcNow;
        var chat = await SeedChatWithLastMessageAt(now);
        await SetMember(chat.Id, m => m.ArchivedAt = now);

        await _h.ChatsStorage.ResetArchivedAtAsync(UserId, [(chat.Id, now.AddHours(-1))]);

        (await ReadMember(chat.Id)).ArchivedAt.Should().Be(now);
        (await _h.ChatListStateOutbox()).Should().BeEmpty();
    }

    [Fact]
    public async Task ResetArchivedAt_MatchingArchivedAt_ClearsRowAndWritesOutbox()
    {
        var now = DateTime.UtcNow;
        var chat = await SeedChatWithLastMessageAt(now);
        await SetMember(chat.Id, m => m.ArchivedAt = now);

        await _h.ChatsStorage.ResetArchivedAtAsync(UserId, [(chat.Id, now)]);

        (await ReadMember(chat.Id)).ArchivedAt.Should().BeNull();
        (await _h.ChatListStateOutbox()).Should().ContainSingle(e => e.UserId == UserId && !e.Archived);
    }
}
