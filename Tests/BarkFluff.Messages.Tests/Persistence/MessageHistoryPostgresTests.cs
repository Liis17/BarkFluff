using System.Data.Common;
using System.Diagnostics;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Queue.Messages;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.EntityFrameworkCore.Migrations;
using Npgsql;
using static BarkFluff.Messages.Tests.Persistence.MessageHistoryTests;

namespace BarkFluff.Messages.Tests.Persistence;

public class MessageHistoryPostgresTests(Xunit.Abstractions.ITestOutputHelper output)
{
    [SearchPostgresFact]
    public Task ConcurrentInsert_WaitsForCommitAndAppendsInNodeArrivalOrder() => AllocationRace(rollback: false);

    [SearchPostgresFact]
    public Task ConcurrentInsert_ReusesRolledBackSlotWithoutGap() => AllocationRace(rollback: true);

    private static async Task AllocationRace(bool rollback)
    {
        await using var database = await HistoryDatabase.Create();
        await using var first = database.Open();
        var chat = Chat();
        first.Chats.Add(chat);
        await first.SaveChangesAsync();
        await using var transaction = await first.Database.BeginTransactionAsync();
        var a = Message(chat.Id);
        first.Messages.Add(a);
        await first.SaveChangesAsync();
        a.ServerSequence.Should().Be(1);
        await using var second = database.Open("history-second");
        var b = Message(chat.Id);
        b.SentAt = a.SentAt.AddDays(-7); // Late federation must append, retaining original timestamp.
        b.SenderId = null;
        b.SenderUuid = Guid.NewGuid();
        b.FederatedId = Guid.NewGuid();
        second.Messages.Add(b);
        var timer = Stopwatch.StartNew();
        var save = second.SaveChangesAsync();
        await database.WaitForLock("history-second");
        save.IsCompleted.Should().BeFalse();
        if (rollback) await transaction.RollbackAsync(); else await transaction.CommitAsync();
        await save.WaitAsync(TimeSpan.FromSeconds(10));
        timer.Stop();
        b.ServerSequence.Should().Be(rollback ? 1 : 2);
        (await second.MessageHistoryStates.AsNoTracking().SingleAsync()).LastSequence.Should().Be(b.ServerSequence);
        var page = await new MessageHistoryStorage(second).ReadPageAsync(1, Cursor(chat.Id), 1, default);
        var ordered = page.SelectMany(x => x.Chunk?.Messages.AsEnumerable() ?? []).ToArray();
        ordered.Last().Id.Should().Be(b.Id);
        ordered.Last().SentAt.ToDateTime().Should().Be(b.SentAt.AddTicks(-(b.SentAt.Ticks % 10)));
        // This elapsed time includes the deliberately held transaction and lock observation,
        // not a throughput benchmark. No process-wide or cross-chat allocation lock is used.
        timer.Elapsed.Should().BeLessThan(TimeSpan.FromSeconds(10));
    }

    [SearchPostgresFact]
    public async Task AllocationLockIsPerChat_ReportsUncontendedSaveCost()
    {
        await using var database = await HistoryDatabase.Create();
        var a = Chat(); var b = Chat();
        await using var locked = database.Open();
        locked.Chats.AddRange(a, b);
        await locked.SaveChangesAsync();
        await using var transaction = await locked.Database.BeginTransactionAsync();
        locked.Messages.Add(Message(a.Id));
        await locked.SaveChangesAsync();
        await using var independent = database.Open();
        var elapsed = new List<double>();
        for (var i = 0; i < 25; i++)
        {
            independent.Messages.Add(Message(b.Id));
            var timer = Stopwatch.StartNew();
            await independent.SaveChangesAsync().WaitAsync(TimeSpan.FromSeconds(10));
            elapsed.Add(timer.Elapsed.TotalMilliseconds);
        }
        (await independent.MessageHistoryStates.AsNoTracking().SingleAsync(x => x.ChatId == b.Id)).LastSequence.Should().Be(25);
        elapsed.Sort();
        output.WriteLine($"Local PostgreSQL: 25 uncontended saves, median {elapsed[12]:F2} ms, p95 {elapsed[23]:F2} ms; another chat's allocation transaction remained locked throughout.");
        await transaction.RollbackAsync();
    }

    [SearchPostgresFact]
    public async Task ConcurrentIdempotentOutboxRetries_CommitOneSlotAndOneEvent()
    {
        await using var database = await HistoryDatabase.Create();
        var chat = Chat();
        await using (var seed = database.Open()) { seed.Chats.Add(chat); await seed.SaveChangesAsync(); }
        var operation = Guid.NewGuid();
        async Task<(Message Message, bool Created)> Send()
        {
            await using var context = database.Open();
            var message = Message(chat.Id);
            message.ClientOperationId = operation;
            var storage = new MessagesStorage(context, new ChatsStorage(context));
            return await storage.AddMessageWithOutboxAsync(message, saved => new NewMessageEvent
            {
                EventId = Guid.NewGuid(), ChatId = saved.ChatId, ChatMembers = [1], Message = [1],
            }, default);
        }
        var results = await Task.WhenAll(Enumerable.Range(0, 8).Select(_ => Send()));
        results.Count(x => x.Created).Should().Be(1);
        results.Select(x => x.Message.Id).Distinct().Should().ContainSingle();
        results.Select(x => x.Message.ServerSequence).Should().OnlyContain(x => x == 1);
        await using var verify = database.Open();
        (await verify.Messages.CountAsync()).Should().Be(1);
        (await verify.MessageOutbox.CountAsync()).Should().Be(1);
        (await verify.MessageHistoryStates.SingleAsync()).LastSequence.Should().Be(1);
    }

    [SearchPostgresFact]
    public async Task FailedOwnedInsertRollsBackCounter_AndRetriesWithGeneratedPositiveKeys()
    {
        await using var database = await HistoryDatabase.Create();
        await using var context = database.Open();
        var chat = Chat();
        context.Chats.Add(chat);
        await context.SaveChangesAsync();
        var message = Message(chat.Id);
        var nested = new ForwardedMessageAttachment { FileId = null!, Type = MessageAttachmentType.Document };
        var attachment = new MessageAttachment { Type = MessageAttachmentType.ForwardedMessage, ForwardedAttachments = [nested] };
        message.Content!.Attachments = [attachment];
        context.Messages.Add(message);
        var failed = async () => await context.SaveChangesAsync();
        await failed.Should().ThrowAsync<DbUpdateException>();
        message.ServerSequence.Should().Be(0);
        (await context.MessageHistoryStates.AsNoTracking().CountAsync()).Should().Be(0);
        nested.FileId = "retry-file";
        await context.SaveChangesAsync();
        message.Id.Should().BePositive();
        attachment.Id.Should().BePositive();
        nested.Id.Should().BePositive();
        message.ServerSequence.Should().Be(1);
        var saved = await context.Messages.AsNoTracking().Include(x => x.Content!.Attachments!).ThenInclude(x => x.ForwardedAttachments).SingleAsync();
        saved.Content!.Attachments!.Single().ForwardedAttachments!.Single().FileId.Should().Be("retry-file");
    }

    [SearchPostgresFact]
    public Task ReappearedRegularChat_IsVisibleToSyncValidationAndFollow() => ReappearedChat(ChatType.Regular);

    [SearchPostgresFact]
    public Task ReappearedPrivateChat_IsVisibleToSyncValidationAndFollow() => ReappearedChat(ChatType.Private);

    private static async Task ReappearedChat(ChatType type)
    {
        await using var database = await HistoryDatabase.Create();
        await using var context = database.Open();
        var chat = Chat(type);
        var initialTime = new DateTime(2026, 1, 1, 0, 0, 0, DateTimeKind.Utc);
        chat.CreatedAt = initialTime.AddDays(-1);
        chat.Members![0].HiddenAt = initialTime.AddHours(1);
        context.Chats.Add(chat);
        for (var i = 0; i < 70; i++)
        {
            if (type == ChatType.Regular) { var message = Message(chat.Id); message.SentAt = initialTime; context.Messages.Add(message); }
            else context.EncryptedMessages.Add(new EncryptedMessage { ChatId = chat.Id, SenderId = 1, SenderDeviceId = Guid.NewGuid(), SentAt = initialTime, Ciphertext = [1], Nonce = [2] });
        }
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var cursor = Cursor(chat.Id);
        cursor.ChatType = (BarkFluff.Proto.Shared.ChatType)type;
        var validation = Validation(chat.Id, 1);
        validation.ChatType = cursor.ChatType;
        (await new ChatsStorage(context).GetUserChats(1, 0, 50)).Should().NotContain(x => x.Id == chat.Id);
        (await storage.ReadPageAsync(1, cursor, 1, default)).Single().Result.Should().Be(MessageHistoryResult.Unavailable);
        (await storage.ValidateChunkAsync(1, validation, default)).Single().Result.Should().Be(MessageHistoryResult.Unavailable);
        (await storage.GetRevisionsAsync(1, [cursor], default)).Single().Result.Should().Be(MessageHistoryResult.Unavailable);
        if (type == ChatType.Regular) { var message = Message(chat.Id); message.SentAt = initialTime.AddHours(2); context.Messages.Add(message); }
        else context.EncryptedMessages.Add(new EncryptedMessage { ChatId = chat.Id, SenderId = 2, SenderDeviceId = Guid.NewGuid(), SentAt = initialTime.AddHours(2), Ciphertext = [3], Nonce = [4] });
        await context.SaveChangesAsync();
        (await new ChatsStorage(context).GetUserChats(1, 0, 50)).Should().Contain(x => x.Id == chat.Id);
        (await storage.ReadPageAsync(1, cursor, 1, default))[0].Result.Should().Be(MessageHistoryResult.Snapshot);
        var chunk = await storage.ValidateChunkAsync(1, validation, default);
        chunk[0].Result.Should().Be(MessageHistoryResult.Snapshot);
        validation.KnownHash = chunk[0].Chunk.Hash;
        (await storage.ValidateChunkAsync(1, validation, default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);
        (await storage.GetRevisionsAsync(1, [cursor], default)).Single().Result.Should().Be(MessageHistoryResult.Snapshot);
        (await context.ChatMembers.AsNoTracking().SingleAsync()).HiddenAt.Should().Be(initialTime.AddHours(1));
    }

    [SearchPostgresFact]
    public Task ExternalTransactionFailedOwnedInsert_RetriesWithoutMissingSlots() => ExternalTransactionRetry(autoSavepoints: true);

    [SearchPostgresFact]
    public Task ExternalTransactionWithoutEfAutoSavepoints_RetriesWithoutMissingSlots() => ExternalTransactionRetry(autoSavepoints: false);

    private static async Task ExternalTransactionRetry(bool autoSavepoints)
    {
        await using var database = await HistoryDatabase.Create();
        await using var context = database.Open();
        context.Database.AutoSavepointsEnabled = autoSavepoints;
        var chat = Chat();
        context.Chats.Add(chat);
        await context.SaveChangesAsync();
        var message = Message(chat.Id);
        var nested = new ForwardedMessageAttachment { FileId = null!, Type = MessageAttachmentType.Document };
        var attachment = new MessageAttachment { Type = MessageAttachmentType.ForwardedMessage, ForwardedAttachments = [nested] };
        message.Content!.Attachments = [attachment];
        await using (var transaction = await context.Database.BeginTransactionAsync())
        {
            context.Messages.Add(message);
            var failed = async () => await context.SaveChangesAsync();
            await failed.Should().ThrowAsync<DbUpdateException>();
            message.ServerSequence.Should().Be(0);
            (await context.MessageHistoryStates.AsNoTracking().CountAsync()).Should().Be(0);
            (await context.Messages.CountAsync()).Should().Be(0);
            nested.FileId = "repaired";
            await context.SaveChangesAsync(false);
            context.Entry(message).State.Should().Be(EntityState.Added);
            context.Entry(message).Property(x => x.Id).IsTemporary.Should().BeFalse();
            await transaction.CommitAsync();
            context.ChangeTracker.AcceptAllChanges();
        }
        message.ServerSequence.Should().Be(1);
        message.Id.Should().BePositive(); attachment.Id.Should().BePositive(); nested.Id.Should().BePositive();
        var page = await new MessageHistoryStorage(context).ReadPageAsync(1, Cursor(chat.Id), 1, default);
        page.SelectMany(x => x.Chunk?.Messages.AsEnumerable() ?? []).Single().ServerSequence.Should().Be(1);
    }

    [SearchPostgresFact]
    public async Task ExternalTransactionFailure_PreservesPreviousSaveHashAndRevision()
    {
        await using var database = await HistoryDatabase.Create();
        await using var context = database.Open();
        var chat = Chat();
        context.Chats.Add(chat);
        var messages = Enumerable.Range(0, 70).Select(_ => Message(chat.Id)).ToArray();
        context.Messages.AddRange(messages);
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var originalHash = (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default))[0].Chunk.Hash;
        var earlier = Message(chat.Id);
        var failedMessage = Message(chat.Id);
        var nested = new ForwardedMessageAttachment { FileId = null!, Type = MessageAttachmentType.Document };
        failedMessage.Content!.Attachments = [new MessageAttachment { Type = MessageAttachmentType.ForwardedMessage, ForwardedAttachments = [nested] }];
        await using (var transaction = await context.Database.BeginTransactionAsync())
        {
            context.Messages.Add(earlier);
            await context.SaveChangesAsync();
            var previous = await context.MessageHistoryStates.AsNoTracking().SingleAsync();
            context.Messages.Add(failedMessage);
            messages[0].Content!.Text = "retry content";
            var failed = async () => await context.SaveChangesAsync();
            await failed.Should().ThrowAsync<DbUpdateException>();
            var after = await context.MessageHistoryStates.AsNoTracking().SingleAsync();
            after.LastSequence.Should().Be(previous.LastSequence);
            after.Revision.Should().Be(previous.Revision);
            (await context.MessageChunkHashes.AsNoTracking().SingleAsync()).Hash.Should().Be(originalHash);
            (await context.Messages.AsNoTracking().CountAsync()).Should().Be(71);
            (await context.Messages.AsNoTracking().Where(x => x.Id == messages[0].Id).Select(x => x.Content!.Text).SingleAsync()).Should().Be("original");
            context.Entry(earlier).State.Should().Be(EntityState.Unchanged);
            context.Entry(messages[0]).State.Should().Be(EntityState.Unchanged);
            context.Entry(failedMessage).State.Should().Be(EntityState.Added);
            context.Entry(messages[0].Content!).Property(x => x.Text).IsModified.Should().BeTrue();
            nested.FileId = "repaired";
            await context.SaveChangesAsync();
            await transaction.CommitAsync();
        }
        (await context.Messages.OrderBy(x => x.ServerSequence).Select(x => x.ServerSequence).ToListAsync()).Should().Equal(Enumerable.Range(1, 72).Select(x => (long)x));
        (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1, originalHash), default))[0].Chunk.Hash.Should().NotBe(originalHash);
        (await storage.ReadPageAsync(1, Cursor(chat.Id), 1, default))[^1].HighWaterSequence.Should().Be(72);
    }

    [SearchPostgresFact]
    public Task OwnedTransactionTransientFailure_ReplaysWholeHistorySave() => TransientHistorySave(external: false);

    [SearchPostgresFact]
    public Task ExternalTransactionTransientFailure_ReplaysCallerTransaction() => TransientHistorySave(external: true);

    private static async Task TransientHistorySave(bool external)
    {
        await using var database = await HistoryDatabase.Create();
        var fault = new FirstMessageWriteTimeout();
        await using var context = database.Open(interceptor: fault, enableRetry: true);
        var chat = Chat();
        context.Chats.Add(chat);
        await context.SaveChangesAsync();
        var message = Message(chat.Id);
        message.Content!.Attachments = [new MessageAttachment { Type = MessageAttachmentType.ForwardedMessage, ForwardedAttachments = [new ForwardedMessageAttachment { Type = MessageAttachmentType.Document, FileId = "retry" }] }];
        context.Messages.Add(message);
        if (external)
        {
            await context.Database.CreateExecutionStrategy().ExecuteAsync(async () =>
            {
                await using var transaction = await context.Database.BeginTransactionAsync();
                await context.SaveChangesAsync();
                await transaction.CommitAsync();
            });
        }
        else await context.SaveChangesAsync();
        fault.Attempts.Should().Be(2);
        message.Id.Should().BePositive();
        message.ServerSequence.Should().Be(1);
        (await context.MessageHistoryStates.AsNoTracking().SingleAsync()).LastSequence.Should().Be(1);
        (await context.Messages.CountAsync()).Should().Be(1);
        var saved = await context.Messages.AsNoTracking().Include(x => x.Content!.Attachments!).ThenInclude(x => x.ForwardedAttachments).SingleAsync();
        saved.Content!.Attachments!.Single().ForwardedAttachments!.Single().FileId.Should().Be("retry");
    }

    [SearchPostgresFact]
    public Task RegularReadStateBatch_IsOneBoundedWindowWithConstantQueryCount() => ReadStateBatchQueries(ChatType.Regular);

    [SearchPostgresFact]
    public Task PrivateReadStateBatch_IsOneBoundedWindowWithConstantQueryCount() => ReadStateBatchQueries(ChatType.Private);

    private static async Task ReadStateBatchQueries(ChatType type)
    {
        await using var database = await HistoryDatabase.Create();
        var chat = Chat(type);
        var cutoff = DateTime.UtcNow.Date.AddDays(-1);
        chat.Members![0].HiddenAt = cutoff;
        long[] ids;
        await using (var seed = database.Open())
        {
            seed.Chats.Add(chat);
            if (type == ChatType.Regular)
            {
                var messages = Enumerable.Range(0, 100).Select(i => { var message = Message(chat.Id); message.FederatedId = Guid.NewGuid(); message.ReadBy = [2]; message.SentAt = DateTime.UtcNow.AddHours(-(i * 19) % 101); return message; }).ToArray();
                seed.Messages.AddRange(messages);
                seed.FederatedReadStates.Add(new FederatedReadState { ChatId = chat.Id, UserUuid = Guid.NewGuid(), ReadAt = DateTime.UtcNow.AddDays(1) });
                await seed.SaveChangesAsync();
                ids = messages.Select(x => x.Id).ToArray();
            }
            else
            {
                var messages = Enumerable.Range(0, 100).Select(_ => new EncryptedMessage { ChatId = chat.Id, SenderId = 1, SenderDeviceId = Guid.NewGuid(), SentAt = DateTime.UtcNow, Ciphertext = [1], Nonce = [2] }).ToArray();
                seed.EncryptedMessages.AddRange(messages);
                await seed.SaveChangesAsync();
                ids = messages.Select(x => x.Id).ToArray();
                seed.PrivateChatReadStates.Add(new PrivateChatReadState { ChatId = chat.Id, UserId = 2, LastReadMessageId = ids.Max() });
                await seed.SaveChangesAsync();
            }
        }
        var counter = new ReadStateCommandRecorder();
        await using var context = database.Open(interceptor: counter);
        var result = await new MessageHistoryStorage(context).GetReadStatesAsync(1, MessageReadStatesTests.Request(chat.Id, (BarkFluff.Proto.Shared.ChatType)type, ids), default);
        result.Result.Should().Be(MessageHistoryResult.Snapshot);
        result.ReadStates.Should().HaveCount(100);
        result.ReadStates.Should().OnlyContain(x => x.ReadBy.SequenceEqual(new[] { 2L }));
        if (type == ChatType.Regular)
        {
            result.HiddenAt.ToDateTime().Should().Be(cutoff);
            result.ReadStates.Should().OnlyContain(x => x.FederatedReadBy.Count == 1 && x.HasHistoryRevision);
        }
        else
        {
            result.HiddenAt.Should().BeNull();
            result.ReadStates.Should().OnlyContain(x => !x.HasHistoryRevision && !x.IsEdited);
        }
        counter.Commands.Should().HaveCount(3); // Access, bounded IDs, one chat's receipt states.
        counter.Commands.Should().OnlyContain(sql => !sql.Contains("Content_Text") && !sql.Contains("Ciphertext"));
    }

    [SearchPostgresFact]
    public async Task PrivateConcurrentSends_HaveContiguousCommittedSlots()
    {
        await using var database = await HistoryDatabase.Create();
        var chat = Chat(ChatType.Private);
        await using (var seed = database.Open()) { seed.Chats.Add(chat); await seed.SaveChangesAsync(); }
        await Task.WhenAll(Enumerable.Range(0, 12).Select(async i =>
        {
            await using var context = database.Open();
            await new EncryptedMessagesStorage(context).AddAsync(chat.Id, 1, Guid.NewGuid(), [(byte)i], [2], [3]);
        }));
        await using var verify = database.Open();
        (await verify.EncryptedMessages.OrderBy(x => x.ServerSequence).Select(x => x.ServerSequence).ToListAsync())
            .Should().Equal(Enumerable.Range(1, 12).Select(x => (long)x));
        var state = await verify.MessageHistoryStates.SingleAsync();
        state.ChatType.Should().Be(ChatType.Private);
        state.LastSequence.Should().Be(12);
    }

    [SearchPostgresFact]
    public async Task PageHoldsOneSnapshotThroughSealing_ThenCachedHashValidationDoesNotLoadRows()
    {
        await using var database = await HistoryDatabase.Create();
        var chat = Chat();
        await using (var seed = database.Open())
        {
            seed.Chats.Add(chat);
            seed.Messages.AddRange(Enumerable.Range(0, 69).Select(_ => Message(chat.Id)));
            await seed.SaveChangesAsync();
        }
        var blocker = new HistoryReaderBarrier();
        await using var reader = database.Open(interceptor: blocker);
        var pageTask = new MessageHistoryStorage(reader).ReadPageAsync(1, Cursor(chat.Id), 1, default);
        await blocker.Reading.Task.WaitAsync(TimeSpan.FromSeconds(10));
        await using var writer = database.Open("history-writer");
        writer.Messages.Add(Message(chat.Id));
        var save = writer.SaveChangesAsync();
        try { await database.WaitForLock("history-writer"); }
        finally { blocker.Release.TrySetResult(); }
        var page = await pageTask;
        await save;
        page[^1].HighWaterSequence.Should().Be(69);
        page[^1].LastFormedChunkId.Should().Be(0);
        page.SelectMany(x => x.Chunk?.Messages.AsEnumerable() ?? []).Should().HaveCount(69);
        var storage = new MessageHistoryStorage(writer);
        var formed = await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default);
        var hash = formed[0].Chunk.Hash;
        (await storage.GetRevisionsAsync(1, new[] { Cursor(chat.Id) }, default)).Single().HighWaterSequence.Should().Be(70);
        var counter = new HistoryReaderBarrier { Block = false };
        await using var validator = database.Open(interceptor: counter);
        var validated = await new MessageHistoryStorage(validator).ValidateChunkAsync(1, Validation(chat.Id, 1, hash), default);
        validated[0].Result.Should().Be(MessageHistoryResult.Unchanged);
        counter.MessageSelects.Should().Be(0);
        var edited = await writer.Messages.FirstAsync();
        edited.Content!.Text = "new content";
        await writer.SaveChangesAsync();
        (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1, hash), default))[0].Chunk.Hash.Should().NotBe(hash);
    }

    [SearchPostgresFact]
    public async Task Migration_BackfillsDeletedAndPrivateRowsDeterministically_AndContinuesCounters()
    {
        await using var database = await HistoryDatabase.Create(ensureCreated: false);
        await using var context = database.Open();
        var migrator = context.GetService<IMigrator>();
        await migrator.MigrateAsync("20261130164302_AddReliableChatPushPersistence");
        var chatId = Guid.NewGuid();
        var privateId = Guid.NewGuid();
        await context.Database.ExecuteSqlInterpolatedAsync($"""
            INSERT INTO "Chats" ("Id", "IsGroupChat", "Type") VALUES ({chatId}, FALSE, 0), ({privateId}, FALSE, 1);
            INSERT INTO "Messages" ("Id", "ChatId", "SenderId", "ReadBy", "SentAt", "LastChangeAt", "Type", "IsDeleted")
            VALUES (20, {chatId}, 1, ARRAY[]::bigint[], '2026-01-02Z', '2026-01-02Z', 1, FALSE),
                   (10, {chatId}, 1, ARRAY[]::bigint[], '2026-01-02Z', '2026-01-02Z', 1, TRUE),
                   (30, {chatId}, 1, ARRAY[]::bigint[], '2026-01-01Z', '2026-01-01Z', 1, FALSE);
            INSERT INTO "EncryptedMessages" ("Id", "ChatId", "SenderId", "SenderDeviceId", "SentAt", "Ciphertext", "Nonce", "AssociatedData", "IsDeleted")
            VALUES (10, {privateId}, 1, {Guid.NewGuid()}, '2026-01-01Z', ''::bytea, ''::bytea, ''::bytea, TRUE),
                   (20, {privateId}, 1, {Guid.NewGuid()}, '2026-01-02Z', '\x01'::bytea, '\x02'::bytea, ''::bytea, FALSE);
            """);
        await migrator.MigrateAsync();
        (await context.Messages.OrderBy(x => x.ServerSequence).Select(x => x.Id).ToListAsync()).Should().Equal(30, 10, 20);
        (await context.Messages.SingleAsync(x => x.Id == 10)).IsDeleted.Should().BeTrue();
        (await context.EncryptedMessages.OrderBy(x => x.ServerSequence).Select(x => x.Id).ToListAsync()).Should().Equal(10, 20);
        var states = await context.MessageHistoryStates.AsNoTracking().ToListAsync();
        states.Single(x => x.ChatId == chatId).LastSequence.Should().Be(3);
        states.Single(x => x.ChatId == privateId).LastSequence.Should().Be(2);
        states.Select(x => x.ScopeId).Distinct().Should().HaveCount(2);
        // Explicit IDs in the seed are intentionally above the untouched identity generator.
        await context.Database.ExecuteSqlRawAsync("SELECT setval(pg_get_serial_sequence('\"Messages\"', 'Id'), 30)");
        var appended = Message(chatId);
        context.Messages.Add(appended);
        await context.SaveChangesAsync();
        appended.ServerSequence.Should().Be(4);
        var encrypted = await new EncryptedMessagesStorage(context).AddAsync(privateId, 1, Guid.NewGuid(), [1], [2], []);
        encrypted.ServerSequence.Should().Be(3);
    }

    private sealed class ReadStateCommandRecorder : DbCommandInterceptor
    {
        public List<string> Commands { get; } = [];
        public override ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(DbCommand command, CommandEventData eventData, InterceptionResult<DbDataReader> result, CancellationToken cancellationToken = default)
        {
            Commands.Add(command.CommandText);
            return ValueTask.FromResult(result);
        }
    }

    private sealed class FirstMessageWriteTimeout : DbCommandInterceptor
    {
        public int Attempts { get; private set; }
        public override ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(DbCommand command, CommandEventData eventData, InterceptionResult<DbDataReader> result, CancellationToken cancellationToken = default)
        {
            if (command.CommandText.Contains("INSERT INTO \"Messages\"") && ++Attempts == 1)
                throw new TimeoutException("Injected once after history metadata SQL, before the message write.");
            return ValueTask.FromResult(result);
        }
    }

    private sealed class HistoryReaderBarrier : DbCommandInterceptor
    {
        public TaskCompletionSource Reading { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Release { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public bool Block { get; init; } = true;
        public int MessageSelects { get; private set; }
        public override async ValueTask<DbDataReader> ReaderExecutedAsync(DbCommand command, CommandExecutedEventData eventData, DbDataReader result, CancellationToken cancellationToken = default)
        {
            if (command.CommandText.Contains("FROM \"Messages\"") && command.CommandText.Contains("\"HistoryRevision\""))
            {
                MessageSelects++;
                Reading.TrySetResult();
                if (Block) await Release.Task.WaitAsync(TimeSpan.FromSeconds(10), cancellationToken);
            }
            return result;
        }
    }

    private sealed class HistoryDatabase(string root, string name, string connectionString) : IAsyncDisposable
    {
        public MessagesContext Open(string? applicationName = null, IInterceptor? interceptor = null, bool enableRetry = false)
        {
            var builder = new NpgsqlConnectionStringBuilder(connectionString) { ApplicationName = applicationName ?? "history-tests" };
            var options = new DbContextOptionsBuilder<MessagesContext>().UseNpgsql(builder.ConnectionString, npgsql =>
            {
                if (enableRetry) npgsql.EnableRetryOnFailure(1, TimeSpan.Zero, null);
            });
            if (interceptor is not null) options.AddInterceptors(interceptor);
            return new MessagesContext(options.Options);
        }
        public static async Task<HistoryDatabase> Create(bool ensureCreated = true)
        {
            var root = Environment.GetEnvironmentVariable("BARKFLUFF_SEARCH_POSTGRES")!;
            var name = "barkfluff_history_" + Guid.NewGuid().ToString("N");
            await using var connection = new NpgsqlConnection(root);
            await connection.OpenAsync();
            await using (var command = new NpgsqlCommand($"CREATE DATABASE \"{name}\"", connection)) await command.ExecuteNonQueryAsync();
            var database = new HistoryDatabase(root, name, new NpgsqlConnectionStringBuilder(root) { Database = name, Pooling = false }.ConnectionString);
            if (ensureCreated) { await using var context = database.Open(); await context.Database.EnsureCreatedAsync(); }
            return database;
        }
        public async Task WaitForLock(string applicationName)
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            await using var connection = new NpgsqlConnection(root);
            await connection.OpenAsync(timeout.Token);
            await using var command = new NpgsqlCommand("SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname = @name AND application_name = @app AND wait_event_type = 'Lock')", connection);
            command.Parameters.AddWithValue("name", name);
            command.Parameters.AddWithValue("app", applicationName);
            while (!(bool)(await command.ExecuteScalarAsync(timeout.Token))!) await Task.Yield();
        }
        public async ValueTask DisposeAsync()
        {
            await using var connection = new NpgsqlConnection(root);
            await connection.OpenAsync();
            await using var command = new NpgsqlCommand($"DROP DATABASE \"{name}\" WITH (FORCE)", connection);
            await command.ExecuteNonQueryAsync();
        }
    }
}
