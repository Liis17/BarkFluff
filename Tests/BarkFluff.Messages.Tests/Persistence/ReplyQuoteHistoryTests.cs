using System.Text.Json;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.ApplyFederatedDelete;
using BarkFluff.Messages.Features.DeleteChat;
using BarkFluff.Messages.Features.DeleteMessage;
using BarkFluff.Messages.Features.EditMessage;
using BarkFluff.Messages.Features.ReliableChatPush;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Mapping;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Queue.Messages;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using static BarkFluff.Messages.Tests.Persistence.MessageHistoryTests;

namespace BarkFluff.Messages.Tests.Persistence;

/// <summary>Удаление оригинала стирает цитаты ответов в той же записи истории. true = SQLite, false = InMemory.</summary>
public class ReplyQuoteHistoryTests : IAsyncLifetime
{
    private readonly SqliteConnection _connection = new("Data Source=:memory:");

    public Task InitializeAsync() => _connection.OpenAsync();

    public Task DisposeAsync() => _connection.DisposeAsync().AsTask();

    private DbContextOptions<MessagesContext> SqliteOptions =>
        new DbContextOptionsBuilder<MessagesContext>().UseSqlite(_connection).Options;

    private async Task<TestHelper> Helper(bool relational)
    {
        if (!relational) return new TestHelper();
        var helper = new TestHelper(SqliteOptions);
        await helper.DbContext.Database.EnsureCreatedAsync();
        return helper;
    }

    private static MessageQueueSender Sender(TestHelper helper)
    {
        var configuration = TestHelper.CreateConfiguration();
        configuration["Messages:NotificationOutboxEnabled"] = "true";
        return new MessageQueueSender(helper.PublishEndpointMock.Object, configuration);
    }

    private static DeleteMessageCommandHandler DeleteHandler(TestHelper h) => new(
        h.MessagesStorage, h.ChatsStorage, h.PinnedMessagesStorage, h.CreateUserContext(1), Sender(h), h.Metrics,
        TestHelper.CreateLogger<DeleteMessageCommandHandler>());

    private static EditMessageCommandHandler EditHandler(TestHelper h) => new(
        h.MessagesStorage, h.ChatsStorage, Mock.Of<FilesServerApi.FilesServerApiClient>(), h.CreateUserContext(1), Sender(h),
        TestHelper.CreateConfiguration(), h.Metrics, h.CreateReplyPreviewResolver(), TestHelper.CreateLogger<EditMessageCommandHandler>());

    internal static Message Reply(Guid chatId, long originalId, string quote = "original")
    {
        var message = Message(chatId);
        message.Content!.Text = "answer";
        message.ReplyToMessageId = originalId;
        message.ReplyQuoteText = quote;
        message.ReplyQuoteOffset = 0;
        return message;
    }

    [Theory]
    [InlineData(false, false)]
    [InlineData(true, false)]
    [InlineData(true, true)]
    public async Task DeletingOriginal_ErasesQuotesRaisesRevisionAndInvalidatesReplyChunk(bool relational, bool detached)
    {
        var h = await Helper(relational);
        var db = h.DbContext;
        var chat = Chat();
        db.Chats.Add(chat);
        var messages = Enumerable.Range(0, 170).Select(_ => Message(chat.Id)).ToArray();
        db.Messages.AddRange(messages);
        await db.SaveChangesAsync();
        // Оригинал в первом чанке, ответ с цитатой — во втором; третий чанк удаление не задевает.
        var original = messages[0];
        var reply = messages[60];
        reply.ReplyToMessageId = original.Id;
        reply.ReplyQuoteText = "rig";
        reply.ReplyQuoteOffset = 1;
        var other = messages[61];
        other.ReplyToMessageId = messages[1].Id;
        other.ReplyQuoteText = "orig";
        other.ReplyQuoteOffset = 0;
        await db.SaveChangesAsync();
        var storage = new MessageHistoryStorage(db);
        var hashes = new List<string>();
        for (var chunk = 1; chunk <= 3; chunk++)
            hashes.Add((await storage.ValidateChunkAsync(1, Validation(chat.Id, chunk), default))[0].Chunk.Hash);
        var before = await db.MessageHistoryStates.AsNoTracking().SingleAsync();
        var lastChangeAt = reply.LastChangeAt;
        if (detached)
        {
            db.ChangeTracker.Clear();
        }

        await DeleteHandler(h).Handle(new DeleteMessageCommand { MessageId = original.Id }, default);

        var state = await db.MessageHistoryStates.AsNoTracking().SingleAsync();
        state.Revision.Should().Be(before.Revision + 1);
        state.LastSequence.Should().Be(170);
        var stored = await db.Messages.AsNoTracking().SingleAsync(x => x.Id == reply.Id);
        stored.ReplyQuoteText.Should().BeNull();
        stored.ReplyQuoteOffset.Should().BeNull();
        stored.ReplyToMessageId.Should().Be(original.Id);
        stored.HistoryRevision.Should().Be(state.Revision);
        stored.IsEdited.Should().BeFalse();
        stored.LastChangeAt.Should().Be(lastChangeAt); // По нему работает федеративный LWW.
        (await db.Messages.AsNoTracking().SingleAsync(x => x.Id == other.Id)).ReplyQuoteText.Should().Be("orig");
        (await db.MessageChunkHashes.AsNoTracking().Select(x => x.ChunkId).ToListAsync()).Should().Equal(3);
        var second = await storage.ValidateChunkAsync(1, Validation(chat.Id, 2, hashes[1]), default);
        second[0].Chunk.Hash.Should().NotBe(hashes[1]);
        second[0].Chunk.Messages.Single(x => x.Id == reply.Id).ReplyQuote.Should().BeNull();
        second[0].Chunk.Messages.Single(x => x.Id == other.Id).ReplyQuote.Text.Should().Be("orig");
        (await storage.ValidateChunkAsync(1, Validation(chat.Id, 3, hashes[2]), default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);

        // Отслеживаемый ответ не должен остаться со старой ревизией: иначе его правка упрётся в конфликт.
        var tracked = await db.Messages.SingleAsync(x => x.Id == reply.Id);
        db.Entry(tracked).State.Should().Be(EntityState.Unchanged);
        tracked.Content!.Text = "edited";
        await db.SaveChangesAsync();
        (await db.Messages.AsNoTracking().SingleAsync(x => x.Id == reply.Id)).ReplyQuoteText.Should().BeNull();
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task EditingOriginalOrReply_KeepsQuoteInHistoryAndOutbox(bool relational)
    {
        var h = await Helper(relational);
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var original = await h.SeedMessage(chat.Id, 1, "original");
        var reply = Reply(chat.Id, original.Id);
        await h.MessagesStorage.AddMessage(reply);
        var revision = reply.HistoryRevision;

        await EditHandler(h).Handle(new EditMessageCommand { MessageId = original.Id, Text = "changed" }, default);
        var stored = await h.DbContext.Messages.AsNoTracking().SingleAsync(x => x.Id == reply.Id);
        stored.ReplyQuoteText.Should().Be("original");
        stored.HistoryRevision.Should().Be(revision);

        var response = await EditHandler(h).Handle(new EditMessageCommand { MessageId = reply.Id, Text = "new answer" }, default);
        response.Message.ReplyQuote.Text.Should().Be("original");
        var row = await h.DbContext.MessageOutbox.OrderBy(x => x.Id).LastAsync();
        Payload(row).ReplyQuote.Text.Should().Be("original");
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task WriteAfterDeletion_NeverStoresOrPublishesQuote(bool relational)
    {
        var h = await Helper(relational);
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var original = await h.SeedMessage(chat.Id, 1, "original");
        await DeleteHandler(h).Handle(new DeleteMessageCommand { MessageId = original.Id }, default);

        // Состояние гонки: цитату проверили до удаления, а сохраняют после.
        var reply = Reply(chat.Id, original.Id);
        await h.MessagesStorage.AddMessageWithOutboxAsync(reply, saved => Sender(h).CreateMessageEvent(saved, chat.Id, [1, 2]), default);
        reply.ReplyQuoteText.Should().BeNull();
        var rows = await h.DbContext.MessageOutbox.OrderBy(x => x.Id).ToListAsync();
        Proto.Shared.Message.Parser.ParseFrom(JsonSerializer.Deserialize<NewMessageEvent>(rows[^1].Payload)!.Message).ReplyQuote.Should().BeNull();

        reply.ReplyQuoteText = "original";
        reply.Content!.Text = "edited";
        await Sender(h).SaveEditedAsync(h.MessagesStorage, reply, [1, 2], null, default);
        Payload(await h.DbContext.MessageOutbox.OrderBy(x => x.Id).LastAsync()).ReplyQuote.Should().BeNull();
        (await h.DbContext.Messages.AsNoTracking().SingleAsync(x => x.Id == reply.Id)).ReplyQuoteText.Should().BeNull();
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task DeletingReplyWithoutContent_ErasesItsQuote(bool relational)
    {
        var h = await Helper(relational);
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var original = await h.SeedMessage(chat.Id, 1, "original");
        var reply = Reply(chat.Id, original.Id);
        reply.Content = null;
        await h.MessagesStorage.AddMessage(reply);

        await DeleteHandler(h).Handle(new DeleteMessageCommand { MessageId = reply.Id }, default);

        var stored = await h.DbContext.Messages.AsNoTracking().SingleAsync(x => x.Id == reply.Id);
        stored.ReplyQuoteText.Should().BeNull();
        stored.ReplyQuoteOffset.Should().BeNull();
    }

    [Fact]
    public void DeletedMessage_IsNeverMappedWithQuote()
    {
        var reply = Reply(Guid.NewGuid(), 1);
        reply.ToGrpc().ReplyQuote.Text.Should().Be("original");
        reply.ToGrpc(new Dictionary<string, UploadFileInfo>()).ReplyQuote.Text.Should().Be("original");
        reply.IsDeleted = true;
        reply.ToGrpc().ReplyQuote.Should().BeNull();
        reply.ToGrpc(new Dictionary<string, UploadFileInfo>()).ReplyQuote.Should().BeNull();
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task WipingChat_ErasesAllQuotesIncludingNestedReplies(bool relational)
    {
        var h = await Helper(relational);
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var original = await h.SeedMessage(chat.Id, 1, "original");
        var reply = Reply(chat.Id, original.Id);
        await h.MessagesStorage.AddMessage(reply);
        await h.MessagesStorage.AddMessage(Reply(chat.Id, reply.Id, "answer"));
        h.DbContext.ChangeTracker.Clear();

        await new DeleteChatCommandHandler(h.ChatsStorage, h.MessagesStorage, h.EncryptedMessagesStorage, h.PinnedMessagesStorage,
                h.CreateUserContext(1), Sender(h), h.Metrics, TestHelper.CreateLogger<DeleteChatCommandHandler>())
            .Handle(new DeleteChatCommand { ChatId = chat.Id, DeleteForEveryone = true }, default);

        var stored = await h.DbContext.Messages.AsNoTracking().ToListAsync();
        stored.Should().HaveCount(3).And.OnlyContain(x => x.IsDeleted && x.ReplyQuoteText == null && x.ReplyQuoteOffset == null);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task FederatedDelete_ErasesQuotes(bool relational)
    {
        var h = await Helper(relational);
        var remote = Guid.NewGuid();
        var chat = await h.SeedFederatedChat(1, Guid.NewGuid(), remote, "peer.test");
        var original = await h.SeedFederatedMessage(chat.Id, Guid.NewGuid(), remote, text: "original", lastChangeAt: DateTime.UtcNow.AddMinutes(-1));
        var reply = Reply(chat.Id, original.Id);
        await h.MessagesStorage.AddMessage(reply);

        var response = await new ApplyFederatedDeleteCommandHandler(h.DbContext, h.MessagesStorage, h.ChatsStorage, h.PinnedMessagesStorage,
                Sender(h), TestHelper.CreateConfiguration(), h.Metrics, TestHelper.CreateLogger<ApplyFederatedDeleteCommandHandler>())
            .Handle(new ApplyFederatedDeleteCommand(new ApplyFederatedDeleteRequest
            {
                ChatId = chat.Id.ToString(), FederatedMessageId = original.FederatedId.ToString(), OriginServer = "peer.test",
                OriginTsMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), EventId = Guid.NewGuid().ToString(),
            }), default);

        response.Applied.Should().BeTrue();
        (await h.DbContext.Messages.AsNoTracking().SingleAsync(x => x.Id == reply.Id)).ReplyQuoteText.Should().BeNull();
    }

    [Theory]
    [InlineData("Messages", false)]
    [InlineData("Messages", true)]
    [InlineData("MessageOutbox", true)]
    public async Task FailedDeletion_RollsBackQuotesAndRetriesCleanly(string failingTable, bool withOutbox)
    {
        var h = await Helper(relational: true);
        var db = h.DbContext;
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var original = await h.SeedMessage(chat.Id, 1, "original");
        var reply = Reply(chat.Id, original.Id);
        await h.MessagesStorage.AddMessage(reply);
        var revision = reply.HistoryRevision;
        // Messages: сбой внутри Save() после стирания цитат. MessageOutbox: сбой уже после успешного Save().
#pragma warning disable EF1002
        await db.Database.ExecuteSqlRawAsync(failingTable == "Messages"
            ? """CREATE TRIGGER reject BEFORE UPDATE OF "IsDeleted" ON "Messages" BEGIN SELECT RAISE(ABORT, 'reject'); END;"""
            : """CREATE TRIGGER reject BEFORE INSERT ON "MessageOutbox" BEGIN SELECT RAISE(ABORT, 'reject'); END;""");
#pragma warning restore EF1002

        original.IsDeleted = true;
        original.ClearContent();
        var delete = () => withOutbox
            ? Sender(h).SaveDeletedAsync(h.MessagesStorage, original, [1, 2], default)
            : db.SaveChangesAsync();
        await delete.Should().ThrowAsync<DbUpdateException>();

        await using (var verify = new MessagesContext(SqliteOptions))
            (await verify.Messages.SingleAsync(x => x.Id == reply.Id)).ReplyQuoteText.Should().Be("original");
        reply.ReplyQuoteText.Should().Be("original");
        reply.HistoryRevision.Should().Be(revision);
        db.Entry(reply).State.Should().Be(EntityState.Unchanged);
        db.Entry(original).State.Should().Be(EntityState.Modified);

        await db.Database.ExecuteSqlRawAsync("DROP TRIGGER reject");
        await delete();
        await using var saved = new MessagesContext(SqliteOptions);
        var stored = await saved.Messages.SingleAsync(x => x.Id == reply.Id);
        stored.ReplyQuoteText.Should().BeNull();
        stored.HistoryRevision.Should().Be(revision + 1);
        reply.HistoryRevision.Should().Be(revision + 1);
        (await saved.MessageOutbox.CountAsync(x => x.EventKind == MessageOutboxEventKind.MessageDeleted)).Should().Be(withOutbox ? 1 : 0);
    }

    [Fact]
    public async Task NotificationSnapshot_DoesNotExposeQuote()
    {
        var h = new TestHelper();
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var original = await h.SeedMessage(chat.Id, 1, "original");
        var reply = Reply(chat.Id, original.Id);
        await h.MessagesStorage.AddMessage(reply);

        var snapshot = await new GetNotificationSnapshotHandler(h.DbContext)
            .Handle(new GetNotificationSnapshotQuery(chat.Id, reply.Id, [2]), default);

        snapshot.Message.Content.Text.Should().Be("answer");
        snapshot.Message.ReplyQuote.Should().BeNull();
    }

    private static Proto.Shared.Message Payload(MessageOutboxEntry row) =>
        Proto.Shared.Message.Parser.ParseFrom(JsonSerializer.Deserialize<MessageEditedEvent>(row.Payload)!.Message);
}
