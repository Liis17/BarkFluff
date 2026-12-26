using System.Security.Cryptography;
using System.Text;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Mapping;
using BarkFluff.Proto.Messages;
using Google.Protobuf;
using Google.Protobuf.WellKnownTypes;
using Grpc.Core;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Storage;
using ProtoChatType = BarkFluff.Proto.Shared.ChatType;
using ProtoMessage = BarkFluff.Proto.Shared.Message;
using ProtoEncryptedMessage = BarkFluff.Proto.Shared.EncryptedMessage;

namespace BarkFluff.Messages.Persistence.Services;

public class MessageHistoryStorage(MessagesContext context)
{
    public const int ChunkSize = 50;
    public const int BufferSize = 20;
    private const int MaxPartBytes = 256 * 1024;
    private const int MaxMessageBytes = 3 * 1024 * 1024;
    private const int MaxReadStateResponseBytes = 3 * 1024 * 1024;

    public static long FormedChunks(long lastSequence) => Math.Max(0, (lastSequence - BufferSize) / ChunkSize);

    public static void Validate(SyncMessageHistoryRequest request)
    {
        if (request.Chats.Count is < 1 or > 100 || request.MaxChunksPerChat is < 0 or > 4)
            throw Invalid("History accepts 1..100 chats and at most 4 chunks per page");
        var scopes = new HashSet<(Guid, ProtoChatType)>();
        foreach (var cursor in request.Chats)
        {
            var id = ValidateScope(cursor.ChatId, cursor.ChatType, cursor.ScopeId);
            if (!scopes.Add((id, cursor.ChatType)) || cursor.LastChunkId < 0 || cursor.ExpectedRevision < 0 ||
                !ValidHash(cursor.LastChunkHash) || (!cursor.HasCache && (cursor.LastChunkId != 0 || cursor.LastChunkHash.Length != 0)))
                throw Invalid("Invalid history cursor");
        }
    }

    public Task<List<MessageHistoryFrame>> ReadPageAsync(long userId, MessageHistoryCursor cursor, int maxChunks, CancellationToken cancellationToken) =>
        InSnapshotAsync(async () =>
        {
            var chatId = ValidateScope(cursor.ChatId, cursor.ChatType, cursor.ScopeId);
            var type = (ChatType)cursor.ChatType;
            if (!await HasAccessAsync(userId, chatId, type, cancellationToken)) return [Unavailable(cursor.ChatId, cursor.ChatType)];
            var state = await context.LockHistoryStateAsync(chatId, type, cancellationToken);
            if (!context.Database.IsRelational()) await context.SaveChangesAsync(cancellationToken);
            var header = Header(state);
            if (cursor.ScopeId.Length > 0 && Guid.Parse(cursor.ScopeId) != state.ScopeId)
                return [Finish(header, MessageHistoryResult.ResetRequired)];
            if (cursor.ExpectedRevision > 0 && cursor.ExpectedRevision != state.Revision)
                return [Finish(header, MessageHistoryResult.RevisionChanged)];
            if (cursor.LastChunkId > header.LastFormedChunkId)
                return [Finish(header, MessageHistoryResult.ResetRequired)];

            var frames = new List<MessageHistoryFrame>();
            if (cursor.HasCache && cursor.LastChunkId > 0)
                frames.AddRange(await ChunkAsync(state, cursor.LastChunkId, cursor.LastChunkHash, cancellationToken));
            var first = cursor.HasCache ? cursor.LastChunkId + 1 : Math.Max(1, header.LastFormedChunkId);
            var last = Math.Min(header.LastFormedChunkId, first + Math.Clamp(maxChunks, 1, 4) - 1);
            for (var id = first; id <= last; id++)
                frames.AddRange(await ChunkAsync(state, id, "", cancellationToken));
            var next = last < header.LastFormedChunkId ? last + 1 : 0;
            if (next == 0)
                frames.AddRange(await ChunkAsync(state, 0, "", cancellationToken));
            var end = Header(state);
            end.NextChunkId = next;
            end.Complete = true;
            frames.Add(end);
            return frames;
        }, cancellationToken);

    public Task<List<MessageHistoryFrame>> ValidateChunkAsync(long userId, ValidateMessageChunkRequest request, CancellationToken cancellationToken)
    {
        var id = ValidateScope(request.ChatId, request.ChatType, request.ScopeId);
        if (request.ChunkId <= 0 || !ValidHash(request.KnownHash)) throw Invalid("Invalid formed chunk");
        return InSnapshotAsync(async () =>
        {
            var type = (ChatType)request.ChatType;
            if (!await HasAccessAsync(userId, id, type, cancellationToken)) return [Unavailable(request.ChatId, request.ChatType)];
            var state = await context.LockHistoryStateAsync(id, type, cancellationToken);
            if (!context.Database.IsRelational()) await context.SaveChangesAsync(cancellationToken);
            var header = Header(state);
            if (request.ScopeId.Length > 0 && Guid.Parse(request.ScopeId) != state.ScopeId)
                return [Finish(header, MessageHistoryResult.ResetRequired)];
            if (request.ChunkId > header.LastFormedChunkId) return [Finish(header, MessageHistoryResult.NotFormed)];
            var frames = await ChunkAsync(state, request.ChunkId, request.KnownHash, cancellationToken);
            frames.Add(Finish(header, MessageHistoryResult.Snapshot));
            return frames;
        }, cancellationToken);
    }

    // Polling persisted state also covers the sync/subscribe gap and changes whose
    // RabbitMQ notification was lost. It does not create an old-history change log.
    public async Task<List<MessageHistoryFrame>> GetRevisionsAsync(long userId, IReadOnlyCollection<MessageHistoryCursor> cursors, CancellationToken cancellationToken)
    {
        var ids = cursors.Select(x => Guid.Parse(x.ChatId)).Distinct().ToArray();
        // One bounded query per connection tick, including membership/visibility checks.
        var visible = await (from chat in new ChatsStorage(context).GetUserVisibleMemberChats(userId)
            where ids.Contains(chat.Id) && (chat.Type == ChatType.Regular || chat.Type == ChatType.Private) &&
                (!chat.IsFederated || chat.FederatedStatus == FederatedStatus.Active) &&
                (chat.Type != ChatType.Private || chat.PrivateInviteState == PrivateChatInviteState.Accepted)
            join state in context.MessageHistoryStates.AsNoTracking()
                on new { ChatId = chat.Id, ChatType = chat.Type } equals new { state.ChatId, state.ChatType } into states
            from state in states.DefaultIfEmpty()
            select new { chat.Id, chat.Type, State = state }).ToListAsync(cancellationToken);
        return cursors.Select(cursor =>
        {
            var chat = visible.SingleOrDefault(x => x.Id == Guid.Parse(cursor.ChatId) && x.Type == (ChatType)cursor.ChatType);
            return chat is null ? Unavailable(cursor.ChatId, cursor.ChatType) : chat.State is null
                ? new MessageHistoryFrame { ChatId = cursor.ChatId, ChatType = cursor.ChatType, Result = MessageHistoryResult.Snapshot }
                : Header(chat.State);
        }).ToList();
    }

    public async Task<GetMessageReadStatesResponse> GetReadStatesAsync(long userId, GetMessageReadStatesRequest request, CancellationToken cancellationToken)
    {
        var chatId = ValidateScope(request.ChatId, request.ChatType, "");
        if (request.MessageIds.Count is < 1 or > 100 || request.MessageIds.Any(id => id <= 0))
            throw Invalid("Read states accept 1..100 positive message IDs");
        var type = (ChatType)request.ChatType;
        var response = new GetMessageReadStatesResponse { ChatId = chatId.ToString(), ChatType = request.ChatType, Result = MessageHistoryResult.Snapshot };
        var access = await AccessibleChat(userId, chatId, type)
            .Select(chat => new
            {
                HiddenAt = type == ChatType.Regular
                    ? chat.Members!.Where(member => member.UserId == userId).Select(member => member.HiddenAt).FirstOrDefault()
                    : null
            }).SingleOrDefaultAsync(cancellationToken);
        if (access is null)
        {
            response.Result = MessageHistoryResult.Unavailable;
            return response;
        }
        var ids = request.MessageIds.Distinct().ToArray();
        if (type == ChatType.Regular)
        {
            if (access.HiddenAt is { } hiddenAt)
                response.HiddenAt = Timestamp.FromDateTime(DateTime.SpecifyKind(hiddenAt, DateTimeKind.Utc));
            // A new message can reopen a hidden chat. Keep receipts for the whole window
            // and let the caller apply its own cutoff to cached notifications.
            var messages = await context.Messages.AsNoTracking()
                .Where(message => message.ChatId == chatId && !message.IsDeleted && ids.Contains(message.Id))
                .OrderBy(message => message.Id)
                .Select(message => new { message.Id, message.ReadBy, message.FederatedId, message.SentAt, message.HistoryRevision, message.IsEdited })
                .ToListAsync(cancellationToken);
            var federated = messages.Any(message => message.FederatedId.HasValue)
                ? await new FederatedReadStatesStorage(context).GetForChatAsync(chatId, cancellationToken) : [];
            foreach (var message in messages)
                response.ReadStates.Add(new MessageReadState
                {
                    MessageId = message.Id,
                    HistoryRevision = message.HistoryRevision,
                    IsEdited = message.IsEdited,
                    ReadBy = { message.ReadBy },
                    FederatedReadBy = { FederatedReadStatesStorage.ResolveReaders(message.FederatedId, message.SentAt, federated).Select(id => id.ToString()) },
                });
        }
        else
        {
            var messageIds = await context.EncryptedMessages.AsNoTracking()
                .Where(message => message.ChatId == chatId && !message.IsDeleted && ids.Contains(message.Id))
                .OrderBy(message => message.Id).Select(message => message.Id).ToListAsync(cancellationToken);
            var readStates = await context.PrivateChatReadStates.AsNoTracking().Where(state => state.ChatId == chatId).ToListAsync(cancellationToken);
            foreach (var id in messageIds)
                response.ReadStates.Add(new MessageReadState
                {
                    MessageId = id,
                    // Existing Private receipt semantics use message-ID watermarks.
                    ReadBy = { readStates.Where(state => id <= state.LastReadMessageId).Select(state => state.UserId) },
                });
        }
        if (response.CalculateSize() > MaxReadStateResponseBytes)
            throw new RpcException(new Status(StatusCode.ResourceExhausted, "Read-state batch exceeds response limit"));
        return response;
    }

    private Task<bool> HasAccessAsync(long userId, Guid chatId, ChatType type, CancellationToken cancellationToken) =>
        AccessibleChat(userId, chatId, type).AnyAsync(cancellationToken);

    private IQueryable<Domain.Chat> AccessibleChat(long userId, Guid chatId, ChatType type) =>
        new ChatsStorage(context).GetUserVisibleMemberChats(userId).Where(x => x.Id == chatId && x.Type == type &&
            (!x.IsFederated || x.FederatedStatus == FederatedStatus.Active) &&
            (type != ChatType.Private || x.PrivateInviteState == PrivateChatInviteState.Accepted));

    private async Task<List<MessageHistoryFrame>> ChunkAsync(MessageHistoryState state, long chunkId, string knownHash, CancellationToken cancellationToken)
    {
        var first = chunkId == 0 ? FormedChunks(state.LastSequence) * ChunkSize + 1 : (chunkId - 1) * ChunkSize + 1;
        var last = chunkId == 0 ? state.LastSequence : chunkId * ChunkSize;
        var cached = chunkId == 0 ? null : await context.MessageChunkHashes.AsNoTracking().SingleOrDefaultAsync(
            x => x.ChatId == state.ChatId && x.ChatType == state.ChatType && x.ChunkId == chunkId, cancellationToken);
        if (cached is not null && cached.Hash == knownHash)
        {
            var unchanged = Header(state);
            unchanged.Result = MessageHistoryResult.Unchanged;
            unchanged.Chunk = new MessageHistoryChunkPart { ChunkId = chunkId, FirstSequence = first, LastSequence = last, Hash = cached.Hash, LastPart = true };
            return [unchanged];
        }
        var regular = new List<ProtoMessage>();
        var encrypted = new List<ProtoEncryptedMessage>();
        if (state.ChatType == ChatType.Regular)
        {
            var messages = await context.Messages.AsNoTracking().AsSplitQuery()
                .Include(x => x.Content!.Attachments!).ThenInclude(x => x.ForwardedAttachments)
                .Where(x => x.ChatId == state.ChatId && x.ServerSequence >= first && x.ServerSequence <= last)
                .OrderBy(x => x.ServerSequence).ToListAsync(cancellationToken);
            regular.AddRange(messages.Select(CanonicalMessage));
        }
        else
        {
            var messages = await context.EncryptedMessages.AsNoTracking()
                .Where(x => x.ChatId == state.ChatId && x.ServerSequence >= first && x.ServerSequence <= last)
                .OrderBy(x => x.ServerSequence).ToListAsync(cancellationToken);
            encrypted.AddRange(messages.Select(x =>
            {
                var message = x.ToGrpc();
                if (x.IsDeleted) { message.Ciphertext = ByteString.Empty; message.Nonce = ByteString.Empty; message.AssociatedData = ByteString.Empty; }
                return message;
            }));
        }
        var actualCount = regular.Count + encrypted.Count;
        if (actualCount != Math.Max(0, last - first + 1))
            throw new RpcException(new Status(StatusCode.DataLoss, "Stored history contains missing sequence slots"));
        var hash = cached?.Hash ?? Hash(state, chunkId, first, last, regular, encrypted);
        if (chunkId > 0 && cached is null)
        {
            if (context.Database.IsRelational())
                await context.Database.ExecuteSqlInterpolatedAsync($"""
                    INSERT INTO "MessageChunkHashes" ("ChatId", "ChatType", "ChunkId", "Hash")
                    VALUES ({state.ChatId}, {(int)state.ChatType}, {chunkId}, {hash})
                    ON CONFLICT ("ChatId", "ChatType", "ChunkId") DO NOTHING
                    """, cancellationToken);
            else
            {
                context.MessageChunkHashes.Add(new MessageChunkHash { ChatId = state.ChatId, ChatType = state.ChatType, ChunkId = chunkId, Hash = hash });
                await context.SaveChangesAsync(cancellationToken);
            }
        }
        if (hash == knownHash)
        {
            var frame = Header(state);
            frame.Result = MessageHistoryResult.Unchanged;
            frame.Chunk = new MessageHistoryChunkPart { ChunkId = chunkId, FirstSequence = first, LastSequence = last, Hash = hash, LastPart = true };
            return [frame];
        }
        var frames = new List<MessageHistoryFrame>();
        MessageHistoryFrame NewPart()
        {
            var frame = Header(state);
            frame.Chunk = new MessageHistoryChunkPart { ChunkId = chunkId, FirstSequence = first, LastSequence = last, Hash = hash, PartIndex = frames.Count };
            frames.Add(frame);
            return frame;
        }
        var part = NewPart();
        foreach (var message in regular.Cast<IMessage>().Concat(encrypted))
        {
            cancellationToken.ThrowIfCancellationRequested();
            if (message.CalculateSize() > MaxMessageBytes) throw new RpcException(new Status(StatusCode.ResourceExhausted, "History message exceeds frame limit"));
            if ((part.Chunk.Messages.Count + part.Chunk.PrivateMessages.Count) > 0 && part.CalculateSize() + message.CalculateSize() > MaxPartBytes) part = NewPart();
            if (message is ProtoMessage regularMessage) part.Chunk.Messages.Add(regularMessage);
            else part.Chunk.PrivateMessages.Add((ProtoEncryptedMessage)message);
        }
        part.Chunk.LastPart = true;
        return frames;
    }

    private static ProtoMessage CanonicalMessage(Message source)
    {
        var message = source.ToGrpc();
        message.ReadBy.Clear(); // Read state is supplied separately by existing APIs/Updates.
        message.FederatedReadBy.Clear();
        message.ReplyTo = null;
        if (source.IsDeleted) { message.Content = null; return message; }
        if (message.Content is null) return message;
        // Do not persist expiring URLs or embed resolved profiles/reply previews in chunks.
        var attachments = source.Content!.Attachments?.OrderBy(x => x.ForwardedOrder ?? 0).ThenBy(x => x.Id).ToArray() ?? [];
        message.Content.Attachments.Clear();
        foreach (var attachment in attachments)
        {
            var mapped = new MessageContent { Text = "", Attachments = [attachment] }.ToGrpc().Attachments[0];
            mapped.PreviewUrl = "";
            mapped.FileName = attachment.FileName ?? "";
            mapped.PreviewFileId = attachment.PreviewFileId ?? "";
            mapped.ImageWidth = attachment.ImageWidth ?? 0;
            mapped.ImageHeight = attachment.ImageHeight ?? 0;
            if (mapped.ForwardedMessage is { } forwarded)
            {
                var sorted = forwarded.Attachments.OrderBy(x => x.Id).ToArray();
                forwarded.Attachments.Clear();
                foreach (var nested in sorted) { nested.PreviewUrl = ""; forwarded.Attachments.Add(nested); }
            }
            message.Content.Attachments.Add(mapped);
        }
        return message;
    }

    private static string Hash(MessageHistoryState state, long chunkId, long first, long last, List<ProtoMessage> regular, List<ProtoEncryptedMessage> encrypted)
    {
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        hash.AppendData(Encoding.UTF8.GetBytes($"barkfluff-message-chunk-v1:{state.ScopeId:D}:{state.ChatId:D}:{(int)state.ChatType}:{chunkId}:{first}:{last}:"));
        foreach (var source in regular)
        {
            var message = source.Clone();
            message.HistoryRevision = 0;
            Append(message);
        }
        foreach (var source in encrypted)
        {
            var message = source.Clone();
            message.HistoryRevision = 0;
            Append(message);
        }
        return Convert.ToHexStringLower(hash.GetHashAndReset());
        void Append(IMessage message)
        {
            var bytes = message.ToByteArray();
            Span<byte> length = stackalloc byte[4];
            System.Buffers.Binary.BinaryPrimitives.WriteInt32LittleEndian(length, bytes.Length);
            hash.AppendData(length);
            hash.AppendData(bytes);
        }
    }

    private async Task<T> InSnapshotAsync<T>(Func<Task<T>> action, CancellationToken cancellationToken) =>
        await context.Database.CreateExecutionStrategy().ExecuteAsync(async () =>
        {
            // Every content writer takes the same state-row lock BEFORE writing. Keeping it
            // until all bounded reads/hash writes finish gives one consistent page even for split queries.
            await using var transaction = context.Database.IsRelational() ? await context.Database.BeginTransactionAsync(cancellationToken) : null;
            var result = await action();
            if (transaction is not null) await transaction.CommitAsync(cancellationToken);
            return result;
        });

    private static MessageHistoryFrame Header(MessageHistoryState state) => new()
    {
        ChatId = state.ChatId.ToString(), ChatType = (ProtoChatType)state.ChatType,
        ScopeId = state.ScopeId.ToString(), Revision = state.Revision, HighWaterSequence = state.LastSequence,
        LastFormedChunkId = FormedChunks(state.LastSequence), Result = MessageHistoryResult.Snapshot,
    };
    private static MessageHistoryFrame Finish(MessageHistoryFrame frame, MessageHistoryResult result) { frame.Result = result; frame.Complete = true; return frame; }
    private static MessageHistoryFrame Unavailable(string id, ProtoChatType type) => new() { ChatId = id, ChatType = type, Result = MessageHistoryResult.Unavailable, Complete = true };
    private static Guid ValidateScope(string chatId, ProtoChatType type, string scopeId)
    {
        if (!Guid.TryParse(chatId, out var id) || id == Guid.Empty || type is not (ProtoChatType.Regular or ProtoChatType.Private) ||
            (scopeId.Length > 0 && !Guid.TryParse(scopeId, out _))) throw Invalid("Invalid history scope");
        return id;
    }
    private static bool ValidHash(string hash) => hash.Length == 0 || (hash.Length == 64 && hash.All(x => x is >= '0' and <= '9' or >= 'a' and <= 'f'));
    private static RpcException Invalid(string message) => new(new Status(StatusCode.InvalidArgument, message));
}
