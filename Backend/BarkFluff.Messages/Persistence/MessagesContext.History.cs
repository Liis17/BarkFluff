using BarkFluff.Messages.Domain;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.ChangeTracking;
using Microsoft.EntityFrameworkCore.Metadata;
using Microsoft.EntityFrameworkCore.Storage;

namespace BarkFluff.Messages.Persistence;

public partial class MessagesContext
{
    public override int SaveChanges(bool acceptAllChangesOnSuccess) =>
        SaveChangesAsync(acceptAllChangesOnSuccess).GetAwaiter().GetResult();

    public override async Task<int> SaveChangesAsync(bool acceptAllChangesOnSuccess, CancellationToken cancellationToken = default)
    {
        ChangeTracker.DetectChanges();
        var tracked = ChangeTracker.Entries().ToArray();
        var regular = tracked.Where(x => x.Entity is Message && IsHistoryChange(x)).Select(x => (Message)x.Entity).ToHashSet();
        var encrypted = tracked.Where(x => x.Entity is EncryptedMessage && IsHistoryChange(x)).Select(x => (EncryptedMessage)x.Entity).ToHashSet();
        // History owners all have single-column keys. Index once rather than scan the
        // entire tracked graph for every attachment during a whole-chat clear.
        var owners = tracked.Where(x => x.Entity is Message or MessageContent or MessageAttachment)
            .ToLookup(x => (x.Metadata, x.Property(x.Metadata.FindPrimaryKey()!.Properties.Single().Name).CurrentValue));
        // Content and both attachment levels are owned entities. Resolve their owner even when
        // ClearContent removed a collection, so deletion invalidates the original slot as well.
        foreach (var entry in tracked.Where(x => x.State is EntityState.Added or EntityState.Modified or EntityState.Deleted))
        {
            if (entry.Metadata.FindOwnership() is null || entry.Entity is Message or EncryptedMessage)
                continue;
            if (entry.Entity is MessageAttachment && entry.State == EntityState.Modified &&
                entry.Properties.Where(x => x.IsModified).All(x => x.Metadata.Name == nameof(MessageAttachment.PreviewUrl)))
                continue;
            if (entry.Entity is ForwardedMessageAttachment && entry.State == EntityState.Modified &&
                entry.Properties.Where(x => x.IsModified).All(x => x.Metadata.Name == nameof(ForwardedMessageAttachment.PreviewUrl)))
                continue;
            var owner = FindTrackedMessageOwner(entry, owners);
            if (owner is not null) regular.Add(owner);
        }

        if (regular.Count == 0 && encrypted.Count == 0)
            return await base.SaveChangesAsync(acceptAllChangesOnSuccess, cancellationToken);
        if (regular.Any(x => Entry(x).State == EntityState.Deleted) || encrypted.Any(x => Entry(x).State == EntityState.Deleted))
            throw new InvalidOperationException("Stored history slots must be tombstoned, not physically deleted.");

        var checkpoints = tracked.Select(x => new HistoryCheckpoint(
            x.Entity, x.State, x.CurrentValues.Clone(), x.OriginalValues.Clone(),
            x.Properties.Where(p => p.IsModified).Select(p => p.Metadata.Name).ToHashSet(),
            x.Properties.Where(p => p.IsTemporary).Select(p => p.Metadata.Name).ToHashSet())).ToArray();

        async Task<int> Save()
        {
            await using var transaction = Database.IsRelational() && Database.CurrentTransaction is null
                ? await Database.BeginTransactionAsync(cancellationToken) : null;
            var externalTransaction = transaction is null ? Database.CurrentTransaction : null;
            string? savepoint = null;
            if (externalTransaction is not null)
            {
                if (!externalTransaction.SupportsSavepoints)
                    throw new NotSupportedException("History writes require savepoint support inside an external transaction.");
                savepoint = "MessageHistory_" + Guid.NewGuid().ToString("N");
                // EF's own SaveChanges savepoint starts after our raw metadata SQL.
                // Enclose allocation, invalidation and the entire owned graph together.
                await externalTransaction.CreateSavepointAsync(savepoint, cancellationToken);
            }
            int result;
            try
            {
                var scopes = regular.Select(x => (x.ChatId, Type: ChatType.Regular))
                    .Concat(encrypted.Select(x => (x.ChatId, Type: ChatType.Private)))
                    .Distinct().OrderBy(x => x.ChatId).ThenBy(x => x.Type);
                foreach (var scope in scopes)
                {
                    var state = await LockHistoryStateAsync(scope.ChatId, scope.Type, cancellationToken);
                    state.Revision++;
                    var sequences = new List<long>();
                    foreach (var message in regular.Where(x => x.ChatId == scope.ChatId && scope.Type == ChatType.Regular))
                    {
                        if (Entry(message).State == EntityState.Added) message.ServerSequence = ++state.LastSequence;
                        else EnsureImmutableSequence(Entry(message));
                        message.HistoryRevision = state.Revision;
                        sequences.Add(message.ServerSequence);
                    }
                    foreach (var message in encrypted.Where(x => x.ChatId == scope.ChatId && scope.Type == ChatType.Private))
                    {
                        if (Entry(message).State == EntityState.Added) message.ServerSequence = ++state.LastSequence;
                        else EnsureImmutableSequence(Entry(message));
                        message.HistoryRevision = state.Revision;
                        sequences.Add(message.ServerSequence);
                    }
                    if (scope.Type == ChatType.Regular)
                        sequences.AddRange(await ClearQuotesOfDeletedOriginalsAsync(
                            scope.ChatId, regular.Where(x => x.ChatId == scope.ChatId).ToArray(), state.Revision, cancellationToken));
                    await StoreHistoryStateAsync(state, cancellationToken);
                    var chunks = sequences.Select(x => (x - 1) / 50 + 1).Distinct().ToArray();
                    var invalid = MessageChunkHashes.Where(x => x.ChatId == scope.ChatId && x.ChatType == scope.Type && chunks.Contains(x.ChunkId));
                    if (Database.IsRelational()) await invalid.ExecuteDeleteAsync(cancellationToken);
                    else MessageChunkHashes.RemoveRange(await invalid.ToListAsync(cancellationToken));
                }
                result = await base.SaveChangesAsync(false, cancellationToken);
                if (transaction is not null)
                    await transaction.CommitAsync(cancellationToken);
                else if (savepoint is not null)
                    await externalTransaction!.ReleaseSavepointAsync(savepoint, cancellationToken);
            }
            catch
            {
                // Execution strategies may replay after rollback. Restore pending entities and
                // generated keys as well as sequence values; never reuse an uncommitted allocation.
                try
                {
                    if (transaction is not null) await transaction.RollbackAsync(CancellationToken.None);
                    else if (savepoint is not null)
                    {
                        await externalTransaction!.RollbackToSavepointAsync(savepoint, CancellationToken.None);
                        await externalTransaction.ReleaseSavepointAsync(savepoint, CancellationToken.None);
                    }
                }
                finally
                {
                    // Restore even if a broken connection prevents rollback; an outer
                    // execution strategy may then retry its whole transaction.
                    foreach (var entry in ChangeTracker.Entries().ToArray())
                        if (!checkpoints.Any(x => ReferenceEquals(x.Entity, entry.Entity))) entry.State = EntityState.Detached;
                    foreach (var checkpoint in checkpoints)
                    {
                        var entry = Entry(checkpoint.Entity);
                        entry.State = checkpoint.State;
                        entry.CurrentValues.SetValues(checkpoint.Current);
                        entry.OriginalValues.SetValues(checkpoint.Original);
                        foreach (var property in entry.Properties)
                            property.IsTemporary = checkpoint.Temporary.Contains(property.Metadata.Name);
                        if (checkpoint.State == EntityState.Modified)
                            foreach (var property in entry.Properties) property.IsModified = checkpoint.Modified.Contains(property.Metadata.Name);
                        // Restoring values of an untouched reply whose quote was erased marks it modified again.
                        else if (checkpoint.State == EntityState.Unchanged) entry.State = EntityState.Unchanged;
                    }
                }
                throw;
            }
            if (acceptAllChangesOnSuccess) ChangeTracker.AcceptAllChanges();
            return result;
        }

        return Database.IsRelational() && Database.CurrentTransaction is null
            ? await Database.CreateExecutionStrategy().ExecuteAsync(Save) : await Save();
    }

    // Runs under the chat's history lock, which every content writer takes first: a quote can neither
    // outlive its deleted original nor be committed after that deletion. Returns the erased slots.
    private async Task<List<long>> ClearQuotesOfDeletedOriginalsAsync(
        Guid chatId, Message[] changed, long revision, CancellationToken cancellationToken)
    {
        var stored = changed.Where(x => Entry(x).State != EntityState.Added).ToArray();
        var deletedIds = stored.Where(x => x.IsDeleted).Select(x => x.Id).ToArray();

        var quoted = changed.Where(x => x.ReplyQuoteText is not null).ToArray();
        if (quoted.Length > 0)
        {
            var originalIds = quoted.Where(x => x.ReplyToMessageId.HasValue).Select(x => x.ReplyToMessageId!.Value).Distinct().ToArray();
            var available = await Messages.AsNoTracking()
                .Where(x => x.ChatId == chatId && originalIds.Contains(x.Id) && !x.IsDeleted)
                .Select(x => x.Id).ToListAsync(cancellationToken);
            foreach (var message in quoted)
                if (message.IsDeleted || message.ReplyToMessageId is not { } originalId ||
                    !available.Contains(originalId) || deletedIds.Contains(originalId))
                    message.ClearReplyQuote();
        }

        if (deletedIds.Length == 0) return [];
        // Replies saved together with the deletion are handled above: raising their revision here
        // would make EF's own update fail the concurrency check.
        var storedIds = stored.Select(x => x.Id).ToHashSet();
        var replies = (await Messages.AsNoTracking()
                .Where(x => x.ChatId == chatId && x.ReplyQuoteText != null &&
                    x.ReplyToMessageId != null && deletedIds.Contains(x.ReplyToMessageId.Value))
                .Select(x => new { x.Id, x.ServerSequence }).ToListAsync(cancellationToken))
            .Where(x => !storedIds.Contains(x.Id)).ToArray();
        if (replies.Length == 0) return [];

        var replyIds = replies.Select(x => x.Id).ToArray();
        if (!Database.IsRelational())
        {
            foreach (var reply in await Messages.Where(x => replyIds.Contains(x.Id)).ToListAsync(cancellationToken))
            {
                reply.ClearReplyQuote();
                reply.HistoryRevision = revision;
            }
            return replies.Select(x => x.ServerSequence).ToList();
        }

        if (Database.IsNpgsql())
        {
            // Read receipts lock message rows by ascending Id. Take originals and replies in the same
            // order at once; otherwise EF would lock the original after its replies and deadlock.
            var lockedIds = storedIds.Concat(replyIds).ToArray();
            await Database.ExecuteSqlInterpolatedAsync(
                $"""SELECT "Id" FROM "Messages" WHERE "Id" = ANY({lockedIds}) ORDER BY "Id" FOR UPDATE""", cancellationToken);
        }
        await Messages.Where(x => replyIds.Contains(x.Id)).ExecuteUpdateAsync(update => update
            .SetProperty(x => x.ReplyQuoteText, (string?)null)
            .SetProperty(x => x.ReplyQuoteOffset, (int?)null)
            .SetProperty(x => x.HistoryRevision, revision), cancellationToken);
        foreach (var entry in ChangeTracker.Entries<Message>().Where(x => replyIds.Contains(x.Entity.Id)).ToArray())
        {
            Sync(entry.Property(x => x.ReplyQuoteText), null);
            Sync(entry.Property(x => x.ReplyQuoteOffset), null);
            Sync(entry.Property(x => x.HistoryRevision), revision);
        }
        return replies.Select(x => x.ServerSequence).ToList();

        static void Sync<T>(PropertyEntry<Message, T> property, T value)
        {
            property.CurrentValue = value;
            property.OriginalValue = value;
            property.IsModified = false;
        }
    }

    private static bool IsHistoryChange(EntityEntry entry) =>
        entry.State is EntityState.Added or EntityState.Deleted ||
        (entry.State == EntityState.Modified && entry.Properties.Any(x => x.IsModified &&
            x.Metadata.Name is not (nameof(Message.ReadBy) or nameof(Message.LastChangeAt))));

    private static Message? FindTrackedMessageOwner(EntityEntry entry, ILookup<(IEntityType, object?), EntityEntry> owners)
    {
        while (entry.Metadata.FindOwnership() is { } ownership)
        {
            var key = entry.Property(ownership.Properties.Single().Name).CurrentValue;
            var principal = owners[(ownership.PrincipalEntityType, key)].FirstOrDefault();
            if (principal is null) throw new InvalidOperationException("History content must be saved with its tracked message owner.");
            entry = principal;
        }
        return entry.Entity as Message;
    }

    private static void EnsureImmutableSequence(EntityEntry entry)
    {
        if (entry.Property(nameof(Message.ServerSequence)).IsModified || entry.Property(nameof(Message.ChatId)).IsModified)
            throw new InvalidOperationException("History membership is immutable.");
    }

    internal async Task<MessageHistoryState> LockHistoryStateAsync(Guid chatId, ChatType type, CancellationToken cancellationToken)
    {
        if (!Database.IsRelational())
        {
            var existing = await MessageHistoryStates.FindAsync([chatId, type], cancellationToken);
            if (existing is not null) return existing;
            var added = new MessageHistoryState { ChatId = chatId, ChatType = type };
            MessageHistoryStates.Add(added);
            return added;
        }
        var scopeId = Guid.NewGuid();
        await Database.ExecuteSqlInterpolatedAsync($"""
            INSERT INTO "MessageHistoryStates" ("ChatId", "ChatType", "ScopeId", "LastSequence", "Revision")
            VALUES ({chatId}, {(int)type}, {scopeId}, 0, 0) ON CONFLICT ("ChatId", "ChatType") DO NOTHING
            """, cancellationToken);
        var query = Database.IsNpgsql()
            ? MessageHistoryStates.FromSqlInterpolated($"""SELECT * FROM "MessageHistoryStates" WHERE "ChatId" = {chatId} AND "ChatType" = {(int)type} FOR UPDATE""")
            : MessageHistoryStates.Where(x => x.ChatId == chatId && x.ChatType == type);
        return await query.AsNoTracking().SingleAsync(cancellationToken);
    }

    internal Task StoreHistoryStateAsync(MessageHistoryState state, CancellationToken cancellationToken) =>
        Database.IsRelational() ? Database.ExecuteSqlInterpolatedAsync($"""
            UPDATE "MessageHistoryStates" SET "LastSequence" = {state.LastSequence}, "Revision" = {state.Revision}
            WHERE "ChatId" = {state.ChatId} AND "ChatType" = {(int)state.ChatType}
            """, cancellationToken) : Task.CompletedTask;

    private sealed record HistoryCheckpoint(object Entity, EntityState State, PropertyValues Current, PropertyValues Original, HashSet<string> Modified, HashSet<string> Temporary);
}
