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
using System.Collections.Concurrent;
using BarkFluff.Shared.Exceptions.Messages;

using Google.Protobuf;
using Grpc.Core;

using MassTransit;

using Microsoft.EntityFrameworkCore;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;

using Moq;
using Npgsql;

namespace BarkFluff.Federation.Tests.BackgroundServices;

public class OutboxDispatcherTests
{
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
        TestHelpers.TestDatabase? testDatabase = null)
    {
        var db = testDatabase ?? TestHelpers.CreateDatabase();
        var configuration = TestHelpers.CreateConfiguration(configOverrides);
        var provider = TestHelpers.CreateProvider(db, configuration, publishEndpoint: publishEndpoint);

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

                (await ReloadAsync(db, follower.Id)).LastError.Should().Be("max_attempts:retry");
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
            OutboxJanitor? janitor = null;
            try
            {
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, creation.Id)).Status == OutboxStatus.Delivered,
                    "the first ChatCreated copy should be successfully delivered");

                janitor = new OutboxJanitor(
                    provider.GetRequiredService<IServiceScopeFactory>(),
                    new FakeSingleRunner(),
                    NullLogger<OutboxJanitor>.Instance);
                await janitor.StartAsync(CancellationToken.None);
                await TestHelpers.WaitUntilAsync(
                    async () => await ReloadMaybeAsync(db, cleanupSentinel.Id) is null,
                    "janitor should finish its TTL cleanup pass");

                (await ReloadAsync(db, creation.Id)).Status.Should().Be(OutboxStatus.Delivered,
                    "the successful marker must survive TTL cleanup");
                await using (var context = TestHelpers.CreateContext(db))
                {
                    var pendingFollower = await context.Outbox.SingleAsync(row => row.Id == follower.Id);
                    pendingFollower.NextAttemptAt = DateTime.UtcNow;
                    await context.SaveChangesAsync();
                }
                await TestHelpers.WaitUntilAsync(
                    async () => (await ReloadAsync(db, follower.Id)).Status == OutboxStatus.Delivered,
                    "the durable delivered-creation marker should release the follower after cleanup");

                (await ReloadAsync(db, creation.Id)).Status.Should().Be(OutboxStatus.Delivered);
                var rejectedCopy = await ReloadAsync(db, terminalDuplicate.Id);
                rejectedCopy.Status.Should().Be(OutboxStatus.DeadLetter);
                rejectedCopy.LastError.Should().Be("FederatedDmRejected");
            }
            finally
            {
                if (janitor is not null)
                    await janitor.StopAsync(CancellationToken.None);
                await dispatcher.StopAsync(CancellationToken.None);
            }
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
