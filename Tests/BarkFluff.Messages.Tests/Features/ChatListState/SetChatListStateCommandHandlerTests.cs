using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Features.SetChatArchived;
using BarkFluff.Messages.Features.SetChatMarkedUnread;
using BarkFluff.Messages.Features.SetChatPinned;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Shared.Exceptions.Messages;
using BarkFluff.Shared.Queue.Messages;

namespace BarkFluff.Messages.Tests.Features.ChatListState;

public class SetChatListStateCommandHandlerTests
{
    private const long UserId = 1;
    private const long PeerId = 2;

    private readonly TestHelper _h = new();
    private readonly MessageQueueSender _queueSender;

    public SetChatListStateCommandHandlerTests()
    {
        _queueSender = new MessageQueueSender(_h.PublishEndpointMock.Object);
    }

    private SetChatArchivedCommandHandler ArchiveHandler(long userId) =>
        new(_h.ChatsStorage, _h.CreateUserContext(userId), _queueSender);

    private SetChatPinnedCommandHandler PinHandler(long userId) =>
        new(_h.ChatsStorage, _h.CreateUserContext(userId), _queueSender);

    private SetChatMarkedUnreadCommandHandler MarkedUnreadHandler(long userId) =>
        new(_h.ChatsStorage, _h.CreateUserContext(userId), _queueSender);

    private async Task<ChatMember> MemberOf(Guid chatId, long userId)
    {
        var chat = await _h.ChatsStorage.GetChat(chatId);
        return chat!.Members!.First(m => m.UserId == userId);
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
    public async Task SetChatArchived_RepeatedCall_KeepsOriginalTimestampAndPublishesOnce()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        var handler = ArchiveHandler(UserId);
        await handler.Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);
        var firstArchivedAt = (await MemberOf(chat.Id, UserId)).ArchivedAt;

        await handler.Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).ArchivedAt.Should().Be(firstArchivedAt);
        _h.PublishEndpointMock.Verify(
            p => p.Publish(It.IsAny<ChatListStateChangedEvent>(), It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task SetChatArchived_False_ClearsArchiveAndPublishesCurrentState()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        await ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = true }, CancellationToken.None);

        await ArchiveHandler(UserId).Handle(new SetChatArchivedCommand { ChatId = chat.Id, Archived = false }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).ArchivedAt.Should().BeNull();
        _h.PublishEndpointMock.Verify(
            p => p.Publish(
                It.Is<ChatListStateChangedEvent>(e => e.UserId == UserId && e.ChatId == chat.Id && !e.Archived),
                It.IsAny<CancellationToken>()),
            Times.Once);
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
    public async Task SetChatPinned_Pin_StoresPinnedAtAndPublishesState()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);

        await PinHandler(UserId).Handle(new SetChatPinnedCommand { ChatId = chat.Id, Pinned = true }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).PinnedAt.Should().NotBeNull();
        _h.PublishEndpointMock.Verify(
            p => p.Publish(
                It.Is<ChatListStateChangedEvent>(e => e.UserId == UserId && e.ChatId == chat.Id && e.Pinned && e.PinnedAt != null),
                It.IsAny<CancellationToken>()),
            Times.Once);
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
    public async Task SetChatMarkedUnread_SetsFlagOnlyForCallerAndPublishesState()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);

        await MarkedUnreadHandler(UserId).Handle(new SetChatMarkedUnreadCommand { ChatId = chat.Id, MarkedUnread = true }, CancellationToken.None);

        (await MemberOf(chat.Id, UserId)).MarkedUnread.Should().BeTrue();
        (await MemberOf(chat.Id, PeerId)).MarkedUnread.Should().BeFalse();
        _h.PublishEndpointMock.Verify(
            p => p.Publish(
                It.Is<ChatListStateChangedEvent>(e => e.UserId == UserId && e.MarkedUnread),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }
}
