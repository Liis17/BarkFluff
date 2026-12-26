using System.Text.Json;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.Tracing;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence;
using BarkFluff.Shared.Queue.Messages;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.BackgroundServices;

/// <summary>
/// Publishes durable message and chat events. A crash after publish and before Delivered can
/// publish the same EventId again, so delivery is intentionally at-least-once.
/// </summary>
public class MessageOutboxDispatcher : BackgroundService
{
    private static readonly TimeSpan LoopInterval = TimeSpan.FromSeconds(2);
    private static readonly TimeSpan ProcessingLease = TimeSpan.FromMinutes(2);
    private static readonly TimeSpan RetryWindow = TimeSpan.FromDays(7);
    private static readonly TimeSpan[] BackoffSteps =
    [
        TimeSpan.FromSeconds(1),
        TimeSpan.FromSeconds(5),
        TimeSpan.FromSeconds(30),
        TimeSpan.FromMinutes(2),
        TimeSpan.FromMinutes(10),
        TimeSpan.FromMinutes(30),
    ];
    private const int MaxBatchSize = 100;

    private readonly IServiceScopeFactory _scopeFactory;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<MessageOutboxDispatcher> _logger;
    private readonly MessageOutboxWakeSignal? _wakeSignal;

    public MessageOutboxDispatcher(
        IServiceScopeFactory scopeFactory,
        MetricsCollector metrics,
        ILogger<MessageOutboxDispatcher> logger,
        MessageOutboxWakeSignal? wakeSignal = null)
    {
        _scopeFactory = scopeFactory;
        _metrics = metrics;
        _logger = logger;
        _wakeSignal = wakeSignal;
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                await DispatchOnceAsync(stoppingToken);
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception exception)
            {
                _logger.LogError(exception, "Ошибка диспетчера outbox Messages");
                _metrics.Increment("message_outbox_dispatch_errors");
            }
            try
            {
                if (_wakeSignal is null)
                    await Task.Delay(LoopInterval, stoppingToken);
                else
                    await _wakeSignal.WaitForWakeOrTimeoutAsync(LoopInterval, stoppingToken);
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
        }
    }

    public async Task DispatchOnceAsync(CancellationToken cancellationToken)
    {
        using var scope = _scopeFactory.CreateScope();
        var context = scope.ServiceProvider.GetRequiredService<MessagesContext>();
        var sender = scope.ServiceProvider.GetRequiredService<MessageQueueSender>();
        var now = DateTime.UtcNow;

        var expired = await context.MessageOutbox
            .Where(entry => entry.Status == MessageOutboxStatus.Processing && entry.NextAttemptAt <= now)
            .ToListAsync(cancellationToken);
        if (expired.Count > 0)
        {
            foreach (var entry in expired)
                entry.Status = MessageOutboxStatus.Pending;
            await context.SaveChangesAsync(cancellationToken);
            _metrics.Add("message_outbox_reclaimed", expired.Count);
            foreach (var group in expired.GroupBy(entry => entry.EventKind))
                _metrics.Add($"message_outbox_{MetricKind(group.Key)}_reclaimed", group.Count());
        }

        var batch = await ClaimBatchAsync(context, now, cancellationToken);
        foreach (var entry in batch)
        {
            using var trace = TraceContext.StartDispatch("Messages.Outbox.Dispatch",
                entry.TraceParent, entry.TraceState, entry.CorrelationId);
            try
            {
                await PublishAsync(sender, entry, cancellationToken);
                _metrics.ObserveDurationMilliseconds(
                    $"message_outbox_{MetricKind(entry.EventKind)}_commit_to_rabbit_ms",
                    Math.Max(0, (long)(DateTime.UtcNow - entry.CreatedAt).TotalMilliseconds));
                _logger.LogDebug(
                    "Message outbox event published. EventId={EventId}, EventKind={EventKind}",
                    entry.EventId, entry.EventKind);
                entry.Status = MessageOutboxStatus.Delivered;
                entry.LastError = null;
                _metrics.Increment("message_outbox_delivered");
                _metrics.Increment($"message_outbox_{MetricKind(entry.EventKind)}_delivered");
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception exception)
            {
                ScheduleRetry(entry, exception, now);
            }

            await context.SaveChangesAsync(cancellationToken);
        }

        var pending = await context.MessageOutbox
            .Where(entry => entry.Status == MessageOutboxStatus.Pending)
            .GroupBy(entry => entry.EventKind)
            .Select(group => new { Kind = group.Key, Count = group.Count() })
            .ToDictionaryAsync(row => row.Kind, row => row.Count, cancellationToken);
        _metrics.Set("message_outbox_pending", pending.Values.Sum());
        foreach (var kind in Enum.GetValues<MessageOutboxEventKind>())
            _metrics.Set($"message_outbox_pending_{MetricKind(kind)}", pending.GetValueOrDefault(kind));
    }

    private static Task PublishAsync(MessageQueueSender sender, MessageOutboxEntry entry, CancellationToken cancellationToken)
    {
        Task Publish<T>(Action<T>? setId = null) where T : class
        {
            var message = JsonSerializer.Deserialize<T>(entry.Payload) ?? throw new JsonException("Пустой payload outbox");
            setId?.Invoke(message);
            return sender.PublishOutbox(message, entry.EventId, cancellationToken);
        }

        return entry.EventKind switch
        {
            MessageOutboxEventKind.NewMessage => Publish<NewMessageEvent>(e => e.EventId = entry.EventId),
            MessageOutboxEventKind.ReadBy => Publish<MessageReadEvent>(),
            MessageOutboxEventKind.ChatListStateChanged => Publish<ChatListStateChangedEvent>(),
            MessageOutboxEventKind.MessageEdited => Publish<MessageEditedEvent>(e => e.EventId = entry.EventId),
            MessageOutboxEventKind.MessageDeleted => Publish<MessageDeletedEvent>(e => e.EventId = entry.EventId),
            MessageOutboxEventKind.ChatHidden => Publish<ChatHiddenEvent>(),
            _ => throw new JsonException($"Неизвестный вид outbox event: {entry.EventKind}")
        };
    }

    private static async Task<List<MessageOutboxEntry>> ClaimBatchAsync(
        MessagesContext context,
        DateTime now,
        CancellationToken cancellationToken)
    {
        var executionStrategy = context.Database.CreateExecutionStrategy();
        return await executionStrategy.ExecuteAsync(async () =>
        {
            var isNpgsql = context.Database.IsNpgsql();
            await using var transaction = isNpgsql
                ? await context.Database.BeginTransactionAsync(cancellationToken)
                : null;

            List<MessageOutboxEntry> batch;
            if (isNpgsql)
            {
                // Prioritize NewMessage to protect chat latency; sustained new-message traffic can delay ReadBy.
                batch = await context.MessageOutbox.FromSqlInterpolated($"""
                    SELECT * FROM "MessageOutbox"
                    WHERE "Status" = 0 AND "NextAttemptAt" <= {now}
                    ORDER BY "EventKind", "Id"
                    LIMIT {MaxBatchSize}
                    FOR UPDATE SKIP LOCKED
                    """).ToListAsync(cancellationToken);
            }
            else
            {
                batch = await context.MessageOutbox
                    .Where(entry => entry.Status == MessageOutboxStatus.Pending && entry.NextAttemptAt <= now)
                    .OrderBy(entry => entry.EventKind)
                    .ThenBy(entry => entry.Id)
                    .Take(MaxBatchSize)
                    .ToListAsync(cancellationToken);
            }

            foreach (var entry in batch)
            {
                entry.Status = MessageOutboxStatus.Processing;
                entry.NextAttemptAt = now + ProcessingLease;
            }

            await context.SaveChangesAsync(cancellationToken);
            if (transaction is not null)
                await transaction.CommitAsync(cancellationToken);
            return batch;
        });
    }

    private void ScheduleRetry(MessageOutboxEntry entry, Exception exception, DateTime now)
    {
        entry.Attempts += 1;
        entry.LastError = exception.Message.Length <= 2_000
            ? exception.Message
            : exception.Message[..2_000];

        if (now - entry.CreatedAt >= RetryWindow)
        {
            entry.Status = MessageOutboxStatus.DeadLetter;
            _metrics.Increment("message_outbox_deadletter");
            _metrics.Increment($"message_outbox_{MetricKind(entry.EventKind)}_deadletter");
        }
        else
        {
            entry.Status = MessageOutboxStatus.Pending;
            entry.NextAttemptAt = now + GetBackoff(entry.Attempts);
            _metrics.Increment("message_outbox_delivery_errors");
            _metrics.Increment($"message_outbox_{MetricKind(entry.EventKind)}_delivery_errors");
        }

        _logger.LogWarning(
            exception,
            "Не удалось опубликовать outbox event {EventId}, попытка {Attempt}",
            entry.EventId,
            entry.Attempts);
    }

    private static TimeSpan GetBackoff(int attempts)
    {
        var index = Math.Clamp(attempts - 1, 0, BackoffSteps.Length - 1);
        return BackoffSteps[index];
    }

    private static string MetricKind(MessageOutboxEventKind kind) => kind switch
    {
        MessageOutboxEventKind.NewMessage => "new_message",
        MessageOutboxEventKind.ReadBy => "read_by",
        MessageOutboxEventKind.ChatListStateChanged => "chat_list_state",
        MessageOutboxEventKind.MessageEdited => "message_edited",
        MessageOutboxEventKind.MessageDeleted => "message_deleted",
        MessageOutboxEventKind.ChatHidden => "chat_hidden",
        _ => $"unknown_{(int)kind}",
    };
}
