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

        var reclaimCutoff = DateTime.UtcNow;
        var maxAttempts = GetMaxAttempts();

        // Reclaim (масштабирование, docs/scaling/federation.md): строки, застрявшие в Processing
        // после крэша инстанса (истёкший lease в NextAttemptAt), возвращаем в Pending — их заберёт
        // любой инстанс на следующих проходах (дубли на приёме отсекает ProcessedEvents пира).
        if (context.Database.IsRelational())
        {
            var reclaimed = await context.Outbox
                .Where(row => row.Status == OutboxStatus.Processing && row.NextAttemptAt <= reclaimCutoff)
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
                .Where(row => row.Status == OutboxStatus.Processing && row.NextAttemptAt <= reclaimCutoff)
                .ToListAsync(ct);
            foreach (var row in stuckRows)
                row.Status = OutboxStatus.Pending;
            if (stuckRows.Count > 0)
            {
                await context.SaveChangesAsync(ct);
                _metrics.Add("outbox_reclaimed", stuckRows.Count);
            }
        }

        // This bounded metadata query releases rows that were already eligible before claim.
        // Claim repeats the eligibility predicate against live rows in its own statement so
        // commits that happen after this recovery snapshot cannot spend an old attempt budget.
        var recoveryCandidates = await GetRecoveryCandidates(context).ToListAsync(ct);
        await RecoverPreCreationFollowersAsync(context, recoveryCandidates, DateTime.UtcNow, ct);

        // Группировка по Destination — обрабатываем один Destination за раз, чтобы транзакционно
        // применять результаты per-event.
        var dispatchCutoff = DateTime.UtcNow;
        var destinations = await context.Outbox
            .Where(r => r.Status == OutboxStatus.Pending && r.NextAttemptAt <= dispatchCutoff)
            .Select(r => r.Destination)
            .Distinct()
            .ToListAsync(ct);

        foreach (var destination in destinations)
            await DispatchDestinationAsync(context, resolver, channelFactory, publishEndpoint, destination, dispatchCutoff, maxAttempts,
                ct);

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
        CancellationToken ct)
    {
        var selected = await ClaimDestinationBatchAsync(context, destination, now, ct);
        if (selected.Count == 0)
            return;

        Task<KnownServer?>? peerResolution = null;
        foreach (var group in selected.GroupBy(claim => new
                 {
                     claim.Row.TraceParent,
                     claim.Row.TraceState,
                     claim.Row.CorrelationId,
                 }))
        {
            using var trace = TraceContext.StartDispatch("Federation.Outbox.Dispatch",
                group.Key.TraceParent, group.Key.TraceState, group.Key.CorrelationId);
            peerResolution ??= resolver.ResolveAsync(destination, ct);
            await DeliverBatchAsync(context, (await peerResolution) is not null, channelFactory, publishEndpoint,
                destination, group.Select(claim => claim.Row).ToList(), maxAttempts, ct);
        }
    }

    private sealed class ClaimSelection
    {
        public long Id { get; set; }
        public bool IsFallback { get; set; }
    }

    private sealed record SelectedOutbox(FederationOutbox Row, bool IsFallback);

    private async Task<List<SelectedOutbox>> ClaimDestinationBatchAsync(
        FederationContext context,
        string destination,
        DateTime dueCutoff,
        CancellationToken ct)
    {
        var executionStrategy = context.Database.CreateExecutionStrategy();
        return await executionStrategy.ExecuteAsync(async () =>
        {
            context.ChangeTracker.Clear();
            var isNpgsql = context.Database.IsNpgsql();
            await using var transaction = isNpgsql
                ? await context.Database.BeginTransactionAsync(ct)
                : null;
            var chatCreatedEventType = FederationEvent.PayloadOneofCase.ChatCreated.ToString();
            var recoveryMarkerErrors = GetRecoveryMarkerErrors();
            var legacyRecoveryErrors = GetLegacyRecoveryErrors();

            List<ClaimSelection> selections;
            if (isNpgsql)
            {
                selections = await context.Database.SqlQuery<ClaimSelection>($"""
                    WITH recovery_eligible AS MATERIALIZED (
                        SELECT f."Id"
                        FROM "FederationOutbox" AS f
                        WHERE f."Destination" = {destination}
                          AND f."Status" IN (0, 2)
                          AND f."ChatId" IS NOT NULL
                          AND f."EventType" <> {chatCreatedEventType}
                          AND f."LastError" IS NOT NULL
                          AND EXISTS (
                              SELECT 1 FROM "FederationOutbox" AS root
                              WHERE root."Destination" = f."Destination"
                                AND root."ChatId" = f."ChatId"
                                AND root."EventType" = {chatCreatedEventType}
                          )
                          AND (
                              f."LastError" = ANY ({recoveryMarkerErrors})
                              OR (f."LastError" = ANY ({legacyRecoveryErrors})
                                  AND f."Attempts" > 0
                                  AND (
                                      SELECT MIN(root."CreatedAt")
                                      FROM "FederationOutbox" AS root
                                      WHERE root."Destination" = f."Destination"
                                        AND root."ChatId" = f."ChatId"
                                        AND root."EventType" = {chatCreatedEventType}
                                        AND (NOT EXISTS (
                                            SELECT 1 FROM "FederationOutbox" AS delivered
                                            WHERE delivered."Destination" = f."Destination"
                                              AND delivered."ChatId" = f."ChatId"
                                              AND delivered."EventType" = {chatCreatedEventType}
                                              AND delivered."Status" = 1
                                        ) OR root."Status" = 1)
                                  ) > f."NextAttemptAt" - CASE
                                      WHEN f."Attempts" <= 1 THEN INTERVAL '30 seconds'
                                      WHEN f."Attempts" = 2 THEN INTERVAL '120 seconds'
                                      WHEN f."Attempts" = 3 THEN INTERVAL '600 seconds'
                                      WHEN f."Attempts" = 4 THEN INTERVAL '3600 seconds'
                                      ELSE INTERVAL '21600 seconds'
                                  END)
                          )
                    )
                    SELECT r."Id",
                           (r."ChatId" IS NOT NULL AND r."EventType" <> {chatCreatedEventType}
                            AND NOT EXISTS (
                                SELECT 1 FROM "FederationOutbox" AS root
                                WHERE root."Destination" = r."Destination"
                                  AND root."ChatId" = r."ChatId"
                                  AND root."EventType" = {chatCreatedEventType}
                            )) AS "IsFallback"
                    FROM "FederationOutbox" AS r
                    WHERE r."Destination" = {destination}
                      AND r."Status" = 0
                      AND r."NextAttemptAt" <= {dueCutoff}
                      AND NOT EXISTS (SELECT 1 FROM recovery_eligible AS recovery WHERE recovery."Id" = r."Id")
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
                            AND (e."Status" IN (0, 3)
                                 OR EXISTS (SELECT 1 FROM recovery_eligible AS recovery WHERE recovery."Id" = e."Id"))
                            AND (r."EventType" <> {chatCreatedEventType} OR e."EventType" = {chatCreatedEventType})))
                    ORDER BY r."ChatId" NULLS FIRST, r."Id"
                    LIMIT {MaxBatchSize}
                    FOR UPDATE OF r SKIP LOCKED
                    """).ToListAsync(ct);
            }
            else
            {
                var recoveryEligible = GetRecoveryEligibleRows(context, destination);
                selections = await (
                    from r in context.Outbox
                    let hasCreation = context.Outbox.Any(created => created.Destination == r.Destination
                        && created.ChatId == r.ChatId
                        && created.EventType == chatCreatedEventType)
                    let hasDeliveredCreation = context.Outbox.Any(created => created.Destination == r.Destination
                        && created.ChatId == r.ChatId
                        && created.EventType == chatCreatedEventType
                        && created.Status == OutboxStatus.Delivered)
                    where r.Destination == destination && r.Status == OutboxStatus.Pending && r.NextAttemptAt <= dueCutoff
                    where !recoveryEligible.Any(recovery => recovery.Id == r.Id)
                    where r.ChatId == null || r.EventType == chatCreatedEventType || !hasCreation || hasDeliveredCreation
                    where r.ChatId == null || !context.Outbox.Any(earlier =>
                        earlier.Destination == r.Destination
                        && earlier.ChatId == r.ChatId
                        && earlier.Id < r.Id
                        && ((earlier.Status == OutboxStatus.Pending || earlier.Status == OutboxStatus.Processing)
                            || recoveryEligible.Any(recovery => recovery.Id == earlier.Id))
                        && (r.EventType != chatCreatedEventType || earlier.EventType == chatCreatedEventType))
                    orderby r.ChatId, r.Id
                    select new ClaimSelection
                    {
                        Id = r.Id,
                        IsFallback = r.ChatId != null && r.EventType != chatCreatedEventType && !hasCreation,
                    }
                ).Take(MaxBatchSize).ToListAsync(ct);
            }

            if (selections.Count == 0)
            {
                if (transaction is not null)
                    await transaction.CommitAsync(ct);
                return [];
            }

            var selectedIds = selections.Select(selection => selection.Id).ToArray();
            var loadedRows = await context.Outbox
                .Where(row => selectedIds.Contains(row.Id))
                .ToDictionaryAsync(row => row.Id, ct);
            var selected = new List<SelectedOutbox>();
            var totalBytes = 0;
            foreach (var selection in selections)
            {
                if (!loadedRows.TryGetValue(selection.Id, out var row))
                    continue;
                if (selected.Count > 0 && totalBytes + row.PayloadBytes.Length > MaxBatchBytes)
                    break;
                selected.Add(new SelectedOutbox(row, selection.IsFallback));
                totalBytes += row.PayloadBytes.Length;
            }

            var fallbackChatIds = selected
                .Where(claim => claim.IsFallback && claim.Row.ChatId.HasValue)
                .Select(claim => claim.Row.ChatId!.Value)
                .Distinct()
                .ToArray();
            if (fallbackChatIds.Length > 0)
            {
                var appearedRoots = (await context.Outbox
                    .AsNoTracking()
                    .Where(row => row.Destination == destination
                        && row.ChatId.HasValue
                        && fallbackChatIds.Contains(row.ChatId.Value)
                        && row.EventType == chatCreatedEventType)
                    .Select(row => row.ChatId!.Value)
                    .Distinct()
                    .ToListAsync(ct)).ToHashSet();
                selected.RemoveAll(claim => claim.IsFallback
                    && claim.Row.ChatId is Guid chatId
                    && appearedRoots.Contains(chatId));
            }

            if (selected.Count == 0)
            {
                if (transaction is not null)
                    await transaction.CommitAsync(ct);
                return [];
            }

            var leaseStartedAt = DateTime.UtcNow;
            foreach (var claim in selected)
            {
                var row = claim.Row;
                row.Status = OutboxStatus.Processing;
                row.NextAttemptAt = leaseStartedAt + ProcessingLease;
                if (row.ChatId.HasValue && row.EventType != chatCreatedEventType)
                    row.LastError = claim.IsFallback
                        ? ChatCreatedInFlightError
                        : ChatCreatedReleasedErrorPrefix + "in_flight";
            }

            await context.SaveChangesAsync(ct);
            if (transaction is not null)
                await transaction.CommitAsync(ct);
            return selected;
        });
    }

    private sealed record RecoveryCandidate(long Id, string Destination, string PreviousError);

    private static IQueryable<RecoveryCandidate> GetRecoveryCandidates(FederationContext context)
    {
        var chatCreated = FederationEvent.PayloadOneofCase.ChatCreated.ToString();
        return GetRecoveryEligibleRows(context)
            .Where(follower => context.Outbox.Any(created => created.Destination == follower.Destination
                && created.ChatId == follower.ChatId
                && created.EventType == chatCreated
                && created.Status == OutboxStatus.Delivered))
            .OrderBy(follower => follower.Id)
            .Take(MaxBatchSize)
            .Select(follower => new RecoveryCandidate(
                follower.Id,
                follower.Destination,
                follower.LastError!));
    }

    private static IQueryable<FederationOutbox> GetRecoveryEligibleRows(
        FederationContext context,
        string? destination = null)
    {
        var markerErrors = GetRecoveryMarkerErrors();
        var chatCreated = FederationEvent.PayloadOneofCase.ChatCreated.ToString();
        var candidates = context.Outbox
            .Where(follower => (follower.Status == OutboxStatus.Pending || follower.Status == OutboxStatus.DeadLetter)
                && follower.ChatId != null
                && follower.EventType != chatCreated
                && follower.LastError != null);
        if (destination is not null)
            candidates = candidates.Where(follower => follower.Destination == destination);

        var rowsWithCreation = candidates.Where(follower => context.Outbox.Any(created =>
            created.Destination == follower.Destination
            && created.ChatId == follower.ChatId
            && created.EventType == chatCreated));
        if (context.Database.ProviderName == "Microsoft.EntityFrameworkCore.Sqlite")
        {
            var legacyEligibleIds = GetSqliteLegacyRecoveryIds(context, destination);
            return rowsWithCreation.Where(follower => markerErrors.Contains(follower.LastError!)
                || legacyEligibleIds.Contains(follower.Id));
        }

        var legacyErrors = GetLegacyRecoveryErrors();
        return rowsWithCreation.Where(follower => markerErrors.Contains(follower.LastError!)
            || (legacyErrors.Contains(follower.LastError!)
                && follower.Attempts > 0
                && context.Outbox
                    .Where(created => created.Destination == follower.Destination
                        && created.ChatId == follower.ChatId
                        && created.EventType == chatCreated
                        && (!context.Outbox.Any(delivered => delivered.Destination == follower.Destination
                                && delivered.ChatId == follower.ChatId
                                && delivered.EventType == chatCreated
                                && delivered.Status == OutboxStatus.Delivered)
                            || created.Status == OutboxStatus.Delivered))
                    .Min(created => (DateTime?)created.CreatedAt)
                        > follower.NextAttemptAt.AddSeconds(-(follower.Attempts <= 1 ? 30d
                            : follower.Attempts == 2 ? 120d
                            : follower.Attempts == 3 ? 600d
                            : follower.Attempts == 4 ? 3600d
                            : 21600d))));
    }

    private static IQueryable<long> GetSqliteLegacyRecoveryIds(FederationContext context, string? destination)
    {
        var legacyErrors = GetLegacyRecoveryErrors();
        var chatCreated = FederationEvent.PayloadOneofCase.ChatCreated.ToString();
        // SQLite datetime() and AddSeconds() truncate subsecond values. Compare integer epoch
        // seconds plus the stored seven-digit fraction so the cutoff stays strict at microseconds.
        return context.Database.SqlQuery<long>($"""
            SELECT follower."Id" AS "Value"
            FROM "FederationOutbox" AS follower
            WHERE ({destination} IS NULL OR follower."Destination" = {destination})
              AND follower."Status" IN (0, 2)
              AND follower."ChatId" IS NOT NULL
              AND follower."EventType" <> {chatCreated}
              AND follower."LastError" IN ({legacyErrors[0]}, {legacyErrors[1]}, {legacyErrors[2]}, {legacyErrors[3]})
              AND follower."Attempts" > 0
              AND EXISTS (
                  SELECT 1 FROM "FederationOutbox" AS root
                  WHERE root."Destination" = follower."Destination"
                    AND root."ChatId" = follower."ChatId"
                    AND root."EventType" = {chatCreated}
              )
              AND (
                  SELECT MIN(
                      CAST(strftime('%s', substr(root."CreatedAt", 1, 19)) AS INTEGER) * 10000000
                      + CAST(substr(substr(root."CreatedAt", 21) || '0000000', 1, 7) AS INTEGER))
                  FROM "FederationOutbox" AS root
                  WHERE root."Destination" = follower."Destination"
                    AND root."ChatId" = follower."ChatId"
                    AND root."EventType" = {chatCreated}
                    AND (NOT EXISTS (
                        SELECT 1 FROM "FederationOutbox" AS delivered
                        WHERE delivered."Destination" = follower."Destination"
                          AND delivered."ChatId" = follower."ChatId"
                          AND delivered."EventType" = {chatCreated}
                          AND delivered."Status" = 1
                    ) OR root."Status" = 1)
              ) > (
                  (CAST(strftime('%s', substr(follower."NextAttemptAt", 1, 19)) AS INTEGER)
                      - CASE
                          WHEN follower."Attempts" <= 1 THEN 30
                          WHEN follower."Attempts" = 2 THEN 120
                          WHEN follower."Attempts" = 3 THEN 600
                          WHEN follower."Attempts" = 4 THEN 3600
                          ELSE 21600
                      END) * 10000000
                  + CAST(substr(substr(follower."NextAttemptAt", 21) || '0000000', 1, 7) AS INTEGER)
              )
            """);
    }

    private static string[] GetRecoveryMarkerErrors()
    {
        var maxAttemptsPrefix = "max_attempts:";
        return
        [
            ChatCreatedInFlightError,
            ChatCreatedPendingErrorPrefix + "retry",
            ChatCreatedPendingErrorPrefix + ChatUnknownErrorCode,
            maxAttemptsPrefix + ChatCreatedPendingErrorPrefix + "retry",
            maxAttemptsPrefix + ChatCreatedPendingErrorPrefix + ChatUnknownErrorCode,
        ];
    }

    private static string[] GetLegacyRecoveryErrors()
    {
        var maxAttemptsPrefix = "max_attempts:";
        return ["retry", maxAttemptsPrefix + "retry", ChatUnknownErrorCode, maxAttemptsPrefix + ChatUnknownErrorCode];
    }

    private static async Task RecoverPreCreationFollowersAsync(
        FederationContext context,
        IReadOnlyList<RecoveryCandidate> candidates,
        DateTime now,
        CancellationToken ct)
    {
        var rowsToRelease = candidates
            .Select(candidate => (candidate.Id, candidate.Destination, candidate.PreviousError, Reason: GetRecoveryReason(candidate.PreviousError)))
            .Where(candidate => candidate.Reason is not null)
            .Select(candidate => (candidate.Id, candidate.Destination, candidate.PreviousError, Reason: candidate.Reason!))
            .ToList();

        if (rowsToRelease.Count == 0)
            return;

        if (context.Database.IsRelational())
        {
            foreach (var group in rowsToRelease.GroupBy(row => (row.Destination, row.PreviousError, row.Reason)))
            {
                var ids = group.Select(row => row.Id).ToArray();
                await context.Outbox
                    .Where(follower => ids.Contains(follower.Id)
                        && follower.Destination == group.Key.Destination
                        && (follower.Status == OutboxStatus.Pending || follower.Status == OutboxStatus.DeadLetter)
                        && follower.LastError == group.Key.PreviousError
                        && context.Outbox.Any(created =>
                            created.Destination == follower.Destination
                            && created.ChatId == follower.ChatId
                            && created.EventType == FederationEvent.PayloadOneofCase.ChatCreated.ToString()
                            && created.Status == OutboxStatus.Delivered)
                        && GetRecoveryEligibleRows(context, group.Key.Destination)
                            .Any(eligible => eligible.Id == follower.Id))
                    .ExecuteUpdateAsync(update => update
                        .SetProperty(follower => follower.Status, OutboxStatus.Pending)
                        .SetProperty(follower => follower.Attempts, 0)
                        .SetProperty(follower => follower.LastError, ChatCreatedReleasedErrorPrefix + group.Key.Reason)
                        .SetProperty(follower => follower.NextAttemptAt, now), ct);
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
        }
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
        int maxAttempts,
        CancellationToken ct)
    {
        // Проверим: пир доступен?
        if (!peerResolved)
        {
            await ApplyTransportFailureAsync(context, selected, "peer_unresolved", maxAttempts, ct);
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
            await ApplyTransportFailureAsync(context, selected, "payload_corrupt", maxAttempts, ct);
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
            await ApplyTransportFailureAsync(context, selected, "transport_error", maxAttempts, ct);
            return;
        }

        // Per-event обработка. Если в ответе меньше результатов, чем в батче — недостающие считаем RETRY.
        var byEventId = response.Results.ToDictionary(r => r.EventId);
        foreach (var row in selected)
        {
            var eventIdStr = row.EventId.ToString();
            if (!byEventId.TryGetValue(eventIdStr, out var result))
            {
                ApplyRetry(context, row, "no_result", DateTime.UtcNow, maxAttempts);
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
                    ApplyRetry(context, row,
                        string.IsNullOrEmpty(result.ErrorCode) ? "retry" : result.ErrorCode,
                        DateTime.UtcNow,
                        maxAttempts);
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
        int maxAttempts)
    {
        var persistedReason = row.LastError?.StartsWith(ChatCreatedReleasedErrorPrefix, StringComparison.Ordinal) == true
            ? ChatCreatedReleasedErrorPrefix + reason
            : row.LastError?.StartsWith(ChatCreatedPendingErrorPrefix, StringComparison.Ordinal) == true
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
        int maxAttempts,
        CancellationToken ct)
    {
        var failedAt = DateTime.UtcNow;
        foreach (var row in rows)
            ApplyRetry(context, row, reason, failedAt, maxAttempts);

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
