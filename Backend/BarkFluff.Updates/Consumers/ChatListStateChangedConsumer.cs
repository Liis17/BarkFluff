namespace BarkFluff.Updates.Consumers;

using BarkFluff.GrpcServer.Metrics;

using Features.SubscribeChatListStateChanged;

using MassTransit;

using MediatR;

using QueueEvent = BarkFluff.Shared.Queue.Messages.ChatListStateChangedEvent;

public class ChatListStateChangedConsumer : IConsumer<QueueEvent>
{
    private readonly IMediator _mediator;
    private readonly MetricsCollector _metrics;

    public ChatListStateChangedConsumer(IMediator mediator, MetricsCollector metrics)
    {
        _mediator = mediator;
        _metrics = metrics;
    }

    public async Task Consume(ConsumeContext<QueueEvent> context)
    {
        _metrics.Increment("rabbitmq_events_consumed");
        _metrics.Increment("chat_list_state_changed_events_consumed");
        var message = context.Message;
        await _mediator.Publish(new ChatListStateChangedNotification(
            message.UserId,
            message.ChatId,
            message.Archived,
            message.Pinned,
            message.PinnedAt,
            message.MarkedUnread), context.CancellationToken);
    }
}
