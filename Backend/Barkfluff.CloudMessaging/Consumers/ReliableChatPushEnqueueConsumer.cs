using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Shared;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Shared.Queue.Messages;

using MassTransit;

using System.Diagnostics;
using Grpc.Core;

namespace Barkfluff.CloudMessaging.Consumers;

/// <summary>Persists marked NewMessageEvent work before RabbitMQ acknowledges it.</summary>
public sealed class ReliableChatPushEnqueueConsumer(
    MessagesServerApi.MessagesServerApiClient messagesClient,
    MetricsCollector metrics,
    ILogger<ReliableChatPushEnqueueConsumer> logger) : IConsumer<NewMessageEvent>
{
    private static readonly TimeSpan PerAttemptTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan MaxRetryDelay = TimeSpan.FromSeconds(30);

    public async Task Consume(ConsumeContext<NewMessageEvent> context)
    {
        var message = context.Message;
        if (message.PushDeliveryVersion <= 0)
            return;
        if (message.EventId == Guid.Empty || message.ChatId == Guid.Empty || message.LocalOriginAt is null)
            throw new InvalidOperationException("Marked NewMessageEvent is missing durable push identifiers or origin time.");

        var payload = Message.Parser.ParseFrom(message.Message);
        if (payload.Id <= 0)
            throw new InvalidOperationException("Marked NewMessageEvent is missing its persisted message id.");
        if (message.ChatMembers.Count == 0)
        {
            logger.LogDebug("Reliable chat push has no audience. EventId={EventId}", message.EventId);
            return;
        }

        var stopwatch = Stopwatch.StartNew();
        var request = new EnqueueReliableChatPushRequest
        {
            EventId = message.EventId.ToString("D"),
            ChatId = message.ChatId.ToString("D"),
            MessageId = payload.Id,
            Message = CompactMessage(payload),
            AttachmentCount = payload.Content?.Attachments.Count ?? 0,
            LocalOriginAt = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTimeOffset(message.LocalOriginAt.Value),
            AudienceUserIds = { message.ChatMembers.Where(userId => userId > 0).Distinct() },
        };
        var deliveryDeadline = message.LocalOriginAt.Value.AddMinutes(15);
        var attempt = 0;
        while (DateTimeOffset.UtcNow < deliveryDeadline)
        {
            var attemptDeadline = Min(deliveryDeadline, DateTimeOffset.UtcNow.Add(PerAttemptTimeout)).UtcDateTime;
            try
            {
                await messagesClient.EnqueueReliableChatPushAsync(
                    request,
                    deadline: attemptDeadline,
                    cancellationToken: context.CancellationToken);

                metrics.Increment("reliable_chat_push_rabbit_events_persisted");
                metrics.ObserveDurationMilliseconds("reliable_chat_push_rabbit_to_messages_ms", stopwatch.ElapsedMilliseconds);
                logger.LogDebug("Reliable chat push enqueued. EventId={EventId}, MessageId={MessageId}, Audience={AudienceCount}",
                    message.EventId, payload.Id, message.ChatMembers.Count);
                return;
            }
            catch (RpcException exception) when (
                !context.CancellationToken.IsCancellationRequested && IsTransient(exception.StatusCode))
            {
                attempt++;
                var remaining = deliveryDeadline - DateTimeOffset.UtcNow;
                if (remaining <= TimeSpan.Zero)
                    break;

                var retryDelay = GetRetryDelay(attempt);
                logger.LogWarning(
                    "Reliable chat push enqueue is retrying after a transient Messages RPC failure. EventId={EventId}, Attempt={Attempt}, Status={Status}, RetryDelayMs={RetryDelayMs}",
                    message.EventId, attempt, exception.StatusCode, retryDelay.TotalMilliseconds);
                await Task.Delay(retryDelay < remaining ? retryDelay : remaining, context.CancellationToken);
            }
        }

        metrics.Increment("reliable_chat_push_expired_enqueue_events");
        logger.LogDebug("Reliable chat push expired before it could be persisted. EventId={EventId}", message.EventId);
    }

    private static bool IsTransient(StatusCode code) => code is
        StatusCode.Unavailable or StatusCode.DeadlineExceeded or StatusCode.ResourceExhausted or
        StatusCode.Internal or StatusCode.Unknown or StatusCode.Aborted;

    private static Message CompactMessage(Message message)
    {
        var compact = new Message
        {
            Id = message.Id,
            SenderId = message.SenderId,
            HistoryRevision = message.HistoryRevision,
            EditedAt = message.EditedAt,
            SentAt = message.SentAt,
        };
        if (message.Content is null)
            return compact;

        var text = message.Content.Text ?? string.Empty;
        compact.Content = new MessageContent { Text = text.Length > 101 ? text[..(char.IsHighSurrogate(text[100]) ? 100 : 101)] : text };
        var image = message.Content.Attachments.FirstOrDefault(attachment =>
            attachment.Type == MessageAttachmentType.Image);
        var previewAttachment = image ?? message.Content.Attachments.FirstOrDefault();
        if (previewAttachment is not null)
        {
            compact.Content.Attachments.Add(new MessageAttachment
            {
                Type = previewAttachment.Type,
                FileId = previewAttachment.FileId.Length <= 256 && previewAttachment.OriginServer.Length <= 255
                    ? previewAttachment.FileId : string.Empty,
                PreviewFileId = previewAttachment.PreviewFileId.Length <= 256 && previewAttachment.OriginServer.Length <= 255
                    ? previewAttachment.PreviewFileId : string.Empty,
                OriginServer = previewAttachment.OriginServer.Length <= 255 ? previewAttachment.OriginServer : string.Empty,
                AttachmentSize = previewAttachment.AttachmentSize,
                PreviewUrl = previewAttachment.PreviewUrl.Length <= 2048 ? previewAttachment.PreviewUrl : string.Empty,
            });
        }
        return compact;
    }

    private static TimeSpan GetRetryDelay(int attempt)
    {
        var baseMilliseconds = Math.Min(MaxRetryDelay.TotalMilliseconds, 1000 * Math.Pow(2, Math.Min(attempt - 1, 5)));
        var minimum = Math.Max(1, (int)(baseMilliseconds * 0.75));
        var maximum = Math.Max(minimum + 1, (int)(baseMilliseconds * 1.25));
        return TimeSpan.FromMilliseconds(Random.Shared.Next(minimum, maximum));
    }

    private static DateTimeOffset Min(DateTimeOffset left, DateTimeOffset right) => left <= right ? left : right;
}
