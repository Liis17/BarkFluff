using BarkFluff.Messages.Domain;
using BarkFluff.Messages.BackgroundServices;
using BarkFluff.GrpcServer.Tracing;
using System.Diagnostics;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Shared.Queue.Messages;

using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.EntityFrameworkCore.Migrations;

namespace BarkFluff.Messages.Tests.Persistence;

public class MessagesStorageOutboxRelationalTests
{
    [Fact]
    public void VoiceMigration_AddsNullableColumnsWithoutRewritingOldAttachments()
    {
        using var context = new MessagesContext(new DbContextOptionsBuilder<MessagesContext>()
            .UseNpgsql("Host=127.0.0.1;Database=voice_migration_validation;Username=unused;Password=unused").Options);
        var sql = context.GetService<IMigrator>().GenerateScript("20261206031454_AddChatMemberListState",
            "20261226120000_AddVoiceWaveforms");
        sql.Should().Contain("ALTER TABLE \"MessageAttachments\" ADD \"VoiceWaveform\" bytea;")
            .And.Contain("ALTER TABLE \"ForwardedMessageAttachment\" ADD \"VoiceWaveform\" bytea;")
            .And.NotContain("DROP TABLE");
    }

    [Fact]
    public void TraceMigration_MatchesModelAndGeneratesAdditiveSqlWithoutConnecting()
    {
        using var context = new MessagesContext(new DbContextOptionsBuilder<MessagesContext>()
            .UseNpgsql("Host=127.0.0.1;Database=trace_migration_validation;Username=unused;Password=unused").Options);
        context.Database.HasPendingModelChanges().Should().BeFalse();
        var sql = context.GetService<IMigrator>().GenerateScript("20260930171527_AddMessageSearchIndexes",
            "20261019211114_AddOutboxTraceContext");
        sql.Should().Contain("ADD \"TraceParent\" text").And.Contain("ADD \"TraceState\" text")
            .And.Contain("ADD \"CorrelationId\" text").And.NotContain("DROP TABLE");
    }

    [Fact]
    public async Task AddMessageWithOutboxAsync_PersistsTraceAlongsideMessage()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection).Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var storage = new MessagesStorage(context, new ChatsStorage(context));
        string? parent;
        using (var activity = new Activity("request").SetIdFormat(ActivityIdFormat.W3C).Start())
        using (TraceContext.PushCorrelationId("business"))
        {
            activity.TraceStateString = "vendor=value";
            parent = activity.Id;
            await storage.AddMessageWithOutboxAsync(CreateMessage(Guid.NewGuid()), _ => new NewMessageEvent(), CancellationToken.None);
        }
        context.ChangeTracker.Clear();
        var row = await context.MessageOutbox.SingleAsync();
        row.TraceParent.Should().Be(parent);
        row.TraceState.Should().Be("vendor=value");
        row.CorrelationId.Should().Be("business");
        (await context.Messages.SingleAsync()).Id.Should().Be(row.MessageId);
    }

    [Fact]
    public async Task AddMessageWithOutboxAsync_WakesDispatcherAfterOwnedTransactionCommits()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection).Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var wakeSignal = new MessageOutboxWakeSignal();
        var storage = new MessagesStorage(context, new ChatsStorage(context), wakeSignal);

        await storage.AddMessageWithOutboxAsync(
            CreateMessage(Guid.NewGuid()), _ => new NewMessageEvent(), CancellationToken.None);

        wakeSignal.TryConsumeWake().Should().BeTrue();
        wakeSignal.TryConsumeWake().Should().BeFalse();
    }

    [Fact]
    public async Task AddMessageWithOutboxAsync_AmbientTransactionWakesOnlyAfterCommit()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var wakeSignal = new MessageOutboxWakeSignal();
        var tracker = new MessageOutboxWriteTracker();
        var options = new DbContextOptionsBuilder<MessagesContext>()
            .UseSqlite(connection)
            .AddInterceptors(
                new MessageOutboxSaveChangesInterceptor(tracker),
                new MessageOutboxTransactionInterceptor(tracker, wakeSignal))
            .Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var storage = new MessagesStorage(context, new ChatsStorage(context), wakeSignal);

        await using (var transaction = await context.Database.BeginTransactionAsync())
        {
            await storage.AddMessageWithOutboxAsync(
                CreateMessage(Guid.NewGuid()), _ => new NewMessageEvent(), CancellationToken.None);
            wakeSignal.TryConsumeWake().Should().BeFalse();
            await transaction.CommitAsync();
        }

        wakeSignal.TryConsumeWake().Should().BeTrue();
        wakeSignal.TryConsumeWake().Should().BeFalse();
    }

    [Fact]
    public async Task AddMessageWithOutboxAsync_AmbientRollbackDoesNotWake()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var wakeSignal = new MessageOutboxWakeSignal();
        var tracker = new MessageOutboxWriteTracker();
        var options = new DbContextOptionsBuilder<MessagesContext>()
            .UseSqlite(connection)
            .AddInterceptors(
                new MessageOutboxSaveChangesInterceptor(tracker),
                new MessageOutboxTransactionInterceptor(tracker, wakeSignal))
            .Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var storage = new MessagesStorage(context, new ChatsStorage(context), wakeSignal);

        await using (var transaction = await context.Database.BeginTransactionAsync())
        {
            await storage.AddMessageWithOutboxAsync(
                CreateMessage(Guid.NewGuid()), _ => new NewMessageEvent(), CancellationToken.None);
            wakeSignal.TryConsumeWake().Should().BeFalse();
            await transaction.RollbackAsync();
        }

        wakeSignal.TryConsumeWake().Should().BeFalse();
        context.ChangeTracker.Clear();
        (await context.Messages.CountAsync()).Should().Be(0);
        (await context.MessageOutbox.CountAsync()).Should().Be(0);
    }

    [Fact]
    public void MessageOutboxWakeSignal_CoalescesPendingWrites()
    {
        var wakeSignal = new MessageOutboxWakeSignal();

        for (var index = 0; index < 1000; index++)
            wakeSignal.Wake();

        wakeSignal.TryConsumeWake().Should().BeTrue();
        wakeSignal.TryConsumeWake().Should().BeFalse();
    }

    [Fact]
    public async Task EnqueueReliableChatPushAsync_DeduplicatesEventAndMessageAndDistinctPositiveAudience()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection).Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var storage = new MessagesStorage(context, new ChatsStorage(context));
        var eventId = Guid.NewGuid();
        var chatId = Guid.NewGuid();
        const long messageId = 51;
        var payload = new byte[] { 1, 2, 3 };

        await storage.EnqueueReliableChatPushAsync(
            eventId, chatId, messageId, payload, DateTimeOffset.UtcNow, [1, 1, 2, 0, -1]);
        await storage.EnqueueReliableChatPushAsync(
            eventId, chatId, messageId, payload, DateTimeOffset.UtcNow, [1, 2]);
        await storage.EnqueueReliableChatPushAsync(
            Guid.NewGuid(), chatId, messageId, payload, DateTimeOffset.UtcNow, [3]);

        var persisted = await context.ReliableChatPushMessages.Include(message => message.Recipients).SingleAsync();
        persisted.EventId.Should().Be(eventId);
        persisted.MessagePayload.Should().Equal(payload);
        persisted.Recipients.Select(recipient => recipient.UserId).Should().BeEquivalentTo([1L, 2L]);
    }

    [Fact]
    public async Task AddMessageWithOutboxAsync_WhenEventCreationFails_RollsBackMessage()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>()
            .UseSqlite(connection)
            .Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var storage = new MessagesStorage(context, new ChatsStorage(context));
        var message = CreateMessage(Guid.NewGuid());

        var action = async () => await storage.AddMessageWithOutboxAsync(
            message,
            _ => throw new InvalidOperationException("Cannot create event"),
            CancellationToken.None);

        await action.Should().ThrowAsync<InvalidOperationException>();
        context.ChangeTracker.Clear();
        (await context.Messages.CountAsync()).Should().Be(0);
        (await context.MessageOutbox.CountAsync()).Should().Be(0);
    }

    [Fact]
    public async Task AddMessageWithOutboxAsync_WhenFirstFederatedEventCreationFails_RollsBackChatMessageAndOutbox()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>()
            .UseSqlite(connection)
            .Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var chatsStorage = new ChatsStorage(context);
        var storage = new MessagesStorage(context, chatsStorage);
        var localUuid = Guid.NewGuid();
        var remoteUuid = Guid.NewGuid();
        var chatId = Guid.NewGuid();
        var message = CreateMessage(Guid.NewGuid());
        message.ChatId = chatId;
        var (uuidLow, uuidHigh) = BarkFluff.Messages.Features.Federation.FederatedUuidPair.Normalize(localUuid, remoteUuid);

        var action = async () => await storage.AddMessageWithOutboxAsync(
            message,
            _ => throw new InvalidOperationException("Cannot create first federated event"),
            CancellationToken.None,
            async cancellationToken =>
            {
                await chatsStorage.CreateFederatedChatAsync(
                    chatId,
                    42,
                    localUuid,
                    remoteUuid,
                    "peer.test",
                    uuidLow,
                    uuidHigh,
                    cancellationToken);
            });

        await action.Should().ThrowAsync<InvalidOperationException>();
        context.ChangeTracker.Clear();
        (await context.Chats.CountAsync()).Should().Be(0);
        (await context.ChatMembers.CountAsync()).Should().Be(0);
        (await context.Messages.CountAsync()).Should().Be(0);
        (await context.MessageOutbox.CountAsync()).Should().Be(0);
    }

    [Fact]
    public async Task UniqueIndex_RejectsSecondMessageForSameSenderAndOperation()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>()
            .UseSqlite(connection)
            .Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();
        var operationId = Guid.NewGuid();

        context.Messages.AddRange(CreateMessage(operationId), CreateMessage(operationId));

        var action = async () => await context.SaveChangesAsync();
        await action.Should().ThrowAsync<DbUpdateException>();
    }

    [Fact]
    public async Task AddMessageWithOutboxAsync_ConcurrentSameOperation_ReturnsSingleWinner()
    {
        var connectionString = new SqliteConnectionStringBuilder
        {
            DataSource = $"messages-outbox-{Guid.NewGuid():N}",
            Mode = SqliteOpenMode.Memory,
            Cache = SqliteCacheMode.Shared,
            DefaultTimeout = 30,
        }.ToString();
        await using var anchor = new SqliteConnection(connectionString);
        await anchor.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>()
            .UseSqlite(connectionString)
            .Options;
        await using (var setup = new MessagesContext(options))
            await setup.Database.EnsureCreatedAsync();

        var operationId = Guid.NewGuid();
        var start = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);

        async Task<(Message Message, bool Created)> AddAsync(string text)
        {
            await using var context = new MessagesContext(options);
            var storage = new MessagesStorage(context, new ChatsStorage(context));
            var message = CreateMessage(operationId);
            message.Content!.Text = text;
            await start.Task;
            return await storage.AddMessageWithOutboxAsync(
                message,
                _ => new NewMessageEvent(),
                CancellationToken.None);
        }

        var first = AddAsync("first");
        var second = AddAsync("second");
        start.SetResult();
        var results = await Task.WhenAll(first, second);

        results.Select(result => result.Message.Id).Distinct().Should().ContainSingle();
        results.Count(result => result.Created).Should().Be(1);
        await using var verification = new MessagesContext(options);
        (await verification.Messages.CountAsync()).Should().Be(1);
        (await verification.MessageOutbox.CountAsync()).Should().Be(1);
    }

    private static Message CreateMessage(Guid operationId)
    {
        return new Message
        {
            SenderId = 42,
            ClientOperationId = operationId,
            ChatId = Guid.NewGuid(),
            SentAt = DateTime.UtcNow,
            LastChangeAt = DateTime.UtcNow,
            Type = MessageContentType.Generic,
            ReadBy = [42],
            Content = new MessageContent { Text = "once", Attachments = [] },
        };
    }
}
