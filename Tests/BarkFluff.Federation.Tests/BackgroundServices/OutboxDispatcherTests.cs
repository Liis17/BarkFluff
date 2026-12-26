using BarkFluff.Federation.BackgroundServices;
using BarkFluff.Federation.Consumers;
using BarkFluff.Federation.Domain.Entities;
using BarkFluff.Federation.Domain.Enums;
using BarkFluff.Federation.Infrastructure;
using BarkFluff.Federation.Persistence.Contexts;
using BarkFluff.Federation.Services;
using BarkFluff.Federation.Tests.Infrastructure;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Federation;
using BarkFluff.Shared.Queue.Federation;
using BarkFluff.Shared.Queue.Messages;
using BarkFluff.GrpcServer.Tracing;
using System.Diagnostics;
using System.Data.Common;
using System.Collections.Concurrent;
using BarkFluff.Shared.Exceptions.Messages;

using Google.Protobuf;
using Grpc.Core;

using MassTransit;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;

using Moq;
using Npgsql;

namespace BarkFluff.Federation.Tests.BackgroundServices;

public class OutboxDispatcherTests
{
    private sealed class RecoveryDeliveryRaceInterceptor(
        TestHelpers.TestDatabase database,
        long creationId) : DbCommandInterceptor
    {
        private int _creationUpdated;

        public TaskCompletionSource<bool> InitialPassCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public bool UsedSeparateConnections { get; private set; }

        public override async ValueTask<DbDataReader> ReaderExecutedAsync(
            DbCommand command,
            CommandExecutedEventData eventData,
            DbDataReader result,
            CancellationToken cancellationToken = default)
        {
            var sql = command.CommandText;
            if (database.PostgresConnectionString is not null
                && IsDeliveredRecoveryQuery(sql)
                && Interlocked.CompareExchange(ref _creationUpdated, 1, 0) == 0)
            {
                await MarkCreationDeliveredAsync(command, cancellationToken);
            }
            else if (IsCountQuery(sql))
            {
                InitialPassCompleted.TrySetResult(true);
            }

            return result;
        }

        private static bool IsDeliveredRecoveryQuery(string sql)
            => sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("LastError", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("Status\" = 1", StringComparison.OrdinalIgnoreCase);

        private static bool IsCountQuery(string sql)
            => sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("COUNT(", StringComparison.OrdinalIgnoreCase);

        private async Task MarkCreationDeliveredAsync(DbCommand command, CancellationToken ct)
        {
            await using var context = TestHelpers.CreateContext(database);
            await context.Database.OpenConnectionAsync(ct);
            UsedSeparateConnections = command.Connection is not null
                && !ReferenceEquals(command.Connection, context.Database.GetDbConnection());
            if (!UsedSeparateConnections)
                throw new InvalidOperationException("Recovery race test requires two open database connections.");

            var affected = await context.Outbox
                .Where(row => row.Id == creationId)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(row => row.Status, OutboxStatus.Delivered)
                    .SetProperty(row => row.PayloadBytes, Array.Empty<byte>()), ct);
            if (affected != 1)
                throw new InvalidOperationException("ChatCreated row was not updated by the competing connection.");
        }
    }

    private sealed class RecoveryClaimRaceInterceptor(
        TestHelpers.TestDatabase database,
        string destination,
        Guid chatId,
        long followerId,
        string followerError) : DbCommandInterceptor
    {
        private int _stateChanged;
        private int _orderedLimitedQueries;

        public TaskCompletionSource<bool> FirstPassCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public bool UsedSeparateConnections { get; private set; }

        public override async ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(
            DbCommand command,
            CommandEventData eventData,
            InterceptionResult<DbDataReader> result,
            CancellationToken cancellationToken = default)
        {
            if (IsClaimQuery(command.CommandText)
                && Interlocked.CompareExchange(ref _stateChanged, 1, 0) == 0)
                await DeliverCreationAndFinishFollowerAsync(command, cancellationToken);

            return result;
        }

        public override ValueTask<DbDataReader> ReaderExecutedAsync(
            DbCommand command,
            CommandExecutedEventData eventData,
            DbDataReader result,
            CancellationToken cancellationToken = default)
        {
            if (Volatile.Read(ref _stateChanged) == 1 && IsCountQuery(command.CommandText))
                FirstPassCompleted.TrySetResult(true);

            return ValueTask.FromResult(result);
        }

        private bool IsClaimQuery(string sql)
        {
            if (!sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase))
                return false;
            if (sql.Contains("FOR UPDATE SKIP LOCKED", StringComparison.OrdinalIgnoreCase))
                return true;
            return sql.Contains("ORDER BY", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("LIMIT", StringComparison.OrdinalIgnoreCase)
                && Interlocked.Increment(ref _orderedLimitedQueries) > 1;
        }

        private static bool IsCountQuery(string sql)
            => sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("COUNT(", StringComparison.OrdinalIgnoreCase);

        private async Task DeliverCreationAndFinishFollowerAsync(DbCommand command, CancellationToken ct)
        {
            await using var context = TestHelpers.CreateContext(database);
            await context.Database.OpenConnectionAsync(ct);
            UsedSeparateConnections = command.Connection is not null
                && !ReferenceEquals(command.Connection, context.Database.GetDbConnection());
            if (!UsedSeparateConnections)
                throw new InvalidOperationException("Recovery claim race test requires two open database connections.");

            await using var transaction = await context.Database.BeginTransactionAsync(ct);
            var creationEventId = Guid.NewGuid();
            var creation = new FederationOutbox
            {
                Destination = destination,
                ChatId = chatId,
                EventId = creationEventId,
                EventType = FederationEvent.PayloadOneofCase.ChatCreated.ToString(),
                PayloadBytes = EventPayload(creationEventId, chatId,
                    FederationEvent.PayloadOneofCase.ChatCreated.ToString()),
                CreatedAt = DateTime.UtcNow,
                NextAttemptAt = DateTime.UtcNow,
                Status = OutboxStatus.Pending,
            };
            context.Outbox.Add(creation);
            await context.SaveChangesAsync(ct);
            await context.Outbox
                .Where(row => row.Id == creation.Id)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(row => row.Status, OutboxStatus.Delivered)
                    .SetProperty(row => row.PayloadBytes, Array.Empty<byte>()), ct);
            var followerAffected = await context.Outbox
                .Where(row => row.Id == followerId && row.Status == OutboxStatus.Processing)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(row => row.Status, followerError.StartsWith("max_attempts:", StringComparison.Ordinal)
                        ? OutboxStatus.DeadLetter
                        : OutboxStatus.Pending)
                    .SetProperty(row => row.LastError, followerError)
                    .SetProperty(row => row.Attempts, 1)
                    .SetProperty(row => row.NextAttemptAt, DateTime.UtcNow.AddMinutes(-1)), ct);
            if (followerAffected != 1)
                throw new InvalidOperationException("The competing connection did not finish the in-flight follower.");

            await transaction.CommitAsync(ct);
        }
    }

    private enum RootMutationBoundary
    {
        BeforeClaim,
        BeforeCreationLookup,
    }

    private sealed class ClaimRootRaceInterceptor(
        TestHelpers.TestDatabase database,
        string destination,
        Guid chatId,
        RootMutationBoundary boundary,
        Func<DateTime, DateTime>? creationTimeFactory = null,
        bool insertCreation = true) : DbCommandInterceptor
    {
        private int _orderedLimitedQueries;
        private int _boundaryReached;
        private int _dispatchPasses;

        public TaskCompletionSource<bool> BoundaryReached { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<bool> FirstDispatchPassCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<bool> SecondDispatchPassCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public bool UsedSeparateConnections { get; private set; }
        public DateTime? ClaimCutoff { get; private set; }
        public DateTime? RootCreatedAt { get; private set; }

        public override async ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(
            DbCommand command,
            CommandEventData eventData,
            InterceptionResult<DbDataReader> result,
            CancellationToken cancellationToken = default)
        {
            var isBoundary = boundary == RootMutationBoundary.BeforeClaim
                ? IsClaimQuery(command.CommandText)
                : IsCreationLookup(command.CommandText);
            if (!isBoundary || Interlocked.CompareExchange(ref _boundaryReached, 1, 0) != 0)
                return result;

            var cutoff = boundary == RootMutationBoundary.BeforeClaim
                ? GetClaimCutoff(command)
                : DateTime.UtcNow;
            if (boundary == RootMutationBoundary.BeforeClaim)
                ClaimCutoff = cutoff;
            if (insertCreation)
                await InsertDeliveredCreationAsync(command, creationTimeFactory?.Invoke(cutoff) ?? DateTime.UtcNow,
                    cancellationToken);
            BoundaryReached.TrySetResult(true);
            return result;
        }

        public override ValueTask<DbDataReader> ReaderExecutedAsync(
            DbCommand command,
            CommandExecutedEventData eventData,
            DbDataReader result,
            CancellationToken cancellationToken = default)
        {
            if (Volatile.Read(ref _boundaryReached) == 1 && IsCountQuery(command.CommandText))
            {
                var pass = Interlocked.Increment(ref _dispatchPasses);
                if (pass >= 1)
                    FirstDispatchPassCompleted.TrySetResult(true);
                if (pass >= 2)
                    SecondDispatchPassCompleted.TrySetResult(true);
            }

            return ValueTask.FromResult(result);
        }

        private bool IsClaimQuery(string sql)
        {
            if (!sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase))
                return false;
            if (sql.Contains("FOR UPDATE SKIP LOCKED", StringComparison.OrdinalIgnoreCase))
                return true;
            return sql.Contains("ORDER BY", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("LIMIT", StringComparison.OrdinalIgnoreCase)
                && Interlocked.Increment(ref _orderedLimitedQueries) > 1;
        }

        private static bool IsCreationLookup(string sql)
            => sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("ChatId", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("EventType", StringComparison.OrdinalIgnoreCase)
                && !sql.Contains("PayloadBytes", StringComparison.OrdinalIgnoreCase)
                && !sql.Contains("LastError", StringComparison.OrdinalIgnoreCase)
                && !sql.Contains("ORDER BY", StringComparison.OrdinalIgnoreCase)
                && !sql.Contains("LIMIT", StringComparison.OrdinalIgnoreCase);

        private static bool IsCountQuery(string sql)
            => sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("COUNT(", StringComparison.OrdinalIgnoreCase);

        private static DateTime GetClaimCutoff(DbCommand command)
        {
            var values = command.Parameters.Cast<DbParameter>()
                .Select(parameter => parameter.Value)
                .OfType<DateTime>()
                .ToArray();
            if (values.Length != 1)
                throw new InvalidOperationException($"Expected one claim DateTime cutoff, found {values.Length}.");
            return values[0];
        }

        private async Task InsertDeliveredCreationAsync(DbCommand command, DateTime createdAt, CancellationToken ct)
        {
            await using var context = TestHelpers.CreateContext(database);
            await context.Database.OpenConnectionAsync(ct);
            UsedSeparateConnections = command.Connection is not null
                && !ReferenceEquals(command.Connection, context.Database.GetDbConnection());
            if (!UsedSeparateConnections)
                throw new InvalidOperationException("Claim boundary test requires two open database connections.");

            await using var transaction = await context.Database.BeginTransactionAsync(ct);
            var eventId = Guid.NewGuid();
            context.Outbox.Add(new FederationOutbox
            {
                Destination = destination,
                ChatId = chatId,
                EventId = eventId,
                EventType = FederationEvent.PayloadOneofCase.ChatCreated.ToString(),
                PayloadBytes = Array.Empty<byte>(),
                CreatedAt = createdAt,
                NextAttemptAt = createdAt,
                Status = OutboxStatus.Delivered,
            });
            await context.SaveChangesAsync(ct);
            await transaction.CommitAsync(ct);
            RootCreatedAt = createdAt;
        }
    }

    private sealed class ReclaimDeliveryRaceInterceptor(
        TestHelpers.TestDatabase database,
        long creationId) : DbCommandInterceptor
    {
        private int _creationUpdated;
        private int _reclaimSelectObserved;

        public TaskCompletionSource<bool> InitialPassCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public bool UsedSeparateConnections { get; private set; }

        public override ValueTask<DbDataReader> ReaderExecutedAsync(
            DbCommand command,
            CommandExecutedEventData eventData,
            DbDataReader result,
            CancellationToken cancellationToken = default)
        {
            var sql = command.CommandText;
            if (IsReclaimSelect(sql))
                Interlocked.Exchange(ref _reclaimSelectObserved, 1);
            else if (Volatile.Read(ref _creationUpdated) == 1 && IsReclaimWrite(sql))
                InitialPassCompleted.TrySetResult(true);

            return ValueTask.FromResult(result);
        }

        public override async ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(
            DbCommand command,
            CommandEventData eventData,
            InterceptionResult<DbDataReader> result,
            CancellationToken cancellationToken = default)
        {
            if (ShouldRace(command.CommandText))
                await MarkCreationDeliveredAsync(command, cancellationToken);
            return result;
        }

        public override async ValueTask<InterceptionResult<int>> NonQueryExecutingAsync(
            DbCommand command,
            CommandEventData eventData,
            InterceptionResult<int> result,
            CancellationToken cancellationToken = default)
        {
            var sql = command.CommandText;
            if (ShouldRace(sql))
                await MarkCreationDeliveredAsync(command, cancellationToken);

            return result;
        }

        public override ValueTask<int> NonQueryExecutedAsync(
            DbCommand command,
            CommandExecutedEventData eventData,
            int result,
            CancellationToken cancellationToken = default)
        {
            if (Volatile.Read(ref _creationUpdated) == 1 && IsReclaimWrite(command.CommandText))
                InitialPassCompleted.TrySetResult(true);
            return ValueTask.FromResult(result);
        }

        private static bool IsReclaimSelect(string sql)
            => sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("NextAttemptAt", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("Status", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("<=", StringComparison.OrdinalIgnoreCase);

        private static bool IsConditionalReclaimUpdate(string sql)
            => sql.StartsWith("UPDATE", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("Status", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("NextAttemptAt", StringComparison.OrdinalIgnoreCase)
                && !sql.Contains("LastError", StringComparison.OrdinalIgnoreCase);

        private static bool IsReclaimWrite(string sql)
            => sql.StartsWith("UPDATE", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("Status", StringComparison.OrdinalIgnoreCase)
                && !sql.Contains("Attempts", StringComparison.OrdinalIgnoreCase)
                && !sql.Contains("LastError", StringComparison.OrdinalIgnoreCase);

        private bool ShouldRace(string sql)
        {
            var isUpdate = IsConditionalReclaimUpdate(sql)
                || (Volatile.Read(ref _reclaimSelectObserved) == 1 && IsReclaimWrite(sql));
            return isUpdate && Interlocked.CompareExchange(ref _creationUpdated, 1, 0) == 0;
        }

        private async Task MarkCreationDeliveredAsync(DbCommand command, CancellationToken ct)
        {
            await using var context = TestHelpers.CreateContext(database);
            await context.Database.OpenConnectionAsync(ct);
            UsedSeparateConnections = command.Connection is not null
                && !ReferenceEquals(command.Connection, context.Database.GetDbConnection());
            if (!UsedSeparateConnections)
                throw new InvalidOperationException("Reclaim race test requires two open database connections.");

            var affected = await context.Outbox
                .Where(row => row.Id == creationId)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(row => row.Status, OutboxStatus.Delivered)
                    .SetProperty(row => row.PayloadBytes, Array.Empty<byte>())
                    .SetProperty(row => row.NextAttemptAt, DateTime.UtcNow.AddHours(1)), ct);
            if (affected != 1)
                throw new InvalidOperationException("ChatCreated row was not updated by the competing connection.");
        }
    }

    private sealed class RecoveryQueryCaptureInterceptor : DbCommandInterceptor
    {
        private int _dispatchPasses;

        public TaskCompletionSource<bool> FirstRecoveryQueryObserved { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<bool> FirstDispatchPassCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<bool> SecondDispatchPassCompleted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public ConcurrentQueue<string> RecoverySql { get; } = new();

        public override ValueTask<DbDataReader> ReaderExecutedAsync(
            DbCommand command,
            CommandExecutedEventData eventData,
            DbDataReader result,
            CancellationToken cancellationToken = default)
        {
            var sql = command.CommandText;
            if (sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("FederationOutbox", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("LastError", StringComparison.OrdinalIgnoreCase))
            {
                RecoverySql.Enqueue(sql);
                FirstRecoveryQueryObserved.TrySetResult(true);
            }
            else if (sql.StartsWith("SELECT", StringComparison.OrdinalIgnoreCase)
                && sql.Contains("COUNT(", StringComparison.OrdinalIgnoreCase))
            {
                var pass = Interlocked.Increment(ref _dispatchPasses);
                if (pass >= 1)
                    FirstDispatchPassCompleted.TrySetResult(true);
                if (pass >= 2)
                    SecondDispatchPassCompleted.TrySetResult(true);
            }

            return ValueTask.FromResult(result);
        }
    }

    [Fact]
    public async Task Dispatch_MixedTraces_UsesSeparateCallsWithOriginalParents()
    {
        using var diagnostics = new TraceDiagnostics();
        await diagnostics.StartAsync(CancellationToken.None);
        var observed = new ConcurrentDictionary<Guid, ActivityContext>();
        var calls = 0;
        var stub = new StubS2SApi
        {
            ObserveDelivery = (request, context) =>
            {
                Interlocked.Increment(ref calls);
                var header = context.RequestHeaders.FirstOrDefault(value => value.Key == "traceparent")?.Value;
                ActivityContext.TryParse(header, null, out var parent);
                foreach (var evt in request.Events)
                    observed[Guid.Parse(evt.EventId)] = parent;
            },
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                response.Results.AddRange(request.Events.Select(evt => new EventResult { EventId = evt.EventId, Status = EventStatus.Ok }));
                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var first = await SeedRowAsync(db, server.HostName);
            var second = await SeedRowAsync(db, server.HostName);
            var expected = new Dictionary<Guid, ActivityContext>();
            foreach (var row in new[] { first, second })
            {
                using var origin = new Activity("origin").SetIdFormat(ActivityIdFormat.W3C).Start();
                expected[row.EventId] = origin.Context;
                await using var context = TestHelpers.CreateContext(db);
                var stored = await context.Outbox.SingleAsync(value => value.Id == row.Id);
                stored.TraceParent = origin.Id;
                await context.SaveChangesAsync();
            }

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(async () =>
                (await ReloadAsync(db, first.Id)).Status == OutboxStatus.Delivered &&
                (await ReloadAsync(db, second.Id)).Status == OutboxStatus.Delivered, "both traces should be delivered");
            await dispatcher.StopAsync(CancellationToken.None);

            calls.Should().Be(2);
            foreach (var (eventId, parent) in expected)
            {
                observed[eventId].TraceId.Should().Be(parent.TraceId);
                observed[eventId].SpanId.Should().NotBe(parent.SpanId);
            }
        }
    }

    private static async Task<(TestHelpers.TestDatabase Db, ServiceProvider Provider, OutboxDispatcher Dispatcher)> CreateDispatcherAsync(
        IDictionary<string, string?>? configOverrides = null,
        IPublishEndpoint? publishEndpoint = null,
        TestHelpers.TestDatabase? testDatabase = null,
        DbCommandInterceptor? commandInterceptor = null)
    {
        var db = testDatabase ?? TestHelpers.CreateDatabase();
        var configuration = TestHelpers.CreateConfiguration(configOverrides);
        var provider = TestHelpers.CreateProvider(
            db, configuration, publishEndpoint: publishEndpoint, commandInterceptor: commandInterceptor);

        // Активный ключ нужен XFedClientInterceptor'у при реальных исходящих вызовах.
        await using (var seed = TestHelpers.CreateContext(db))
        {
            await TestHelpers.EnsureActiveKeyAsync(seed);
        }
        await provider.GetRequiredService<ActiveSigningKeyCache>().RefreshAsync();

        var dispatcher = new OutboxDispatcher(
            provider.GetRequiredService<IServiceScopeFactory>(),
            configuration,
            provider.GetRequiredService<FederationSwitch>(),
            provider.GetRequiredService<BarkFluff.GrpcServer.Metrics.MetricsCollector>(),
            NullLogger<OutboxDispatcher>.Instance);

        return (db, provider, dispatcher);
    }

    private static byte[] EventPayload(Guid eventId, Guid chatId, string eventType)
    {
        var evt = new FederationEvent
        {
            EventId = eventId.ToString(),
            OriginServer = TestHelpers.OwnServerName,
            OriginTsMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
        };
        if (eventType == "ChatCreated")
            evt.ChatCreated = new ChatCreatedPayload { ChatId = chatId.ToString() };
        else
            evt.NewMessage = new NewMessagePayload
            {
                ChatId = chatId.ToString(),
                FederatedMessageId = Guid.NewGuid().ToString(),
            };
        return evt.ToByteArray();
    }

    private static async Task<FederationOutbox> SeedRowAsync(
        TestHelpers.TestDatabase db,
        string destination,
        Guid? chatId = null,
        byte[]? payload = null,
        Guid? eventId = null,
        OutboxStatus status = OutboxStatus.Pending,
        TimeSpan? nextAttemptOffset = null,
        string eventType = "NewMessage")
    {
        await using var context = TestHelpers.CreateContext(db);
        var id = eventId ?? Guid.NewGuid();
        var payloadChatId = chatId ?? Guid.NewGuid();
        var row = new FederationOutbox
        {
            Destination = destination,
            ChatId = chatId,
            EventId = id,
            EventType = eventType,
            PayloadBytes = payload ?? EventPayload(id, payloadChatId, eventType),
            CreatedAt = DateTime.UtcNow,
            NextAttemptAt = DateTime.UtcNow + (nextAttemptOffset ?? TimeSpan.Zero),
            Status = status,
        };
        context.Outbox.Add(row);
        await context.SaveChangesAsync();
        return row;
    }

    private static async Task SeedManualPeerAsync(TestHelpers.TestDatabase db, string serverName, string endpoint)
    {
        await using var context = TestHelpers.CreateContext(db);
        context.KnownServers.Add(new KnownServer
        {
            ServerName = serverName,
            FederationEndpoint = endpoint,
            Source = KnownServerSource.Manual,
            Status = KnownServerStatus.Active,
            FirstSeenAt = DateTime.UtcNow,
            LastSeenAt = DateTime.UtcNow,
            ProtocolVersion = 1,
        });
        await context.SaveChangesAsync();
    }

    private static async Task<FederationOutbox> ReloadAsync(TestHelpers.TestDatabase db, long id)
    {
        await using var context = TestHelpers.CreateContext(db);
        return await context.Outbox.SingleAsync(r => r.Id == id);
    }

    private static async Task<FederationOutbox?> ReloadMaybeAsync(TestHelpers.TestDatabase db, long id)
    {
        await using var context = TestHelpers.CreateContext(db);
        return await context.Outbox.SingleOrDefaultAsync(r => r.Id == id);
    }

    [Fact]
    public async Task Dispatch_InactiveSwitch_RowsUntouched()
    {
        var (db, provider, dispatcher) = await CreateDispatcherAsync(new Dictionary<string, string?>
        {
            ["Federation:Enabled"] = "false",
        });
        using (provider)
        {
            var row = await SeedRowAsync(db, "ghost.test");

            await dispatcher.StartAsync(CancellationToken.None);
            await Task.Delay(300); // негативный кейс: ждём фиксированно, эффекта быть не должно
            await dispatcher.StopAsync(CancellationToken.None);

            var reloaded = await ReloadAsync(db, row.Id);
            reloaded.Attempts.Should().Be(0);
            reloaded.Status.Should().Be(OutboxStatus.Pending);
        }
    }

    [Fact]
    public async Task Dispatch_UnresolvedPeer_BackoffWithReason()
    {
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            var row = await SeedRowAsync(db, "ghost.test");
            var before = DateTime.UtcNow;

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, row.Id)).Attempts == 1,
                "ожидалась попытка доставки с backoff");
            await dispatcher.StopAsync(CancellationToken.None);

            var reloaded = await ReloadAsync(db, row.Id);
            reloaded.Status.Should().Be(OutboxStatus.Pending);
            reloaded.LastError.Should().Be("peer_unresolved");
            // Первая ступень backoff — 30 секунд.
            reloaded.NextAttemptAt.Should().BeOnOrAfter(before + TimeSpan.FromSeconds(29));
            reloaded.NextAttemptAt.Should().BeOnOrBefore(DateTime.UtcNow + TimeSpan.FromSeconds(35));
        }
    }

    [Fact]
    public async Task Dispatch_MaxAttemptsReached_GoesToDeadLetter()
    {
        var (db, provider, dispatcher) = await CreateDispatcherAsync(new Dictionary<string, string?>
        {
            ["Federation:OutboxMaxAttempts"] = "1",
        });
        using (provider)
        {
            var row = await SeedRowAsync(db, "ghost.test");

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, row.Id)).Status == OutboxStatus.DeadLetter,
                "строка должна уйти в DeadLetter после исчерпания попыток");
            await dispatcher.StopAsync(CancellationToken.None);

            var reloaded = await ReloadAsync(db, row.Id);
            reloaded.LastError.Should().Be("max_attempts:peer_unresolved");
        }
    }

    [Fact]
    public async Task Dispatch_PerChatOrdering_OnlyHeadOfEachChatIsDispatched()
    {
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            var chatX = Guid.NewGuid();
            var first = await SeedRowAsync(db, "ghost.test", chatX);
            var blocked = await SeedRowAsync(db, "ghost.test", chatX); // ждёт first
            var otherChat = await SeedRowAsync(db, "ghost.test", Guid.NewGuid());
            var noChat = await SeedRowAsync(db, "ghost.test");

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, first.Id)).Attempts == 1,
                "голова очереди чата должна быть обработана");
            await dispatcher.StopAsync(CancellationToken.None);

            (await ReloadAsync(db, blocked.Id)).Attempts.Should().Be(0, "более позднее событие того же чата ждёт");
            (await ReloadAsync(db, otherChat.Id)).Attempts.Should().Be(1, "чужие чаты не блокируются");
            (await ReloadAsync(db, noChat.Id)).Attempts.Should().Be(1, "события без чата едут без ограничений");
        }
    }

    [Fact]
    public async Task Dispatch_BatchSizeLimit_AtMost100PerDestination()
    {
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            var ids = new List<long>();
            for (var i = 0; i < 101; i++)
                ids.Add((await SeedRowAsync(db, "ghost.test")).Id);

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () =>
                {
                    await using var context = TestHelpers.CreateContext(db);
                    return await context.Outbox.CountAsync(r => r.Attempts == 1) == 100;
                },
                "батч ограничен 100 событиями");
            await dispatcher.StopAsync(CancellationToken.None);

            await using var verify = TestHelpers.CreateContext(db);
            (await verify.Outbox.CountAsync(r => r.Attempts == 0)).Should().Be(1);
        }
    }

    [Fact]
    public async Task Dispatch_BatchBytesLimit_StopsAt1Mb()
    {
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            var payload = new byte[600_000];
            var first = await SeedRowAsync(db, "ghost.test", payload: payload);
            var second = await SeedRowAsync(db, "ghost.test", payload: payload);

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, first.Id)).Attempts == 1,
                "первая строка должна попасть в батч");
            await dispatcher.StopAsync(CancellationToken.None);

            (await ReloadAsync(db, second.Id)).Attempts.Should().Be(0, "600КБ + 600КБ не влезают в 1МБ батч");
        }
    }

    [Fact]
    public async Task Dispatch_TransportError_BackoffsWholeBatch()
    {
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            // Пир известен, но порт мёртв — соединение отклоняется → RpcException → backoff.
            await SeedManualPeerAsync(db, "peer-down.test", "http://peer-down.test:1");
            var row = await SeedRowAsync(db, "peer-down.test");

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, row.Id)).Attempts == 1,
                "транспортная ошибка должна дать backoff");
            await dispatcher.StopAsync(CancellationToken.None);

            var reloaded = await ReloadAsync(db, row.Id);
            reloaded.Status.Should().Be(OutboxStatus.Pending);
            reloaded.LastError.Should().Be("transport_error");
        }
    }

    [Fact]
    public async Task Dispatch_SuccessfulDelivery_PerEventClassification()
    {
        var stub = new StubS2SApi();
        await using var server = await LoopbackS2SServer.StartAsync(stub);

        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);

            var ok = await SeedRowAsync(db, server.HostName);
            var duplicate = await SeedRowAsync(db, server.HostName);
            var rejected = await SeedRowAsync(db, server.HostName);
            var retry = await SeedRowAsync(db, server.HostName);
            var noResult = await SeedRowAsync(db, server.HostName);

            stub.OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    if (evt.EventId == ok.EventId.ToString())
                        response.Results.Add(new EventResult { EventId = evt.EventId, Status = EventStatus.Ok });
                    else if (evt.EventId == duplicate.EventId.ToString())
                        response.Results.Add(new EventResult { EventId = evt.EventId, Status = EventStatus.AlreadyProcessed });
                    else if (evt.EventId == rejected.EventId.ToString())
                        response.Results.Add(new EventResult { EventId = evt.EventId, Status = EventStatus.Rejected, ErrorCode = "FederatedDmRejected" });
                    else if (evt.EventId == retry.EventId.ToString())
                        response.Results.Add(new EventResult { EventId = evt.EventId, Status = EventStatus.Retry, ErrorCode = "NotImplementedYet" });
                    // noResult намеренно не добавлен — недостающий результат трактуется как RETRY.
                }
                return response;
            };

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, ok.Id)).Status == OutboxStatus.Delivered,
                "OK-событие должно быть доставлено");
            await dispatcher.StopAsync(CancellationToken.None);

            (await ReloadAsync(db, ok.Id)).Status.Should().Be(OutboxStatus.Delivered);
            (await ReloadAsync(db, duplicate.Id)).Status.Should().Be(OutboxStatus.Delivered, "ALREADY_PROCESSED засчитывается как доставка");

            var rejectedRow = await ReloadAsync(db, rejected.Id);
            rejectedRow.Status.Should().Be(OutboxStatus.DeadLetter, "REJECTED → DeadLetter немедленно");
            rejectedRow.LastError.Should().Be("FederatedDmRejected");
            rejectedRow.Attempts.Should().Be(0);

            var retryRow = await ReloadAsync(db, retry.Id);
            retryRow.Status.Should().Be(OutboxStatus.Pending);
            retryRow.Attempts.Should().Be(1);
            retryRow.LastError.Should().Be("NotImplementedYet");

            var noResultRow = await ReloadAsync(db, noResult.Id);
            noResultRow.Attempts.Should().Be(1);
            noResultRow.LastError.Should().Be("no_result");
        }
    }

    [Fact]
    public async Task Dispatch_StuckProcessingRow_IsReclaimedAndRetried()
    {
        // Крэш инстанса в момент отправки: строка застряла в Processing с истёкшим lease —
        // reclaim должен вернуть её в Pending и диспетчеры продолжат доставку (docs/scaling/federation.md).
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            var row = await SeedRowAsync(db, "ghost.test", status: OutboxStatus.Processing, nextAttemptOffset: TimeSpan.FromMinutes(-1));

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, row.Id)).Attempts == 1,
                "reclaim должен вернуть строку в оборот и дать попытку доставки");
            await dispatcher.StopAsync(CancellationToken.None);

            var reloaded = await ReloadAsync(db, row.Id);
            reloaded.Status.Should().Be(OutboxStatus.Pending);
            reloaded.LastError.Should().Be("peer_unresolved");
        }
    }

    [Fact]
    public async Task Dispatch_ProcessingHeadOfChat_BlocksLaterEvents()
    {
        // Голова чата в полёте на другом инстансе (Processing, lease не истёк): следующее событие
        // того же чата не должно быть отправлено, пока голова не завершится.
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            var chatX = Guid.NewGuid();
            await SeedRowAsync(db, "ghost.test", chatX, status: OutboxStatus.Processing, nextAttemptOffset: TimeSpan.FromMinutes(1));
            var later = await SeedRowAsync(db, "ghost.test", chatX);

            await dispatcher.StartAsync(CancellationToken.None);
            await Task.Delay(300); // негативный кейс: ждём фиксированно, отправки быть не должно
            await dispatcher.StopAsync(CancellationToken.None);

            (await ReloadAsync(db, later.Id)).Attempts.Should().Be(0, "событие за Processing-головой ждёт своей очереди");
        }
    }

    [Fact]
    public async Task Dispatch_FirstMessageConsumerArrivesAfterRetriedFollowUp_ChatCreatedPrecedesMessages()
    {
        var sentTypes = new ConcurrentQueue<FederationEvent.PayloadOneofCase>();
        var createdAttempts = 0;
        var remoteChatExists = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    sentTypes.Enqueue(evt.PayloadCase);
                    var status = evt.PayloadCase switch
                    {
                        FederationEvent.PayloadOneofCase.ChatCreated when Interlocked.Increment(ref createdAttempts) == 1 =>
                            MarkCreatedButLoseAcknowledgement(),
                        FederationEvent.PayloadOneofCase.ChatCreated => EventStatus.AlreadyProcessed,
                        FederationEvent.PayloadOneofCase.NewMessage when Volatile.Read(ref remoteChatExists) == 0 => EventStatus.Retry,
                        _ => EventStatus.Ok,
                    };
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = status,
                        ErrorCode = status == EventStatus.Retry ? ChatUnknownException.Code : string.Empty,
                    });
                }

                return response;
            },
        };

        EventStatus MarkCreatedButLoseAcknowledgement()
        {
            Interlocked.Exchange(ref remoteChatExists, 1);
            return EventStatus.Retry;
        }

        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;

        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var (db, provider, dispatcher) = await CreateDispatcherAsync(testDatabase: testDb);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var chatId = Guid.NewGuid();
            var peerUuid = Guid.NewGuid();
            var senderUuid = Guid.NewGuid();
            var config = TestHelpers.CreateConfiguration();

            await using (var context = TestHelpers.CreateContext(db))
            {
                await TestHelpers.EnsureActiveKeyAsync(context);
                var writer = new OutboxWriter(context, TestHelpers.CreateSigningKeyService(context), config, new MetricsCollector());
                var consumer = new NewMessageFederationConsumer(writer, config, new MetricsCollector());
                var followUp = new NewMessageEvent
                {
                    ChatId = chatId,
                    IsFederated = true,
                    FederatedId = Guid.NewGuid(),
                    SenderUuid = senderUuid,
                    LastChangeAt = DateTimeOffset.UtcNow,
                };
                followUp.RemoteParticipants.Add(new FederatedParticipant { Uuid = peerUuid, ServerName = server.HostName });

                // At-least-once delivery can let the follow-up reach this consumer before the first message.
                await consumer.Consume(ConsumeContextOf(followUp));
                var earlierFollowUp = await context.Outbox.SingleAsync();
                earlierFollowUp.Attempts = 1;
                earlierFollowUp.LastError = ChatUnknownException.Code;
                earlierFollowUp.NextAttemptAt = DateTime.UtcNow;
                await context.SaveChangesAsync();

                var firstMessage = new NewMessageEvent
                {
                    ChatId = chatId,
                    IsFederated = true,
                    IsFirstMessageInChat = true,
                    FederatedId = Guid.NewGuid(),
                    SenderUuid = senderUuid,
                    InitiatorUuid = senderUuid,
                    InviteeUuid = peerUuid,
                    SenderFid = "@alice:node-a.test",
                    LastChangeAt = DateTimeOffset.UtcNow,
                };
                firstMessage.RemoteParticipants.Add(new FederatedParticipant { Uuid = peerUuid, ServerName = server.HostName });
                await consumer.Consume(ConsumeContextOf(firstMessage));

                var rows = await context.Outbox.OrderBy(row => row.Id).ToListAsync();
                rows.Should().HaveCount(3);
                rows.Select(row => row.EventType).Should().Equal("NewMessage", "ChatCreated", "NewMessage");
            }

            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    () => Task.FromResult(!sentTypes.IsEmpty),
                    "the dispatcher should start sending the chat's outbox events");
                sentTypes.TryPeek(out var firstSent).Should().BeTrue();
                firstSent.Should().Be(FederationEvent.PayloadOneofCase.ChatCreated,
                    "ChatCreated must pass a retried earlier NewMessage");

                var created = await ReloadByEventTypeAsync(db, chatId, "ChatCreated");
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, created.Id)).Attempts == 1,
                    "the first ChatCreated delivery should be retried after the simulated lost response");

                await using (var context = TestHelpers.CreateContext(db))
                {
                    var retry = await context.Outbox.SingleAsync(row => row.Id == created.Id);
                    retry.NextAttemptAt = DateTime.UtcNow.AddSeconds(-1);
                    await context.SaveChangesAsync();
                }

                await TestHelpers.WaitUntilAsync(
                    async () => (await GetRowsAsync(db, chatId)).All(row => row.Status == OutboxStatus.Delivered),
                    "an AlreadyProcessed retry should release the ordered NewMessage events",
                    timeoutMs: 20000);

                sentTypes.ToArray().Should().Equal(
                    FederationEvent.PayloadOneofCase.ChatCreated,
                    FederationEvent.PayloadOneofCase.ChatCreated,
                    FederationEvent.PayloadOneofCase.NewMessage,
                    FederationEvent.PayloadOneofCase.NewMessage);
                (await GetRowsAsync(db, chatId)).Single(row => row.EventType == "ChatCreated")
                    .Status.Should().Be(OutboxStatus.Delivered);
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_InFlightChatUnknownFollower_IsRetriedAfterLaterChatCreatedDelivery()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var followerEventId = Guid.NewGuid();
        var followerInFlight = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var releaseFirstFollower = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var sentTypes = new ConcurrentQueue<FederationEvent.PayloadOneofCase>();
        var followerCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEventsAsync = async (request, ct) =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    sentTypes.Enqueue(evt.PayloadCase);
                    var status = EventStatus.Ok;
                    var errorCode = string.Empty;
                    if (evt.EventId == followerEventId.ToString() && Interlocked.Increment(ref followerCalls) == 1)
                    {
                        followerInFlight.TrySetResult(true);
                        await releaseFirstFollower.Task.WaitAsync(ct);
                        status = EventStatus.Retry;
                        errorCode = string.Empty;
                    }

                    response.Results.Add(new EventResult { EventId = evt.EventId, Status = status, ErrorCode = errorCode });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(config, testDatabase: testDb);
        var (secondDb, secondProvider, secondDispatcher) = await CreateDispatcherAsync(config, testDatabase: testDb);
        using (provider)
        using (secondProvider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var follower = await SeedRowAsync(db, server.HostName, chatId, eventId: followerEventId);
            await dispatcher.StartAsync(CancellationToken.None);
            var secondDispatcherStarted = false;
            try
            {
                await followerInFlight.Task.WaitAsync(TimeSpan.FromSeconds(5));
                (await ReloadAsync(db, follower.Id)).Status.Should().Be(OutboxStatus.Processing);

                var creation = await SeedRowAsync(db, server.HostName, chatId, eventType: "ChatCreated");
                await secondDispatcher.StartAsync(CancellationToken.None);
                secondDispatcherStarted = true;
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(secondDb, creation.Id)).Status == OutboxStatus.Delivered,
                    "another dispatcher should deliver the newly inserted ChatCreated while NewMessage is still in flight");

                (await ReloadAsync(db, follower.Id)).Status.Should().Be(OutboxStatus.Processing);
                releaseFirstFollower.TrySetResult(true);

                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, follower.Id)).Status == OutboxStatus.Delivered,
                    "the empty-code retry from the pre-creation call should receive a fresh bounded attempt",
                    timeoutMs: 15000);

                sentTypes.ToArray().Should().Equal(
                    FederationEvent.PayloadOneofCase.NewMessage,
                    FederationEvent.PayloadOneofCase.ChatCreated,
                    FederationEvent.PayloadOneofCase.NewMessage);
                followerCalls.Should().Be(2);
                var deliveredCreation = await ReloadAsync(db, creation.Id);
                deliveredCreation.PayloadBytes.Should().BeEmpty("the permanent gate marker should not retain participant payload");
                (await ReloadAsync(db, follower.Id)).Attempts.Should().Be(0,
                    "the pre-creation attempt must not consume the bounded post-creation retry budget");
            }
            finally
            {
                releaseFirstFollower.TrySetResult(true);
                if (secondDispatcherStarted)
                    await secondDispatcher.StopAsync(CancellationToken.None);
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_CompletedEmptyCodeRetryBeforeChatCreated_IsRecoveredOnceAfterCreationDelivery()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var followerEventId = Guid.NewGuid();
        var followerCalls = 0;
        var sentTypes = new ConcurrentQueue<FederationEvent.PayloadOneofCase>();
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    sentTypes.Enqueue(evt.PayloadCase);
                    var status = evt.EventId == followerEventId.ToString()
                        && Interlocked.Increment(ref followerCalls) == 1
                        ? EventStatus.Retry
                        : EventStatus.Ok;
                    response.Results.Add(new EventResult { EventId = evt.EventId, Status = status });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(config, testDatabase: testDb);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var follower = await SeedRowAsync(db, server.HostName, chatId, eventId: followerEventId);

            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, follower.Id)).Status == OutboxStatus.DeadLetter,
                    "an old peer's empty-code pre-creation retry should exhaust its first bounded budget");
                (await ReloadAsync(db, follower.Id)).LastError.Should().Be("max_attempts:before_chat_created:retry");

                var creation = await SeedRowAsync(db, server.HostName, chatId, eventType: "ChatCreated");
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, follower.Id)).Status == OutboxStatus.Delivered,
                    "a delivered ChatCreated should release the eligible legacy retry for one fresh budget",
                    timeoutMs: 15000);

                sentTypes.ToArray().Should().Equal(
                    FederationEvent.PayloadOneofCase.NewMessage,
                    FederationEvent.PayloadOneofCase.ChatCreated,
                    FederationEvent.PayloadOneofCase.NewMessage);
                followerCalls.Should().Be(2);
                (await ReloadAsync(db, creation.Id)).Status.Should().Be(OutboxStatus.Delivered);
                (await ReloadAsync(db, follower.Id)).Attempts.Should().Be(0);
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_PreUpgradeRetryWithFailureBeforeCreation_IsRecoveredOnce()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var followerCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                Interlocked.Add(ref followerCalls, request.Events.Count);
                var response = new DeliverEventsResponse();
                response.Results.AddRange(request.Events.Select(evt => new EventResult
                {
                    EventId = evt.EventId,
                    Status = EventStatus.Ok,
                }));
                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(config, testDatabase: testDb);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var chatId = Guid.NewGuid();
            var failureAt = DateTime.UtcNow.AddMinutes(-1);
            var creation = await SeedRowAsync(db, server.HostName, chatId, status: OutboxStatus.Delivered, eventType: "ChatCreated");
            var follower = await SeedRowAsync(db, server.HostName, chatId, status: OutboxStatus.DeadLetter);
            await using (var context = TestHelpers.CreateContext(db))
            {
                var oldCreation = await context.Outbox.SingleAsync(row => row.Id == creation.Id);
                oldCreation.CreatedAt = failureAt.AddSeconds(10);
                var oldFollower = await context.Outbox.SingleAsync(row => row.Id == follower.Id);
                oldFollower.CreatedAt = failureAt.AddSeconds(-10);
                oldFollower.Attempts = 1;
                oldFollower.LastError = "max_attempts:retry";
                oldFollower.NextAttemptAt = failureAt.AddSeconds(30);
                await context.SaveChangesAsync();
            }

            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, follower.Id)).Status == OutboxStatus.Delivered,
                    "a pre-upgrade retry is eligible only when its persisted failure time predates ChatCreated");
                (await ReloadAsync(db, follower.Id)).Attempts.Should().Be(0);
                followerCalls.Should().Be(1);
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_LegacyRetryAfterCreationExhaustion_IsNotRecovered()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var followerEventId = Guid.NewGuid();
        var followerCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    var isFollower = evt.EventId == followerEventId.ToString();
                    if (isFollower)
                        Interlocked.Increment(ref followerCalls);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = isFollower ? EventStatus.Retry : EventStatus.Ok,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(config, testDatabase: testDb);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var creation = await SeedRowAsync(db, server.HostName, chatId, status: OutboxStatus.Delivered, eventType: "ChatCreated");
            var follower = await SeedRowAsync(db, server.HostName, chatId, eventId: followerEventId);
            var unrelated = await SeedRowAsync(db, server.HostName, Guid.NewGuid());

            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, follower.Id)).Status == OutboxStatus.DeadLetter
                        && (await ReloadAsync(db, unrelated.Id)).Status == OutboxStatus.Delivered,
                    "the ordinary exhausted retry should remain terminal while unrelated work proceeds");
                await dispatcher.StopAsync(CancellationToken.None);

                (await ReloadAsync(db, follower.Id)).LastError.Should().Be("max_attempts:after_chat_created:retry");
                (await ReloadAsync(db, follower.Id)).Attempts.Should().Be(1);
                (await ReloadAsync(db, creation.Id)).Status.Should().Be(OutboxStatus.Delivered);
                followerCalls.Should().Be(1);
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Theory]
    [InlineData(OutboxStatus.DeadLetter, "max_attempts:before_chat_created:retry")]
    [InlineData(OutboxStatus.Pending, "before_chat_created:retry")]
    public async Task Dispatch_ConcurrentCreationDeliveryDoesNotSkipRecoverableFollowerOrReuseItsBudget(
        OutboxStatus initialStatus,
        string preCreationError)
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var followerEventId = Guid.NewGuid();
        var followUpEventId = Guid.NewGuid();
        var sentEventIds = new ConcurrentQueue<string>();
        var followerCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    sentEventIds.Enqueue(evt.EventId);
                    var isFollower = evt.EventId == followerEventId.ToString();
                    if (isFollower)
                        Interlocked.Increment(ref followerCalls);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = isFollower ? EventStatus.Retry : EventStatus.Ok,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var creation = await SeedRowAsync(
            testDb,
            server.HostName,
            chatId,
            status: testDb.PostgresConnectionString is null ? OutboxStatus.Delivered : OutboxStatus.Pending,
            eventType: "ChatCreated");
        if (testDb.PostgresConnectionString is null)
        {
            await using var context = TestHelpers.CreateContext(testDb);
            await context.Outbox
                .Where(row => row.Id == creation.Id)
                .ExecuteUpdateAsync(update => update.SetProperty(row => row.PayloadBytes, Array.Empty<byte>()));
        }
        var follower = await SeedRowAsync(
            testDb,
            server.HostName,
            chatId,
            eventId: followerEventId,
            status: initialStatus,
            nextAttemptOffset: TimeSpan.FromMinutes(-1));
        var followUp = await SeedRowAsync(testDb, server.HostName, chatId, eventId: followUpEventId);
        await using (var context = TestHelpers.CreateContext(testDb))
        {
            var storedFollower = await context.Outbox.SingleAsync(row => row.Id == follower.Id);
            storedFollower.Attempts = 1;
            storedFollower.LastError = preCreationError;
            await context.SaveChangesAsync();
        }

        var race = new RecoveryDeliveryRaceInterceptor(testDb, creation.Id);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            config, testDatabase: testDb, commandInterceptor: race);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await race.InitialPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));
                if (testDb.PostgresConnectionString is not null)
                    race.UsedSeparateConnections.Should().BeTrue("the root ACK must come from a second PostgreSQL connection");
                (await ReloadAsync(db, creation.Id)).Status.Should().Be(OutboxStatus.Delivered);
                (await ReloadAsync(db, creation.Id)).PayloadBytes.Should().BeEmpty();
                var followerAfterFirstPass = await ReloadAsync(db, follower.Id);
                followerAfterFirstPass.Attempts.Should().Be(1);
                (await ReloadAsync(db, followUp.Id)).Status.Should().Be(OutboxStatus.Pending,
                    "a later message must not pass a recoverable earlier event");
                if (testDb.PostgresConnectionString is not null)
                {
                    followerAfterFirstPass.Status.Should().Be(initialStatus);
                    followerAfterFirstPass.LastError.Should().Be(preCreationError);
                    sentEventIds.Should().BeEmpty("the stale row is blocked until the next recovery pass");
                }
                else
                {
                    followerAfterFirstPass.Status.Should().Be(OutboxStatus.DeadLetter);
                    followerAfterFirstPass.LastError.Should().Be("max_attempts:after_chat_created:retry");
                    sentEventIds.ToArray().Should().Equal(followerEventId.ToString());
                }

                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, followUp.Id)).Status == OutboxStatus.Delivered,
                    "the follow-up should be delivered after the recovered earlier message exhausts one fresh attempt",
                    timeoutMs: 20000);

                sentEventIds.ToArray().Should().Equal(followerEventId.ToString(), followUpEventId.ToString());
                followerCalls.Should().Be(1);
                var boundedFollower = await ReloadAsync(db, follower.Id);
                boundedFollower.Status.Should().Be(OutboxStatus.DeadLetter);
                boundedFollower.Attempts.Should().Be(1);
                boundedFollower.LastError.Should().Be("max_attempts:after_chat_created:retry");
                (await ReloadAsync(db, followUp.Id)).Status.Should().Be(OutboxStatus.Delivered,
                    "an ordinary post-creation terminal row must not block later events");
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Theory]
    [InlineData(OutboxStatus.Pending, "before_chat_created:retry")]
    [InlineData(OutboxStatus.DeadLetter, "max_attempts:before_chat_created:retry")]
    public async Task Dispatch_LiveClaimPredicateSeesRecoveryStateCommittedAfterSnapshot(
        OutboxStatus completedStatus,
        string preCreationError)
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var followerEventId = Guid.NewGuid();
        var followUpEventId = Guid.NewGuid();
        var sentEventIds = new ConcurrentQueue<string>();
        var followerCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    sentEventIds.Enqueue(evt.EventId);
                    var isFollower = evt.EventId == followerEventId.ToString();
                    if (isFollower)
                        Interlocked.Increment(ref followerCalls);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = isFollower ? EventStatus.Retry : EventStatus.Ok,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var follower = await SeedRowAsync(
            testDb,
            server.HostName,
            chatId,
            eventId: followerEventId,
            status: OutboxStatus.Processing,
            nextAttemptOffset: TimeSpan.FromMinutes(2));
        await using (var context = TestHelpers.CreateContext(testDb))
        {
            var storedFollower = await context.Outbox.SingleAsync(row => row.Id == follower.Id);
            storedFollower.Attempts = 1;
            storedFollower.LastError = "before_chat_created:in_flight";
            await context.SaveChangesAsync();
        }
        var followUp = await SeedRowAsync(testDb, server.HostName, chatId, eventId: followUpEventId);

        var race = new RecoveryClaimRaceInterceptor(testDb, server.HostName, chatId, follower.Id, preCreationError);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            config, testDatabase: testDb, commandInterceptor: race);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await race.FirstPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));
                race.UsedSeparateConnections.Should().BeTrue(
                    "the root and completed follower must be committed on a second connection before claim");

                var followerBeforeRecovery = await ReloadAsync(db, follower.Id);
                followerBeforeRecovery.Status.Should().Be(completedStatus);
                followerBeforeRecovery.Attempts.Should().Be(1);
                followerBeforeRecovery.LastError.Should().Be(preCreationError);
                (await ReloadAsync(db, followUp.Id)).Status.Should().Be(OutboxStatus.Pending,
                    "the live recovery predicate must keep a later event behind a row absent from the initial snapshot");
                sentEventIds.Should().BeEmpty(
                    "neither the due follower nor its later event may be claimed in the stale-snapshot pass");

                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, followUp.Id)).Status == OutboxStatus.Delivered,
                    "recovery should release the follower, give it one fresh attempt, then unblock the follow-up",
                    timeoutMs: 20000);

                sentEventIds.ToArray().Should().Equal(followerEventId.ToString(), followUpEventId.ToString());
                followerCalls.Should().Be(1);
                var recoveredFollower = await ReloadAsync(db, follower.Id);
                recoveredFollower.Status.Should().Be(OutboxStatus.DeadLetter);
                recoveredFollower.Attempts.Should().Be(1);
                recoveredFollower.LastError.Should().Be("max_attempts:after_chat_created:retry");
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task Dispatch_FallbackClaimCannotBeUpgradedByCreationLookup(bool creationAppears)
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var earlierEventId = Guid.NewGuid();
        var laterEventId = Guid.NewGuid();
        var sentEventIds = new ConcurrentQueue<string>();
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    sentEventIds.Enqueue(evt.EventId);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = evt.EventId == earlierEventId.ToString() ? EventStatus.Retry : EventStatus.Ok,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var earlier = await SeedRowAsync(
            testDb, server.HostName, chatId, eventId: earlierEventId, status: OutboxStatus.DeadLetter);
        var later = await SeedRowAsync(testDb, server.HostName, chatId, eventId: laterEventId);
        await using (var context = TestHelpers.CreateContext(testDb))
        {
            var row = await context.Outbox.SingleAsync(item => item.Id == earlier.Id);
            row.Attempts = 1;
            row.LastError = "max_attempts:before_chat_created:retry";
            row.NextAttemptAt = DateTime.UtcNow.AddMinutes(-1);
            await context.SaveChangesAsync();
        }

        var race = new ClaimRootRaceInterceptor(
            testDb,
            server.HostName,
            chatId,
            RootMutationBoundary.BeforeCreationLookup,
            insertCreation: creationAppears);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            config, testDatabase: testDb, commandInterceptor: race);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await race.FirstDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));
                await race.BoundaryReached.Task.WaitAsync(TimeSpan.FromSeconds(10));

                if (!creationAppears)
                {
                    var livenessState = await ReloadAsync(db, later.Id);
                    sentEventIds.ToArray().Should().Equal([laterEventId.ToString()],
                        $"without a root, the legacy fallback path must remain live; later={livenessState.Status}/{livenessState.LastError}/{livenessState.Attempts}");
                    livenessState.Status.Should().Be(OutboxStatus.Delivered);
                    var stillTerminal = await ReloadAsync(db, earlier.Id);
                    stillTerminal.Status.Should().Be(OutboxStatus.DeadLetter);
                    stillTerminal.LastError.Should().Be("max_attempts:before_chat_created:retry");
                    await using var noRootContext = TestHelpers.CreateContext(db);
                    (await noRootContext.Outbox.AnyAsync(row => row.ChatId == chatId
                        && row.EventType == "ChatCreated")).Should().BeFalse();
                    return;
                }

                race.UsedSeparateConnections.Should().BeTrue(
                    "ChatCreated must commit after claim selection and before the veto lookup");
                sentEventIds.Should().BeEmpty("the lookup may veto a fallback claim but cannot upgrade it");
                (await ReloadAsync(db, later.Id)).Status.Should().Be(OutboxStatus.Pending);
                var notYetRecovered = await ReloadAsync(db, earlier.Id);
                notYetRecovered.Status.Should().Be(OutboxStatus.DeadLetter);
                notYetRecovered.LastError.Should().Be("max_attempts:before_chat_created:retry");

                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, earlier.Id)).LastError == "max_attempts:after_chat_created:retry",
                    "the next pass must recover and retry the earlier row before the later follower",
                    timeoutMs: 20000);
                (await ReloadAsync(db, later.Id)).Status.Should().Be(OutboxStatus.Pending);

                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, later.Id)).Status == OutboxStatus.Delivered,
                    "the later follower should proceed after the earlier recovery row is terminal",
                    timeoutMs: 20000);
                sentEventIds.ToArray().Should().Equal(earlierEventId.ToString(), laterEventId.ToString());
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_FirstAttemptAfterCreationPersistsPostCreationPhase()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var eventId = Guid.NewGuid();
        var calls = 0;
        var claimedStates = new ConcurrentQueue<FederationOutbox>();
        var stub = new StubS2SApi
        {
            OnDeliverEventsAsync = async (request, _) =>
            {
                var response = new DeliverEventsResponse();
                await using var context = TestHelpers.CreateContext(testDb);
                foreach (var evt in request.Events)
                {
                    var claimedState = await context.Outbox
                        .AsNoTracking()
                        .SingleAsync(row => row.EventId == Guid.Parse(evt.EventId));
                    claimedStates.Enqueue(claimedState);
                    if (evt.EventId == eventId.ToString())
                        Interlocked.Increment(ref calls);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = EventStatus.Retry,
                        ErrorCode = ChatUnknownException.Code,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var follower = await SeedRowAsync(testDb, server.HostName, chatId, eventId: eventId);
        var race = new ClaimRootRaceInterceptor(
            testDb,
            server.HostName,
            chatId,
            RootMutationBoundary.BeforeClaim,
            cutoff => cutoff.AddMinutes(1));
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            config, testDatabase: testDb, commandInterceptor: race);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await race.FirstDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));
                race.UsedSeparateConnections.Should().BeTrue();
                race.RootCreatedAt.Should().BeAfter(race.ClaimCutoff!.Value);

                var afterFirstClaim = await ReloadAsync(db, follower.Id);
                afterFirstClaim.Status.Should().Be(OutboxStatus.DeadLetter);
                afterFirstClaim.Attempts.Should().Be(1);
                afterFirstClaim.LastError.Should().Be($"max_attempts:after_chat_created:{ChatUnknownException.Code}");
                var claimedState = claimedStates.Single();
                claimedState.Status.Should().Be(OutboxStatus.Processing);
                claimedState.LastError.Should().Be("after_chat_created:in_flight");
                claimedState.NextAttemptAt.Should().BeAfter(race.ClaimCutoff!.Value.AddMinutes(2),
                    "the lease must use fresh claim time, not the earlier dispatch-pass timestamp");
                afterFirstClaim.NextAttemptAt.Should().BeAfter(race.ClaimCutoff.Value.AddSeconds(30),
                    "the retry schedule must use fresh response time, not the earlier dispatch-pass timestamp");
                calls.Should().Be(1);

                await race.SecondDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(15));
                var afterSecondPass = await ReloadAsync(db, follower.Id);
                afterSecondPass.Status.Should().Be(OutboxStatus.DeadLetter);
                afterSecondPass.Attempts.Should().Be(1);
                afterSecondPass.LastError.Should().Be($"max_attempts:after_chat_created:{ChatUnknownException.Code}");
                calls.Should().Be(1, "a modern post-creation attempt must not be reclassified by pass-start time");
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Theory]
    [InlineData(-1000, false)]
    [InlineData(0, false)]
    [InlineData(1000, true)]
    public async Task Dispatch_LegacyRecoveryUsesStrictSubmillisecondCreationCutoff(
        long rootOffsetTicks,
        bool shouldRecoverOlderRow)
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var earlierEventId = Guid.NewGuid();
        var laterEventId = Guid.NewGuid();
        var sentEventIds = new ConcurrentQueue<string>();
        var earlierCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    sentEventIds.Enqueue(evt.EventId);
                    var isEarlier = evt.EventId == earlierEventId.ToString();
                    if (isEarlier)
                        Interlocked.Increment(ref earlierCalls);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = isEarlier ? EventStatus.Retry : EventStatus.Ok,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var now = DateTime.UtcNow;
        var wholeSecond = new DateTime(now.Ticks - now.Ticks % TimeSpan.TicksPerSecond, DateTimeKind.Utc);
        var nextAttemptAt = wholeSecond.AddSeconds(30).AddTicks(1_234_000);
        var earlier = await SeedRowAsync(
            testDb, server.HostName, chatId, eventId: earlierEventId, status: OutboxStatus.DeadLetter);
        var later = await SeedRowAsync(testDb, server.HostName, chatId, eventId: laterEventId);
        await using (var context = TestHelpers.CreateContext(testDb))
        {
            var row = await context.Outbox.SingleAsync(item => item.Id == earlier.Id);
            row.Attempts = 1;
            row.LastError = "max_attempts:retry";
            row.NextAttemptAt = nextAttemptAt;
            await context.SaveChangesAsync();
        }

        var rootCreatedAt = nextAttemptAt.AddSeconds(-30).AddTicks(rootOffsetTicks);
        var race = new ClaimRootRaceInterceptor(
            testDb,
            server.HostName,
            chatId,
            RootMutationBoundary.BeforeClaim,
            _ => rootCreatedAt);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            config, testDatabase: testDb, commandInterceptor: race);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await race.FirstDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));
                race.UsedSeparateConnections.Should().BeTrue();

                var afterFirstPass = await ReloadAsync(db, earlier.Id);
                if (shouldRecoverOlderRow)
                {
                    sentEventIds.Should().BeEmpty("a strictly later creation timestamp makes the earlier row a live blocker");
                    afterFirstPass.Status.Should().Be(OutboxStatus.DeadLetter);
                    afterFirstPass.LastError.Should().Be("max_attempts:retry");
                    (await ReloadAsync(db, later.Id)).Status.Should().Be(OutboxStatus.Pending);

                    await TestHelpers.WaitUntilAsync(
                        async () => (await ReloadAsync(db, earlier.Id)).LastError == "max_attempts:after_chat_created:retry",
                        "the next recovery pass should release the strictly eligible legacy row",
                        timeoutMs: 20000);
                    (await ReloadAsync(db, later.Id)).Status.Should().Be(OutboxStatus.Pending);
                    await TestHelpers.WaitUntilAsync(
                        async () => (await ReloadAsync(db, later.Id)).Status == OutboxStatus.Delivered,
                        "the later event should follow the retried earlier row",
                        timeoutMs: 20000);
                    sentEventIds.ToArray().Should().Equal(earlierEventId.ToString(), laterEventId.ToString());
                    earlierCalls.Should().Be(1);
                }
                else
                {
                    sentEventIds.ToArray().Should().Equal([laterEventId.ToString()],
                        "timestamps below or equal to the inferred legacy attempt time must not block");
                    (await ReloadAsync(db, later.Id)).Status.Should().Be(OutboxStatus.Delivered);
                    afterFirstPass.Status.Should().Be(OutboxStatus.DeadLetter);
                    afterFirstPass.LastError.Should().Be("max_attempts:retry");

                    await race.SecondDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(15));
                    var afterSecondPass = await ReloadAsync(db, earlier.Id);
                    afterSecondPass.Status.Should().Be(OutboxStatus.DeadLetter);
                    afterSecondPass.Attempts.Should().Be(1);
                    afterSecondPass.LastError.Should().Be("max_attempts:retry");
                    earlierCalls.Should().Be(0);
                }
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_LateExpiredLeaseReclaimCannotUndoDeliveredChatCreated()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var creation = await SeedRowAsync(
            testDb,
            "peer.test",
            Guid.NewGuid(),
            status: OutboxStatus.Processing,
            nextAttemptOffset: TimeSpan.FromMinutes(-5),
            eventType: "ChatCreated");
        var race = new ReclaimDeliveryRaceInterceptor(testDb, creation.Id);
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            testDatabase: testDb, commandInterceptor: race);
        using (provider)
        {
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await race.InitialPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));
                race.UsedSeparateConnections.Should().BeTrue();
                var reloaded = await ReloadAsync(db, creation.Id);
                reloaded.Status.Should().Be(OutboxStatus.Delivered,
                    "the expired lease update must recheck Processing and its due lease at write time");
                reloaded.PayloadBytes.Should().BeEmpty("the durable gate row must stay compacted");
                reloaded.NextAttemptAt.Should().BeAfter(DateTime.UtcNow);
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_RecoveryFiltersHistoricalTerminalRowsAndKeepsPostCreationFailuresTerminal()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request => new DeliverEventsResponse
            {
                Results =
                {
                    request.Events.Select(evt => new EventResult { EventId = evt.EventId, Status = EventStatus.Ok }),
                },
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var creation = await SeedRowAsync(
            testDb, server.HostName, chatId, status: OutboxStatus.Delivered, eventType: "ChatCreated");
        var beforeCreation = await SeedRowAsync(
            testDb, server.HostName, chatId, status: OutboxStatus.DeadLetter);
        var afterCreation = await SeedRowAsync(
            testDb, server.HostName, chatId, status: OutboxStatus.DeadLetter);
        var ordinaryTerminal = await SeedRowAsync(
            testDb, server.HostName, chatId, status: OutboxStatus.DeadLetter);
        var privacyRejected = await SeedRowAsync(
            testDb, server.HostName, chatId, status: OutboxStatus.DeadLetter);
        await using (var context = TestHelpers.CreateContext(testDb))
        {
            var creationTime = DateTime.UtcNow.AddMinutes(-2);
            var storedCreation = await context.Outbox.SingleAsync(row => row.Id == creation.Id);
            storedCreation.CreatedAt = creationTime;
            storedCreation.PayloadBytes = Array.Empty<byte>();

            var eligibleLegacy = await context.Outbox.SingleAsync(row => row.Id == beforeCreation.Id);
            eligibleLegacy.Attempts = 1;
            eligibleLegacy.LastError = "max_attempts:retry";
            eligibleLegacy.NextAttemptAt = creationTime.AddSeconds(-30);

            var ineligibleLegacy = await context.Outbox.SingleAsync(row => row.Id == afterCreation.Id);
            ineligibleLegacy.Attempts = 1;
            ineligibleLegacy.LastError = "max_attempts:retry";
            ineligibleLegacy.NextAttemptAt = creationTime.AddSeconds(60);

            var postCreationFailure = await context.Outbox.SingleAsync(row => row.Id == ordinaryTerminal.Id);
            postCreationFailure.Attempts = 1;
            postCreationFailure.LastError = "max_attempts:after_chat_created:retry";

            var rejected = await context.Outbox.SingleAsync(row => row.Id == privacyRejected.Id);
            rejected.LastError = "FederatedDmRejected";
            await context.Outbox.AddRangeAsync(Enumerable.Range(0, 64).Select(index => new FederationOutbox
            {
                Destination = server.HostName,
                ChatId = chatId,
                EventId = Guid.NewGuid(),
                EventType = "NewMessage",
                PayloadBytes = new byte[4096],
                CreatedAt = DateTime.UtcNow.AddDays(-index - 1),
                NextAttemptAt = DateTime.UtcNow,
                Status = OutboxStatus.DeadLetter,
                Attempts = 1,
                LastError = "FederatedDmRejected",
            }));
            await context.SaveChangesAsync();
        }

        var capture = new RecoveryQueryCaptureInterceptor();
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            testDatabase: testDb, commandInterceptor: capture);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await capture.FirstRecoveryQueryObserved.Task.WaitAsync(TimeSpan.FromSeconds(10));
                capture.RecoverySql.TryPeek(out var firstRecoverySql).Should().BeTrue();
                firstRecoverySql.Should().NotBeNull();
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, beforeCreation.Id)).Status == OutboxStatus.Delivered,
                    "the only eligible legacy row should be released and delivered");
                await capture.SecondDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(15));

                var selectEnd = firstRecoverySql!.IndexOf("FROM", StringComparison.OrdinalIgnoreCase);
                selectEnd.Should().BeGreaterThan(0);
                firstRecoverySql[..selectEnd].Should().NotContain("PayloadBytes",
                    "recovery should project only candidate metadata, not historical event payloads");
                firstRecoverySql.Should().Contain("NextAttemptAt");
                firstRecoverySql.Should().Contain("CreatedAt");

                var ineligible = await ReloadAsync(db, afterCreation.Id);
                ineligible.Status.Should().Be(OutboxStatus.DeadLetter);
                ineligible.LastError.Should().Be("max_attempts:retry");
                var ordinary = await ReloadAsync(db, ordinaryTerminal.Id);
                ordinary.Status.Should().Be(OutboxStatus.DeadLetter);
                ordinary.LastError.Should().Be("max_attempts:after_chat_created:retry");
                var rejectedAfterRecovery = await ReloadAsync(db, privacyRejected.Id);
                rejectedAfterRecovery.Status.Should().Be(OutboxStatus.DeadLetter);
                rejectedAfterRecovery.LastError.Should().Be("FederatedDmRejected");
                (await ReloadAsync(db, creation.Id)).PayloadBytes.Should().BeEmpty();
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_RecoveryReleasesAtMostOneClaimBatchPerPass()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var deliveredIds = new ConcurrentQueue<string>();
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    deliveredIds.Enqueue(evt.EventId);
                    response.Results.Add(new EventResult { EventId = evt.EventId, Status = EventStatus.Ok });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var followerIds = Enumerable.Range(0, 101).Select(_ => Guid.NewGuid()).ToArray();
        var chatIds = Enumerable.Range(0, followerIds.Length).Select(_ => Guid.NewGuid()).ToArray();
        await using (var context = TestHelpers.CreateContext(testDb))
        {
            var rows = new List<FederationOutbox>();
            for (var index = 0; index < followerIds.Length; index++)
            {
                var creationEventId = Guid.NewGuid();
                rows.Add(new FederationOutbox
                {
                    Destination = server.HostName,
                    ChatId = chatIds[index],
                    EventId = creationEventId,
                    EventType = "ChatCreated",
                    PayloadBytes = Array.Empty<byte>(),
                    CreatedAt = DateTime.UtcNow,
                    NextAttemptAt = DateTime.UtcNow,
                    Status = OutboxStatus.Delivered,
                });
                rows.Add(new FederationOutbox
                {
                    Destination = server.HostName,
                    ChatId = chatIds[index],
                    EventId = followerIds[index],
                    EventType = "NewMessage",
                    PayloadBytes = EventPayload(followerIds[index], chatIds[index], "NewMessage"),
                    CreatedAt = DateTime.UtcNow,
                    NextAttemptAt = DateTime.UtcNow.AddMinutes(-1),
                    Status = OutboxStatus.Pending,
                    Attempts = 1,
                    LastError = "before_chat_created:retry",
                });
            }
            await context.Outbox.AddRangeAsync(rows);
            await context.SaveChangesAsync();
        }

        var capture = new RecoveryQueryCaptureInterceptor();
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            testDatabase: testDb, commandInterceptor: capture);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await capture.FirstDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));

                deliveredIds.Should().HaveCount(100,
                    "one recovery pass must release no more than the dispatch claim limit");
                deliveredIds.ToArray().Should().BeEquivalentTo(followerIds.Take(100).Select(id => id.ToString()));
                await using var context = TestHelpers.CreateContext(db);
                var notYetReleased = await context.Outbox.SingleAsync(row => row.EventId == followerIds[100]);
                notYetReleased.Status.Should().Be(OutboxStatus.Pending);
                notYetReleased.Attempts.Should().Be(1);
                notYetReleased.LastError.Should().Be("before_chat_created:retry");

                await TestHelpers.WaitUntilAsync(
                    async () => deliveredIds.Count == followerIds.Length,
                    "the next recovery pass should release the remaining bounded batch",
                    timeoutMs: 15000);
                deliveredIds.ToArray().Should().BeEquivalentTo(followerIds.Select(id => id.ToString()));
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_ExpiredLeaseRecoveredBeforeTransportRetry_UsesFreshAttemptsOnSqliteOrPostgres()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var stub = new StubS2SApi
        {
            OnDeliverEventsAsync = (_, _) => throw new RpcException(new Status(StatusCode.Unavailable, "temporary")),
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "3" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(config, testDatabase: testDb);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var chatId = Guid.NewGuid();
            await SeedRowAsync(db, server.HostName, chatId, status: OutboxStatus.Delivered, eventType: "ChatCreated");
            var follower = await SeedRowAsync(
                db,
                server.HostName,
                chatId,
                status: OutboxStatus.Processing,
                nextAttemptOffset: TimeSpan.FromMinutes(-5));
            await using (var context = TestHelpers.CreateContext(db))
            {
                var expired = await context.Outbox.SingleAsync(row => row.Id == follower.Id);
                expired.Attempts = 2;
                expired.LastError = ChatUnknownException.Code;
                await context.SaveChangesAsync();
            }

            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, follower.Id)).LastError == "after_chat_created:transport_error",
                    "the recovered row should record one new attempt after a transport failure");
                await dispatcher.StopAsync(CancellationToken.None);

                var result = await ReloadAsync(db, follower.Id);
                result.Status.Should().Be(OutboxStatus.Pending);
                result.Attempts.Should().Be(1, "ExecuteUpdate recovery must not be overwritten by a stale reclaimed entity");
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_DeliveredChatCreatedMarkerSurvivesJanitorBesideTerminalDuplicate()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request => new DeliverEventsResponse
            {
                Results =
                {
                    request.Events.Select(evt => new EventResult { EventId = evt.EventId, Status = EventStatus.Ok }),
                },
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var (db, provider, dispatcher) = await CreateDispatcherAsync(testDatabase: testDb);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var chatId = Guid.NewGuid();
            var creation = await SeedRowAsync(
                db,
                server.HostName,
                chatId,
                status: OutboxStatus.Pending,
                nextAttemptOffset: TimeSpan.Zero,
                eventType: "ChatCreated");
            var terminalDuplicate = await SeedRowAsync(
                db,
                server.HostName,
                chatId,
                status: OutboxStatus.DeadLetter,
                eventType: "ChatCreated");
            var follower = await SeedRowAsync(
                db,
                server.HostName,
                chatId,
                nextAttemptOffset: TimeSpan.FromHours(1));
            var cleanupSentinel = await SeedRowAsync(db, server.HostName, status: OutboxStatus.Delivered);

            await using (var context = TestHelpers.CreateContext(db))
            {
                var oldCutoff = DateTime.UtcNow.AddDays(-8);
                (await context.Outbox.SingleAsync(row => row.Id == creation.Id)).CreatedAt = oldCutoff;
                (await context.Outbox.SingleAsync(row => row.Id == terminalDuplicate.Id)).LastError = "FederatedDmRejected";
                (await context.Outbox.SingleAsync(row => row.Id == cleanupSentinel.Id)).CreatedAt = oldCutoff;
                await context.SaveChangesAsync();
            }

            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, creation.Id)).Status == OutboxStatus.Delivered,
                    "the first ChatCreated copy should be successfully delivered");
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }

            using var janitor = new OutboxJanitor(
                provider.GetRequiredService<IServiceScopeFactory>(),
                new FakeSingleRunner(),
                NullLogger<OutboxJanitor>.Instance);
            await janitor.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => await ReloadMaybeAsync(db, cleanupSentinel.Id) is null,
                    "janitor should finish its TTL cleanup pass");
            }
            finally
            {
                await janitor.StopAsync(CancellationToken.None);
            }

            (await ReloadAsync(db, creation.Id)).Status.Should().Be(OutboxStatus.Delivered,
                "the successful marker must survive TTL cleanup");
            await using (var context = TestHelpers.CreateContext(db))
            {
                var pendingFollower = await context.Outbox.SingleAsync(row => row.Id == follower.Id);
                pendingFollower.NextAttemptAt = DateTime.UtcNow;
                await context.SaveChangesAsync();
            }

            // Start the next dispatch pass after the follower is due instead of waiting for a poll tick.
            var (_, restartedProvider, restartedDispatcher) = await CreateDispatcherAsync(testDatabase: db);
            using (restartedProvider)
            using (restartedDispatcher)
            {
                await restartedDispatcher.StartAsync(CancellationToken.None);
                try
                {
                    await TestHelpers.WaitUntilAsync(
                        async () => (await ReloadAsync(db, follower.Id)).Status == OutboxStatus.Delivered,
                        "the durable delivered-creation marker should release the follower after cleanup");
                }
                finally
                {
                    await restartedDispatcher.StopAsync(CancellationToken.None);
                }
            }

            (await ReloadAsync(db, creation.Id)).Status.Should().Be(OutboxStatus.Delivered);
            var rejectedCopy = await ReloadAsync(db, terminalDuplicate.Id);
            rejectedCopy.Status.Should().Be(OutboxStatus.DeadLetter);
            rejectedCopy.LastError.Should().Be("FederatedDmRejected");
        }
    }

    [Fact]
    public async Task Dispatch_ExhaustedPostCreationChatUnknownBudgetIsNotResetAgain()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var followerEventId = Guid.NewGuid();
        var followerCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    var isFollower = evt.EventId == followerEventId.ToString();
                    if (isFollower)
                        Interlocked.Increment(ref followerCalls);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = isFollower ? EventStatus.Retry : EventStatus.Ok,
                        ErrorCode = isFollower ? ChatUnknownException.Code : string.Empty,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var (db, provider, dispatcher) = await CreateDispatcherAsync(config, testDatabase: testDb);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var chatId = Guid.NewGuid();
            await SeedRowAsync(db, server.HostName, chatId, status: OutboxStatus.Delivered, eventType: "ChatCreated");
            var follower = await SeedRowAsync(
                db,
                server.HostName,
                chatId,
                eventId: followerEventId,
                status: OutboxStatus.DeadLetter);
            const string exhaustedReason = "max_attempts:after_chat_created:" + ChatUnknownException.Code;
            await using (var context = TestHelpers.CreateContext(db))
            {
                var storedFollower = await context.Outbox.SingleAsync(row => row.Id == follower.Id);
                storedFollower.Attempts = 1;
                storedFollower.LastError = exhaustedReason;
                await context.SaveChangesAsync();
            }

            var independent = await SeedRowAsync(db, server.HostName, Guid.NewGuid());
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, independent.Id)).Status == OutboxStatus.Delivered,
                    "an unrelated chat should keep dispatching");

                var exhaustedFollower = await ReloadAsync(db, follower.Id);
                exhaustedFollower.Status.Should().Be(OutboxStatus.DeadLetter);
                exhaustedFollower.Attempts.Should().Be(1);
                exhaustedFollower.LastError.Should().Be(exhaustedReason);
                followerCalls.Should().Be(0, "a second ChatUnknown must not reset the post-creation budget");
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Fact]
    public async Task Dispatch_UnprefixedPostCreationChatUnknownExhaustionIsNotRecoveredOnLaterPasses()
    {
        var (testDb, sqliteAnchor) = await CreateRelationalTestDatabaseAsync();
        await using var databaseAnchor = sqliteAnchor;
        var chatId = Guid.NewGuid();
        var followerEventId = Guid.NewGuid();
        var followerCalls = 0;
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request =>
            {
                var response = new DeliverEventsResponse();
                foreach (var evt in request.Events)
                {
                    var isFollower = evt.EventId == followerEventId.ToString();
                    if (isFollower)
                        Interlocked.Increment(ref followerCalls);
                    response.Results.Add(new EventResult
                    {
                        EventId = evt.EventId,
                        Status = isFollower ? EventStatus.Retry : EventStatus.Ok,
                        ErrorCode = isFollower ? ChatUnknownException.Code : string.Empty,
                    });
                }

                return response;
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var config = new Dictionary<string, string?> { ["Federation:OutboxMaxAttempts"] = "1" };
        var capture = new RecoveryQueryCaptureInterceptor();
        var (db, provider, dispatcher) = await CreateDispatcherAsync(
            config, testDatabase: testDb, commandInterceptor: capture);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var creation = await SeedRowAsync(
                db, server.HostName, chatId, status: OutboxStatus.Delivered, eventType: "ChatCreated");
            await using (var context = TestHelpers.CreateContext(db))
            {
                await context.Outbox
                    .Where(row => row.Id == creation.Id)
                    .ExecuteUpdateAsync(update => update.SetProperty(row => row.PayloadBytes, Array.Empty<byte>()));
            }
            var follower = await SeedRowAsync(db, server.HostName, chatId, eventId: followerEventId);
            var unrelated = await SeedRowAsync(db, server.HostName, Guid.NewGuid());
            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await capture.FirstDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(10));
                var firstPassFollower = await ReloadAsync(db, follower.Id);
                firstPassFollower.Status.Should().Be(OutboxStatus.DeadLetter,
                    $"first pass error={firstPassFollower.LastError}, attempts={firstPassFollower.Attempts}, calls={followerCalls}");
                firstPassFollower.Attempts.Should().Be(1);
                firstPassFollower.LastError.Should().Be($"max_attempts:after_chat_created:{ChatUnknownException.Code}");
                followerCalls.Should().Be(1);

                await capture.SecondDispatchPassCompleted.Task.WaitAsync(TimeSpan.FromSeconds(15));

                var exhaustedFollower = await ReloadAsync(db, follower.Id);
                exhaustedFollower.Status.Should().Be(OutboxStatus.DeadLetter,
                    $"last error={exhaustedFollower.LastError}, attempts={exhaustedFollower.Attempts}, calls={followerCalls}");
                exhaustedFollower.Attempts.Should().Be(1);
                exhaustedFollower.LastError.Should().Be($"max_attempts:after_chat_created:{ChatUnknownException.Code}");
                followerCalls.Should().Be(1,
                    "an unprefixed ChatUnknown without pre-creation time evidence must not receive a second budget");
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    [Theory]
    [InlineData(OutboxStatus.Processing)]
    [InlineData(OutboxStatus.DeadLetter)]
    public async Task Dispatch_UnfinishedOrTerminalChatCreated_BlocksChatEventsButNotOtherChats(OutboxStatus creationStatus)
    {
        var stub = new StubS2SApi
        {
            OnDeliverEvents = request => new DeliverEventsResponse
            {
                Results =
                {
                    request.Events.Select(evt => new EventResult { EventId = evt.EventId, Status = EventStatus.Ok }),
                },
            },
        };
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var (db, provider, dispatcher) = await CreateDispatcherAsync();
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var chatId = Guid.NewGuid();
            var creation = await SeedRowAsync(
                db,
                server.HostName,
                chatId,
                status: creationStatus,
                nextAttemptOffset: creationStatus == OutboxStatus.Processing ? TimeSpan.FromMinutes(1) : null,
                eventType: "ChatCreated");
            var follower = await SeedRowAsync(db, server.HostName, chatId);
            var independent = await SeedRowAsync(db, server.HostName, Guid.NewGuid());

            await dispatcher.StartAsync(CancellationToken.None);
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, independent.Id)).Status == OutboxStatus.Delivered,
                    "events in an unrelated chat must remain dispatchable");

                (await ReloadAsync(db, creation.Id)).Status.Should().Be(creationStatus);
                var blockedFollower = await ReloadAsync(db, follower.Id);
                blockedFollower.Status.Should().Be(OutboxStatus.Pending);
                blockedFollower.Attempts.Should().Be(0);
            }
            finally
            {
                await dispatcher.StopAsync(CancellationToken.None);
            }
        }
    }

    private static ConsumeContext<NewMessageEvent> ConsumeContextOf(NewMessageEvent message)
    {
        var context = new Mock<ConsumeContext<NewMessageEvent>>();
        context.Setup(c => c.Message).Returns(message);
        context.Setup(c => c.CancellationToken).Returns(CancellationToken.None);
        return context.Object;
    }

    private static async Task<FederationOutbox> ReloadByEventTypeAsync(TestHelpers.TestDatabase db, Guid chatId, string eventType)
    {
        await using var context = TestHelpers.CreateContext(db);
        return await context.Outbox.SingleAsync(row => row.ChatId == chatId && row.EventType == eventType);
    }

    private static async Task<List<FederationOutbox>> GetRowsAsync(TestHelpers.TestDatabase db, Guid chatId)
    {
        await using var context = TestHelpers.CreateContext(db);
        return await context.Outbox.Where(row => row.ChatId == chatId).OrderBy(row => row.Id).ToListAsync();
    }

    [Fact]
    public async Task EnqueueMessageChange_RepeatedDeliveryCreatesOneRowPerDestination()
    {
        var (db, anchor) = await CreateRelationalTestDatabaseAsync();
        await using var sqlite = anchor;
        await using var context = TestHelpers.CreateContext(db);
        await TestHelpers.EnsureActiveKeyAsync(context);
        var id = Guid.NewGuid();
        var chatId = Guid.NewGuid();

        async Task Enqueue()
        {
            await using var other = TestHelpers.CreateContext(db);
            var writer = new OutboxWriter(other, TestHelpers.CreateSigningKeyService(other),
                TestHelpers.CreateConfiguration(), new MetricsCollector());
            await writer.EnqueueMessageChangeAsync(new FederationEvent
            {
                EventId = id.ToString(),
                OriginServer = TestHelpers.OwnServerName,
                OriginTsMs = 123,
                MessageDeleted = new MessageDeletedPayload { ChatId = chatId.ToString() }
            }, chatId, ["a.test", "b.test"], default);
        }
        if (db.PostgresConnectionString != null)
            await Task.WhenAll(Enqueue(), Enqueue());
        else
        {
            await Enqueue();
            await Enqueue();
        }
        (await context.Outbox.Where(row => row.EventId == id).Select(row => row.Destination).ToListAsync())
            .Should().BeEquivalentTo("a.test", "b.test");
    }

    private static async Task<(TestHelpers.TestDatabase Database, SqliteConnection? SqliteAnchor)> CreateRelationalTestDatabaseAsync()
    {
        var postgresConnectionString = Environment.GetEnvironmentVariable("BARKFLUFF_FEDERATION_TEST_POSTGRES");
        var sqliteConnectionString = $"Data Source={Guid.NewGuid()};Mode=Memory;Cache=Shared";
        SqliteConnection? sqliteAnchor = null;
        TestHelpers.TestDatabase database;
        if (postgresConnectionString is null)
        {
            sqliteAnchor = new SqliteConnection(sqliteConnectionString);
            await sqliteAnchor.OpenAsync();
            database = TestHelpers.CreateSqliteDatabase(sqliteConnectionString);
        }
        else
        {
            var schemaName = $"federation_test_{Guid.NewGuid():N}";
            await using (var connection = new NpgsqlConnection(postgresConnectionString))
            {
                await connection.OpenAsync();
                await using var command = connection.CreateCommand();
                command.CommandText = $"CREATE SCHEMA \"{schemaName}\"";
                await command.ExecuteNonQueryAsync();
            }

            var isolatedConnectionString = new NpgsqlConnectionStringBuilder(postgresConnectionString)
            {
                SearchPath = schemaName,
            }.ConnectionString;
            database = TestHelpers.CreatePostgresDatabase(isolatedConnectionString);
        }

        await using (var schema = TestHelpers.CreateContext(database))
        {
            if (postgresConnectionString is null)
                await schema.Database.EnsureCreatedAsync();
            else
                await schema.Database.ExecuteSqlRawAsync(schema.Database.GenerateCreateScript());
        }
        return (database, sqliteAnchor);
    }

    [Fact]
    public async Task Dispatch_FederatedDmRejected_PublishesFederatedChatRejectedEvent()
    {
        // Этап 2.5: privacy-отказ ChatCreated (DenyFederatedDm) на DeadLetter → origin-нода узнаёт
        // через FederatedChatRejectedEvent и помечает свою копию чата Rejected.
        var stub = new StubS2SApi();
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var publishMock = new Mock<IPublishEndpoint>();

        var (db, provider, dispatcher) = await CreateDispatcherAsync(publishEndpoint: publishMock.Object);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var chatId = Guid.NewGuid();
            var rejected = await SeedRowAsync(db, server.HostName, chatId);

            stub.OnDeliverEvents = request => new DeliverEventsResponse
            {
                Results =
                {
                    new EventResult { EventId = rejected.EventId.ToString(), Status = EventStatus.Rejected, ErrorCode = "FederatedDmRejected" },
                },
            };

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, rejected.Id)).Status == OutboxStatus.DeadLetter,
                "строка должна уйти в DeadLetter");
            await dispatcher.StopAsync(CancellationToken.None);

            publishMock.Verify(p => p.Publish(
                It.Is<FederatedChatRejectedEvent>(e => e.ChatId == chatId && e.Reason == "FederatedDmRejected"),
                It.IsAny<CancellationToken>()), Times.Once);
        }
    }

    [Fact]
    public async Task Dispatch_RejectedWithoutChatId_DoesNotPublishFederatedChatRejectedEvent()
    {
        // Вне-чатовые события (ChatId=null, напр. профильные 2.9) не порождают FederatedChatRejectedEvent.
        var stub = new StubS2SApi();
        await using var server = await LoopbackS2SServer.StartAsync(stub);
        var publishMock = new Mock<IPublishEndpoint>();

        var (db, provider, dispatcher) = await CreateDispatcherAsync(publishEndpoint: publishMock.Object);
        using (provider)
        {
            await SeedManualPeerAsync(db, server.HostName, server.Endpoint);
            var rejected = await SeedRowAsync(db, server.HostName, chatId: null);

            stub.OnDeliverEvents = request => new DeliverEventsResponse
            {
                Results =
                {
                    new EventResult { EventId = rejected.EventId.ToString(), Status = EventStatus.Rejected, ErrorCode = "FederatedDmRejected" },
                },
            };

            await dispatcher.StartAsync(CancellationToken.None);
            await TestHelpers.WaitUntilAsync(
                async () => (await ReloadAsync(db, rejected.Id)).Status == OutboxStatus.DeadLetter,
                "строка должна уйти в DeadLetter");
            await dispatcher.StopAsync(CancellationToken.None);

            publishMock.Verify(p => p.Publish(
                It.IsAny<FederatedChatRejectedEvent>(),
                It.IsAny<CancellationToken>()), Times.Never);
        }
    }
}
