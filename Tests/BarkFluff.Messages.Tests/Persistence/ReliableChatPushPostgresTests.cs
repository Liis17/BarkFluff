using BarkFluff.Messages.BackgroundServices;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.EntityFrameworkCore.Migrations;
using Microsoft.EntityFrameworkCore.Storage;

using Google.Protobuf;
using Npgsql;

namespace BarkFluff.Messages.Tests.Persistence;

public sealed class ReliableChatPushPostgresTests
{
    [SearchPostgresFact]
    public async Task ReliablePushMigration_UpgradesPreviousMessagesSchema()
    {
        await using var database = await PostgresDatabase.Create(ensureCreated: false);
        var migrator = database.Context.GetService<IMigrator>();

        await migrator.MigrateAsync("20261024002540_AddReadByMessageOutbox");
        await database.Context.Database.MigrateAsync();

        database.Context.Database.HasPendingModelChanges().Should().BeFalse();
        (await database.Context.ReliableChatPushMessages.CountAsync()).Should().Be(0);
        (await database.Context.ReliableChatPushRecipients.CountAsync()).Should().Be(0);
        (await database.Context.ReliableChatPushDevices.CountAsync()).Should().Be(0);
    }

    [SearchPostgresFact]
    public async Task ClaimPartitionsConcurrentWorkersAndReclaimsExpiredLease()
    {
        await using var database = await PostgresDatabase.Create();
        var now = DateTime.UtcNow;
        var chat = new Chat
        {
            Type = ChatType.Regular,
            Members =
            [
                new ChatMember { UserId = 1, JoinedAt = now },
                new ChatMember { UserId = 3, JoinedAt = now },
            ],
        };
        database.Context.Chats.Add(chat);
        await database.Context.SaveChangesAsync();
        var message = CreateMessage(chat.Id, now, senderId: 2);
        database.Context.Messages.Add(message);
        await database.Context.SaveChangesAsync();
        var eventId = Guid.NewGuid();
        database.Context.ReliableChatPushMessages.Add(CreatePushMessage(
            eventId, chat.Id, message.Id, now.AddSeconds(-8), now, [1, 3]));
        await database.Context.SaveChangesAsync();

        var start = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        async Task<IReadOnlyList<ReliableChatPushClaimedJob>> ClaimAsync()
        {
            await using var context = database.CreateContext();
            await start.Task;
            return await new MessagesStorage(context, new ChatsStorage(context)).ClaimReliableChatPushAsync(1);
        }

        var firstClaim = ClaimAsync();
        var secondClaim = ClaimAsync();
        start.SetResult();
        var claims = (await Task.WhenAll(firstClaim, secondClaim)).SelectMany(result => result).ToArray();
        var recipients = claims.SelectMany(job => job.Recipients).ToArray();

        recipients.Select(recipient => recipient.UserId).Should().BeEquivalentTo([1L, 3L]);
        recipients.Select(recipient => recipient.LeaseToken).Distinct().Should().HaveCount(2);

        var firstToken = recipients.Single(recipient => recipient.UserId == 1).LeaseToken;
        await using (var update = database.CreateContext())
        {
            var leased = await update.ReliableChatPushRecipients.SingleAsync(recipient =>
                recipient.EventId == eventId && recipient.UserId == 1);
            leased.LeaseUntilUtc = DateTime.UtcNow.AddSeconds(-1);
            await update.SaveChangesAsync();
        }

        await using var reclaimContext = database.CreateContext();
        var reclaimed = await new MessagesStorage(reclaimContext, new ChatsStorage(reclaimContext))
            .ClaimReliableChatPushAsync(1);
        var recipient = reclaimed.SelectMany(job => job.Recipients).Should().ContainSingle().Which;
        recipient.UserId.Should().Be(1);
        recipient.LeaseToken.Should().NotBe(firstToken);
        (await reclaimContext.ReliableChatPushRecipients.SingleAsync(item =>
            item.EventId == eventId && item.UserId == 1)).Attempts.Should().Be(2);
    }

    [SearchPostgresFact]
    public async Task StaleLeaseCannotRecordDeviceOrCompleteNewerClaim()
    {
        await using var database = await PostgresDatabase.Create();
        var now = DateTime.UtcNow;
        var chat = new Chat
        {
            Type = ChatType.Regular,
            Members = [new ChatMember { UserId = 1, JoinedAt = now }],
        };
        database.Context.Chats.Add(chat);
        await database.Context.SaveChangesAsync();
        var message = CreateMessage(chat.Id, now, senderId: 2);
        database.Context.Messages.Add(message);
        await database.Context.SaveChangesAsync();
        var eventId = Guid.NewGuid();
        database.Context.ReliableChatPushMessages.Add(CreatePushMessage(
            eventId, chat.Id, message.Id, now.AddSeconds(-8), now, [1]));
        await database.Context.SaveChangesAsync();

        await using var firstClaimContext = database.CreateContext();
        var staleClaim = (await new MessagesStorage(firstClaimContext, new ChatsStorage(firstClaimContext))
            .ClaimReliableChatPushAsync(1)).Single();
        var staleLeaseToken = staleClaim.Recipients.Single().LeaseToken;
        await using (var expireContext = database.CreateContext())
        {
            var recipient = await expireContext.ReliableChatPushRecipients.SingleAsync(item => item.EventId == eventId);
            recipient.LeaseUntilUtc = DateTime.UtcNow.AddSeconds(-1);
            await expireContext.SaveChangesAsync();
        }

        await using var newerClaimContext = database.CreateContext();
        var newerClaim = (await new MessagesStorage(newerClaimContext, new ChatsStorage(newerClaimContext))
            .ClaimReliableChatPushAsync(1)).Single();
        var newerLeaseToken = newerClaim.Recipients.Single().LeaseToken;
        newerLeaseToken.Should().NotBe(staleLeaseToken);

        var deviceId = Guid.NewGuid();
        await using (var staleWriteContext = database.CreateContext())
        {
            var storage = new MessagesStorage(staleWriteContext, new ChatsStorage(staleWriteContext));
            await storage.RecordReliableChatPushDevicesAsync(eventId,
            [new ReliableChatPushDeviceAttemptResult(
                1, staleLeaseToken, deviceId, new string('a', 64),
                (int)ReliableChatPushDeviceStatus.Accepted, 0, null)]);
            await storage.CompleteReliableChatPushAsync(eventId,
            [new ReliableChatPushRecipientCompletionResult(1, staleLeaseToken, [], false, 0, null)]);
        }

        await using var verifyContext = database.CreateContext();
        var current = await verifyContext.ReliableChatPushRecipients.SingleAsync(item => item.EventId == eventId);
        current.Status.Should().Be(ReliableChatPushRecipientStatus.Pending);
        current.LeaseToken.Should().Be(newerLeaseToken);
        current.LeaseUntilUtc.Should().BeAfter(DateTime.UtcNow);
        (await verifyContext.ReliableChatPushDevices.Where(device => device.RecipientId == current.Id).ToListAsync())
            .Should().BeEmpty();
    }

    [SearchPostgresFact]
    public async Task CompleteKeepsRecipientsWithAnUnattemptedDevicePending()
    {
        await using var database = await PostgresDatabase.Create();
        var now = DateTime.UtcNow;
        var chat = new Chat
        {
            Type = ChatType.Regular,
            Members = [new ChatMember { UserId = 1, JoinedAt = now }],
        };
        database.Context.Chats.Add(chat);
        await database.Context.SaveChangesAsync();
        var message = CreateMessage(chat.Id, now, senderId: 2);
        database.Context.Messages.Add(message);
        await database.Context.SaveChangesAsync();
        var eventId = Guid.NewGuid();
        database.Context.ReliableChatPushMessages.Add(CreatePushMessage(
            eventId, chat.Id, message.Id, now.AddSeconds(-8), now, [1]));
        await database.Context.SaveChangesAsync();

        await using var context = database.CreateContext();
        var storage = new MessagesStorage(context, new ChatsStorage(context));
        var lease = (await storage.ClaimReliableChatPushAsync(1)).Single().Recipients.Single().LeaseToken;
        var delivered = Guid.NewGuid();
        var unattempted = Guid.NewGuid();
        await storage.RecordReliableChatPushDevicesAsync(eventId,
        [
            new ReliableChatPushDeviceAttemptResult(
                1, lease, delivered, new string('a', 64), (int)ReliableChatPushDeviceStatus.Accepted, 0, null)
        ]);

        await storage.CompleteReliableChatPushAsync(eventId,
        [
            new ReliableChatPushRecipientCompletionResult(1, lease, [delivered, unattempted], false, 0, null)
        ]);

        var reclaimed = (await storage.ClaimReliableChatPushAsync(1)).Single().Recipients.Single();
        reclaimed.LeaseToken.Should().NotBe(lease);
        reclaimed.DeviceStates.Should().ContainSingle().Which.DeviceId.Should().Be(delivered);
    }

    [SearchPostgresFact]
    public async Task ClaimIncludesTransientDeviceSchedulesAndAttemptCounts()
    {
        await using var database = await PostgresDatabase.Create();
        var now = DateTime.UtcNow;
        var chat = new Chat
        {
            Type = ChatType.Regular,
            Members = [new ChatMember { UserId = 1, JoinedAt = now }],
        };
        database.Context.Chats.Add(chat);
        await database.Context.SaveChangesAsync();
        var message = CreateMessage(chat.Id, now, senderId: 2);
        database.Context.Messages.Add(message);
        await database.Context.SaveChangesAsync();
        var eventId = Guid.NewGuid();
        database.Context.ReliableChatPushMessages.Add(CreatePushMessage(
            eventId, chat.Id, message.Id, now.AddSeconds(-8), now, [1]));
        await database.Context.SaveChangesAsync();
        var recipient = await database.Context.ReliableChatPushRecipients.SingleAsync(item => item.EventId == eventId);
        var dueDeviceId = Guid.NewGuid();
        var laterDeviceId = Guid.NewGuid();
        var laterAt = DateTime.UtcNow.AddMinutes(3);
        database.Context.ReliableChatPushDevices.AddRange(
            new ReliableChatPushDevice
            {
                RecipientId = recipient.Id,
                DeviceId = dueDeviceId,
                TokenFingerprint = new string('a', 64),
                Status = ReliableChatPushDeviceStatus.Transient,
                Attempts = 2,
                LastAttemptLeaseToken = Guid.NewGuid(),
                NextAttemptAtUtc = DateTime.UtcNow.AddSeconds(-1),
            },
            new ReliableChatPushDevice
            {
                RecipientId = recipient.Id,
                DeviceId = laterDeviceId,
                TokenFingerprint = new string('b', 64),
                Status = ReliableChatPushDeviceStatus.Transient,
                Attempts = 4,
                LastAttemptLeaseToken = Guid.NewGuid(),
                NextAttemptAtUtc = laterAt,
            });
        await database.Context.SaveChangesAsync();

        await using var claimContext = database.CreateContext();
        var claimed = (await new MessagesStorage(claimContext, new ChatsStorage(claimContext))
            .ClaimReliableChatPushAsync(1)).Single().Recipients.Single();

        claimed.DeviceStates.Should().HaveCount(2);
        claimed.DeviceStates.Single(device => device.DeviceId == dueDeviceId).Attempts.Should().Be(2);
        claimed.DeviceStates.Single(device => device.DeviceId == dueDeviceId).NextAttemptAtUtc.Should().BeBefore(DateTime.UtcNow);
        claimed.DeviceStates.Single(device => device.DeviceId == laterDeviceId).Attempts.Should().Be(4);
        claimed.DeviceStates.Single(device => device.DeviceId == laterDeviceId).NextAttemptAtUtc.Should().BeCloseTo(laterAt, TimeSpan.FromMilliseconds(10));
    }

    [SearchPostgresFact]
    public async Task CleanupReleasesPayloadsAndRetainsDedupeKeysForEightDays()
    {
        await using var database = await PostgresDatabase.Create();
        var now = DateTime.UtcNow;
        var terminalId = Guid.NewGuid();
        var expiredId = Guid.NewGuid();
        var oldId = Guid.NewGuid();
        var activeId = Guid.NewGuid();
        var terminal = CreatePushMessage(terminalId, Guid.NewGuid(), 1, now.AddHours(-2), now, [1]);
        terminal.Recipients[0].Status = ReliableChatPushRecipientStatus.Completed;
        var expired = CreatePushMessage(expiredId, Guid.NewGuid(), 2, now.AddMinutes(-16), now, [2]);
        var old = CreatePushMessage(oldId, Guid.NewGuid(), 3, now.AddDays(-9), now.AddDays(-9), [3]);
        old.Recipients[0].Status = ReliableChatPushRecipientStatus.Completed;
        var active = CreatePushMessage(activeId, Guid.NewGuid(), 4, now.AddMinutes(-5), now, [4]);
        database.Context.ReliableChatPushMessages.AddRange(terminal, expired, old, active);
        await database.Context.SaveChangesAsync();

        await using var cleanupContext = database.CreateContext();
        var result = await new MessagesStorage(cleanupContext, new ChatsStorage(cleanupContext))
            .CleanupReliableChatPushAsync(now);

        result.ExpiredRecipients.Should().Be(1);
        result.ReleasedPayloads.Should().Be(3);
        result.DeletedKeys.Should().Be(1);
        var terminalAfter = await cleanupContext.ReliableChatPushMessages.SingleAsync(message => message.EventId == terminalId);
        terminalAfter.PayloadRetained.Should().BeFalse();
        terminalAfter.MessagePayload.Should().BeEmpty();
        var expiredAfter = await cleanupContext.ReliableChatPushRecipients.SingleAsync(recipient => recipient.EventId == expiredId);
        expiredAfter.Status.Should().Be(ReliableChatPushRecipientStatus.Expired);
        (await cleanupContext.ReliableChatPushMessages.SingleAsync(message => message.EventId == expiredId))
            .PayloadRetained.Should().BeFalse();
        (await cleanupContext.ReliableChatPushMessages.AnyAsync(message => message.EventId == oldId)).Should().BeFalse();
        var activeAfter = await cleanupContext.ReliableChatPushMessages.SingleAsync(message => message.EventId == activeId);
        activeAfter.PayloadRetained.Should().BeTrue();
        BarkFluff.Proto.Shared.Message.Parser.ParseFrom(activeAfter.MessagePayload).Id.Should().Be(4);
    }

    [SearchPostgresFact]
    public async Task OversizedSingleClaimIsExpiredInsteadOfBeingWedgedByGrpcLimit()
    {
        await using var database = await PostgresDatabase.Create();
        var now = DateTime.UtcNow;
        var chat = new Chat
        {
            Type = ChatType.Regular,
            Members = [new ChatMember { UserId = 1, JoinedAt = now }],
        };
        database.Context.Chats.Add(chat);
        await database.Context.SaveChangesAsync();
        var message = CreateMessage(chat.Id, now, senderId: 2);
        database.Context.Messages.Add(message);
        await database.Context.SaveChangesAsync();
        var eventId = Guid.NewGuid();
        var largePayload = new BarkFluff.Proto.Shared.Message
        {
            Id = message.Id,
            SenderId = 2,
            Content = new BarkFluff.Proto.Shared.MessageContent { Text = new string('x', 3_200_000) },
        }.ToByteArray();
        var pushMessage = CreatePushMessage(eventId, chat.Id, message.Id, now.AddSeconds(-8), now, [1]);
        pushMessage.MessagePayload = largePayload;
        database.Context.ReliableChatPushMessages.Add(pushMessage);
        await database.Context.SaveChangesAsync();

        await using var claimContext = database.CreateContext();
        var claims = await new MessagesStorage(claimContext, new ChatsStorage(claimContext)).ClaimReliableChatPushAsync(1);

        claims.Should().BeEmpty();
        var recipient = await claimContext.ReliableChatPushRecipients.SingleAsync(item => item.EventId == eventId);
        recipient.Status.Should().Be(ReliableChatPushRecipientStatus.Expired);
        recipient.LeaseToken.Should().BeNull();
        recipient.LastErrorCode.Should().Be("grpc_claim_too_large");
    }

    [SearchPostgresFact]
    public async Task ClaimExpiresOldJobsAndSkipsReadAndNonMemberRecipients()
    {
        await using var database = await PostgresDatabase.Create();
        var now = DateTime.UtcNow;
        var chat = new Chat
        {
            Type = ChatType.Regular,
            Members = [new ChatMember { UserId = 1, JoinedAt = now }],
        };
        database.Context.Chats.Add(chat);
        await database.Context.SaveChangesAsync();
        var readMessage = CreateMessage(chat.Id, now, senderId: 2, readBy: [1]);
        var nonMemberMessage = CreateMessage(chat.Id, now.AddSeconds(1), senderId: 2);
        var expiredMessage = CreateMessage(chat.Id, now.AddSeconds(2), senderId: 2);
        database.Context.Messages.AddRange(readMessage, nonMemberMessage, expiredMessage);
        await database.Context.SaveChangesAsync();

        var readJob = CreatePushMessage(Guid.NewGuid(), chat.Id, readMessage.Id, now.AddSeconds(-8), now, [1]);
        var nonMemberJob = CreatePushMessage(Guid.NewGuid(), chat.Id, nonMemberMessage.Id, now.AddSeconds(-8), now, [3]);
        var expiredJob = CreatePushMessage(Guid.NewGuid(), chat.Id, expiredMessage.Id, now.AddMinutes(-16), now, [1]);
        database.Context.ReliableChatPushMessages.AddRange(readJob, nonMemberJob, expiredJob);
        await database.Context.SaveChangesAsync();

        await using var claimContext = database.CreateContext();
        var storage = new MessagesStorage(claimContext, new ChatsStorage(claimContext));
        (await storage.ClaimReliableChatPushAsync(10)).Should().BeEmpty();
        (await claimContext.ReliableChatPushRecipients.SingleAsync(recipient => recipient.EventId == expiredJob.EventId))
            .Status.Should().Be(ReliableChatPushRecipientStatus.Expired);

        readMessage.ReadBy.Clear();
        await database.Context.SaveChangesAsync();
        await using var recheckContext = database.CreateContext();
        var eligible = await new MessagesStorage(recheckContext, new ChatsStorage(recheckContext))
            .ClaimReliableChatPushAsync(10);
        eligible.SelectMany(job => job.Recipients).Should().ContainSingle().Which.UserId.Should().Be(1);
    }

    [SearchPostgresFact]
    public async Task ReadOutboxWakeOccursAfterAmbientCommitAndNotAfterRollback()
    {
        await using var database = await PostgresDatabase.Create();
        var chat = new Chat
        {
            Type = ChatType.Regular,
            Members = [new ChatMember { UserId = 1, JoinedAt = DateTime.UtcNow }],
        };
        database.Context.Chats.Add(chat);
        await database.Context.SaveChangesAsync();
        var message = CreateMessage(chat.Id, DateTime.UtcNow, senderId: 2);
        database.Context.Messages.Add(message);
        await database.Context.SaveChangesAsync();

        var wakeSignal = new MessageOutboxWakeSignal();
        var tracker = new MessageOutboxWriteTracker();
        var options = new DbContextOptionsBuilder<MessagesContext>()
            .UseNpgsql(database.ConnectionString, npgsql => npgsql.EnableRetryOnFailure(3))
            .AddInterceptors(
                new MessageOutboxSaveChangesInterceptor(tracker),
                new MessageOutboxTransactionInterceptor(tracker, wakeSignal))
            .Options;
        await using var context = new MessagesContext(options);
        var storage = new MessagesStorage(context, new ChatsStorage(context), wakeSignal);

        var strategy = context.Database.CreateExecutionStrategy();
        await strategy.ExecuteAsync(async () =>
        {
            await using var transaction = await context.Database.BeginTransactionAsync();
            await storage.MarkMessagesAsReadWithOutboxAsync([message.Id], 1);
            wakeSignal.TryConsumeWake().Should().BeFalse();
            await transaction.RollbackAsync();
        });
        wakeSignal.TryConsumeWake().Should().BeFalse();

        await strategy.ExecuteAsync(async () =>
        {
            await using var transaction = await context.Database.BeginTransactionAsync();
            await storage.MarkMessagesAsReadWithOutboxAsync([message.Id], 1);
            wakeSignal.TryConsumeWake().Should().BeFalse();
            await transaction.CommitAsync();
        });
        wakeSignal.TryConsumeWake().Should().BeTrue();
        wakeSignal.TryConsumeWake().Should().BeFalse();

        await using var verification = database.CreateContext();
        (await verification.MessageOutbox.CountAsync(entry => entry.MessageId == message.Id)).Should().Be(1);
        (await verification.Messages.Where(item => item.Id == message.Id)
            .Select(item => item.ReadBy.Contains(1L)).SingleAsync()).Should().BeTrue();
    }

    private static Message CreateMessage(Guid chatId, DateTime sentAt, long senderId, IReadOnlyCollection<long>? readBy = null) => new()
    {
        ChatId = chatId,
        SenderId = senderId,
        SentAt = sentAt,
        LastChangeAt = sentAt,
        Type = MessageContentType.Generic,
        ReadBy = readBy?.ToList() ?? [],
        Content = new MessageContent { Text = "reliable push", Attachments = [] },
    };

    private static ReliableChatPushMessage CreatePushMessage(
        Guid eventId,
        Guid chatId,
        long messageId,
        DateTime originAt,
        DateTime now,
        IEnumerable<long> audience) => new()
    {
        EventId = eventId,
        ChatId = chatId,
        MessageId = messageId,
        MessagePayload = new BarkFluff.Proto.Shared.Message { Id = messageId }.ToByteArray(),
        LocalOriginAtUtc = DateTime.SpecifyKind(originAt, DateTimeKind.Utc),
        EnqueuedAtUtc = DateTime.SpecifyKind(now, DateTimeKind.Utc),
        Recipients = audience.Select(userId => new ReliableChatPushRecipient
        {
            UserId = userId,
            Status = ReliableChatPushRecipientStatus.Pending,
            NextAttemptAtUtc = DateTime.UtcNow.AddSeconds(-1),
        }).ToList(),
    };

    private sealed class PostgresDatabase : IAsyncDisposable
    {
        private readonly string _rootConnectionString;
        private readonly string _name;

        public string ConnectionString { get; }
        public MessagesContext Context { get; }

        private PostgresDatabase(string root, string name, string connectionString, MessagesContext context)
        {
            _rootConnectionString = root;
            _name = name;
            ConnectionString = connectionString;
            Context = context;
        }

        public MessagesContext CreateContext() => new(new DbContextOptionsBuilder<MessagesContext>()
            .UseNpgsql(ConnectionString, options => options.EnableRetryOnFailure(3)).Options);

        public static async Task<PostgresDatabase> Create(bool ensureCreated = true)
        {
            var root = Environment.GetEnvironmentVariable("BARKFLUFF_SEARCH_POSTGRES")!;
            var name = "barkfluff_reliable_push_" + Guid.NewGuid().ToString("N");
            await using var connection = new NpgsqlConnection(root);
            await connection.OpenAsync();
            await using (var command = new NpgsqlCommand($"CREATE DATABASE \"{name}\"", connection))
                await command.ExecuteNonQueryAsync();
            var builder = new NpgsqlConnectionStringBuilder(root) { Database = name, Pooling = false };
            var context = new MessagesContext(new DbContextOptionsBuilder<MessagesContext>()
                .UseNpgsql(builder.ConnectionString, options => options.EnableRetryOnFailure(3)).Options);
            if (ensureCreated)
                await context.Database.EnsureCreatedAsync();
            return new PostgresDatabase(root, name, builder.ConnectionString, context);
        }

        public async ValueTask DisposeAsync()
        {
            await Context.DisposeAsync();
            await using var connection = new NpgsqlConnection(_rootConnectionString);
            await connection.OpenAsync();
            await using var command = new NpgsqlCommand($"DROP DATABASE \"{_name}\" WITH (FORCE)", connection);
            await command.ExecuteNonQueryAsync();
        }
    }
}
