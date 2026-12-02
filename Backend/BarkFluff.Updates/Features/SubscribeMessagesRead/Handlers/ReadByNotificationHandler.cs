using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Updates.Features.Shared;

using MediatR;

namespace BarkFluff.Updates.Features.SubscribeMessagesRead.Handlers;

public class ReadByNotificationHandler : INotificationHandler<ReadByNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<ReadByNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public ReadByNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<ReadByNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(ReadByNotification notification, CancellationToken cancellationToken)
    {
        _logger.LogInformation(
            "Обработка события прочтения сообщения. ChatId: {ChatId}, MessageId: {MessageId}, Прочитали: {ReadByCount} пользователей",
            notification.ChatId,
            notification.MessageId,
            notification.NewReadBy.Count()
        );

        int successfulStreams = 0;
        int failedStreams = 0;

        var targets = notification.ChatMembers.SelectMany(memberId =>
        {
            var subscriptions = _subscriptionsManager.GetUserStreams(memberId);
            _logger.LogDebug(
                "Отправка события прочтения пользователю {UserId}. Активных потоков: {StreamCount}",
                memberId,
                subscriptions.Count());
            return subscriptions.Select(subscription => (MemberId: memberId, Subscription: subscription));
        });

        var results = await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new BarkFluff.Proto.Updates.MessageReadEvent
            {
                ChatId = notification.ChatId.ToString(),
                MessageId = notification.MessageId,
                NewReadBy = { notification.NewReadBy },
            }, cancellationToken),
            _ => _metrics.Increment("read_by_broadcast"),
            (target, exception) =>
            {
                _metrics.Increment("read_by_broadcast_errors");
                _logger.LogWarning(
                    exception,
                    "Ошибка при отправке события прочтения пользователю {UserId}. ChatId: {ChatId}, MessageId: {MessageId}",
                    target.MemberId,
                    notification.ChatId,
                    notification.MessageId);
            },
            cancellationToken);

        successfulStreams = results.Count(r => r);
        failedStreams = results.Count(r => !r);

        _logger.LogInformation(
            "Событие прочтения обработано. ChatId: {ChatId}, MessageId: {MessageId}, Успешно: {SuccessCount}, Ошибок: {FailCount}",
            notification.ChatId,
            notification.MessageId,
            successfulStreams,
            failedStreams
        );
    }
}
