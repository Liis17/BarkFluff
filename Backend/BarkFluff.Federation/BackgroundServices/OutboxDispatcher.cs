using System.Diagnostics;

using BarkFluff.Federation.Domain.Entities;
using BarkFluff.Federation.Domain.Enums;
using BarkFluff.Federation.Persistence.Contexts;
using BarkFluff.Federation.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.Tracing;
using BarkFluff.Proto.Federation;
using BarkFluff.Shared.Exceptions.Messages;
using BarkFluff.Shared.Queue.Federation;

using Grpc.Core;

using MassTransit;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Federation.BackgroundServices;

// Диспетчер outbox (этап 2.2). Гарантирует at-least-once доставку с упорядочиванием
// per-(Destination, ChatId): ChatCreated может пройти раньше пришедших не по порядку сообщений,
// остальные события ждут успешной доставки создания и более ранних незавершённых событий.
// События разных чатов едут независимо.
//
// Масштабирование (docs/scaling/federation.md): батч забирается атомарно через
// SELECT … FOR UPDATE SKIP LOCKED + статус Processing (claim-then-send), поэтому несколько
// инстансов делят работу без дублей забора; застрявшие после крэша строки возвращает reclaim.
//
// Backoff: 30s → 2m → 10m → 1h → 6h (далее кап 6h); MaxAttempts (по умолчанию эквивалент 7 суток
// окна ретраев, configurable) → DeadLetter. REJECTED → DeadLetter немедленно, очередь чата едет дальше.
public class OutboxDispatcher : BackgroundService
{
    private static readonly TimeSpan LoopInterval = TimeSpan.FromSeconds(5);
    private static readonly TimeSpan[] BackoffSteps =
    [
        TimeSpan.FromSeconds(30),
        TimeSpan.FromMinutes(2),
        TimeSpan.FromMinutes(10),
        TimeSpan.FromHours(1),
        TimeSpan.FromHours(6),
    ];
    private const int MaxBatchSize = 100;
    private const int MaxBatchBytes = 1_000_000;
    private const string ChatCreatedPendingErrorPrefix = "before_chat_created:";
    private const string ChatCreatedInFlightError = ChatCreatedPendingErrorPrefix + "in_flight";
    private const string ChatCreatedReleasedErrorPrefix = "after_chat_created:";
    private static readonly string ChatUnknownErrorCode = ChatUnknownException.Code;

    // Lease на застролбленные Processing-строки: переживает типовую gRPC-отправку, при крэше
    // инстанса reclaim вернёт строку в Pending после истечения lease.
    private static readonly TimeSpan ProcessingLease = TimeSpan.FromMinutes(2);

    private readonly IServiceScopeFactory _scopeFactory;
    private readonly IConfiguration _configuration;
    private readonly FederationSwitch _switch;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<OutboxDispatcher> _logger;

    public OutboxDispatcher(
        IServiceScopeFactory scopeFactory,
        IConfiguration configuration,
        FederationSwitch federationSwitch,
        MetricsCollector metrics,
        ILogger<OutboxDispatcher> logger)
    {
        _scopeFactory = scopeFactory;
        _configuration = configuration;
        _switch = federationSwitch;
        _metrics = metrics;
        _logger = logger;
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        using var timer = new PeriodicTimer(LoopInterval);
        do
        {
            try
            {
                await DispatchOnceAsync(stoppingToken);
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Ошибка диспетчера outbox Federation");
                _metrics.Increment("outbox_dispatch_errors");
            }
        }
        while (await timer.WaitForNextTickAsync(stoppingToken));
    }

    private async Task DispatchOnceAsync(CancellationToken ct)
    {
        // P1-04: выключенная/несконфигурированная нода не шлёт исходящий federation-трафик.
        if (!_switch.IsActive)
            return;

        using var scope = _scopeFactory.CreateScope();
        var context = scope.ServiceProvider.GetRequiredService<FederationContext>();
        var resolver = scope.ServiceProvider.GetRequiredService<ServerResolver>();
        var channelFactory = scope.ServiceProvider.GetRequiredService<S2SChannelFactory>();
        var publishEndpoint = scope.ServiceProvider.GetRequiredService<IPublishEndpoint>();

        var now = DateTime.UtcNow;
        var maxAttempts = GetMaxAttempts();

        // Reclaim (масштабирование, docs/scaling/federation.md): строки, застрявшие в Processing
        // после крэша инстанса (истёкший lease в NextAttemptAt), возвращаем в Pending — их заберёт
        // любой инстанс на следующих проходах (дубли на приёме отсекает ProcessedEvents пира).
        if (context.Database.IsRelational())
        {
            var reclaimed = await context.Outbox
                .Where(row => row.Status == OutboxStatus.Processing && row.NextAttemptAt <= now)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(row => row.Status, OutboxStatus.Pending), ct);
            if (reclaimed > 0)
                _metrics.Add("outbox_reclaimed", reclaimed);
        }
        else
        {
            // EF InMemory is used only by tests; relational providers use a conditional UPDATE so
            // an expired snapshot cannot overwrite a concurrent delivery or newer lease.
            var stuckRows = await context.Outbox
                .Where(row => row.Status == OutboxStatus.Processing && row.NextAttemptAt <= now)
                .ToListAsync(ct);
            foreach (var row in stuckRows)
                row.Status = OutboxStatus.Pending;
            if (stuckRows.Count > 0)
            {
                await context.SaveChangesAsync(ct);
                _metrics.Add("outbox_reclaimed", stuckRows.Count);
            }
        }

        // One bounded metadata query supplies both recovery candidates and claim blockers. If
        // ChatCreated is ACKed after this snapshot, its eligible follower stays blocked until the
        // next pass rather than claiming against its old attempt budget.
        var recoveryCandidates = await GetRecoveryCandidates(context).ToListAsync(ct);
        var unreleasedRecoveryIds = await RecoverPreCreationFollowersAsync(context, recoveryCandidates, now, ct);

        // Группировка по Destination — обрабатываем один Destination за раз, чтобы транзакционно
        // применять результаты per-event.
        var destinations = await context.Outbox
            .Where(r => r.Status == OutboxStatus.Pending && r.NextAttemptAt <= now)
            .Select(r => r.Destination)
            .Distinct()
            .ToListAsync(ct);

        foreach (var destination in destinations)
            await DispatchDestinationAsync(context, resolver, channelFactory, publishEndpoint, destination, now, maxAttempts,
                unreleasedRecoveryIds.GetValueOrDefault(destination, []), ct);

        // Gauge: текущая глубина Pending.
        var pendingCount = await context.Outbox.CountAsync(r => r.Status == OutboxStatus.Pending, ct);
        _metrics.Set("outbox_pending", pendingCount);
    }

    private async Task DispatchDestinationAsync(
        FederationContext context,
        ServerResolver resolver,
        S2SChannelFactory channelFactory,
        IPublishEndpoint publishEndpoint,
        string destination,
        DateTime now,
        int maxAttempts,
        long[] unreleasedRecoveryIds,
        CancellationToken ct)
    {
        // Claim-then-send (масштабирование, docs/scaling/federation.md): батч атомарно «застолблен»
        // за этим инстансом в короткой транзакции — SELECT … FOR UPDATE SKIP LOCKED + статус
        // Processing с lease в NextAttemptAt; отправка идёт уже вне блокировки строк. Несколько
        // инстансов делят работу без дублей забора.
        var isNpgsql = context.Database.IsNpgsql();
        await using var tx = isNpgsql ? await context.Database.BeginTransactionAsync(ct) : null;
        // These still-eligible rows block their own claim and later events until recovery releases them.

        // ChatCreated — предпосылка для доставки событий чата. At-least-once consumers могут
        // вставить NewMessage раньше первого сообщения и его ChatCreated; тогда ChatCreated
        // обходит такие строки, а остальные события ждут хотя бы одну успешную доставку создания.
        // Без ChatCreated строки остаются совместимы с legacy чатами. Pending и Processing
        // ChatCreated одинаково блокируют followers; терминальный ChatCreated тоже не даёт
        // доставить события в чат, которого на пире не подтвердили.
        //
        // После ChatCreated сохраняется исходный порядок Id. Для ChatCreated более ранние
        // NewMessage не являются блокерами, но предыдущий ChatCreated остаётся головой очереди.
        // Claim и перевод в Processing выполняются в одной транзакции; unreleased pre-creation
        // rows are separately held out of claim and FIFO until recovery releases them.
        List<FederationOutbox> batchRows;
        var chatCreatedEventType = FederationEvent.PayloadOneofCase.ChatCreated.ToString();

        // Row-level лок только на PostgreSQL (паттерн job-queue; precedent — PrekeyStorage):
        // тестовые провайдеры (InMemory/SQLite) raw-SQL лок не поддерживают — там claim
        // работает через статус Processing в одиночном экземпляре.
        if (isNpgsql)
        {
            batchRows = await context.Outbox.FromSqlInterpolated($"""
                SELECT * FROM "FederationOutbox" AS r
                WHERE r."Destination" = {destination} AND r."Status" = 0 AND r."NextAttemptAt" <= {now}
                  AND r."Id" <> ALL ({unreleasedRecoveryIds})
                  AND (r."ChatId" IS NULL OR r."EventType" = {chatCreatedEventType}
                       OR NOT EXISTS (
                          SELECT 1 FROM "FederationOutbox" AS c
                          WHERE c."Destination" = r."Destination"
                            AND c."ChatId" = r."ChatId"
                            AND c."EventType" = {chatCreatedEventType}
                       )
                       OR EXISTS (
                          SELECT 1 FROM "FederationOutbox" AS c
                          WHERE c."Destination" = r."Destination"
                            AND c."ChatId" = r."ChatId"
                            AND c."EventType" = {chatCreatedEventType}
                            AND c."Status" = 1
                       ))
                  AND (r."ChatId" IS NULL OR NOT EXISTS (
                      SELECT 1 FROM "FederationOutbox" AS e
                      WHERE e."Destination" = r."Destination"
                        AND e."ChatId" = r."ChatId"
                        AND e."Id" < r."Id"
                        AND (e."Status" IN (0, 3) OR e."Id" = ANY ({unreleasedRecoveryIds}))
                        AND (r."EventType" <> {chatCreatedEventType} OR e."EventType" = {chatCreatedEventType})))
                ORDER BY r."ChatId" NULLS FIRST, r."Id"
                LIMIT {MaxBatchSize}
                FOR UPDATE SKIP LOCKED
                """).ToListAsync(ct);
        }
        else
        {
            batchRows = await (
                from r in context.Outbox
                where r.Destination == destination && r.Status == OutboxStatus.Pending && r.NextAttemptAt <= now
                where !unreleasedRecoveryIds.Contains(r.Id)
                where r.ChatId == null
                    || r.EventType == chatCreatedEventType
                    || !context.Outbox.Any(created =>
                        created.Destination == r.Destination
                        && created.ChatId == r.ChatId
                        && created.EventType == chatCreatedEventType)
                    || context.Outbox.Any(deliveredCreation =>
                        deliveredCreation.Destination == r.Destination
                        && deliveredCreation.ChatId == r.ChatId
                        && deliveredCreation.EventType == chatCreatedEventType
                        && deliveredCreation.Status == OutboxStatus.Delivered)
                where r.ChatId == null || !context.Outbox.Any(earlier =>
                    earlier.Destination == r.Destination
                    && earlier.ChatId == r.ChatId
                    && earlier.Id < r.Id
                    && ((earlier.Status == OutboxStatus.Pending || earlier.Status == OutboxStatus.Processing)
                        || unreleasedRecoveryIds.Contains(earlier.Id))
                    && (r.EventType != chatCreatedEventType || earlier.EventType == chatCreatedEventType))
                orderby r.ChatId, r.Id
                select r
            ).Take(MaxBatchSize).ToListAsync(ct);
        }

        if (batchRows.Count == 0)
            return;

        // Ограничение по сумме байт.
        var selected = new List<FederationOutbox>();
        var totalBytes = 0;
        foreach (var row in batchRows)
        {
            if (selected.Count > 0 && (totalBytes + row.PayloadBytes.Length > MaxBatchBytes))
                break;
            selected.Add(row);
            totalBytes += row.PayloadBytes.Length;
        }

        // Recheck the creation gate after selection. If ChatCreated appeared between the select
        // and this read, leave the follower pending for the root instead of sending it early.
        var selectedChatIds = selected
            .Where(row => row.ChatId.HasValue && row.EventType != chatCreatedEventType)
            .Select(row => row.ChatId!.Value)
            .Distinct()
            .ToArray();
        var chatsWithCreation = new HashSet<Guid>();
        var chatsWithDeliveredCreation = new HashSet<Guid>();
        if (selectedChatIds.Length > 0)
        {
            var creationRows = await context.Outbox
                .AsNoTracking()
                .Where(row => row.Destination == destination
                    && row.ChatId.HasValue
                    && selectedChatIds.Contains(row.ChatId.Value)
                    && row.EventType == chatCreatedEventType)
                .Select(row => new { ChatId = row.ChatId!.Value, row.Status })
                .ToListAsync(ct);
            chatsWithCreation = creationRows.Select(row => row.ChatId).ToHashSet();
            chatsWithDeliveredCreation = creationRows
                .Where(row => row.Status == OutboxStatus.Delivered)
                .Select(row => row.ChatId)
                .ToHashSet();
        }
        selected.RemoveAll(row => row.ChatId is Guid chatId
            && row.EventType != chatCreatedEventType
            && chatsWithCreation.Contains(chatId)
            && !chatsWithDeliveredCreation.Contains(chatId));
        if (selected.Count == 0)
            return;

        // Persist evidence before the RPC: an older peer may reply RETRY without a wire code,
        // and ChatCreated can be inserted while this event is still in flight.

        // Claim: отмечаем выбранные строки Processing с lease — при крэше между claim и
        // отправкой reclaim вернёт их в Pending после истечения lease.
        foreach (var row in selected)
        {
            row.Status = OutboxStatus.Processing;
            row.NextAttemptAt = now + ProcessingLease;
            if (row.ChatId is Guid chatId
                && row.EventType != chatCreatedEventType
                && !chatsWithCreation.Contains(chatId))
                row.LastError = ChatCreatedInFlightError;
        }

        await context.SaveChangesAsync(ct);
        if (tx is not null)
            await tx.CommitAsync(ct);

        // A transport call has one parent context. Keep unrelated events in separate calls.
        Task<KnownServer?>? peerResolution = null;
        foreach (var group in selected.GroupBy(row => new { row.TraceParent, row.TraceState, row.CorrelationId }))
        {
            using var trace = TraceContext.StartDispatch("Federation.Outbox.Dispatch",
                group.Key.TraceParent, group.Key.TraceState, group.Key.CorrelationId);
            peerResolution ??= resolver.ResolveAsync(destination, ct);
            await DeliverBatchAsync(context, (await peerResolution) is not null, channelFactory, publishEndpoint,
                destination, group.ToList(), now, maxAttempts, ct);
        }
    }

    private sealed record RecoveryCandidate(long Id, string Destination, string PreviousError, bool HasDeliveredCreation);

    private static IQueryable<RecoveryCandidate> GetRecoveryCandidates(FederationContext context)
    {
        var maxAttemptsChatUnknown = $"max_attempts:{ChatUnknownErrorCode}";
        var maxAttemptsPrefix = "max_attempts:";
        var markerErrors = new[]
        {
            ChatUnknownErrorCode,
            maxAttemptsChatUnknown,
            ChatCreatedInFlightError,
            ChatCreatedPendingErrorPrefix + "retry",
            ChatCreatedPendingErrorPrefix + ChatUnknownErrorCode,
            maxAttemptsPrefix + ChatCreatedPendingErrorPrefix + "retry",
            maxAttemptsPrefix + ChatCreatedPendingErrorPrefix + ChatUnknownErrorCode,
        };
        var legacyErrors = new[] { "retry", "max_attempts:retry" };
        var chatCreated = FederationEvent.PayloadOneofCase.ChatCreated.ToString();

        return context.Outbox
            .AsNoTracking()
            .Where(follower => (follower.Status == OutboxStatus.Pending || follower.Status == OutboxStatus.DeadLetter)
                && follower.ChatId != null
                && follower.EventType != chatCreated
                && follower.LastError != null)
            .Where(follower =>
                context.Outbox.Any(created =>
                    created.Destination == follower.Destination
                    && created.ChatId == follower.ChatId
                    && created.EventType == chatCreated)
                && (markerErrors.Contains(follower.LastError!)
                    || (legacyErrors.Contains(follower.LastError!)
                        && follower.Attempts > 0
                        && context.Outbox
                            .Where(created => created.Destination == follower.Destination
                                && created.ChatId == follower.ChatId
                                && created.EventType == chatCreated
                                && (!context.Outbox.Any(delivered =>
                                        delivered.Destination == follower.Destination
                                        && delivered.ChatId == follower.ChatId
                                        && delivered.EventType == chatCreated
                                        && delivered.Status == OutboxStatus.Delivered)
                                    || created.Status == OutboxStatus.Delivered))
                            .Min(created => (DateTime?)created.CreatedAt)
                                > follower.NextAttemptAt.AddSeconds(-(follower.Attempts <= 1 ? 30d
                                    : follower.Attempts == 2 ? 120d
                                    : follower.Attempts == 3 ? 600d
                                    : follower.Attempts == 4 ? 3600d
                                    : 21600d)))))
            .Select(follower => new RecoveryCandidate(
                follower.Id,
                follower.Destination,
                follower.LastError!,
                context.Outbox.Any(created => created.Destination == follower.Destination
                    && created.ChatId == follower.ChatId
                    && created.EventType == chatCreated
                    && created.Status == OutboxStatus.Delivered)));
    }

    private static async Task<Dictionary<string, long[]>> RecoverPreCreationFollowersAsync(
        FederationContext context,
        IReadOnlyList<RecoveryCandidate> candidates,
        DateTime now,
        CancellationToken ct)
    {
        var rowsToRelease = candidates
            .Where(candidate => candidate.HasDeliveredCreation)
            .Select(candidate => (candidate.Id, candidate.Destination, candidate.PreviousError, Reason: GetRecoveryReason(candidate.PreviousError)))
            .Where(candidate => candidate.Reason is not null)
            .Select(candidate => (candidate.Id, candidate.Destination, candidate.PreviousError, Reason: candidate.Reason!))
            .ToList();

        var blocked = candidates
            .Where(candidate => !candidate.HasDeliveredCreation)
            .Select(candidate => candidate.Id)
            .ToHashSet();
        if (rowsToRelease.Count == 0)
            return candidates
                .Where(candidate => blocked.Contains(candidate.Id))
                .GroupBy(candidate => candidate.Destination)
                .ToDictionary(group => group.Key, group => group.Select(candidate => candidate.Id).ToArray());

        if (context.Database.IsRelational())
        {
            foreach (var group in rowsToRelease.GroupBy(row => (row.Destination, row.PreviousError, row.Reason)))
            {
                var ids = group.Select(row => row.Id).ToArray();
                var affected = await context.Outbox
                    .Where(follower => ids.Contains(follower.Id)
                        && follower.Destination == group.Key.Destination
                        && (follower.Status == OutboxStatus.Pending || follower.Status == OutboxStatus.DeadLetter)
                        && follower.LastError == group.Key.PreviousError
                        && context.Outbox.Any(created =>
                            created.Destination == follower.Destination
                            && created.ChatId == follower.ChatId
                            && created.EventType == FederationEvent.PayloadOneofCase.ChatCreated.ToString()
                            && created.Status == OutboxStatus.Delivered))
                    .ExecuteUpdateAsync(update => update
                        .SetProperty(follower => follower.Status, OutboxStatus.Pending)
                        .SetProperty(follower => follower.Attempts, 0)
                        .SetProperty(follower => follower.LastError, ChatCreatedReleasedErrorPrefix + group.Key.Reason)
                        .SetProperty(follower => follower.NextAttemptAt, now), ct);
                if (affected != ids.Length)
                    foreach (var id in ids)
                        blocked.Add(id);
            }
        }
        else
        {
            // EF InMemory is used only by tests; retain its behavior without relational bulk SQL.
            var releasableIds = rowsToRelease.Select(row => row.Id).ToArray();
            var rows = await context.Outbox
                .Where(row => releasableIds.Contains(row.Id)
                    && (row.Status == OutboxStatus.Pending || row.Status == OutboxStatus.DeadLetter)
                    && context.Outbox.Any(created => created.Destination == row.Destination
                        && created.ChatId == row.ChatId
                        && created.EventType == FederationEvent.PayloadOneofCase.ChatCreated.ToString()
                        && created.Status == OutboxStatus.Delivered))
                .ToListAsync(ct);
            foreach (var row in rows)
            {
                var reason = rowsToRelease.Single(candidate => candidate.Id == row.Id).Reason;
                row.Status = OutboxStatus.Pending;
                row.Attempts = 0;
                row.LastError = ChatCreatedReleasedErrorPrefix + reason;
                row.NextAttemptAt = now;
            }

            if (rows.Count > 0)
                await context.SaveChangesAsync(ct);
            if (rows.Count != releasableIds.Length)
                foreach (var id in releasableIds)
                    blocked.Add(id);
        }

        return candidates
            .Where(candidate => blocked.Contains(candidate.Id))
            .GroupBy(candidate => candidate.Destination)
            .ToDictionary(group => group.Key, group => group.Select(candidate => candidate.Id).ToArray());
    }

    private static string? GetRecoveryReason(string error)
    {
        if (error == ChatUnknownErrorCode || error == $"max_attempts:{ChatUnknownErrorCode}")
            return ChatUnknownErrorCode;
        if (error == ChatCreatedInFlightError)
            return "retry";

        var errorWithoutAttempts = error.StartsWith("max_attempts:", StringComparison.Ordinal)
            ? error["max_attempts:".Length..]
            : error;
        if (errorWithoutAttempts.StartsWith(ChatCreatedPendingErrorPrefix, StringComparison.Ordinal))
        {
            var reason = errorWithoutAttempts[ChatCreatedPendingErrorPrefix.Length..];
            return reason is "retry" || reason == ChatUnknownErrorCode ? reason : null;
        }

        return error is "retry" or "max_attempts:retry" ? "retry" : null;
    }

    private async Task DeliverBatchAsync(
        FederationContext context,
        bool peerResolved,
        S2SChannelFactory channelFactory,
        IPublishEndpoint publishEndpoint,
        string destination,
        List<FederationOutbox> selected,
        DateTime now,
        int maxAttempts,
        CancellationToken ct)
    {
        // Проверим: пир доступен?
        if (!peerResolved)
        {
            await ApplyTransportFailureAsync(context, selected, "peer_unresolved", now, maxAttempts, ct);
            return;
        }

        DeliverEventsRequest request;
        try
        {
            var events = selected.Select(r => FederationEvent.Parser.ParseFrom(r.PayloadBytes)).ToList();
            request = new DeliverEventsRequest();
            request.Events.AddRange(events);
        }
        catch (Exception ex)
        {
            // Не должны сюда попадать — payload писали сами. Если упало — критическая ошибка, в DLQ.
            _logger.LogError(ex, "Не удалось десериализовать payload outbox для destination={Destination}", destination);
            await ApplyTransportFailureAsync(context, selected, "payload_corrupt", now, maxAttempts, ct);
            return;
        }

        DeliverEventsResponse response;
        var stopwatch = Stopwatch.StartNew();
        try
        {
            var invoker = await channelFactory.GetInvokerAsync(destination, ct);
            var client = new FederationS2SApi.FederationS2SApiClient(invoker);
            response = await client.DeliverEventsAsync(request, cancellationToken: ct);
            _metrics.Add("outbox_deliver_duration_ms_total", stopwatch.ElapsedMilliseconds);
        }
        catch (RpcException ex)
        {
            _logger.LogWarning(ex, "Транспортная ошибка доставки outbox → {Destination}", destination);
            await ApplyTransportFailureAsync(context, selected, "transport_error", now, maxAttempts, ct);
            return;
        }

        // Per-event обработка. Если в ответе меньше результатов, чем в батче — недостающие считаем RETRY.
        var byEventId = response.Results.ToDictionary(r => r.EventId);
        foreach (var row in selected)
        {
            var eventIdStr = row.EventId.ToString();
            if (!byEventId.TryGetValue(eventIdStr, out var result))
            {
                ApplyRetry(context, row, "no_result", now, maxAttempts);
                continue;
            }

            switch (result.Status)
            {
                case EventStatus.Ok:
                case EventStatus.AlreadyProcessed:
                    row.Status = OutboxStatus.Delivered;
                    row.LastError = null;
                    if (row.EventType == FederationEvent.PayloadOneofCase.ChatCreated.ToString())
                        row.PayloadBytes = Array.Empty<byte>();
                    _metrics.Increment("outbox_delivered");
                    break;

                case EventStatus.Rejected:
                    row.Status = OutboxStatus.DeadLetter;
                    row.LastError = result.ErrorCode;
                    _metrics.Increment("outbox_deadletter.rejected");
                    // Privacy-отказ → FederatedChatRejectedEvent (этап 2.5).
                    if (result.ErrorCode == "FederatedDmRejected" && row.ChatId.HasValue)
                    {
                        _metrics.Increment("outbox_deadletter.federated_dm_rejected");
                        await publishEndpoint.Publish(new FederatedChatRejectedEvent
                        {
                            ChatId = row.ChatId.Value,
                            Reason = result.ErrorCode,
                        }, ct);
                    }
                    break;

                case EventStatus.Retry:
                case EventStatus.Unknown:
                default:
                    var isPreCreationRetry = result.Status == EventStatus.Retry
                        && row.LastError == ChatCreatedInFlightError
                        && (string.IsNullOrEmpty(result.ErrorCode) || result.ErrorCode == ChatUnknownErrorCode);
                    ApplyRetry(context, row,
                        string.IsNullOrEmpty(result.ErrorCode) ? "retry" : result.ErrorCode,
                        now,
                        maxAttempts,
                        isPreCreationRetry);
                    break;
            }
        }

        await context.SaveChangesAsync(ct);
    }

    private void ApplyRetry(
        FederationContext context,
        FederationOutbox row,
        string reason,
        DateTime now,
        int maxAttempts,
        bool isPreCreationRetry = false)
    {
        var persistedReason = row.LastError?.StartsWith(ChatCreatedReleasedErrorPrefix, StringComparison.Ordinal) == true
            ? ChatCreatedReleasedErrorPrefix + reason
            : isPreCreationRetry
                ? ChatCreatedPendingErrorPrefix + reason
                : reason;
        row.Attempts += 1;
        if (row.Attempts >= maxAttempts)
        {
            row.Status = OutboxStatus.DeadLetter;
            row.LastError = $"max_attempts:{persistedReason}";
            row.NextAttemptAt = now + GetBackoff(row.Attempts);
            _metrics.Increment("outbox_deadletter.max_attempts");
            return;
        }

        row.Status = OutboxStatus.Pending;
        row.LastError = persistedReason;
        row.NextAttemptAt = now + GetBackoff(row.Attempts);
        _metrics.Increment("outbox_retry");
    }

    private async Task ApplyTransportFailureAsync(
        FederationContext context,
        IReadOnlyList<FederationOutbox> rows,
        string reason,
        DateTime now,
        int maxAttempts,
        CancellationToken ct)
    {
        foreach (var row in rows)
            ApplyRetry(context, row, reason, now, maxAttempts);

        await context.SaveChangesAsync(ct);
    }

    private static TimeSpan GetBackoff(int attempts)
    {
        if (attempts <= 0)
            return BackoffSteps[0];
        var idx = Math.Min(attempts - 1, BackoffSteps.Length - 1);
        return BackoffSteps[idx];
    }

    private int GetMaxAttempts()
    {
        // По умолчанию: 20 попыток по экспоненте до 6ч — кумулятивно ~7 суток окна ретраев.
        const int defaultMaxAttempts = 20;
        var raw = _configuration["Federation:OutboxMaxAttempts"];
        return int.TryParse(raw, out var parsed) && parsed > 0 ? parsed : defaultMaxAttempts;
    }
}
