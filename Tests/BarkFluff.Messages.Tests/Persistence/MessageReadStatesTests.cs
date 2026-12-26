using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Messages;
using Grpc.Core;
using Microsoft.EntityFrameworkCore;
using static BarkFluff.Messages.Tests.Persistence.MessageHistoryTests;
using ProtoChatType = BarkFluff.Proto.Shared.ChatType;

namespace BarkFluff.Messages.Tests.Persistence;

public class MessageReadStatesTests
{
    [Fact]
    public async Task RegularWindow_ReturnsCurrentLocalAndFederatedReadersById_WithoutChangingChunkHash()
    {
        await using var context = Context();
        var chat = Chat(); var otherChat = Chat();
        var start = new DateTime(2026, 1, 1, 0, 0, 0, DateTimeKind.Utc);
        var messages = Enumerable.Range(0, 102).Select(i => { var message = Message(chat.Id); message.SentAt = start.AddHours((i * 17) % 103); return message; }).ToArray();
        messages[0].FederatedId = Guid.NewGuid(); messages[0].SentAt = start;
        messages[45].FederatedId = Guid.NewGuid(); messages[45].SentAt = start.AddDays(3);
        messages[101].FederatedId = Guid.NewGuid(); messages[101].SentAt = start.AddDays(1);
        messages[1].IsDeleted = true; messages[1].ClearContent();
        var foreign = Message(otherChat.Id); foreign.ReadBy = [999];
        context.Chats.AddRange(chat, otherChat);
        context.Messages.AddRange(messages.Append(foreign));
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var originalHash = (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1), default))[0].Chunk.Hash;
        var originalRevision = (await context.MessageHistoryStates.SingleAsync(x => x.ChatId == chat.Id)).Revision;
        var request = Request(chat.Id, ProtoChatType.Regular, messages[0].Id, messages[2].Id, messages[45].Id, messages[101].Id, messages[1].Id, foreign.Id, long.MaxValue, messages[0].Id);
        var before = await storage.GetReadStatesAsync(1, request, default);
        before.ReadStates.Should().OnlyContain(state => state.ReadBy.Count == 0 && state.FederatedReadBy.Count == 0);
        await new MessagesStorage(context, new ChatsStorage(context)).MarkMessagesAsRead([messages[0].Id, messages[45].Id], 2);
        var remoteReader = Guid.NewGuid();
        await new FederatedReadStatesStorage(context).UpsertAsync(chat.Id, remoteReader, messages[101].FederatedId, start.AddDays(2));
        var after = await storage.GetReadStatesAsync(1, request, default);
        after.Result.Should().Be(MessageHistoryResult.Snapshot);
        after.ReadStates.Select(x => x.MessageId).Should().BeEquivalentTo([messages[0].Id, messages[2].Id, messages[45].Id, messages[101].Id]);
        after.ReadStates.Single(x => x.MessageId == messages[0].Id).ReadBy.Should().Equal(2);
        after.ReadStates.Single(x => x.MessageId == messages[45].Id).ReadBy.Should().Equal(2);
        after.ReadStates.Single(x => x.MessageId == messages[0].Id).FederatedReadBy.Should().Equal(remoteReader.ToString());
        after.ReadStates.Single(x => x.MessageId == messages[101].Id).FederatedReadBy.Should().Equal(remoteReader.ToString());
        after.ReadStates.Single(x => x.MessageId == messages[45].Id).FederatedReadBy.Should().BeEmpty();
        after.ReadStates.Single(x => x.MessageId == messages[2].Id).FederatedReadBy.Should().BeEmpty();
        (await storage.ValidateChunkAsync(1, Validation(chat.Id, 1, originalHash), default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);
        (await context.MessageHistoryStates.SingleAsync(x => x.ChatId == chat.Id)).Revision.Should().Be(originalRevision);
    }

    [Fact]
    public async Task RegularWindow_AfterMissedHideAndEdit_ReturnsCallerCutoffAndExactVersions()
    {
        await using var context = Context();
        var chat = Chat();
        chat.Members!.Add(new Domain.ChatMember { UserId = 2, JoinedAt = DateTime.UtcNow });
        context.Chats.Add(chat);
        var first = Message(chat.Id);
        first.Id = 10;
        first.SenderId = 2;
        context.Messages.Add(first);
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var request = Request(chat.Id, ProtoChatType.Regular, 100, 10);
        var cutoff = first.SentAt.AddSeconds(1);
        await new ChatsStorage(context).HideChatForUsers(chat.Id, [1], cutoff);
        var hidden = await storage.GetReadStatesAsync(1, request, default);
        hidden.Result.Should().Be(MessageHistoryResult.Unavailable);
        hidden.HiddenAt.Should().BeNull();

        var latest = Message(chat.Id);
        latest.Id = 100;
        latest.SenderId = 2;
        latest.SentAt = cutoff.AddSeconds(1);
        context.Messages.Add(latest);
        await context.SaveChangesAsync();
        var originalVersion = first.HistoryRevision;
        first.Content!.Text = "missed edit";
        first.IsEdited = true;
        await context.SaveChangesAsync();
        context.ChangeTracker.Clear();

        var snapshot = await storage.GetReadStatesAsync(1, request, default);
        snapshot.Result.Should().Be(MessageHistoryResult.Snapshot);
        snapshot.HiddenAt.ToDateTime().Should().Be(cutoff);
        snapshot.ReadStates.Select(s => s.MessageId).Should().Equal(10, 100);
        snapshot.ReadStates.Should().OnlyContain(s => s.HasHistoryRevision && s.ReadBy.Count == 0);
        snapshot.ReadStates[0].IsEdited.Should().BeTrue();
        snapshot.ReadStates[0].HistoryRevision.Should().Be(first.HistoryRevision).And.BeGreaterThan(originalVersion);
        snapshot.ReadStates[1].IsEdited.Should().BeFalse();
        snapshot.ReadStates[1].HistoryRevision.Should().Be(latest.HistoryRevision).And.BeLessThan(first.HistoryRevision);

        var nextEdit = await context.Messages.SingleAsync(m => m.Id == 100);
        nextEdit.IsEdited = true;
        await context.SaveChangesAsync();
        var refreshed = await storage.GetReadStatesAsync(1, request, default);
        refreshed.ReadStates[0].Should().Be(snapshot.ReadStates[0]);
        refreshed.ReadStates[1].IsEdited.Should().BeTrue();
        refreshed.ReadStates[1].HistoryRevision.Should().Be(nextEdit.HistoryRevision).And.BeGreaterThan(first.HistoryRevision);

        var peer = await storage.GetReadStatesAsync(2, request, default);
        peer.Result.Should().Be(MessageHistoryResult.Snapshot);
        peer.HiddenAt.Should().BeNull();
        var outsider = await storage.GetReadStatesAsync(3, request, default);
        outsider.Result.Should().Be(MessageHistoryResult.Unavailable);
        outsider.HiddenAt.Should().BeNull();
        outsider.ReadStates.Should().BeEmpty();
    }

    [Fact]
    public async Task PrivateWindow_UsesExistingIdWatermarks_AndOmitsTombstonesWithoutFetchingCiphertext()
    {
        await using var context = Context();
        var chat = Chat(ChatType.Private);
        context.Chats.Add(chat);
        var messages = Enumerable.Range(0, 70).Select(i => new EncryptedMessage
        {
            ChatId = chat.Id, SenderId = 1, SenderDeviceId = Guid.NewGuid(), SentAt = DateTime.UtcNow.AddHours(-i), Ciphertext = [1], Nonce = [2],
        }).ToArray();
        messages[1].IsDeleted = true;
        chat.Members![0].HiddenAt = messages[0].SentAt.AddSeconds(-1);
        context.EncryptedMessages.AddRange(messages);
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var validation = Validation(chat.Id, 1); validation.ChatType = ProtoChatType.Private;
        var hash = (await storage.ValidateChunkAsync(1, validation, default))[0].Chunk.Hash;
        context.PrivateChatReadStates.AddRange(
            new PrivateChatReadState { ChatId = chat.Id, UserId = 1, LastReadMessageId = messages[2].Id },
            new PrivateChatReadState { ChatId = chat.Id, UserId = 2, LastReadMessageId = messages[1].Id });
        await context.SaveChangesAsync();
        var request = Request(chat.Id, ProtoChatType.Private, messages[0].Id, messages[1].Id, messages[2].Id, messages[69].Id, long.MaxValue);
        var before = await storage.GetReadStatesAsync(1, request, default);
        before.HiddenAt.Should().BeNull();
        before.ReadStates.Should().OnlyContain(x => !x.HasHistoryRevision && !x.IsEdited);
        before.ReadStates.Should().HaveCount(3);
        before.ReadStates.Single(x => x.MessageId == messages[0].Id).ReadBy.Should().BeEquivalentTo([1L, 2L]);
        before.ReadStates.Single(x => x.MessageId == messages[2].Id).ReadBy.Should().Equal(1);
        before.ReadStates.Single(x => x.MessageId == messages[69].Id).ReadBy.Should().BeEmpty();
        before.ReadStates.Should().OnlyContain(x => x.FederatedReadBy.Count == 0);
        await new EncryptedMessagesStorage(context).MarkReadThroughAsync(chat.Id, 2, messages[2].Id);
        (await storage.GetReadStatesAsync(1, request, default)).ReadStates.Single(x => x.MessageId == messages[2].Id).ReadBy.Should().BeEquivalentTo([1L, 2L]);
        validation.KnownHash = hash;
        (await storage.ValidateChunkAsync(1, validation, default))[0].Result.Should().Be(MessageHistoryResult.Unchanged);
    }

    [Fact]
    public async Task UnavailableHiddenWrongTypeAndPendingChats_DoNotDiscloseReaders()
    {
        await using var context = Context();
        var chat = Chat();
        context.Chats.Add(chat);
        var message = Message(chat.Id); message.ReadBy = [2];
        context.Messages.Add(message);
        await context.SaveChangesAsync();
        var storage = new MessageHistoryStorage(context);
        var request = Request(chat.Id, ProtoChatType.Regular, message.Id);
        var unauthorized = await storage.GetReadStatesAsync(99, request, default);
        unauthorized.Result.Should().Be(MessageHistoryResult.Unavailable);
        unauthorized.ReadStates.Should().BeEmpty();
        chat.Members![0].HiddenAt = message.SentAt.AddDays(1);
        await context.SaveChangesAsync();
        var hidden = await storage.GetReadStatesAsync(1, request, default);
        hidden.Result.Should().Be(MessageHistoryResult.Unavailable);
        hidden.ReadStates.Should().BeEmpty();
        request.ChatId = Guid.NewGuid().ToString();
        (await storage.GetReadStatesAsync(1, request, default)).Result.Should().Be(MessageHistoryResult.Unavailable);
        request.ChatId = chat.Id.ToString(); request.ChatType = ProtoChatType.Private;
        (await storage.GetReadStatesAsync(1, request, default)).Result.Should().Be(MessageHistoryResult.Unavailable);
        var pending = Chat(ChatType.Private); pending.PrivateInviteState = PrivateChatInviteState.Pending;
        context.Chats.Add(pending);
        await context.SaveChangesAsync();
        request.ChatId = pending.Id.ToString();
        (await storage.GetReadStatesAsync(1, request, default)).Result.Should().Be(MessageHistoryResult.Unavailable);
        pending.PrivateInviteState = PrivateChatInviteState.Accepted; pending.IsFederated = true; pending.FederatedStatus = FederatedStatus.Rejected;
        await context.SaveChangesAsync();
        (await storage.GetReadStatesAsync(1, request, default)).Result.Should().Be(MessageHistoryResult.Unavailable);
    }

    [Fact]
    public async Task InvalidOrUnboundedBatches_AreRejectedBeforeAccessLookup()
    {
        await using var context = Context();
        var storage = new MessageHistoryStorage(context);
        foreach (var ids in new[] { Array.Empty<long>(), new[] { 0L }, new[] { -1L }, Enumerable.Repeat(1L, 101).ToArray() })
        {
            var action = async () => await storage.GetReadStatesAsync(1, Request(Guid.NewGuid(), ProtoChatType.Regular, ids), default);
            (await action.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        }
        var secret = async () => await storage.GetReadStatesAsync(1, Request(Guid.NewGuid(), ProtoChatType.Secret, 1), default);
        (await secret.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        var invalidId = Request(Guid.NewGuid(), ProtoChatType.Regular, 1); invalidId.ChatId = "invalid";
        var invalid = async () => await storage.GetReadStatesAsync(1, invalidId, default);
        (await invalid.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
    }

    [Fact]
    public async Task ReadStateBatch_HonorsCancellation()
    {
        await using var context = Context();
        using var cancellation = new CancellationTokenSource(); cancellation.Cancel();
        var action = async () => await new MessageHistoryStorage(context).GetReadStatesAsync(1, Request(Guid.NewGuid(), ProtoChatType.Regular, 1), cancellation.Token);
        await action.Should().ThrowAsync<OperationCanceledException>();
    }

    internal static GetMessageReadStatesRequest Request(Guid id, ProtoChatType type, params long[] ids) => new() { ChatId = id.ToString(), ChatType = type, MessageIds = { ids } };
}
