namespace BarkFluff.Updates.Consumers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Shared.Queue.Messages;
using BarkFluff.Updates.Features.SubscribeSecretChatResolutions;

using MassTransit;

using MediatR;

public class SecretChatInviteResolvedElsewhereConsumer : IConsumer<SecretChatInviteResolvedElsewhereEvent>
{
    private readonly IMediator _mediator;
    private readonly ILogger<SecretChatInviteResolvedElsewhereConsumer> _logger;
    private readonly MetricsCollector _metrics;

    public SecretChatInviteResolvedElsewhereConsumer(
        IMediator mediator,
        ILogger<SecretChatInviteResolvedElsewhereConsumer> logger,
        MetricsCollector metrics)
    {
        _mediator = mediator;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Consume(ConsumeContext<SecretChatInviteResolvedElsewhereEvent> context)
    {
        _metrics.Increment("rabbitmq_events_consumed");
        _metrics.Increment("secret_chat_invite_resolved_elsewhere_events_consumed");

        var msg = context.Message;

        await _mediator.Publish(new SecretChatInviteResolvedElsewhereNotification(
            msg.InviteGroupId,
            msg.InviteId,
            msg.RecipientUserId,
            msg.TargetDeviceId,
            msg.WinnerDeviceId,
            msg.Accepted));
    }
}
