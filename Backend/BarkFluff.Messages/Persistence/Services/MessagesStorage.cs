using BarkFluff.Messages.Domain;
using BarkFluff.Messages.BackgroundServices;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.Tracing;
using BarkFluff.Messages.Persistence.Exceptions;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Shared.Queue.Messages;
using BarkFluff.Shared.Exceptions.Messages;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.ChangeTracking;
using Microsoft.EntityFrameworkCore.Storage;

using Npgsql;
using NpgsqlTypes;

using System.Text.Json;
using System.Diagnostics;

namespace BarkFluff.Messages.Persistence.Services;

public class MessagesStorage
{
    private const int ReliablePushCleanupBatchSize = 100;
    private const int ReliablePushCleanupBatchesPerRun = 10;
    private const int MaxReliablePushClaimResponseBytes = 3 * 1024 * 1024;
    private readonly MessagesContext _context;
    private readonly ChatsStorage _chatsStorage;
    private readonly MessageOutboxWakeSignal? _outboxWakeSignal;
    private readonly MetricsCollector? _metrics;

    public MessagesStorage(
        MessagesContext context,
        ChatsStorage chatsStorage,
        MessageOutboxWakeSignal? outboxWakeSignal = null,
        MetricsCollector? metrics = null)
    {
        _context = context;
        _chatsStorage = chatsStorage;
        _outboxWakeSignal = outboxWakeSignal;
        _metrics = metrics;
    }

    public async Task EnqueueReliableChatPushAsync(
        Guid eventId,
        Guid chatId,
        long messageId,
        byte[] messagePayload,
        DateTimeOffset localOriginAt,
        IReadOnlyCollection<long> audienceUserIds,
        int attachmentCount = 0,
        CancellationToken cancellationToken = default)
    {
        if (eventId == Guid.Empty || chatId == Guid.Empty || messageId <= 0 || messagePayload.Length == 0)
            throw new ArgumentException("Durable chat push metadata is invalid.");

        if (await _context.ReliableChatPushMessages.AnyAsync(message =>
                message.EventId == eventId || (message.ChatId == chatId && message.MessageId == messageId),
                cancellationToken))
            return;

        var now = DateTime.UtcNow;
        var recipients = audienceUserIds.Where(userId => userId > 0).Distinct().ToList();
        var entry = new ReliableChatPushMessage
        {
            EventId = eventId,
            ChatId = chatId,
            MessageId = messageId,
            MessagePayload = messagePayload,
            AttachmentCount = Math.Max(0, attachmentCount),
            LocalOriginAtUtc = localOriginAt.UtcDateTime,
            EnqueuedAtUtc = now,
            Recipients = recipients.Select(userId => new ReliableChatPushRecipient
            {
                UserId = userId,
                Status = ReliableChatPushRecipientStatus.Pending,
                NextAttemptAtUtc = now,
            }).ToList(),
        };

        _context.ReliableChatPushMessages.Add(entry);
        try
        {
            await _context.SaveChangesAsync(cancellationToken);
        }
        catch (DbUpdateException)
        {
            _context.ChangeTracker.Clear();
            if (await _context.ReliableChatPushMessages.AnyAsync(message =>
                    message.EventId == eventId || (message.ChatId == chatId && message.MessageId == messageId),
                    cancellationToken))
                return;
            throw;
        }
    }

    public async Task<(int ExpiredRecipients, int ReleasedPayloads, int DeletedKeys)> CleanupReliableChatPushAsync(
        DateTime utcNow,
        CancellationToken cancellationToken = default)
    {
        if (!_context.Database.IsRelational())
            return (0, 0, 0);

        var expiredBefore = utcNow.AddMinutes(-15);
        var keyRetentionBefore = utcNow.AddDays(-8);
        var expiredRecipients = 0;
        var releasedPayloads = 0;
        var deletedKeys = 0;

        for (var batch = 0; batch < ReliablePushCleanupBatchesPerRun; batch++)
        {
            var recipientIds = await _context.ReliableChatPushRecipients.AsNoTracking()
                .Where(recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending &&
                    recipient.Message.LocalOriginAtUtc <= expiredBefore)
                .OrderBy(recipient => recipient.Id)
                .Select(recipient => recipient.Id)
                .Take(ReliablePushCleanupBatchSize)
                .ToArrayAsync(cancellationToken);
            if (recipientIds.Length == 0)
                break;

            expiredRecipients += await _context.ReliableChatPushRecipients
                .Where(recipient => recipientIds.Contains(recipient.Id) &&
                    recipient.Status == ReliableChatPushRecipientStatus.Pending)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(recipient => recipient.Status, ReliableChatPushRecipientStatus.Expired)
                    .SetProperty(recipient => recipient.LeaseToken, (Guid?)null)
                    .SetProperty(recipient => recipient.LeaseUntilUtc, (DateTime?)null), cancellationToken);
        }

        for (var batch = 0; batch < ReliablePushCleanupBatchesPerRun; batch++)
        {
            var eventIds = await _context.ReliableChatPushMessages.AsNoTracking()
                .Where(message => message.PayloadRetained &&
                    (message.LocalOriginAtUtc <= expiredBefore ||
                     !message.Recipients.Any(recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending)))
                .OrderBy(message => message.EnqueuedAtUtc)
                .Select(message => message.EventId)
                .Take(ReliablePushCleanupBatchSize)
                .ToArrayAsync(cancellationToken);
            if (eventIds.Length == 0)
                break;

            releasedPayloads += await _context.ReliableChatPushMessages
                .Where(message => eventIds.Contains(message.EventId) && message.PayloadRetained)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(message => message.MessagePayload, Array.Empty<byte>())
                    .SetProperty(message => message.PayloadRetained, false), cancellationToken);
        }

        for (var batch = 0; batch < ReliablePushCleanupBatchesPerRun; batch++)
        {
            var eventIds = await _context.ReliableChatPushMessages.AsNoTracking()
                .Where(message => message.LocalOriginAtUtc < keyRetentionBefore &&
                    !message.Recipients.Any(recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending))
                .OrderBy(message => message.LocalOriginAtUtc)
                .Select(message => message.EventId)
                .Take(ReliablePushCleanupBatchSize)
                .ToArrayAsync(cancellationToken);
            if (eventIds.Length == 0)
                break;

            deletedKeys += await _context.ReliableChatPushMessages
                .Where(message => eventIds.Contains(message.EventId) &&
                    message.LocalOriginAtUtc < keyRetentionBefore &&
                    !message.Recipients.Any(recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending))
                .ExecuteDeleteAsync(cancellationToken);
        }

        _metrics?.Add("reliable_chat_push_expired_recipients", expiredRecipients);
        _metrics?.Add("reliable_chat_push_payload_snapshots_released", releasedPayloads);
        _metrics?.Add("reliable_chat_push_dedupe_keys_deleted", deletedKeys);
        return (expiredRecipients, releasedPayloads, deletedKeys);
    }

    public async Task<IReadOnlyList<ReliableChatPushClaimedJob>> ClaimReliableChatPushAsync(
        int maxRecipients,
        CancellationToken cancellationToken = default)
    {
        var limit = Math.Clamp(maxRecipients, 1, 1000);
        var now = DateTime.UtcNow;
        var initialDelayElapsedAt = now.AddSeconds(-5);
        var expiresBefore = now.AddMinutes(-15);
        var leaseUntil = now.AddMinutes(2);
        var strategy = _context.Database.CreateExecutionStrategy();

        ReliablePushClaimAttempt claimResult;
        while (true)
        {
            var currentLimit = limit;
            claimResult = await strategy.ExecuteAsync(async () =>
            {
                await using var transaction = await _context.Database.BeginTransactionAsync(cancellationToken);
                var expiredCount = await _context.ReliableChatPushRecipients
                    .Where(recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending &&
                        recipient.Message.LocalOriginAtUtc <= expiresBefore)
                    .ExecuteUpdateAsync(update => update
                        .SetProperty(recipient => recipient.Status, ReliableChatPushRecipientStatus.Expired)
                        .SetProperty(recipient => recipient.LeaseToken, (Guid?)null)
                        .SetProperty(recipient => recipient.LeaseUntilUtc, (DateTime?)null), cancellationToken);

                var claimed = await _context.ReliableChatPushRecipients
                .FromSqlInterpolated($"""
                    WITH candidates AS (
                        SELECT recipient."Id"
                        FROM "ReliableChatPushRecipients" AS recipient
                        JOIN "ReliableChatPushMessages" AS push ON push."EventId" = recipient."EventId"
                        JOIN "Messages" AS message ON message."Id" = push."MessageId" AND message."ChatId" = push."ChatId"
                        WHERE recipient."Status" = 0
                          AND recipient."NextAttemptAtUtc" <= {now}
                          AND (recipient."LeaseUntilUtc" IS NULL OR recipient."LeaseUntilUtc" <= {now})
                          AND push."LocalOriginAtUtc" <= {initialDelayElapsedAt}
                          AND push."LocalOriginAtUtc" > {expiresBefore}
                          AND push."PayloadRetained" = TRUE
                          AND message."IsDeleted" = FALSE
                          AND (message."SenderId" IS NULL OR message."SenderId" <> recipient."UserId")
                          AND recipient."UserId" <> ALL(message."ReadBy")
                          AND (message."Type" = 2 OR EXISTS (
                              SELECT 1 FROM "ChatMembers" AS member
                              WHERE member."ChatId" = push."ChatId" AND member."UserId" = recipient."UserId"
                          ))
                        ORDER BY recipient."NextAttemptAtUtc", push."LocalOriginAtUtc", recipient."Id"
                        LIMIT {currentLimit}
                        FOR UPDATE OF recipient SKIP LOCKED
                    )
                    UPDATE "ReliableChatPushRecipients" AS recipient
                    SET "LeaseToken" = gen_random_uuid(),
                        "LeaseUntilUtc" = {leaseUntil},
                        "Attempts" = recipient."Attempts" + 1
                    FROM candidates
                    WHERE recipient."Id" = candidates."Id"
                    RETURNING recipient.*
                    """)
                .AsNoTracking()
                    .ToListAsync(cancellationToken);

                if (claimed.Count == 0)
                {
                    await transaction.CommitAsync(cancellationToken);
                    return new ReliablePushClaimAttempt([], expiredCount, 0, false);
                }

            var eventIds = claimed.Select(recipient => recipient.EventId).Distinct().ToArray();
            var recipientIds = claimed.Select(recipient => recipient.Id).ToArray();
            var messages = await _context.ReliableChatPushMessages.AsNoTracking()
                .Where(message => eventIds.Contains(message.EventId))
                .ToDictionaryAsync(message => message.EventId, cancellationToken);
            var deviceStates = await _context.ReliableChatPushDevices.AsNoTracking()
                .Where(device => recipientIds.Contains(device.RecipientId))
                .ToListAsync(cancellationToken);
            var devicesByRecipient = deviceStates
                .GroupBy(device => device.RecipientId)
                .ToDictionary(group => group.Key, group => group.ToList());

            var jobs = claimed.GroupBy(recipient => recipient.EventId).Select(group =>
            {
                var message = messages[group.Key];
                var recipients = group.Select(recipient => new ReliableChatPushClaimedRecipient(
                    recipient.UserId,
                    recipient.LeaseToken!.Value,
                    recipient.LeaseUntilUtc!.Value,
                    devicesByRecipient.TryGetValue(recipient.Id, out var devices)
                        ? devices.Select(device => new ReliableChatPushClaimedDevice(
                            device.DeviceId,
                            device.TokenFingerprint,
                            (int)device.Status,
                            device.Attempts,
                            device.NextAttemptAtUtc)).ToList()
                        : []))
                    .ToList();
                return new ReliableChatPushClaimedJob(
                    message.EventId,
                    message.ChatId,
                    message.MessageId,
                    message.MessagePayload,
                    message.AttachmentCount,
                    message.LocalOriginAtUtc,
                    message.LocalOriginAtUtc.AddMinutes(15),
                    recipients);
            }).ToList();

                if (ReliableChatPushClaimMapper.ToResponse(jobs).CalculateSize() > MaxReliablePushClaimResponseBytes)
                {
                    if (currentLimit > 1)
                    {
                        await transaction.RollbackAsync(cancellationToken);
                        return new ReliablePushClaimAttempt([], 0, 0, true);
                    }

                    var claimedIds = claimed.Select(recipient => recipient.Id).ToArray();
                    var oversizedCount = await _context.ReliableChatPushRecipients
                        .Where(recipient => claimedIds.Contains(recipient.Id) &&
                            recipient.Status == ReliableChatPushRecipientStatus.Pending)
                        .ExecuteUpdateAsync(update => update
                            .SetProperty(recipient => recipient.Status, ReliableChatPushRecipientStatus.Expired)
                            .SetProperty(recipient => recipient.LeaseToken, (Guid?)null)
                            .SetProperty(recipient => recipient.LeaseUntilUtc, (DateTime?)null)
                            .SetProperty(recipient => recipient.LastErrorCode, "grpc_claim_too_large"), cancellationToken);
                    await transaction.CommitAsync(cancellationToken);
                    return new ReliablePushClaimAttempt([], expiredCount + oversizedCount, oversizedCount, false);
                }

                await transaction.CommitAsync(cancellationToken);
                return new ReliablePushClaimAttempt(jobs, expiredCount, 0, false);
            });

            if (!claimResult.NeedsSmallerBatch)
                break;
            limit = Math.Max(1, limit / 2);
        }

        if (_metrics is not null)
        {
            _metrics.Add("reliable_chat_push_expired_recipients", claimResult.ExpiredCount);
            _metrics.Add("reliable_chat_push_oversized_claims", claimResult.OversizedCount);
            var depth = await _context.ReliableChatPushRecipients.LongCountAsync(
                recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending,
                cancellationToken);
            _metrics.Set("reliable_chat_push_recipient_depth", depth);
        }

        return claimResult.Jobs;
    }

    private sealed record ReliablePushClaimAttempt(
        IReadOnlyList<ReliableChatPushClaimedJob> Jobs,
        int ExpiredCount,
        int OversizedCount,
        bool NeedsSmallerBatch);

    public async Task<IReadOnlyList<ReliableChatPushPermitData>> ValidateReliableChatPushRecipientsAsync(
        Guid eventId,
        Guid chatId,
        long messageId,
        IReadOnlyCollection<ReliableChatPushLeaseData> leases,
        CancellationToken cancellationToken = default)
    {
        if (leases.Count == 0)
            return [];

        var leasesByUser = leases.ToDictionary(lease => lease.UserId, lease => lease.LeaseToken);
        var userIds = leasesByUser.Keys.ToArray();
        var activeRows = await _context.ReliableChatPushRecipients.AsNoTracking()
            .Where(recipient => recipient.EventId == eventId && recipient.Status == ReliableChatPushRecipientStatus.Pending &&
                userIds.Contains(recipient.UserId))
            .Select(recipient => new
            {
                recipient.UserId,
                recipient.LeaseToken,
                recipient.LeaseUntilUtc,
                recipient.Message.LocalOriginAtUtc,
            })
            .ToListAsync(cancellationToken);

        var now = DateTime.UtcNow;
        var active = activeRows.Where(row =>
                leasesByUser.TryGetValue(row.UserId, out var token) &&
                row.LeaseToken == token && row.LeaseUntilUtc > now &&
                row.LocalOriginAtUtc.AddMinutes(15) > now)
            .ToArray();
        if (active.Length == 0)
            return [];

        var message = await _context.Messages.AsNoTracking()
            .Where(message => message.Id == messageId && message.ChatId == chatId)
            .Select(message => new { message.IsDeleted, message.SenderId, message.ReadBy, message.Type })
            .FirstOrDefaultAsync(cancellationToken);
        var candidateIds = message is null || message.IsDeleted
            ? []
            : active.Select(row => row.UserId)
                .Where(userId => userId > 0 && userId != message.SenderId && !message.ReadBy.Contains(userId))
                .Distinct()
                .ToArray();
        IReadOnlySet<long> eligibleUserIds;
        if (message is null || message.IsDeleted || candidateIds.Length == 0)
        {
            eligibleUserIds = new HashSet<long>();
        }
        else if (message.Type == MessageContentType.System)
        {
            eligibleUserIds = candidateIds.ToHashSet();
        }
        else
        {
            eligibleUserIds = await _context.ChatMembers.AsNoTracking()
                .Where(member => member.ChatId == chatId && member.UserId.HasValue && candidateIds.Contains(member.UserId.Value))
                .Select(member => member.UserId!.Value)
                .ToHashSetAsync(cancellationToken);
        }

        return active.Select(row => new ReliableChatPushPermitData(
            row.UserId,
            row.LeaseToken!.Value,
            eligibleUserIds.Contains(row.UserId),
            row.LeaseUntilUtc!.Value,
            row.LocalOriginAtUtc.AddMinutes(15))).ToArray();
    }

    public async Task RecordReliableChatPushDevicesAsync(
        Guid eventId,
        IReadOnlyCollection<ReliableChatPushDeviceAttemptResult> results,
        CancellationToken cancellationToken = default)
    {
        if (results.Count == 0)
            return;
        foreach (var result in results)
        {
            if (result.UserId <= 0 || result.TokenFingerprint.Length != 64 ||
                result.RetryDelaySeconds is < 0 or > 900 ||
                result.Outcome is < (int)ReliableChatPushDeviceStatus.Transient or > (int)ReliableChatPushDeviceStatus.Permanent ||
                (result.Outcome == (int)ReliableChatPushDeviceStatus.Transient && result.RetryDelaySeconds == 0))
                throw new ArgumentException("Durable chat push device result is invalid.");
        }

        var userIds = results.Select(result => result.UserId).Distinct().ToArray();
        var strategy = _context.Database.CreateExecutionStrategy();
        await strategy.ExecuteAsync(async () =>
        {
            _context.ChangeTracker.Clear();
            await using var transaction = await _context.Database.BeginTransactionAsync(cancellationToken);
            var recipients = await LockReliableChatPushRecipientsAsync(eventId, userIds, cancellationToken);
            var originAt = await _context.ReliableChatPushMessages.AsNoTracking()
                .Where(message => message.EventId == eventId)
                .Select(message => (DateTime?)message.LocalOriginAtUtc)
                .SingleOrDefaultAsync(cancellationToken);
            if (originAt is null)
            {
                await transaction.CommitAsync(cancellationToken);
                return;
            }

            var now = DateTime.UtcNow;
            var recipientsByUser = recipients
                .Where(recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending &&
                    recipient.LeaseUntilUtc > now && originAt.Value.AddMinutes(15) > now)
                .ToDictionary(recipient => recipient.UserId);
            var recipientIds = recipientsByUser.Values.Select(recipient => recipient.Id).ToArray();
            var devices = await _context.ReliableChatPushDevices
                .Where(device => recipientIds.Contains(device.RecipientId))
                .ToDictionaryAsync(device => (device.RecipientId, device.DeviceId), cancellationToken);

            foreach (var result in results)
            {
                if (!recipientsByUser.TryGetValue(result.UserId, out var recipient) || recipient.LeaseToken != result.LeaseToken)
                    continue;

                var outcome = (ReliableChatPushDeviceStatus)result.Outcome;
                var key = (recipient.Id, result.DeviceId);
                if (!devices.TryGetValue(key, out var device))
                {
                    device = new ReliableChatPushDevice
                    {
                        RecipientId = recipient.Id,
                        DeviceId = result.DeviceId,
                    };
                    devices.Add(key, device);
                    _context.ReliableChatPushDevices.Add(device);
                }
                else if (device.LastAttemptLeaseToken == result.LeaseToken &&
                    device.TokenFingerprint == result.TokenFingerprint)
                {
                    continue;
                }

                device.TokenFingerprint = result.TokenFingerprint;
                device.Status = outcome;
                device.Attempts++;
                device.LastAttemptAtUtc = now;
                device.NextAttemptAtUtc = outcome == ReliableChatPushDeviceStatus.Transient
                    ? now.AddSeconds(result.RetryDelaySeconds)
                    : null;
                device.LastAttemptLeaseToken = result.LeaseToken;
                device.LastErrorCode = string.IsNullOrWhiteSpace(result.ErrorCode)
                    ? null
                    : result.ErrorCode[..Math.Min(result.ErrorCode.Length, 100)];
            }

            await _context.SaveChangesAsync(cancellationToken);
            await transaction.CommitAsync(cancellationToken);
        });
    }

    public async Task CompleteReliableChatPushAsync(
        Guid eventId,
        IReadOnlyCollection<ReliableChatPushRecipientCompletionResult> results,
        CancellationToken cancellationToken = default)
    {
        if (results.Count == 0)
            return;
        var userIds = results.Select(result => result.UserId).Distinct().ToArray();
        var strategy = _context.Database.CreateExecutionStrategy();
        await strategy.ExecuteAsync(async () =>
        {
            _context.ChangeTracker.Clear();
            await using var transaction = await _context.Database.BeginTransactionAsync(cancellationToken);
            var recipients = await LockReliableChatPushRecipientsAsync(eventId, userIds, cancellationToken);
            var originAt = await _context.ReliableChatPushMessages.AsNoTracking()
                .Where(message => message.EventId == eventId)
                .Select(message => (DateTime?)message.LocalOriginAtUtc)
                .SingleOrDefaultAsync(cancellationToken);
            if (originAt is null)
            {
                await transaction.CommitAsync(cancellationToken);
                return;
            }

            var now = DateTime.UtcNow;
            var byUser = recipients
                .Where(recipient => recipient.Status == ReliableChatPushRecipientStatus.Pending &&
                    recipient.LeaseUntilUtc > now && originAt.Value.AddMinutes(15) > now)
                .ToDictionary(recipient => recipient.UserId);
            var recipientIds = byUser.Values.Select(recipient => recipient.Id).ToArray();
            var devices = await _context.ReliableChatPushDevices
                .Where(device => recipientIds.Contains(device.RecipientId))
                .ToListAsync(cancellationToken);
            var devicesByRecipient = devices.ToLookup(device => device.RecipientId);

            foreach (var result in results)
            {
                if (!byUser.TryGetValue(result.UserId, out var recipient) || recipient.LeaseToken != result.LeaseToken)
                    continue;
                if (result.RetryDelaySeconds is < 0 or > 900)
                    throw new ArgumentException("Durable chat push retry delay is invalid.");

                var recipientDevices = devicesByRecipient[recipient.Id].ToArray();
                var currentDevices = result.CurrentDeviceIds.ToHashSet();
                if (result.Suppressed)
                {
                    foreach (var device in recipientDevices.Where(device => device.Status == ReliableChatPushDeviceStatus.Transient))
                    {
                        device.Status = ReliableChatPushDeviceStatus.Suppressed;
                        device.NextAttemptAtUtc = null;
                    }
                    recipient.Status = ReliableChatPushRecipientStatus.Suppressed;
                }
                else
                {
                    foreach (var device in recipientDevices.Where(device =>
                                 device.Status == ReliableChatPushDeviceStatus.Transient &&
                                 !currentDevices.Contains(device.DeviceId)))
                    {
                        device.Status = ReliableChatPushDeviceStatus.Suppressed;
                        device.NextAttemptAtUtc = null;
                    }

                    var transient = recipientDevices.Where(device =>
                        device.Status == ReliableChatPushDeviceStatus.Transient &&
                        currentDevices.Contains(device.DeviceId)).ToList();
                    var hasUnattemptedDevice =
                        currentDevices.Count > recipientDevices.Count(device => currentDevices.Contains(device.DeviceId));
                    if (!hasUnattemptedDevice && transient.Count == 0)
                    {
                        recipient.Status = ReliableChatPushRecipientStatus.Completed;
                    }
                    else
                    {
                        recipient.Status = ReliableChatPushRecipientStatus.Pending;
                        recipient.NextAttemptAtUtc = hasUnattemptedDevice
                            ? now
                            : transient.Min(device => device.NextAttemptAtUtc ?? now.AddSeconds(60));
                    }
                }

                recipient.LastErrorCode = string.IsNullOrWhiteSpace(result.ErrorCode)
                    ? null
                    : result.ErrorCode[..Math.Min(result.ErrorCode.Length, 100)];
                recipient.LeaseToken = null;
                recipient.LeaseUntilUtc = null;
            }

            await _context.SaveChangesAsync(cancellationToken);
            await transaction.CommitAsync(cancellationToken);
        });
    }

    private Task<List<ReliableChatPushRecipient>> LockReliableChatPushRecipientsAsync(
        Guid eventId,
        long[] userIds,
        CancellationToken cancellationToken) =>
        _context.ReliableChatPushRecipients
            .FromSqlInterpolated($"""
                SELECT * FROM "ReliableChatPushRecipients"
                WHERE "EventId" = {eventId} AND "UserId" = ANY({userIds})
                ORDER BY "Id"
                FOR UPDATE
                """)
            .ToListAsync(cancellationToken);

    public async Task<List<Message>> SearchMessages(
        long userId,
        MessageSearchFilter filter,
        CancellationToken cancellationToken = default)
    {
        var query = FilterSearchMessages(userId, filter);
        if (filter.CursorSentAt is { } cursorSentAt)
            query = query.Where(message => message.SentAt < cursorSentAt
                || (message.SentAt == cursorSentAt && message.Id < filter.CursorMessageId));
        return await query.OrderByDescending(message => message.SentAt).ThenByDescending(message => message.Id)
            .Take(Math.Clamp(filter.PageSize, 1, 50) + 1)
            .ToListAsync(cancellationToken);
    }

    /// <summary>Все совпадения фильтра без учёта курсора.</summary>
    public Task<int> CountSearchMessages(
        long userId,
        MessageSearchFilter filter,
        CancellationToken cancellationToken = default) =>
        FilterSearchMessages(userId, filter).CountAsync(cancellationToken);

    private IQueryable<Message> FilterSearchMessages(long userId, MessageSearchFilter filter)
    {
        var visibleChatIds = _context.ChatMembers
            .Where(member => member.UserId == userId && member.Chat.Type == ChatType.Regular)
            .Where(member => member.HiddenAt == null || _context.Messages.Any(message =>
                message.ChatId == member.ChatId && !message.IsDeleted && message.SentAt > member.HiddenAt))
            .Select(member => member.ChatId);
        var query = _context.Messages.AsNoTracking()
            .Where(message => !message.IsDeleted && message.Type != MessageContentType.System
                && message.Content != null && visibleChatIds.Contains(message.ChatId));
        if (filter.ChatId is { } chatId)
            query = query.Where(message => message.ChatId == chatId);
        if (!string.IsNullOrEmpty(filter.Text))
        {
            var escaped = filter.Text.Replace("\\", "\\\\").Replace("%", "\\%").Replace("_", "\\_");
            var pattern = $"%{escaped}%";
            query = query.Where(message => EF.Functions.ILike(message.Content!.Text!, pattern, "\\"));
        }
        if (filter.AuthorUserId is { } authorId)
            query = query.Where(message => message.SenderId == authorId);
        if (filter.AuthorUserUuid is { } authorUuid)
            query = query.Where(message => message.SenderUuid == authorUuid);
        if (filter.SentFrom is { } sentFrom)
            query = query.Where(message => message.SentAt >= sentFrom);
        if (filter.SentBefore is { } sentBefore)
            query = query.Where(message => message.SentAt < sentBefore);
        if (filter.HasAttachments is { } hasAttachments)
            query = query.Where(message => (message.Content!.Attachments != null
                && message.Content.Attachments.Any(attachment => attachment.Type != MessageAttachmentType.Unknown
                    && attachment.Type != MessageAttachmentType.ForwardedMessage)) == hasAttachments);
        if (filter.AttachmentTypes.Count > 0)
        {
            var types = filter.AttachmentTypes.ToArray();
            query = query.Where(message => message.Content!.Attachments != null
                && message.Content.Attachments.Any(attachment => types.Contains(attachment.Type)));
        }
        return query;
    }

    public Task<List<MessageSearchChat>> GetSearchChats(
        long userId,
        IReadOnlyList<Guid> chatIds,
        CancellationToken cancellationToken = default)
    {
        return _context.Chats.AsNoTracking().Where(chat => chatIds.Contains(chat.Id))
            .Select(chat => new MessageSearchChat(
                chat.Id, chat.Title, chat.Picture, chat.IsGroupChat,
                chat.IsGroupChat ? null : chat.Members!.Where(member => member.UserId != userId)
                    .Select(member => member.UserId).FirstOrDefault(),
                chat.IsGroupChat ? null : chat.Members!.Where(member => member.UserId != userId)
                    .Select(member => member.UserUuid).FirstOrDefault()))
            .ToListAsync(cancellationToken);
    }

    public async Task<List<Message>> GetChatMessages(Guid chatId, long? fromMessageId, int count)
    {

        var startDate = DateTime.MaxValue;

        if (fromMessageId != null)
        {
            var startMessage = await _context.Messages
                .FirstOrDefaultAsync(m => m.Id == fromMessageId && m.ChatId == chatId && !m.IsDeleted);

            if (startMessage is null)
            {
                throw new FromMessageNotFoundException();
            }

            startDate = startMessage.SentAt;
        }

        var messages = await _context.Messages.AsNoTracking()
            .Where(m => m.ChatId == chatId && m.SentAt <= startDate && !m.IsDeleted)
            .OrderByDescending(message => message.SentAt)
            .ThenByDescending(message => message.Id)
            .Take(count)
            .ToListAsync();

        return messages;
    }

    /// <summary>
    /// Gets messages with bi-directional offset from a reference message.
    /// Returns messages before, the reference message itself, and messages after.
    /// </summary>
    /// <param name="chatId">Chat identifier</param>
    /// <param name="fromMessageId">Reference message ID (if null, returns latest messages)</param>
    /// <param name="offsetBefore">Number of messages before the reference message</param>
    /// <param name="offsetAfter">Number of messages after the reference message</param>
    /// <returns>List of messages ordered by sent time</returns>
    public async Task<List<Message>> GetChatMessagesWithOffset(Guid chatId, long? fromMessageId, int offsetBefore, int offsetAfter)
    {
        const int MaxOffset = 50;

        if (fromMessageId == null)
        {
            // If no reference message, return the latest messages (use offsetBefore as count, capped at MaxOffset)
            var count = offsetBefore > 0 ? Math.Min(offsetBefore, MaxOffset) : MaxOffset;
            var latestMessages = await _context
                .Messages
                .AsNoTracking()
                .Where(x => x.ChatId == chatId && !x.IsDeleted)
                .OrderByDescending(m => m.SentAt)
                .ThenByDescending(m => m.Id)
                .Take(count)
                .ToListAsync();

            return latestMessages.OrderBy(m => m.SentAt).ThenBy(m => m.Id).ToList();
        }

        var referenceMessage = await _context.Messages
            .FirstOrDefaultAsync(m => m.Id == fromMessageId && m.ChatId == chatId && !m.IsDeleted);

        if (referenceMessage == null)
        {
            throw new FromMessageNotFoundException();
        }

        var result = new List<Message>();

        // Get messages before the reference message (older)
        if (offsetBefore > 0)
        {
            var messagesBefore = await _context
                .Messages
                .AsNoTracking()
                .Where(x => x.ChatId == chatId && !x.IsDeleted &&
                    (x.SentAt < referenceMessage.SentAt || (x.SentAt == referenceMessage.SentAt && x.Id < referenceMessage.Id)))
                .OrderByDescending(m => m.SentAt)
                .ThenByDescending(m => m.Id)
                .Take(offsetBefore)
                .ToListAsync();

            result.AddRange(messagesBefore);
        }

        // Add the reference message itself
        result.Add(referenceMessage);

        // Get messages after the reference message (newer)
        if (offsetAfter > 0)
        {
            var messagesAfter = await _context
                .Messages
                .AsNoTracking()
                .Where(x => x.ChatId == chatId && !x.IsDeleted &&
                    (x.SentAt > referenceMessage.SentAt || (x.SentAt == referenceMessage.SentAt && x.Id > referenceMessage.Id)))
                .OrderBy(m => m.SentAt)
                .ThenBy(m => m.Id)
                .Take(offsetAfter)
                .ToListAsync();

            result.AddRange(messagesAfter);
        }

        // Return messages sorted by sent time
        return result.OrderBy(m => m.SentAt).ThenBy(m => m.Id).ToList();
    }

    public async Task<Message> AddMessage(Message message)
    {
        message.LastChangeAt = message.SentAt;

        var result = await _context.Messages.AddAsync(message);
        await _context.SaveChangesAsync();

        return result.Entity;
    }

    public Task<Message?> GetByClientOperationIdAsync(
        long senderId,
        Guid clientOperationId,
        CancellationToken cancellationToken = default)
    {
        return _context.Messages
            .AsNoTracking()
            .FirstOrDefaultAsync(
                message => message.SenderId == senderId && message.ClientOperationId == clientOperationId,
                cancellationToken);
    }

    public async Task<(Message Message, bool Created)> AddMessageWithOutboxAsync(
        Message message,
        Func<Message, NewMessageEvent> eventFactory,
        CancellationToken cancellationToken,
        Func<CancellationToken, Task>? prepareInTransaction = null)
    {
        if (message.ClientOperationId is { } operationId && message.SenderId is { } senderId)
        {
            var existing = await GetByClientOperationIdAsync(senderId, operationId, cancellationToken);
            if (existing is not null)
                return (existing, false);
        }

        try
        {
            if (!_context.Database.IsRelational())
            {
                var result = await AddMessageAndOutboxRowsAsync(
                    message, eventFactory, prepareInTransaction, cancellationToken);
                if (result.Created)
                    _outboxWakeSignal?.Wake();
                return result;
            }

            if (_context.Database.CurrentTransaction is not null)
                return await AddMessageAndOutboxRowsAsync(
                    message, eventFactory, prepareInTransaction, cancellationToken);

            var strategy = _context.Database.CreateExecutionStrategy();
            var originalMessageId = message.Id;
            var committedResult = await strategy.ExecuteAsync(async () =>
            {
                await using var transaction = await _context.Database.BeginTransactionAsync(cancellationToken);
                try
                {
                    var result = await AddMessageAndOutboxRowsAsync(
                        message, eventFactory, prepareInTransaction, cancellationToken);
                    await transaction.CommitAsync(cancellationToken);
                    return result;
                }
                catch
                {
                    if (prepareInTransaction is not null)
                    {
                        // The execution strategy can replay the callback on this context after rollback.
                        _context.ChangeTracker.Clear();
                        message.Id = originalMessageId;
                    }

                    throw;
                }
            });
            if (committedResult.Created)
                _outboxWakeSignal?.Wake();
            return committedResult;
        }
        catch (DbUpdateException) when (message.ClientOperationId.HasValue && message.SenderId.HasValue)
        {
            _context.ChangeTracker.Clear();
            var winner = await GetByClientOperationIdAsync(
                message.SenderId.Value,
                message.ClientOperationId.Value,
                cancellationToken);
            if (winner is not null)
                return (winner, false);
            throw;
        }
    }

    private async Task<(Message Message, bool Created)> AddMessageAndOutboxRowsAsync(
        Message message,
        Func<Message, NewMessageEvent> eventFactory,
        Func<CancellationToken, Task>? prepareInTransaction,
        CancellationToken cancellationToken)
    {
        // A pending federated chat is created here so its first message and outbox row commit with it.
        if (prepareInTransaction is not null)
            await prepareInTransaction(cancellationToken);

        message.LastChangeAt = message.SentAt;
        await _context.Messages.AddAsync(message, cancellationToken);
        await _context.SaveChangesAsync(cancellationToken);

        var queueEvent = eventFactory(message);
        if (queueEvent.EventId == Guid.Empty)
            queueEvent.EventId = Guid.NewGuid();

        var now = DateTime.UtcNow;
        _context.MessageOutbox.Add(new MessageOutboxEntry
        {
            EventId = queueEvent.EventId,
            MessageId = message.Id,
            Payload = JsonSerializer.SerializeToUtf8Bytes(queueEvent),
            TraceParent = Activity.Current?.Id,
            TraceState = Activity.Current?.TraceStateString,
            CorrelationId = TraceContext.CorrelationId,
            CreatedAt = now,
            NextAttemptAt = now,
            Status = MessageOutboxStatus.Pending,
        });
        await _context.SaveChangesAsync(cancellationToken);
        return (message, true);
    }

    public async Task<List<Message>> GetMessagesByIds(
        List<long> messageIds,
        CancellationToken cancellationToken = default)
    {
        return await _context.Messages
            .Where(m => messageIds.Contains(m.Id) && !m.IsDeleted)
            .ToListAsync(cancellationToken);
    }

    public async Task<List<Message>> GetMessagesByIdsInChatAsync(Guid chatId, List<long> messageIds)
    {
        if (messageIds.Count == 0)
        {
            return [];
        }

        return await _context.Messages
            .Where(m => m.ChatId == chatId && messageIds.Contains(m.Id) && !m.IsDeleted)
            .ToListAsync();
    }

    // Отличается от GetMessagesByIds тем, что НЕ отбрасывает удалённые: цитата на удалённое
    // сообщение должна отрисоваться как «сообщение удалено», а не исчезнуть без следа.
    public async Task<List<Message>> GetMessagesByIdsIncludingDeletedAsync(
        List<long> messageIds,
        CancellationToken cancellationToken = default)
    {
        if (messageIds.Count == 0)
        {
            return [];
        }

        return await _context.Messages
            .Where(m => messageIds.Contains(m.Id))
            .ToListAsync(cancellationToken);
    }

    public async Task<Message?> GetMessageById(long id, CancellationToken cancellationToken = default)
    {
        return await _context.Messages
            .FirstOrDefaultAsync(m => m.Id == id, cancellationToken);
    }

    // Поиск fed-сообщения по стабильному межнодовому id (docs/rearch/05, ApplyFederatedEdit/Delete,
    // этап 2.4). Не фильтрует IsDeleted — удаление терминально, и LWW должен видеть текущее состояние.
    public async Task<Message?> GetByFederatedIdAsync(Guid chatId, Guid federatedId)
    {
        return await _context.Messages
            .FirstOrDefaultAsync(m => m.ChatId == chatId && m.FederatedId == federatedId);
    }

    public Task SaveChangesAsync(CancellationToken cancellationToken = default) =>
        _context.SaveChangesAsync(cancellationToken);

    public async Task SaveWithNotificationAsync<T>(MessageOutboxEventKind kind, long messageId, Guid eventId,
        Func<T> createEvent, CancellationToken cancellationToken) where T : class
    {
        var ambient = _context.Database.CurrentTransaction is not null;
        await ExecuteInTransactionAsync(async _ =>
        {
            // SaveChanges назначает HistoryRevision и ключи вновь добавленных вложений.
            await _context.SaveChangesAsync(cancellationToken);
            var now = DateTime.UtcNow;
            _context.MessageOutbox.Add(new MessageOutboxEntry
            {
                EventKind = kind,
                EventId = eventId,
                MessageId = messageId,
                Payload = JsonSerializer.SerializeToUtf8Bytes(createEvent()),
                TraceParent = Activity.Current?.Id,
                TraceState = Activity.Current?.TraceStateString,
                CorrelationId = TraceContext.CorrelationId,
                CreatedAt = now,
                NextAttemptAt = now
            });
            return await _context.SaveChangesAsync(cancellationToken);
        }, cancellationToken);
        if (!ambient) _outboxWakeSignal?.Wake();
    }

    /// <summary>
    /// DeleteChat(delete_for_everyone=true): та же очистка, что делает DeleteMessage
    /// для одного сообщения (IsDeleted + ClearContent), применённая ко всем ещё
    /// неудалённым сообщениям чата одним SaveChanges. Возвращает id очищенных сообщений
    /// (для рассылки MessageUnpinnedEvent по тем из них, что были закреплены).
    /// </summary>
    public async Task<List<long>> SoftDeleteAllInChatAsync(Guid chatId, bool saveChanges = true)
    {
        var messages = await _context.Messages
            .Where(m => m.ChatId == chatId && !m.IsDeleted)
            .ToListAsync();

        var now = DateTime.UtcNow;
        foreach (var message in messages)
        {
            message.IsDeleted = true;
            message.ClearContent();
            message.LastChangeAt = now;
        }

        if (saveChanges && messages.Count > 0)
        {
            await _context.SaveChangesAsync();
        }

        return messages.Select(m => m.Id).ToList();
    }

    public Task<Dictionary<long, Guid>> GetReadTargetsAsync(List<long> ids, CancellationToken cancellationToken) =>
        _context.Messages
            .Where(m => ids.Contains(m.Id) && !m.IsDeleted)
            .Select(m => new { m.Id, m.ChatId })
            .ToDictionaryAsync(m => m.Id, m => m.ChatId, cancellationToken);

    public async Task<List<Message>> MarkMessagesAsRead(
        List<long> messageIds, long userId, CancellationToken cancellationToken = default)
    {
        // Один UPDATE ... RETURNING даёт только реально изменённые строки при конкурирующем чтении.
        if (_context.Database.IsNpgsql())
        {
            await _context.Database.OpenConnectionAsync(cancellationToken);
            try
            {
                return await AppendReaderAsync(messageIds, userId, _context.Database.CurrentTransaction, cancellationToken);
            }
            finally
            {
                await _context.Database.CloseConnectionAsync();
            }
        }

        var changed = await MarkTrackedMessagesAsync(messageIds, userId, cancellationToken);
        await _context.SaveChangesAsync(cancellationToken);
        return changed;
    }

    public async Task<int> MarkMessagesAsReadWithOutboxAsync(
        IReadOnlyCollection<long> messageIds,
        long userId,
        CancellationToken cancellationToken = default)
    {
        if (messageIds.Count == 0) return 0;
        var ids = messageIds.Distinct().ToArray();
        var hasAmbientTransaction = _context.Database.CurrentTransaction is not null;
        var changedCount = await ExecuteInTransactionAsync(async transaction =>
        {
            var chatIds = await _context.Messages.AsNoTracking()
                .Where(message => ids.Contains(message.Id) && !message.IsDeleted)
                .Select(message => message.ChatId)
                .Distinct()
                .OrderBy(chatId => chatId)
                .ToListAsync(cancellationToken);
            if (_context.Database.IsNpgsql())
                await LockChatsAsync(chatIds, transaction!, cancellationToken);

            foreach (var chatId in chatIds)
            {
                if (!await _context.ChatMembers.AnyAsync(member => member.ChatId == chatId && member.UserId == userId,
                        cancellationToken))
                    throw new NoAccessToChatException();
            }

            List<long> candidates;
            if (_context.Database.IsNpgsql())
            {
                candidates = await SelectLockedMessageIdsAsync(
                    "\"Id\" = ANY(@ids) AND \"IsDeleted\" = FALSE AND @userId <> ALL(\"ReadBy\")",
                    "ORDER BY \"ChatId\", \"Id\" FOR UPDATE",
                    command =>
                    {
                        command.Parameters.Add(new NpgsqlParameter("@ids", NpgsqlDbType.Array | NpgsqlDbType.Bigint) { Value = ids });
                        command.Parameters.AddWithValue("@userId", userId);
                    }, transaction!, cancellationToken);
            }
            else
            {
                var messages = await _context.Messages
                    .Where(message => ids.Contains(message.Id) && !message.IsDeleted)
                    .ToListAsync(cancellationToken);
                candidates = messages.Where(message => !message.ReadBy.Contains(userId))
                    .Select(message => message.Id).ToList();
            }

            var now = DateTime.UtcNow;
            var changed = _context.Database.IsNpgsql()
                ? await AppendReaderAsync(candidates, userId, transaction!, cancellationToken)
                : await MarkTrackedMessagesAsync(candidates, userId, cancellationToken);
            await WriteReadOutboxAsync(changed, userId, now, cancellationToken);
            await _context.SaveChangesAsync(cancellationToken);
            return changed.Count;
        }, cancellationToken);
        if (changedCount > 0 && !hasAmbientTransaction)
            _outboxWakeSignal?.Wake();
        return changedCount;
    }

    public async Task<(int ChangedCount, bool HasMore)> MarkChatMessagesAsReadUpToWithOutboxAsync(
        Guid chatId,
        long upToMessageId,
        long userId,
        CancellationToken cancellationToken = default)
    {
        var hasAmbientTransaction = _context.Database.CurrentTransaction is not null;
        var result = await ExecuteInTransactionAsync(async transaction =>
        {
            if (_context.Database.IsNpgsql())
                await LockChatsAsync([chatId], transaction!, cancellationToken);
            if (!await _context.ChatMembers.AnyAsync(member => member.ChatId == chatId && member.UserId == userId,
                    cancellationToken))
                throw new NoAccessToChatException();

            List<long> candidates;
            if (_context.Database.IsNpgsql())
            {
                candidates = await SelectLockedMessageIdsAsync(
                    "\"ChatId\" = @chatId AND \"Id\" <= @upTo AND \"IsDeleted\" = FALSE AND @userId <> ALL(\"ReadBy\")",
                    "ORDER BY \"Id\" LIMIT 101 FOR UPDATE",
                    command =>
                    {
                        command.Parameters.AddWithValue("@chatId", NpgsqlDbType.Uuid, chatId);
                        command.Parameters.AddWithValue("@upTo", upToMessageId);
                        command.Parameters.AddWithValue("@userId", userId);
                    }, transaction!, cancellationToken);
            }
            else
            {
                candidates = await _context.Messages
                    .Where(message => message.ChatId == chatId && message.Id <= upToMessageId && !message.IsDeleted)
                    .OrderBy(message => message.Id)
                    .Select(message => new { message.Id, message.ReadBy })
                    .Where(message => !message.ReadBy.Contains(userId))
                    .Take(101)
                    .Select(message => message.Id)
                    .ToListAsync(cancellationToken);
            }

            var hasMore = candidates.Count > 100;
            var changedIds = candidates.Take(100).ToArray();
            var now = DateTime.UtcNow;
            var changed = _context.Database.IsNpgsql()
                ? await AppendReaderAsync(changedIds, userId, transaction!, cancellationToken)
                : await MarkTrackedMessagesAsync(changedIds, userId, cancellationToken);
            await WriteReadOutboxAsync(changed, userId, now, cancellationToken);
            await _context.SaveChangesAsync(cancellationToken);
            return (ChangedCount: changed.Count, HasMore: hasMore);
        }, cancellationToken);
        if (result.ChangedCount > 0 && !hasAmbientTransaction)
            _outboxWakeSignal?.Wake();
        return result;
    }

    private async Task<T> ExecuteInTransactionAsync<T>(
        Func<IDbContextTransaction?, Task<T>> operation,
        CancellationToken cancellationToken)
    {
        async Task<T> RunOwnedAttemptAsync()
        {
            var checkpoint = CaptureTransactionCheckpoint();
            try
            {
                await using var transaction = _context.Database.IsRelational()
                    ? await _context.Database.BeginTransactionAsync(cancellationToken)
                    : null;
                var result = await operation(transaction);
                if (transaction is not null) await transaction.CommitAsync(cancellationToken);
                return result;
            }
            catch
            {
                RestoreTransactionCheckpoint(checkpoint);
                throw;
            }
        }

        if (_context.Database.CurrentTransaction is { } existingTransaction)
        {
            var checkpoint = CaptureTransactionCheckpoint();
            var savepoint = "MessageOutbox_" + Guid.NewGuid().ToString("N");
            await existingTransaction.CreateSavepointAsync(savepoint, cancellationToken);
            try
            {
                var result = await operation(existingTransaction);
                await existingTransaction.ReleaseSavepointAsync(savepoint, cancellationToken);
                return result;
            }
            catch
            {
                try
                {
                    await existingTransaction.RollbackToSavepointAsync(savepoint, CancellationToken.None);
                    await existingTransaction.ReleaseSavepointAsync(savepoint, CancellationToken.None);
                }
                finally
                {
                    RestoreTransactionCheckpoint(checkpoint);
                }
                throw;
            }
        }

        if (!_context.Database.IsRelational())
            return await RunOwnedAttemptAsync();

        var strategy = _context.Database.CreateExecutionStrategy();
        return await strategy.ExecuteAsync(RunOwnedAttemptAsync);
    }

    private Dictionary<object, TrackedEntryCheckpoint> CaptureTransactionCheckpoint() =>
        _context.ChangeTracker.Entries()
            .ToDictionary(entry => entry.Entity, entry => new TrackedEntryCheckpoint(
                entry, entry.State, entry.CurrentValues.Clone(), entry.OriginalValues.Clone(),
                entry.Properties.Where(p => p.IsModified).Select(p => p.Metadata.Name).ToHashSet(),
                entry.Properties.Where(p => p.IsTemporary).Select(p => p.Metadata.Name).ToHashSet()),
                ReferenceEqualityComparer.Instance);

    private void RestoreTransactionCheckpoint(Dictionary<object, TrackedEntryCheckpoint> checkpoint)
    {
        foreach (var entry in _context.ChangeTracker.Entries().ToArray())
            if (!checkpoint.ContainsKey(entry.Entity)) entry.State = EntityState.Detached;

        // После первого SaveChanges удалённые вложения уже отсоединены, а у новых есть
        // ключи из отменённой транзакции. Восстанавливаем и удаления, и временные ключи.
        foreach (var saved in checkpoint.Values)
        {
            var entry = saved.Entry;
            entry.State = saved.State;
            entry.CurrentValues.SetValues(saved.CurrentValues);
            entry.OriginalValues.SetValues(saved.OriginalValues);
            foreach (var property in entry.Properties)
            {
                property.IsTemporary = saved.Temporary.Contains(property.Metadata.Name);
                if (saved.State == EntityState.Modified)
                    property.IsModified = saved.Modified.Contains(property.Metadata.Name);
            }
            // Возврат значений ответа, у которого стёрли цитату, снова помечает его изменённым.
            if (saved.State == EntityState.Unchanged) entry.State = EntityState.Unchanged;
        }
    }

    private async Task<List<long>> SelectLockedMessageIdsAsync(
        string predicate,
        string orderBySuffix,
        Action<NpgsqlCommand> configure,
        Microsoft.EntityFrameworkCore.Storage.IDbContextTransaction transaction,
        CancellationToken cancellationToken)
    {
        var connection = (NpgsqlConnection)_context.Database.GetDbConnection();
        await using var command = new NpgsqlCommand(
            $"SELECT \"Id\" FROM \"Messages\" WHERE {predicate} {orderBySuffix}",
            connection,
            (NpgsqlTransaction)transaction.GetDbTransaction());
        configure(command);
        var ids = new List<long>();
        await using var reader = await command.ExecuteReaderAsync(cancellationToken);
        while (await reader.ReadAsync(cancellationToken)) ids.Add(reader.GetInt64(0));
        return ids;
    }

    private async Task LockChatsAsync(
        IReadOnlyCollection<Guid> chatIds,
        Microsoft.EntityFrameworkCore.Storage.IDbContextTransaction transaction,
        CancellationToken cancellationToken)
    {
        if (chatIds.Count == 0) return;
        var connection = (NpgsqlConnection)_context.Database.GetDbConnection();
        await using var command = new NpgsqlCommand(
            "SELECT \"Id\" FROM \"Chats\" WHERE \"Id\" = ANY(@chatIds) ORDER BY \"Id\" FOR UPDATE",
            connection,
            (NpgsqlTransaction)transaction.GetDbTransaction());
        command.Parameters.Add(new NpgsqlParameter("@chatIds", NpgsqlDbType.Array | NpgsqlDbType.Uuid)
        {
            Value = chatIds.ToArray()
        });
        await using var reader = await command.ExecuteReaderAsync(cancellationToken);
        while (await reader.ReadAsync(cancellationToken)) { }
    }

    private async Task<List<Message>> AppendReaderAsync(
        IReadOnlyCollection<long> messageIds,
        long userId,
        IDbContextTransaction? transaction,
        CancellationToken cancellationToken)
    {
        if (messageIds.Count == 0) return [];
        var connection = (NpgsqlConnection)_context.Database.GetDbConnection();
        // Строки берём по возрастанию Id, как и удаление, стирающее цитаты ответов: иначе возможна
        // взаимная блокировка. После ожидания PostgreSQL перепроверяет условия по свежей версии строки.
        await using var command = new NpgsqlCommand("""
            WITH locked AS MATERIALIZED (
                SELECT "Id" FROM "Messages"
                WHERE "Id" = ANY(@ids) AND "IsDeleted" = FALSE AND @userId <> ALL("ReadBy")
                ORDER BY "Id" FOR UPDATE
            )
            UPDATE "Messages" AS message
            SET "ReadBy" = array_append(message."ReadBy", @userId)
            FROM locked
            WHERE message."Id" = locked."Id" AND message."IsDeleted" = FALSE AND @userId <> ALL(message."ReadBy")
            RETURNING message."Id", message."ChatId", message."ReadBy", message."FederatedId", message."SentAt"
            """, connection, (NpgsqlTransaction?)transaction?.GetDbTransaction());
        command.Parameters.AddWithValue("@userId", userId);
        command.Parameters.Add(new NpgsqlParameter("@ids", NpgsqlDbType.Array | NpgsqlDbType.Bigint)
        {
            Value = messageIds.ToArray()
        });

        var messages = new List<Message>();
        await using var reader = await command.ExecuteReaderAsync(cancellationToken);
        while (await reader.ReadAsync(cancellationToken))
        {
            var readBy = reader.GetFieldValue<long[]>(2).ToList();
            var message = new Message
            {
                Id = reader.GetInt64(0),
                ChatId = reader.GetGuid(1),
                ReadBy = readBy,
                FederatedId = reader.IsDBNull(3) ? null : reader.GetGuid(3),
                SentAt = reader.GetDateTime(4),
            };
            messages.Add(message);
        }
        return messages.OrderBy(message => message.ChatId).ThenBy(message => message.Id).ToList();
    }

    private async Task<List<Message>> MarkTrackedMessagesAsync(
        IReadOnlyCollection<long> messageIds,
        long userId,
        CancellationToken cancellationToken)
    {
        if (messageIds.Count == 0) return [];
        var messages = await _context.Messages
            .Where(message => messageIds.Contains(message.Id) && !message.IsDeleted)
            .ToListAsync(cancellationToken);
        var changed = messages.Where(message => !message.ReadBy.Contains(userId)).ToList();
        foreach (var message in changed)
            message.ReadBy.Add(userId);
        return changed.OrderBy(message => message.ChatId).ThenBy(message => message.Id).ToList();
    }

    private async Task WriteReadOutboxAsync(
        IReadOnlyCollection<Message> changed,
        long userId,
        DateTime now,
        CancellationToken cancellationToken)
    {
        if (changed.Count == 0) return;
        var entries = new List<MessageOutboxEntry>();
        foreach (var chatMessages in changed.GroupBy(message => message.ChatId))
        {
            var chat = await _context.Chats.AsNoTracking()
                .Where(item => item.Id == chatMessages.Key)
                .Select(item => new { item.IsFederated })
                .FirstAsync(cancellationToken);
            var members = await _context.ChatMembers.AsNoTracking()
                .Where(member => member.ChatId == chatMessages.Key)
                .OrderBy(member => member.UserId)
                .ToListAsync(cancellationToken);
            var localMembers = members.LocalUserIds();
            var remoteParticipants = chat.IsFederated ? members.RemoteParticipants() : [];
            var readerUuid = members.FirstOrDefault(member => member.UserId == userId)?.UserUuid;
            var anchor = chat.IsFederated && remoteParticipants.Count > 0 && readerUuid.HasValue
                ? await _context.Messages.AsNoTracking()
                    .Where(message => message.ChatId == chatMessages.Key && message.FederatedId.HasValue &&
                        message.ReadBy.Contains(userId))
                    .OrderByDescending(message => message.SentAt)
                    .ThenByDescending(message => message.Id)
                    .Select(message => new { message.Id, message.FederatedId })
                    .FirstOrDefaultAsync(cancellationToken)
                : null;
            var orderedMessages = chatMessages.OrderBy(message => message.SentAt).ThenBy(message => message.Id).ToList();

            foreach (var (message, index) in orderedMessages.Select((message, index) => (message, index)))
            {
                var isFederatedAnchor = anchor is not null && index == orderedMessages.Count - 1;
                var queueEvent = new MessageReadEvent
                {
                    ChatId = chatMessages.Key,
                    MessageId = message.Id,
                    NewReadBy = message.ReadBy.ToList(),
                    NewReaders = [userId],
                    ChatMembers = localMembers,
                    IsFederated = isFederatedAnchor,
                    ReaderUuid = isFederatedAnchor ? readerUuid : null,
                    UpToFederatedMessageId = isFederatedAnchor ? anchor!.FederatedId : null,
                    RemoteParticipants = isFederatedAnchor ? remoteParticipants : [],
                    LastChangeAt = isFederatedAnchor ? new DateTimeOffset(now, TimeSpan.Zero) : null,
                };
                entries.Add(new MessageOutboxEntry
                {
                    EventId = Guid.NewGuid(),
                    MessageId = message.Id,
                    EventKind = MessageOutboxEventKind.ReadBy,
                    Payload = JsonSerializer.SerializeToUtf8Bytes(queueEvent),
                    TraceParent = Activity.Current?.Id,
                    TraceState = Activity.Current?.TraceStateString,
                    CorrelationId = TraceContext.CorrelationId,
                    CreatedAt = now,
                    NextAttemptAt = now,
                    Status = MessageOutboxStatus.Pending,
                });
            }
        }
        await _context.MessageOutbox.AddRangeAsync(entries, cancellationToken);
    }

    /// <summary>
    /// Gets attachments from a chat with pagination, filtering, and sorting.
    /// </summary>
    public async Task<(List<ChatAttachmentDto> Attachments, int TotalCount)> GetChatAttachmentsAsync(
        Guid chatId,
        MessageAttachmentType? attachmentType,
        int skip,
        int take,
        bool sortDescending,
        string? fileNameQuery = null)
    {
        var normalizedFileNameQuery = fileNameQuery?.Trim();
        var query = _context.Messages
            .Where(m => m.ChatId == chatId && !m.IsDeleted && m.Content != null)
            .SelectMany(m => m.Content!.Attachments!, (message, attachment) => new { message, attachment });

        if (attachmentType.HasValue && attachmentType.Value != MessageAttachmentType.Unknown)
            query = query.Where(x => x.attachment.Type == attachmentType.Value);
        else
            query = query.Where(x => x.attachment.Type != MessageAttachmentType.ForwardedMessage);

        if (!string.IsNullOrEmpty(normalizedFileNameQuery))
        {
            var normalizedForComparison = normalizedFileNameQuery.ToUpper();
            query = query.Where(x => x.attachment.FileName != null
                && x.attachment.FileName.ToUpper().Contains(normalizedForComparison));
        }

        var totalCount = await query.CountAsync();
        var ordered = sortDescending
            ? query.OrderByDescending(x => x.message.SentAt).ThenBy(x => x.attachment.Id)
            : query.OrderBy(x => x.message.SentAt).ThenBy(x => x.attachment.Id);
        var attachments = await ordered
            .Skip(skip)
            .Take(take)
            .Select(x => new ChatAttachmentDto
            {
                MessageId = x.message.Id,
                SenderId = x.message.SenderId ?? 0,
                SentAt = x.message.SentAt,
                AttachmentId = x.attachment.Id,
                AttachmentType = x.attachment.Type,
                FileId = x.attachment.FileId ?? string.Empty,
                PreviewUrl = x.attachment.PreviewUrl,
                FileSize = x.attachment.FileSize,
                OriginServer = x.attachment.OriginServer,
                FileName = x.attachment.FileName,
                PreviewFileId = x.attachment.PreviewFileId,
                ImageWidth = x.attachment.ImageWidth,
                VoiceWaveform = x.attachment.VoiceWaveform,
                ImageHeight = x.attachment.ImageHeight
            })
            .ToListAsync();

        return (attachments, totalCount);
    }

    /// <summary>
    /// Возвращает локальные документы без сохранённого имени. Имена старых вложений
    /// лениво заполняются перед серверным поиском через Files.
    /// </summary>
    public async Task<List<string>> GetDocumentFileIdsMissingNamesAsync(Guid chatId)
    {
        return await _context.Messages
            .Where(m => m.ChatId == chatId && !m.IsDeleted && m.Content != null)
            .SelectMany(m => m.Content!.Attachments!)
            .Where(a => a.Type == MessageAttachmentType.Document
                && a.OriginServer == null
                && a.FileName == null
                && a.FileId != null)
            .Select(a => a.FileId!)
            .Distinct()
            .ToListAsync();
    }

    /// <summary>Сохраняет имена локальных документов, полученные из Files для legacy-вложений.</summary>
    public async Task SetDocumentFileNamesAsync(IReadOnlyDictionary<string, string> fileNames)
    {
        if (fileNames.Count == 0)
            return;

        var fileIds = fileNames.Keys.ToList();
        var messages = await _context.Messages
            .Include(m => m.Content!.Attachments)
            .Where(m => !m.IsDeleted && m.Content != null
                && m.Content.Attachments!.Any(a => a.Type == MessageAttachmentType.Document
                    && a.OriginServer == null
                    && a.FileName == null
                    && a.FileId != null
                    && fileIds.Contains(a.FileId)))
            .ToListAsync();

        foreach (var attachment in messages.SelectMany(m => m.Content!.Attachments!))
        {
            if (attachment.Type == MessageAttachmentType.Document
                && attachment.OriginServer == null
                && attachment.FileName == null
                && attachment.FileId != null
                && fileNames.TryGetValue(attachment.FileId, out var fileName))
            {
                attachment.FileName = fileName;
            }
        }

        await _context.SaveChangesAsync();
    }

    private sealed record TrackedEntryCheckpoint(EntityEntry Entry, EntityState State, PropertyValues CurrentValues,
        PropertyValues OriginalValues, HashSet<string> Modified, HashSet<string> Temporary);
}
