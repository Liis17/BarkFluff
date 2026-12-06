using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Updates.Consumers;
using BarkFluff.Updates.Features.SubscribeChatListStateChanged;

using MassTransit;

using MediatR;

using QueueEvent = BarkFluff.Shared.Queue.Messages.ChatListStateChangedEvent;

namespace BarkFluff.Updates.Tests.Consumers;

public class ChatListStateChangedConsumerTests
{
    [Fact]
    public async Task Consume_ForwardsSavedStateToNotificationForEveryUserDevice()
    {
        var chatId = Guid.NewGuid();
        var pinnedAt = DateTime.UtcNow;
        var mediator = new Mock<IMediator>();
        var consumer = new ChatListStateChangedConsumer(mediator.Object, new MetricsCollector());
        var context = new Mock<ConsumeContext<QueueEvent>>();
        context.SetupGet(c => c.Message).Returns(new QueueEvent
        {
            UserId = 7,
            ChatId = chatId,
            Archived = true,
            Pinned = true,
            PinnedAt = pinnedAt,
            MarkedUnread = true,
        });
        context.SetupGet(c => c.CancellationToken).Returns(CancellationToken.None);

        await consumer.Consume(context.Object);

        mediator.Verify(m => m.Publish(
                It.Is<ChatListStateChangedNotification>(n =>
                    n.UserId == 7 && n.ChatId == chatId && n.Archived && n.Pinned && n.PinnedAt == pinnedAt && n.MarkedUnread),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }
}
