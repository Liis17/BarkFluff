namespace BarkFluff.Updates.Features.SubscribeSecretChatResolutions.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;

using MediatR;

public class SecretChatInviteResolvedElsewhereNotificationHandler : INotificationHandler<SecretChatInviteResolvedElsewhereNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<SecretChatInviteResolvedElsewhereNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public SecretChatInviteResolvedElsewhereNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<SecretChatInviteResolvedElsewhereNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(SecretChatInviteResolvedElsewhereNotification notification, CancellationToken cancellationToken)
    {
        // Событие адресовано устройству получателя, которое не отвечало на группу: оно удаляет локальный инвайт.
        var streams = _subscriptionsManager
            .GetDeviceStreams(notification.RecipientUserId, notification.TargetDeviceId)
            .ToList();

        if (streams.Count == 0)
        {
            // Оффлайн: при следующем подключении клиент сверит входящие через ListPendingSecretChatInvites.
            _metrics.Increment("secret_chat_resolved_elsewhere_no_active_stream");
            _logger.LogDebug(
                "Устройство {DeviceId} пользователя {UserId} оффлайн, закрытие группы {InviteGroupId} не доставлено в стрим",
                notification.TargetDeviceId, notification.RecipientUserId, notification.InviteGroupId);
            return;
        }

        var evt = new SecretChatInviteResolutionEvent
        {
            InviteId = notification.InviteId,
            RecipientUserId = notification.RecipientUserId,
            RecipientDeviceId = notification.WinnerDeviceId.ToString(),
            Accepted = notification.Accepted,
            InviteGroupId = notification.InviteGroupId,
            ResolvedElsewhere = true
        };

        await StreamBroadcast.SendAsync(
            streams,
            subscription => subscription,
            subscription => subscription.WriteAsync(evt, cancellationToken),
            _ => _metrics.Increment("secret_chat_resolved_elsewhere_broadcast"),
            (_, exception) =>
            {
                _metrics.Increment("secret_chat_resolved_elsewhere_broadcast_errors");
                _logger.LogWarning(exception,
                    "Не удалось отправить закрытие группы {InviteGroupId} устройству {DeviceId}",
                    notification.InviteGroupId, notification.TargetDeviceId);
            },
            cancellationToken);
    }
}
