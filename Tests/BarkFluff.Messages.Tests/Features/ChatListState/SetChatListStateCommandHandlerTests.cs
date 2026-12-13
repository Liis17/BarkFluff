using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Features.SetChatArchived;
using BarkFluff.Messages.Features.SetChatMarkedUnread;
using BarkFluff.Messages.Features.SetChatPinned;
using BarkFluff.Shared.Exceptions.Messages;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.Tests.Features.ChatListState;

public class SetChatListStateCommandHandlerTests
{
    private const long UserId = 1;
    private const long PeerId = 2;

    private readonly TestHelper _h = new();

    private SetChatArchivedCommandHandler ArchiveHandler(long userId) =>
        new(_h.ChatsStorage, _h.CreateUserContext(userId));

    private SetChatPinnedCommandHandler PinHandler(long userId) =>
        new(_h.ChatsStorage, _h.CreateUserContext(userId));

    private SetChatMarkedUnreadCommandHandler MarkedUnreadHandler(long userId) =>
        new(_h.ChatsStorage, _h.CreateUserContext(userId));

    private async Task<ChatMember> MemberOf(Guid chatId, long userId)
    {
        var chat = await _h.ChatsStorage.GetChat(chatId);
        return chat!.Members!.First(m => m.UserId == userId);
    }

    private async Task SetArchivedAt(Guid chatId, long userId, DateTime archivedAt)
    {
        var member = await _h.DbContext.ChatMembers.FirstAsync(m => m.ChatId == chatId && m.UserId == userId);
        member.ArchivedAt = archivedAt;
        await _h.DbContext.SaveChangesAsync();
    }

    [Fact]
    public async Task SetChatArchived_True_ArchivesOnlyForCaller()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);

        await ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).ArchivedAt.Should().NotBeNull();
        (await MemberOf(chat.Id, PeerId)).ArchivedAt.Should().BeNull();
    }

    [Fact]
    public async Task SetChatArchived_WhenStaleArchivedAtRemains_ArchivesAgainWithNewTimestamp()
    {
        // Метка осталась от прошлой архивации: чат мог вернуться из архива, но ArchivedAt не сброшен
        // (например, Users был недоступен). Новая архивация должна зафиксировать текущий момент.
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        var staleArchivedAt = DateTime.UtcNow.AddHours(-1);
        await SetArchivedAt(chat.Id, UserId, staleArchivedAt);

        await ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).ArchivedAt.Should().BeAfter(staleArchivedAt);
        (await _h.ChatListStateOutbox()).Should().ContainSingle(e =>
            e.UserId == UserId && e.ChatId == chat.Id && e.Archived);
    }

    [Fact]
    public async Task SetChatArchived_False_WhenNotArchived_WritesNoOutboxRow()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);

        await ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = false }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).ArchivedAt.Should().BeNull();
        (await _h.ChatListStateOutbox()).Should().BeEmpty();
    }

    [Fact]
    public async Task SetChatArchived_False_ClearsArchiveAndWritesCurrentStateToOutbox()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        await ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);

        await ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = false }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).ArchivedAt.Should().BeNull();
        (await _h.ChatListStateOutbox()).Should().ContainSingle(e =>
            e.UserId == UserId && e.ChatId == chat.Id && !e.Archived);
    }

    [Fact]
    public async Task SetChatArchived_NonMember_ThrowsNoAccess()
    {
        var chat = await _h.SeedChat(memberUserIds: [PeerId]);

        var act = () => ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);

        await act.Should().ThrowAsync<NoAccessToChatException>();
    }

    [Fact]
    public async Task SetChatArchived_SecretChat_ThrowsTypeMismatch()
    {
        var chat = await _h.SeedChat(type: ChatType.Secret, memberUserIds: [UserId, PeerId]);

        var act = () => ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);

        await act.Should().ThrowAsync<ChatTypeMismatchException>();
    }

    [Fact]
    public async Task SetChatPinned_Pin_StoresPinnedAtAndWritesStateToOutbox()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);

        await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chat.Id, Pinned = true }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).PinnedAt.Should().NotBeNull();
        (await _h.ChatListStateOutbox()).Should().ContainSingle(e =>
            e.UserId == UserId && e.ChatId == chat.Id && e.Pinned && e.PinnedAt != null);
    }

    [Fact]
    public async Task SetChatPinned_EleventhChat_ThrowsPinLimitExceeded()
    {
        var pinned = new List<Chat>();
        for (var i = 0; i < ChatListStateService.MaxPinnedChats; i++)
        {
            var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId + i + 1]);
            await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chat.Id, Pinned = true }, CancellationToken.None);
            pinned.Add(chat);
        }
        var extra = await _h.SeedChat(memberUserIds: [UserId, 100]);

        var act = () => PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = extra.Id, Pinned = true }, CancellationToken.None);

        await act.Should().ThrowAsync<ChatPinLimitExceededException>();
        (await MemberOf(extra.Id, UserId)).PinnedAt.Should().BeNull();
    }

    [Fact]
    public async Task SetChatPinned_HiddenPinnedChat_DoesNotTakeSlot()
    {
        var chats = new List<Chat>();
        for (var i = 0; i < ChatListStateService.MaxPinnedChats; i++)
        {
            var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId + i + 1]);
            await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chat.Id, Pinned = true }, CancellationToken.None);
            chats.Add(chat);
        }
        // Старый клиент закрепил чат, который уже скрыт через DeleteChat.
        var hidden = await _h.DbContext.Chats.Include(c => c.Members).FirstAsync(c => c.Id == chats[0].Id);
        hidden.Members!.First(m => m.UserId == UserId).HiddenAt = DateTime.UtcNow;
        await _h.DbContext.SaveChangesAsync();
        var extra = await _h.SeedChat(memberUserIds: [UserId, 100]);

        var act = () => PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = extra.Id, Pinned = true }, CancellationToken.None);

        await act.Should().NotThrowAsync();
        (await MemberOf(extra.Id, UserId)).PinnedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task SetChatPinned_AlreadyPinnedAtLimit_IsNoOp()
    {
        var chats = new List<Chat>();
        for (var i = 0; i < ChatListStateService.MaxPinnedChats; i++)
        {
            var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId + i + 1]);
            await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chat.Id, Pinned = true }, CancellationToken.None);
            chats.Add(chat);
        }

        var act = () => PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chats[0].Id, Pinned = true }, CancellationToken.None);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task SetChatPinned_Unpin_FreesSlotForAnotherChat()
    {
        var chats = new List<Chat>();
        for (var i = 0; i < ChatListStateService.MaxPinnedChats; i++)
        {
            var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId + i + 1]);
            await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chat.Id, Pinned = true }, CancellationToken.None);
            chats.Add(chat);
        }
        await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chats[0].Id, Pinned = false }, CancellationToken.None);
        var extra = await _h.SeedChat(memberUserIds: [UserId, 100]);

        await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = extra.Id, Pinned = true }, CancellationToken.None);

        (await MemberOf(extra.Id, UserId)).PinnedAt.Should().NotBeNull();
    }

    [Fact]
    public async Task SetChatMarkedUnread_SetsFlagOnlyForCallerAndWritesStateToOutbox()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);

        await MarkedUnreadHandler(UserId).Handle(new SetChatMarkedUnreadCommand { ChatId = chat.Id, MarkedUnread = true }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).MarkedUnread.Should().BeTrue();
        (await MemberOf(chat.Id, PeerId)).MarkedUnread.Should().BeFalse();
        (await _h.ChatListStateOutbox()).Should().ContainSingle(e => e.UserId == UserId && e.MarkedUnread);
    }

    [Fact]
    public async Task SetChatMarkedUnread_SameValue_WritesNoOutboxRow()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);

        await MarkedUnreadHandler(UserId).Handle(new SetChatMarkedUnreadCommand { ChatId = chat.Id, MarkedUnread = false }, CancellationToken.None);

        (await _h.ChatListStateOutbox()).Should().BeEmpty();
    }
}
