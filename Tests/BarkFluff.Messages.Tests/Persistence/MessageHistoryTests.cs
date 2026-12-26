using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.MessageHistory;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Messages;
using Google.Protobuf;
using Grpc.Core;
using Microsoft.EntityFrameworkCore;
using ChatMember = BarkFluff.Messages.Domain.ChatMember;
using Chat = BarkFluff.Messages.Domain.Chat;
using ProtoChatType = BarkFluff.Proto.Shared.ChatType;

namespace BarkFluff.Messages.Tests.Persistence;

public class MessageHistoryTests
{
    [Theory]
    [InlineData(0, 0, 0)]
    [InlineData(49, 0, 49)]
    [InlineData(50, 0, 50)]
    [InlineData(69, 0, 69)]
    [InlineData(70, 1, 20)]
    [InlineData(71, 1, 21)]
    [InlineData(119, 1, 69)]
    [InlineData(120, 2, 20)]
    public async Task Boundaries_ReturnStableFormedSlotsAndAuthoritativeTail(int count, int formed, int tail)
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        context.Messages.AddRange(Enumerable.Range(0, count).Select(_ => Message(chat.Id)));
        await context.SaveChangesAsync();
        var frames = await new MessageHistoryStorage(context).ReadPageAsync(1, Cursor(chat.Id), 2, default);
        frames[^1].LastFormedChunkId.Should().Be(formed);
        var tailParts = frames.Where(x => x.Chunk?.ChunkId == 0).ToArray();
        tailParts.SelectMany(x => x.Chunk.Messages).Should().HaveCount(tail);
        tailParts.Last().Chunk.LastPart.Should().BeTrue();
        frames.Where(x => x.Chunk?.ChunkId > 0).SelectMany(x => x.Chunk.Messages).Should().HaveCount(formed == 0 ? 0 : 50);
        frames[^1].Complete.Should().BeTrue();
    }

    [Fact]
    public async Task FormedChunkIncludesVoiceAndForwardSnapshotAndHashesTheirWaveforms()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        var messages = Enumerable.Range(0, 70).Select(_ => Message(chat.Id)).ToArray();
        var wave = new byte[63];
        wave[62] = 15;
        var voice = new MessageAttachment { Type = MessageAttachmentType.Voice, FileId = "voice", VoiceWaveform = wave };
        messages[0].Content!.Attachments =
        [
            voice,
            new()
            {
                Type = MessageAttachmentType.ForwardedMessage,
                ForwardedAttachments = [new() { FileId = "nested", Type = MessageAttachmentType.Voice, VoiceWaveform = wave }]
            }
        ];
        context.Messages.AddRange(messages);
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var before = (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default))[0].Chunk;
        var files = before.Messages[0].Content.Attachments;
        files.Single(a => a.FileId == "voice").VoiceWaveform.ToByteArray().Should().Equal(wave);
        files.Single(a => a.ForwardedMessage != null).ForwardedMessage.Attachments.Single()
            .VoiceWaveform.ToByteArray().Should().Equal(wave);
        voice.VoiceWaveform = new byte[63];
        await context.SaveChangesAsync();
        var after = await storage.ValidateChunkAsync(1, Validation(chat.Id, 1, before.Hash), default);
        after[0].Chunk.Hash.Should().NotBe(before.Hash);
    }

    [Fact]
    public async Task OfflineTailBecomingFormed_IsRereadWithEditsAndTombstones()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        var messages = Enumerable.Range(0, 69).Select(_ => Message(chat.Id)).ToArray();
        context.Messages.AddRange(messages);
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var before = await storage.ReadPageAsync(1, Cursor(chat.Id), 1, default);
        before[^1].LastFormedChunkId.Should().Be(0);
        messages[0].IsDeleted = true;
        messages[0].ClearContent();
        messages[1].Content!.Text = "edited while offline";
        messages[1].IsEdited = true;
        await context.SaveChangesAsync();
        context.Messages.Add(Message(chat.Id));
        await context.SaveChangesAsync();
        var cursor = Cursor(chat.Id);
        cursor.HasCache = true;
        cursor.ScopeId = before[^1].ScopeId;
        var after = await storage.ReadPageAsync(1, cursor, 1, default);
        var formed = after.Where(x => x.Chunk?.ChunkId == 1).SelectMany(x => x.Chunk.Messages).ToArray();
        formed.Should().HaveCount(50);
        formed[0].IsDeleted.Should().BeTrue();
        formed[0].Content.Should().BeNull();
        formed[1].Content.Text.Should().Be("edited while offline");
        formed.Select(x => x.ServerSequence).Should().Equal(Enumerable.Range(1, 50).Select(x => (long)x));
    }

    [Fact]
    public async Task HashIgnoresReadStateAndUrls_InvalidatesOnlyChangedChunkAndKeepsReplyReference()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        var messages = Enumerable.Range(0, 120).Select(_ => Message(chat.Id)).ToArray();
        messages[0].Content!.Attachments = [new MessageAttachment { FileId = "file", Type = MessageAttachmentType.Document, PreviewUrl = "url" }];
        context.Messages.AddRange(messages);
        await context.SaveChangesAsync();
        messages[51].ReplyToMessageId = messages[0].Id;
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var one = await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default);
        var two = await storage.ValidateChunkAsync(1, Validation(chat.Id, 2), default);
        var hashOne = one[0].Chunk.Hash;
        var hashTwo = two[0].Chunk.Hash;
        two[0].Chunk.Messages.Single(x => x.Id == messages[51].Id).ReplyToMessageId.Should().Be(messages[0].Id);
        two[0].Chunk.Messages.Should().OnlyContain(x => x.ReplyTo == null);
        var revision = await context.MessageHistoryStates.Select(x => x.Revision).SingleAsync();
        messages[0].ReadBy.Add(9);
        messages[0].LastChangeAt = DateTime.UtcNow;
        messages[0].Content!.Attachments![0].PreviewUrl = "new-expiring-url";
        await context.SaveChangesAsync();
        (await context.MessageHistoryStates.Select(x => x.Revision).SingleAsync()).Should().Be(revision);
        var sameScope = Validation(chat.Id, 1, hashOne);
        sameScope.ScopeId = one[0].ScopeId.ToUpperInvariant();
        (await storage.ValidateChunkAsync(1, sameScope, default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);
        messages[0].Content!.Attachments![0].FileId = "changed-file";
        await context.SaveChangesAsync();
        (await context.MessageChunkHashes.Select(x => x.ChunkId).ToListAsync()).Should().Equal(2);
        var changed = await storage.ValidateChunkAsync(1, Validation(chat.Id, 1, hashOne), default);
        changed[0].Chunk.Hash.Should().NotBe(hashOne);
        changed[0].Chunk.ChunkId.Should().Be(1);
        (await storage.ValidateChunkAsync(1, Validation(chat.Id, 2, hashTwo), default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);
    }

    [Fact]
    public async Task PrivateCiphertextAndBulkTombstones_AreChunkedWithoutDeletedBytes()
    {
        await using var context = Context();
        var chat = Chat(ChatType.Private);
        context.Chats.Add(chat);
        context.EncryptedMessages.AddRange(Enumerable.Range(0, 70).Select(_ => new EncryptedMessage
        {
            ChatId = chat.Id, SenderId = 1, SenderDeviceId = Guid.NewGuid(), SentAt = DateTime.UtcNow,
            Ciphertext = new byte[64 * 1024], Nonce = [1, 2], AssociatedData = [3],
        }));
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var request = Validation(chat.Id, 1);
        request.ChatType = ProtoChatType.Private;
        var before = await storage.ValidateChunkAsync(1, request, default);
        before.Where(x => x.Chunk is not null).Should().HaveCountGreaterThan(1);
        before.Should().OnlyContain(x => x.CalculateSize() < 3 * 1024 * 1024);
        before.SelectMany(x => x.Chunk?.PrivateMessages.AsEnumerable() ?? []).Should().HaveCount(50);
        var oldHash = before[0].Chunk.Hash;
        var privateStorage = new EncryptedMessagesStorage(context);
        var messageId = context.EncryptedMessages.Local.First().Id;
        await privateStorage.MarkReadThroughAsync(chat.Id, 1, messageId);
        request.KnownHash = oldHash;
        (await storage.ValidateChunkAsync(1, request, default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);
        await privateStorage.EditAsync(messageId, [9], [8], [7]);
        (await storage.ValidateChunkAsync(1, request, default))[0].Chunk.Hash.Should().NotBe(oldHash);
        await privateStorage.SoftDeleteAllInChatAsync(chat.Id);
        request.KnownHash = oldHash;
        var after = await storage.ValidateChunkAsync(1, request, default);
        after[0].Chunk.Hash.Should().NotBe(oldHash);
        after.SelectMany(x => x.Chunk?.PrivateMessages.AsEnumerable() ?? [])
            .Should().OnlyContain(x => x.IsDeleted && x.Ciphertext.IsEmpty && x.Nonce.IsEmpty && x.AssociatedData.IsEmpty);
    }

    [Fact]
    public async Task MatchingHashDoesNotBypassHiddenMissingRevokedOrWrongTypeAccess()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        context.Messages.AddRange(Enumerable.Range(0, 70).Select(_ => Message(chat.Id)));
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var request = Validation(chat.Id, 1);
        request.KnownHash = (await storage.ValidateChunkAsync(1, request, default))[0].Chunk.Hash;
        (await storage.ValidateChunkAsync(2, request, default)).Single().Result.Should().Be(MessageHistoryResult.Unavailable);
        chat.Members![0].HiddenAt = DateTime.UtcNow;
        await context.SaveChangesAsync();
        var hidden = (await storage.ValidateChunkAsync(1, request, default)).Single();
        hidden.Result.Should().Be(MessageHistoryResult.Unavailable);
        hidden.ScopeId.Should().BeEmpty();
        hidden.Chunk.Should().BeNull();
        context.ChatMembers.Remove(chat.Members[0]);
        await context.SaveChangesAsync();
        (await storage.ValidateChunkAsync(1, request, default)).Single().Result.Should().Be(MessageHistoryResult.Unavailable);
        request.ChatId = Guid.NewGuid().ToString();
        (await storage.ValidateChunkAsync(1, request, default)).Single().Result.Should().Be(MessageHistoryResult.Unavailable);
        request.ChatId = chat.Id.ToString();
        request.ChatType = ProtoChatType.Private;
        (await storage.ValidateChunkAsync(1, request, default)).Single().Result.Should().Be(MessageHistoryResult.Unavailable);
    }

    [Fact]
    public async Task ContinuationIsBounded_ValidatesAnchor_AndRejectsChangedSnapshot()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        var messages = Enumerable.Range(0, 220).Select(_ => Message(chat.Id)).ToArray();
        context.Messages.AddRange(messages);
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var cursor = Cursor(chat.Id);
        cursor.HasCache = true;
        var first = await storage.ReadPageAsync(1, cursor, 1, default);
        first[^1].NextChunkId.Should().Be(2);
        first.Should().NotContain(x => x.Chunk != null && x.Chunk.ChunkId == 0);
        cursor.LastChunkId = 1;
        cursor.ScopeId = first[^1].ScopeId.ToUpperInvariant();
        cursor.LastChunkHash = first[0].Chunk.Hash;
        cursor.ExpectedRevision = first[^1].Revision;
        var next = await storage.ReadPageAsync(1, cursor, 1, default);
        next[0].Result.Should().Be(MessageHistoryResult.Unchanged);
        next[^1].NextChunkId.Should().Be(3);
        messages[0].Content!.Text = "new";
        await context.SaveChangesAsync();
        (await storage.ReadPageAsync(1, cursor, 1, default)).Single().Result.Should().Be(MessageHistoryResult.RevisionChanged);
        cursor.ExpectedRevision = 0;
        var latest = await storage.ReadPageAsync(1, cursor, 1, default);
        latest[0].Result.Should().Be(MessageHistoryResult.Snapshot);
        latest[0].Chunk.Hash.Should().NotBe(cursor.LastChunkHash);
        cursor.ScopeId = Guid.NewGuid().ToString();
        (await storage.ReadPageAsync(1, cursor, 1, default)).Single().Result.Should().Be(MessageHistoryResult.ResetRequired);
    }

    [Fact]
    public async Task FederationImportLwwEditsAndDelete_KeepSlotsAndInvalidateContentHash()
    {
        var helper = new TestHelper();
        var remote = Guid.NewGuid();
        var chat = await helper.SeedFederatedChat(1, Guid.NewGuid(), remote, "remote.test");
        var sender = new BarkFluff.Messages.Infrastructure.MessageQueueSender(helper.PublishEndpointMock.Object);
        var import = new BarkFluff.Messages.Features.ImportFederatedMessage.ImportFederatedMessageCommandHandler(
            helper.DbContext, helper.MessagesStorage, helper.ChatsStorage, sender, TestHelper.CreateConfiguration("home.test"),
            helper.Metrics, TestHelper.CreateLogger<BarkFluff.Messages.Features.ImportFederatedMessage.ImportFederatedMessageCommandHandler>());
        var system = Message(chat.Id);
        system.Type = MessageContentType.System;
        await helper.MessagesStorage.AddMessage(system);
        var origin = DateTimeOffset.UtcNow.AddDays(-2);
        var requests = Enumerable.Range(0, 69).Select(_ => new ImportFederatedMessageRequest
        {
            ChatId = chat.Id.ToString(), FederatedMessageId = Guid.NewGuid().ToString(), SenderUuid = remote.ToString(),
            SenderUsername = "remote", SenderServerName = "remote.test", Text = "imported", OriginTsMs = origin.ToUnixTimeMilliseconds(),
        }).ToArray();
        foreach (var request in requests)
            await import.Handle(new BarkFluff.Messages.Features.ImportFederatedMessage.ImportFederatedMessageCommand(request), default);
        var target = helper.DbContext.Messages.Single(x => x.FederatedId == Guid.Parse(requests[0].FederatedMessageId));
        target.ServerSequence.Should().Be(2); // It arrived after a newer-dated local system message.
        var storage = new MessageHistoryStorage(helper.DbContext);
        var hash = (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default))[0].Chunk.Hash;
        await import.Handle(new BarkFluff.Messages.Features.ImportFederatedMessage.ImportFederatedMessageCommand(requests[0]), default);
        (await helper.DbContext.MessageHistoryStates.SingleAsync()).LastSequence.Should().Be(70);
        var edit = new BarkFluff.Messages.Features.ApplyFederatedEdit.ApplyFederatedEditCommandHandler(
            helper.DbContext, helper.MessagesStorage, helper.ChatsStorage, sender, TestHelper.CreateConfiguration("home.test"), helper.Metrics,
            TestHelper.CreateLogger<BarkFluff.Messages.Features.ApplyFederatedEdit.ApplyFederatedEditCommandHandler>());
        var editRequest = new ApplyFederatedEditRequest
        {
            ChatId = chat.Id.ToString(), FederatedMessageId = target.FederatedId.ToString(), NewText = "LWW edit", OriginServer = "remote.test",
            OriginTsMs = origin.AddHours(1).ToUnixTimeMilliseconds(), EventId = Guid.NewGuid().ToString(),
        };
        await edit.Handle(new BarkFluff.Messages.Features.ApplyFederatedEdit.ApplyFederatedEditCommand(editRequest), default);
        var edited = await storage.ValidateChunkAsync(1, Validation(chat.Id, 1, hash), default);
        edited[0].Chunk.Hash.Should().NotBe(hash);
        var delete = new BarkFluff.Messages.Features.ApplyFederatedDelete.ApplyFederatedDeleteCommandHandler(
            helper.DbContext, helper.MessagesStorage, helper.ChatsStorage, new PinnedMessagesStorage(helper.DbContext), sender,
            TestHelper.CreateConfiguration("home.test"), helper.Metrics, TestHelper.CreateLogger<BarkFluff.Messages.Features.ApplyFederatedDelete.ApplyFederatedDeleteCommandHandler>());
        await delete.Handle(new BarkFluff.Messages.Features.ApplyFederatedDelete.ApplyFederatedDeleteCommand(new ApplyFederatedDeleteRequest
        {
            ChatId = chat.Id.ToString(), FederatedMessageId = target.FederatedId.ToString(), OriginServer = "remote.test",
            OriginTsMs = origin.AddHours(2).ToUnixTimeMilliseconds(), EventId = Guid.NewGuid().ToString(),
        }), default);
        var deleted = await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default);
        deleted[0].Chunk.Messages.Single(x => x.Id == target.Id).Content.Should().BeNull();
        target.ServerSequence.Should().Be(2);
        editRequest.EventId = Guid.NewGuid().ToString();
        await edit.Handle(new BarkFluff.Messages.Features.ApplyFederatedEdit.ApplyFederatedEditCommand(editRequest), default);
        (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1, deleted[0].Chunk.Hash), default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);
        await helper.MessagesStorage.SoftDeleteAllInChatAsync(chat.Id);
        var wiped = await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default);
        wiped.SelectMany(x => x.Chunk?.Messages.AsEnumerable() ?? []).Should().OnlyContain(x => x.IsDeleted && x.Content == null);
        (await helper.DbContext.MessageHistoryStates.SingleAsync()).LastSequence.Should().Be(70);
    }

    [Fact]
    public async Task AllChatStreamEndsWithMarker_AndAcceptsCancellationBeforeDatabaseReads()
    {
        await using var context = Context();
        var a = Chat(); var b = Chat();
        context.Chats.AddRange(a, b);
        await context.SaveChangesAsync();
        var handler = new SyncMessageHistoryQueryHandler(new MessageHistoryStorage(context), new TestHelper().CreateUserContext(1));
        var request = new SyncMessageHistoryRequest { Chats = { Cursor(a.Id), Cursor(b.Id) } };
        var frames = new List<MessageHistoryFrame>();
        await foreach (var frame in handler.Handle(new SyncMessageHistoryQuery(request), default)) frames.Add(frame);
        frames[^1].AllComplete.Should().BeTrue();
        frames.Count(x => x.Complete).Should().Be(2);
        using var cancellation = new CancellationTokenSource();
        cancellation.Cancel();
        var action = async () => { await foreach (var _ in handler.Handle(new SyncMessageHistoryQuery(request), cancellation.Token)) { } };
        await action.Should().ThrowAsync<OperationCanceledException>();
    }

    [Fact]
    public async Task FollowDetectsEditsDuringInitialSyncAndRevocation_WithoutUpdatesReplay()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        var message = Message(chat.Id);
        context.Messages.Add(message);
        await context.SaveChangesAsync();
        var handler = new SyncMessageHistoryQueryHandler(new MessageHistoryStorage(context), new TestHelper().CreateUserContext(1));
        var cursor = Cursor(chat.Id);
        cursor.ChatId = cursor.ChatId.ToUpperInvariant();
        var request = new SyncMessageHistoryRequest { Chats = { cursor }, Follow = true };
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        await using var stream = handler.Handle(new SyncMessageHistoryQuery(request), timeout.Token).GetAsyncEnumerator();
        (await stream.MoveNextAsync()).Should().BeTrue(); // Initial tail already materialized.
        var originalRevision = stream.Current.Revision;
        message.Content!.Text = "edit before subscription would be ready";
        await context.SaveChangesAsync();
        while (await stream.MoveNextAsync()) if (stream.Current.Invalidated) break;
        stream.Current.Invalidated.Should().BeTrue();
        stream.Current.Revision.Should().BeGreaterThan(originalRevision);
        chat.Members![0].HiddenAt = DateTime.UtcNow;
        await context.SaveChangesAsync();
        (await stream.MoveNextAsync()).Should().BeTrue();
        stream.Current.Result.Should().Be(MessageHistoryResult.Unavailable);
        stream.Current.Invalidated.Should().BeTrue();
        stream.Current.ScopeId.Should().BeEmpty();
    }

    [Fact]
    public async Task RevokedSessionStopsAnAlreadyOpenHistoryStream()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        await context.SaveChangesAsync();
        var helper = new TestHelper();
        var user = helper.CreateUserContext(1, Guid.NewGuid().ToString());
        var cache = new BarkFluff.GrpcServer.XAuth.TokenRevocationCache();
        var handler = new SyncMessageHistoryQueryHandler(new MessageHistoryStorage(context), user, cache);
        var request = new SyncMessageHistoryRequest { Chats = { Cursor(chat.Id) }, Follow = true };
        await using var stream = handler.Handle(new SyncMessageHistoryQuery(request), default).GetAsyncEnumerator();
        (await stream.MoveNextAsync()).Should().BeTrue();
        cache.Revoke(1, user.DeviceId!, DateTime.UtcNow.AddHours(1));
        var next = async () => await stream.MoveNextAsync();
        (await next.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.Unauthenticated);
    }

    [Fact]
    public void RequestsRejectUnboundedDuplicateAndSecretScopes()
    {
        var cursor = Cursor(Guid.NewGuid());
        var request = new SyncMessageHistoryRequest { Chats = { cursor, cursor.Clone() } };
        var validate = () => MessageHistoryStorage.Validate(request);
        validate.Should().Throw<RpcException>();
        request.Chats.RemoveAt(1);
        cursor.ChatType = ProtoChatType.Secret;
        validate.Should().Throw<RpcException>();
        cursor.ChatType = ProtoChatType.Regular;
        request.MaxChunksPerChat = 5;
        validate.Should().Throw<RpcException>();
    }

    internal static MessagesContext Context() => new(new DbContextOptionsBuilder<MessagesContext>().UseInMemoryDatabase(Guid.NewGuid().ToString()).Options);
    internal static Chat Chat(ChatType type = ChatType.Regular) => new() { Id = Guid.NewGuid(), Type = type, PrivateInviteState = PrivateChatInviteState.Accepted, Members = [new ChatMember { UserId = 1, JoinedAt = DateTime.UtcNow }] };
    internal static Message Message(Guid chatId) => new() { ChatId = chatId, SenderId = 1, SentAt = DateTime.UtcNow, LastChangeAt = DateTime.UtcNow, ReadBy = [], Type = MessageContentType.Generic, Content = new MessageContent { Text = "original", Attachments = [] } };
    internal static MessageHistoryCursor Cursor(Guid id) => new() { ChatId = id.ToString(), ChatType = ProtoChatType.Regular };
    internal static ValidateMessageChunkRequest Validation(Guid id, long chunk, string hash = "") => new() { ChatId = id.ToString(), ChatType = ProtoChatType.Regular, ChunkId = chunk, KnownHash = hash };
}
