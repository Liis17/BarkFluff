using BarkFluff.Messages.Features.MarkAsRead;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Shared.Queue.Messages;

namespace BarkFluff.Messages.Tests.Features.ChatListState;

public class MarkedUnreadClearedOnReadTests
{
    private const long UserId = 1;
    private const long PeerId = 2;

    private readonly TestHelper _h = new();
    private readonly ReadByQueueSender _readByQueueSender;

    public MarkedUnreadClearedOnReadTests()
    {
        _readByQueueSender = new ReadByQueueSender(_h.PublishEndpointMock.Object);
    }

    private MarkAsReadCommandHandler CreateMarkAsRead() => new(
        _h.MessagesStorage,
        _h.ChatsStorage,
        _h.CreateUserContext(UserId),
        _readByQueueSender,
        _h.ChatListState,
        _h.Metrics,
        TestHelper.CreateLogger<MarkAsReadCommandHandler>());

    private MarkChatAsReadUpToCommandHandler CreateRangeRead() => new(
        _h.MessagesStorage,
        _h.ChatsStorage,
        _h.CreateUserContext(UserId),
        _h.ChatListState,
        _h.Metrics);

    private async Task<bool> MarkedUnread(Guid chatId)
    {
        var chat = await _h.ChatsStorage.GetChat(chatId);
        return chat!.Members!.First(m => m.UserId == UserId).MarkedUnread;
    }

    [Fact]
    public async Task MarkAsRead_ClearsMarkedUnreadAndPublishesState()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        var message = await _h.SeedMessage(chat.Id, PeerId, "unread");
        var member = chat.Members!.First(m => m.UserId == UserId);
        member.MarkedUnread = true;
        await _h.DbContext.SaveChangesAsync();

        await CreateMarkAsRead().Handle(new MarkAsReadCommand { MessageIds = [message.Id] }, CancellationToken.None);

        (await MarkedUnread(chat.Id)).Should().BeFalse();
        _h.PublishEndpointMock.Verify(
            p => p.Publish(
                It.Is<ChatListStateChangedEvent>(e => e.UserId == UserId && e.ChatId == chat.Id && !e.MarkedUnread),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task MarkAsRead_WithoutMarkedUnread_DoesNotPublishStateChange()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        var message = await _h.SeedMessage(chat.Id, PeerId, "unread");

        await CreateMarkAsRead().Handle(new MarkAsReadCommand { MessageIds = [message.Id] }, CancellationToken.None);

        _h.PublishEndpointMock.Verify(
            p => p.Publish(It.IsAny<ChatListStateChangedEvent>(), It.IsAny<CancellationToken>()),
            Times.Never);
    }

    [Fact]
    public async Task MarkChatAsReadUpTo_ClearsMarkedUnread()
    {
        var chat = await _h.SeedChat(memberUserIds: [UserId, PeerId]);
        var message = await _h.SeedMessage(chat.Id, PeerId, "unread");
        var member = chat.Members!.First(m => m.UserId == UserId);
        member.MarkedUnread = true;
        await _h.DbContext.SaveChangesAsync();

        await CreateRangeRead().Handle(new MarkChatAsReadUpToCommand(chat.Id, message.Id), CancellationToken.None);

        (await MarkedUnread(chat.Id)).Should().BeFalse();
    }
}
