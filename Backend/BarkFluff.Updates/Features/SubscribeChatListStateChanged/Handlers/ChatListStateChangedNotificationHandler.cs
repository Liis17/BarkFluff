namespace BarkFluff.Updates.Features.SubscribeChatListStateChanged.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;

using Google.Protobuf.WellKnownTypes;

using MediatR;

using Microsoft.Extensions.Logging;

using System.Threading;
using System.Threading.Tasks;

/// <summary>
/// Рассылает состояние архива, закрепления и отметки «непрочитанный» всем открытым стримам пользователя
/// (включая инициатора). Событие — состояние, а не дельта, поэтому повторная доставка безопасна.
/// </summary>
public class ChatListStateChangedNotificationHandler : INotificationHandler<ChatListStateChangedNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<ChatListStateChangedNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public ChatListStateChangedNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<ChatListStateChangedNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(ChatListStateChangedNotification notification, CancellationToken cancellationToken)
    {
        var grpcEvent = new ChatListStateChangedEvent
        {
            ChatId = notification.ChatId.ToString(),
            Archived = notification.Archived,
            Pinned = notification.Pinned,
            MarkedUnread = notification.MarkedUnread,
        };
        if (notification.PinnedAt is { } pinnedAt)
            grpcEvent.PinnedAt = Timestamp.FromDateTime(DateTime.SpecifyKind(pinnedAt, DateTimeKind.Utc));

        await StreamBroadcast.SendAsync(
            _subscriptionsManager.GetUserStreams(notification.UserId),
            subscription => subscription,
            subscription => subscription.WriteAsync(grpcEvent, cancellationToken),
            _ => _metrics.Increment("chat_list_state_changed_broadcast"),
            (_, exception) =>
            {
                _metrics.Increment("chat_list_state_changed_broadcast_errors");
                _logger.LogWarning(exception, "Failed to send chat-list-state {ChatId} to user {UserId} stream",
                    notification.ChatId, notification.UserId);
            },
            cancellationToken);
    }
}
