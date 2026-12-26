using System.Data.Common;
using System.Text.Json;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.ApplyFederatedDelete;
using BarkFluff.Messages.Features.ApplyFederatedEdit;
using BarkFluff.Messages.Features.DeleteChat;
using BarkFluff.Messages.Features.DeleteMessage;
using BarkFluff.Messages.Features.EditMessage;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Queue.Messages;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;

namespace BarkFluff.Messages.Tests.Features;

public class NotificationOutboxTests
{
    private sealed class CancelRpcAfterCommit(CancellationTokenSource rpc) : DbTransactionInterceptor
    {
        public override Task TransactionCommittedAsync(DbTransaction transaction, TransactionEndEventData eventData,
            CancellationToken cancellationToken = default)
        {
            if (cancellationToken == rpc.Token) rpc.Cancel();
            return Task.CompletedTask;
        }
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task DirectPublication_IgnoresRpcCancellationAfterCommit_ButSkipsFailedSave(bool failSave)
    {
        using var rpc = new CancellationTokenSource();
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection)
            .AddInterceptors(new CancelRpcAfterCommit(rpc)).Options;
        var h = new TestHelper(options);
        await using var db = h.DbContext;
        await db.Database.EnsureCreatedAsync();
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var message = await h.SeedMessage(chat.Id, 1, "original");
        if (failSave)
            await db.Database.ExecuteSqlRawAsync("""
                CREATE TRIGGER reject_edit BEFORE UPDATE ON "Messages"
                BEGIN SELECT RAISE(ABORT, 'reject'); END;
                """);

        var sender = new MessageQueueSender(h.PublishEndpointMock.Object);
        message.Content!.Text = "edited";
        message.IsEdited = true;
        var save = () => sender.SaveEditedAsync(h.MessagesStorage, message, [1, 2], null, rpc.Token);
        if (failSave)
        {
            await save.Should().ThrowAsync<DbUpdateException>();
            h.PublishEndpointMock.VerifyNoOtherCalls();
            return;
        }

        h.PublishEndpointMock.Setup(p => p.Publish(It.IsAny<MessageEditedEvent>(), It.IsAny<CancellationToken>()))
            .Callback<MessageEditedEvent, CancellationToken>((_, token) =>
            {
                rpc.IsCancellationRequested.Should().BeTrue();
                token.CanBeCanceled.Should().BeTrue();
                token.IsCancellationRequested.Should().BeFalse();
            }).Returns(Task.CompletedTask);
        await save();
        h.PublishEndpointMock.Verify(p => p.Publish(It.IsAny<MessageEditedEvent>(), It.IsAny<CancellationToken>()), Times.Once);
        (await db.MessageOutbox.CountAsync()).Should().Be(0);
    }

    private static MessageQueueSender Enabled(TestHelper helper)
    {
        var config = TestHelper.CreateConfiguration();
        config["Messages:NotificationOutboxEnabled"] = "true";
        return new MessageQueueSender(helper.PublishEndpointMock.Object, config);
    }

    private static DeleteChatCommandHandler HideHandler(TestHelper h) =>
        new(h.ChatsStorage, h.MessagesStorage, h.EncryptedMessagesStorage, h.PinnedMessagesStorage,
            h.CreateUserContext(1), Enabled(h), h.Metrics, TestHelper.CreateLogger<DeleteChatCommandHandler>());

    [Fact]
    public async Task EditAndDelete_PayloadUsesSavedRevisionAndKeepsFederationAudience()
    {
        var h = new TestHelper();
        var author = Guid.NewGuid();
        var chat = await h.SeedFederatedChat(1, author, Guid.NewGuid(), "peer.test");
        var msg = await h.SeedFederatedMessage(chat.Id, Guid.NewGuid(), author, 1);
        var original = msg.HistoryRevision;
        var edit = new EditMessageCommandHandler(h.MessagesStorage, h.ChatsStorage,
            Mock.Of<FilesServerApi.FilesServerApiClient>(), h.CreateUserContext(1), Enabled(h),
            TestHelper.CreateConfiguration(), h.Metrics, h.CreateReplyPreviewResolver(),
            TestHelper.CreateLogger<EditMessageCommandHandler>());
        var response = await edit.Handle(new EditMessageCommand { MessageId = msg.Id, Text = "changed" }, default);
        var delete = new DeleteMessageCommandHandler(h.MessagesStorage, h.ChatsStorage, h.PinnedMessagesStorage,
            h.CreateUserContext(1), Enabled(h), h.Metrics, TestHelper.CreateLogger<DeleteMessageCommandHandler>());
        await delete.Handle(new DeleteMessageCommand { MessageId = msg.Id }, default);
        await delete.Handle(new DeleteMessageCommand { MessageId = msg.Id }, default);

        var rows = await h.DbContext.MessageOutbox.OrderBy(e => e.Id).ToListAsync();
        rows.Select(row => row.EventKind).Should().Equal(MessageOutboxEventKind.MessageEdited, MessageOutboxEventKind.MessageDeleted);
        var edited = JsonSerializer.Deserialize<MessageEditedEvent>(rows[0].Payload)!;
        var deleted = JsonSerializer.Deserialize<MessageDeletedEvent>(rows[1].Payload)!;
        edited.EventId.Should().Be(rows[0].EventId).And.NotBeEmpty();
        deleted.EventId.Should().Be(rows[1].EventId).And.NotBe(edited.EventId);
        var payload = Proto.Shared.Message.Parser.ParseFrom(edited.Message);
        payload.HistoryRevision.Should().Be(response.Message.HistoryRevision).And.BeGreaterThan(original);
        payload.Content.Text.Should().Be("changed");
        deleted.HistoryRevision.Should().Be(msg.HistoryRevision).And.BeGreaterThan(payload.HistoryRevision);
        edited.RemoteParticipants.Should().ContainSingle(p => p.ServerName == "peer.test");
        deleted.RemoteParticipants.Should().ContainSingle(p => p.ServerName == "peer.test");
        h.PublishEndpointMock.VerifyNoOtherCalls();
    }

    [Fact]
    public async Task Import_RedeliveryDoesNotRepeatOrRefederateEditAndDelete()
    {
        var h = new TestHelper();
        var author = Guid.NewGuid();
        var chat = await h.SeedFederatedChat(1, Guid.NewGuid(), author, "peer.test");
        var id = Guid.NewGuid();
        var msg = await h.SeedFederatedMessage(chat.Id, id, author, lastChangeAt: DateTime.UtcNow.AddMinutes(-1));
        var editId = Guid.NewGuid();
        var deleteId = Guid.NewGuid();
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var edit = new ApplyFederatedEditCommandHandler(h.DbContext, h.MessagesStorage, h.ChatsStorage, Enabled(h),
            TestHelper.CreateConfiguration(), h.Metrics, TestHelper.CreateLogger<ApplyFederatedEditCommandHandler>());
        var change = new ApplyFederatedEditCommand(new ApplyFederatedEditRequest
        {
            ChatId = chat.Id.ToString(), FederatedMessageId = id.ToString(), OriginServer = "peer.test",
            OriginTsMs = now, EventId = editId.ToString(), NewText = "edited"
        });
        (await edit.Handle(change, default)).Applied.Should().BeTrue();
        (await edit.Handle(change, default)).Applied.Should().BeFalse();
        var delete = new ApplyFederatedDeleteCommandHandler(h.DbContext, h.MessagesStorage, h.ChatsStorage,
            h.PinnedMessagesStorage, Enabled(h), TestHelper.CreateConfiguration(), h.Metrics,
            TestHelper.CreateLogger<ApplyFederatedDeleteCommandHandler>());
        var remove = new ApplyFederatedDeleteCommand(new ApplyFederatedDeleteRequest
        {
            ChatId = chat.Id.ToString(), FederatedMessageId = id.ToString(), OriginServer = "peer.test",
            OriginTsMs = now + 1, EventId = deleteId.ToString()
        });
        (await delete.Handle(remove, default)).Applied.Should().BeTrue();
        (await delete.Handle(remove, default)).Applied.Should().BeFalse();

        var rows = await h.DbContext.MessageOutbox.OrderBy(e => e.Id).ToListAsync();
        rows.Select(e => e.EventId).Should().Equal(editId, deleteId);
        JsonSerializer.Deserialize<MessageEditedEvent>(rows[0].Payload)!.RemoteParticipants.Should().BeEmpty();
        var deleted = JsonSerializer.Deserialize<MessageDeletedEvent>(rows[1].Payload)!;
        deleted.RemoteParticipants.Should().BeEmpty();
        deleted.HistoryRevision.Should().Be(msg.HistoryRevision);
        deleted.ChatMembers.Should().Equal(1);
        (await h.DbContext.FederatedMessageEvents.SingleAsync()).EventId.Should().Be(deleteId);
        h.PublishEndpointMock.VerifyNoOtherCalls();
    }

    [Theory]
    [InlineData(false, false)]
    [InlineData(true, false)]
    [InlineData(true, true)]
    public async Task Hidden_PreservesExactRecipientsAndCutoff(bool wipe, bool isPrivate)
    {
        var h = new TestHelper();
        var chat = await h.SeedChat(type: isPrivate ? ChatType.Private : ChatType.Regular, memberUserIds: [1, 2]);
        await HideHandler(h).Handle(new DeleteChatCommand { ChatId = chat.Id, DeleteForEveryone = wipe }, default);
        var row = await h.DbContext.MessageOutbox.SingleAsync();
        row.EventKind.Should().Be(MessageOutboxEventKind.ChatHidden);
        var hidden = JsonSerializer.Deserialize<ChatHiddenEvent>(row.Payload)!;
        hidden.ContentWiped.Should().Be(wipe);
        hidden.ChatMembers.Should().BeEquivalentTo(wipe ? new long[] { 1, 2 } : new long[] { 1 });
        hidden.HiddenAt.Should().NotBeNull().And.Be(chat.Members!.First(m => m.UserId == 1).HiddenAt);
        h.PublishEndpointMock.VerifyNoOtherCalls();
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task FailedHiddenOutbox_RollsBackCutoffAndContentWipe(bool ambient)
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection).Options;
        var h = new TestHelper(options);
        await using var db = h.DbContext;
        await db.Database.EnsureCreatedAsync();
        var chat = await h.SeedChat(memberUserIds: [1, 2]);
        var message = await h.SeedMessage(chat.Id, 1, "original");
        var version = message.HistoryRevision;
        await db.Database.ExecuteSqlRawAsync("""
            CREATE TRIGGER reject_hidden BEFORE INSERT ON "MessageOutbox"
            BEGIN SELECT RAISE(ABORT, 'reject'); END;
            """);
        await using var transaction = ambient ? await db.Database.BeginTransactionAsync() : null;
        var hide = () => HideHandler(h).Handle(new DeleteChatCommand { ChatId = chat.Id, DeleteForEveryone = true }, default);
        await hide.Should().ThrowAsync<DbUpdateException>();
        if (transaction != null) await transaction.CommitAsync();
        await using var verify = new MessagesContext(options);
        var saved = await verify.Messages.SingleAsync();
        saved.HistoryRevision.Should().Be(version);
        saved.Content!.Text.Should().Be("original");
        (await verify.ChatMembers.AnyAsync(m => m.HiddenAt != null)).Should().BeFalse();
        h.PublishEndpointMock.VerifyNoOtherCalls();
    }
}
