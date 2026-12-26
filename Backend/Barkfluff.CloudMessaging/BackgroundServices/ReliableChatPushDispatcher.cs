using System.Security.Cryptography;
using System.Text;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;

using FirebaseAdmin.Messaging;

using Google.Protobuf.WellKnownTypes;

using Microsoft.Extensions.Hosting;

namespace Barkfluff.CloudMessaging.BackgroundServices;

/// <summary>Claims durable recipients from Messages and sends bounded FCM batches.</summary>
public sealed class ReliableChatPushDispatcher(
    MessagesServerApi.MessagesServerApiClient messagesClient,
    MessagesApi.MessagesApiClient messagesApiClient,
    UsersServerApi.UsersServerApiClient usersClient,
    Services.FirebaseService firebaseService,
    Services.NotificationSnapshots snapshots,
    MetricsCollector metrics,
    ILogger<ReliableChatPushDispatcher> logger) : BackgroundService
{
    private static readonly TimeSpan PollInterval = TimeSpan.FromSeconds(2);
    private static readonly TimeSpan RpcTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan FcmTimeout = TimeSpan.FromSeconds(10);
    private const int MaxClaimRecipients = 50;

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                var response = await messagesClient.ClaimReliableChatPushAsync(
                    new ClaimReliableChatPushRequest { MaxRecipients = MaxClaimRecipients },
                    deadline: DateTime.UtcNow.Add(RpcTimeout),
                    cancellationToken: stoppingToken);
                if (response.Jobs.Count == 0)
                {
                    await Task.Delay(PollInterval, stoppingToken);
                    continue;
                }

                foreach (var job in response.Jobs)
                {
                    try
                    {
                        await ProcessJobAsync(job, stoppingToken);
                    }
                    catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
                    {
                        throw;
                    }
                    catch (Exception exception)
                    {
                        // The fenced lease expires and the durable recipient becomes claimable again.
                        logger.LogError(exception,
                            "Reliable chat push processing failed. EventId={EventId}, Recipients={RecipientCount}",
                            job.EventId, job.Recipients.Count);
                        metrics.Increment("reliable_chat_push_dispatch_errors");
                    }
                }
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception exception)
            {
                logger.LogError(exception, "Reliable chat push claim failed");
                metrics.Increment("reliable_chat_push_claim_errors");
                await Task.Delay(PollInterval, stoppingToken);
            }
        }
    }

    private async Task ProcessJobAsync(ReliableChatPushJob job, CancellationToken cancellationToken)
    {
        if (!Guid.TryParse(job.EventId, out var eventId) || !Guid.TryParse(job.ChatId, out var chatGuid))
            throw new InvalidOperationException("Claimed reliable push has invalid identifiers.");

        var recipientById = job.Recipients.ToDictionary(recipient => recipient.UserId);
        var originAt = job.LocalOriginAt.ToDateTimeOffset();
        var deliveryDeadline = job.DeliveryDeadline is { Seconds: > 0 }
            ? job.DeliveryDeadline.ToDateTimeOffset()
            : originAt.AddMinutes(15);
        if (DateTimeOffset.UtcNow >= deliveryDeadline)
        {
            metrics.Increment("reliable_chat_push_expired_jobs");
            return;
        }

        var waitMs = Math.Max(0, (long)(DateTimeOffset.UtcNow - originAt).TotalMilliseconds);
        metrics.Add("reliable_chat_push_queue_wait_ms_total", waitMs);
        metrics.ObserveDurationMilliseconds("reliable_chat_push_queue_wait_ms", waitMs);
        metrics.Increment("reliable_chat_push_jobs_claimed");
        metrics.Add("reliable_chat_push_recipients_claimed", job.Recipients.Count);

        var validation = await ValidateAsync(job, job.Recipients, cancellationToken);
        var permitsByUser = GetActivePermits(validation, recipientById);
        var eligibleRecipients = job.Recipients
            .Where(recipient => permitsByUser.TryGetValue(recipient.UserId, out var permit) && permit.Eligible)
            .ToArray();
        var suppressed = permitsByUser.Values
            .Where(permit => !permit.Eligible)
            .Select(permit => permit.UserId)
            .ToHashSet();
        var retryByUser = new Dictionary<long, int>();
        var errorByUser = new Dictionary<long, string>();
        var deferredUserIds = new HashSet<long>();
        var currentDeviceIds = job.Recipients.ToDictionary(recipient => recipient.UserId, _ => new HashSet<Guid>());

        if (eligibleRecipients.Length > 0)
        {
            var initialDevices = await GetDevicesAsync(
                job,
                eligibleRecipients.Select(recipient => recipient.UserId),
                cancellationToken);
            UpdateCurrentDeviceIds(initialDevices, currentDeviceIds, eligibleRecipients.Select(recipient => recipient.UserId));
            var initialTargets = BuildTargets(initialDevices, recipientById);
            var payload = await BuildPayloadAsync(job, chatGuid, cancellationToken);

            foreach (var platformTargets in initialTargets.GroupBy(target => target.PushPlatform))
            {
                var queue = new Queue<IReadOnlyList<Services.ReliableChatPushTarget>>(
                    platformTargets.Chunk(500).Select(batch => (IReadOnlyList<Services.ReliableChatPushTarget>)batch));
                var attempted = new HashSet<(long UserId, Guid DeviceId, string TokenFingerprint)>();

                while (queue.TryDequeue(out var candidateBatch))
                {
                    cancellationToken.ThrowIfCancellationRequested();
                    var batchUserIds = candidateBatch.Select(target => target.UserId).Distinct().ToArray();
                    var latestDevices = await GetDevicesAsync(job, batchUserIds, cancellationToken);
                    UpdateCurrentDeviceIds(latestDevices, currentDeviceIds, batchUserIds);
                    var sendValidation = await ValidateAsync(
                        job,
                        batchUserIds.Select(userId => recipientById[userId]),
                        cancellationToken);
                    var sendPermits = GetActivePermits(sendValidation, recipientById);
                    foreach (var userId in batchUserIds)
                    {
                        if (sendPermits.TryGetValue(userId, out var permit) && !permit.Eligible)
                            suppressed.Add(userId);
                        else if (sendPermits.TryGetValue(userId, out permit) && permit.Eligible)
                            suppressed.Remove(userId);
                    }

                    var sendTargets = BuildTargets(latestDevices, recipientById)
                        .Where(target => target.PushPlatform == platformTargets.Key &&
                            batchUserIds.Contains(target.UserId) && !suppressed.Contains(target.UserId))
                        .Where(target => sendPermits.TryGetValue(target.UserId, out var permit) &&
                            permit.Eligible && HasSendBudget(permit))
                        .Where(target => !IsTerminalOrNotDue(target, recipientById[target.UserId]))
                        .Where(target => !attempted.Contains((target.UserId, target.DeviceId, target.TokenFingerprint)))
                        .ToArray();
                    if (sendTargets.Length == 0)
                    {
                        foreach (var userId in batchUserIds.Where(userId =>
                                     sendPermits.TryGetValue(userId, out var permit) && permit.Eligible &&
                                     !HasSendBudget(permit)))
                            deferredUserIds.Add(userId);
                        continue;
                    }

                    var dueUsers = sendTargets.Select(target => target.UserId).Distinct().ToArray();
                    var snapshot = await snapshots.GetAsync(job.ChatId, job.MessageId, dueUsers, cancellationToken);
                    if (snapshot != null)
                        suppressed.UnionWith(dueUsers.Except(snapshot.EligibleUserIds));

                    // Snapshot RPC time also counts against the lease and delivery deadline.
                    foreach (var userId in dueUsers)
                        if (!HasSendBudget(sendPermits[userId]))
                            deferredUserIds.Add(userId);
                    sendTargets = sendTargets.Where(target =>
                        !suppressed.Contains(target.UserId) && !deferredUserIds.Contains(target.UserId)).ToArray();
                    if (sendTargets.Length == 0)
                        continue;

                    var sendBatch = sendTargets.Take(500).ToArray();
                    foreach (var target in sendBatch)
                        attempted.Add((target.UserId, target.DeviceId, target.TokenFingerprint));
                    foreach (var remainingBatch in sendTargets.Skip(500).Chunk(500))
                        queue.Enqueue(remainingBatch);

                    var permitsForSend = sendPermits
                        .Where(pair => sendBatch.Any(target => target.UserId == pair.Key))
                        .ToDictionary(pair => pair.Key, pair => pair.Value);
                    var currentPayload = snapshot?.Message is { } current
                        ? payload with { Content = Services.ChatPushContent.From(current, snapshot.AttachmentCount) }
                        : payload;
                    var results = await SendBatchWithDeadlineAsync(sendBatch, currentPayload, cancellationToken);
                    var record = new RecordReliableChatPushDevicesRequest { EventId = job.EventId };
                    var unregisteredTargets = new List<Services.ReliableChatPushTarget>();
                    foreach (var result in results)
                    {
                        var recipient = recipientById[result.Target.UserId];
                        var outcome = result.Status switch
                        {
                            Services.ReliableChatPushSendStatus.Accepted => ReliableChatPushDeviceOutcome.Accepted,
                            Services.ReliableChatPushSendStatus.Permanent => ReliableChatPushDeviceOutcome.Permanent,
                            _ => ReliableChatPushDeviceOutcome.Transient,
                        };
                        record.Results.Add(new ReliableChatPushDeviceResult
                        {
                            UserId = result.Target.UserId,
                            LeaseToken = recipient.LeaseToken,
                            DeviceId = result.Target.DeviceId.ToString("D"),
                            TokenFingerprint = result.Target.TokenFingerprint,
                            Outcome = outcome,
                            RetryDelaySeconds = result.RetryDelaySeconds,
                            ErrorCode = result.ErrorCode ?? string.Empty,
                        });

                        if (result.Status == Services.ReliableChatPushSendStatus.Transient)
                        {
                            retryByUser[result.Target.UserId] = Math.Max(
                                retryByUser.GetValueOrDefault(result.Target.UserId), result.RetryDelaySeconds);
                            errorByUser[result.Target.UserId] = result.ErrorCode ?? "fcm_transient";
                        }
                        if (result.Status == Services.ReliableChatPushSendStatus.Permanent && result.ErrorCode == "unregistered")
                            unregisteredTargets.Add(result.Target);
                    }

                    // Persist FCM outcomes before token clearance or the next send batch.
                    await messagesClient.RecordReliableChatPushDevicesAsync(
                        record,
                        deadline: DateTime.UtcNow.Add(RpcTimeout),
                        cancellationToken: cancellationToken);
                    foreach (var target in unregisteredTargets)
                        await ClearUnregisteredTokenAsync(target, cancellationToken);

                    foreach (var pair in permitsForSend)
                    {
                        if (!HasSendBudget(pair.Value))
                            deferredUserIds.Add(pair.Key);
                    }
                }
            }
        }

        var finalValidation = await ValidateAsync(job, job.Recipients, cancellationToken);
        var finalPermits = GetActivePermits(finalValidation, recipientById);
        var completion = new CompleteReliableChatPushRequest { EventId = eventId.ToString("D") };
        foreach (var recipient in job.Recipients)
        {
            if (!finalPermits.TryGetValue(recipient.UserId, out var permit) || deferredUserIds.Contains(recipient.UserId))
                continue;
            var isSuppressed = !permit.Eligible || suppressed.Contains(recipient.UserId);
            var deviceIds = currentDeviceIds[recipient.UserId].Select(deviceId => deviceId.ToString("D")).ToArray();
            if (isSuppressed)
                metrics.Increment("reliable_chat_push_suppressed_recipients");
            if (retryByUser.TryGetValue(recipient.UserId, out var retryDelay))
                metrics.Increment("reliable_chat_push_retries_scheduled");

            completion.Recipients.Add(new ReliableChatPushRecipientResult
            {
                UserId = recipient.UserId,
                LeaseToken = recipient.LeaseToken,
                CurrentDeviceIds = { deviceIds },
                Suppressed = isSuppressed,
                RetryDelaySeconds = retryByUser.GetValueOrDefault(recipient.UserId),
                ErrorCode = errorByUser.GetValueOrDefault(recipient.UserId, string.Empty),
            });
        }
        if (completion.Recipients.Count > 0)
        {
            await messagesClient.CompleteReliableChatPushAsync(
                completion,
                deadline: DateTime.UtcNow.Add(RpcTimeout),
                cancellationToken: cancellationToken);
        }
    }

    private async Task<IReadOnlyList<Services.ReliableChatPushSendResult>> SendBatchWithDeadlineAsync(
        IReadOnlyList<Services.ReliableChatPushTarget> targets,
        Services.ReliableChatPushPayload payload,
        CancellationToken cancellationToken)
    {
        if (targets.Count == 0)
            return [];
        using var sendTimeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        sendTimeout.CancelAfter(FcmTimeout);
        try
        {
            return await firebaseService.SendReliableChatPushBatchAsync(targets, payload, sendTimeout.Token);
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            return targets.Select(target => Services.ReliableChatPushSendResult.Transient(
                target, 60, "fcm_timeout")).ToArray();
        }
    }

    private async Task<ValidateReliableChatPushRecipientsResponse> ValidateAsync(
        ReliableChatPushJob job,
        IEnumerable<ReliableChatPushRecipient> recipients,
        CancellationToken cancellationToken) =>
        await messagesClient.ValidateReliableChatPushRecipientsAsync(
            new ValidateReliableChatPushRecipientsRequest
            {
                EventId = job.EventId,
                ChatId = job.ChatId,
                MessageId = job.MessageId,
                Leases =
                {
                    recipients.Select(recipient => new ReliableChatPushLease
                    {
                        UserId = recipient.UserId,
                        LeaseToken = recipient.LeaseToken,
                    })
                },
            },
            deadline: DateTime.UtcNow.Add(RpcTimeout),
            cancellationToken: cancellationToken);

    private async Task<GetDevicesWithFirebaseTokensResponse> GetDevicesAsync(
        ReliableChatPushJob job,
        IEnumerable<long> userIds,
        CancellationToken cancellationToken)
    {
        var boundedIds = userIds.Distinct().ToArray();
        if (boundedIds.Length == 0)
            return new GetDevicesWithFirebaseTokensResponse();
        return await usersClient.GetDevicesWithFirebaseTokensAsync(
            new GetDevicesWithFirebaseTokensRequest
            {
                UserIds = { boundedIds },
                ChatId = job.ChatId,
            },
            deadline: DateTime.UtcNow.Add(RpcTimeout),
            cancellationToken: cancellationToken);
    }

    private static IReadOnlyList<Services.ReliableChatPushTarget> BuildTargets(
        GetDevicesWithFirebaseTokensResponse response,
        IReadOnlyDictionary<long, ReliableChatPushRecipient> recipientById)
    {
        var targets = new List<Services.ReliableChatPushTarget>(response.Tokens.Count);
        foreach (var token in Services.PushDevices.Unambiguous(response.Tokens))
        {
            if (!Guid.TryParse(token.DeviceId, out var deviceId) ||
                !recipientById.TryGetValue(token.UserId, out var recipient))
                continue;
            var fingerprint = Fingerprint(token.FirebaseToken);
            var previous = recipient.DeviceStates.FirstOrDefault(device =>
                device.DeviceId == deviceId.ToString("D") && device.TokenFingerprint == fingerprint);
            targets.Add(new Services.ReliableChatPushTarget(
                token.UserId,
                deviceId,
                token.FirebaseToken,
                fingerprint,
                token.PushPlatform,
                previous?.Attempts ?? 0,
                token.RegistrationId));
        }
        return targets;
    }

    private static void UpdateCurrentDeviceIds(
        GetDevicesWithFirebaseTokensResponse response,
        IDictionary<long, HashSet<Guid>> currentDeviceIds,
        IEnumerable<long> queriedUserIds)
    {
        var userIds = queriedUserIds.ToHashSet();
        foreach (var userId in userIds)
            if (currentDeviceIds.TryGetValue(userId, out var deviceIds))
                deviceIds.Clear();
        foreach (var token in Services.PushDevices.Unambiguous(response.Tokens))
        {
            if (userIds.Contains(token.UserId) && Guid.TryParse(token.DeviceId, out var deviceId) &&
                currentDeviceIds.TryGetValue(token.UserId, out var deviceIds))
                deviceIds.Add(deviceId);
        }
    }

    private static Dictionary<long, ReliableChatPushPermit> GetActivePermits(
        ValidateReliableChatPushRecipientsResponse response,
        IReadOnlyDictionary<long, ReliableChatPushRecipient> recipientById)
    {
        var now = DateTimeOffset.UtcNow;
        var permits = new Dictionary<long, ReliableChatPushPermit>();
        foreach (var permit in response.Permits)
        {
            if (!recipientById.TryGetValue(permit.UserId, out var recipient) ||
                !string.Equals(permit.LeaseToken, recipient.LeaseToken, StringComparison.Ordinal) ||
                permit.LeaseUntil is null || permit.DeliveryDeadline is null)
                continue;
            if (permit.LeaseUntil.ToDateTimeOffset() <= now || permit.DeliveryDeadline.ToDateTimeOffset() <= now)
                continue;
            permits[permit.UserId] = permit;
        }
        return permits;
    }

    private static bool HasSendBudget(ReliableChatPushPermit permit)
    {
        var stopAt = permit.LeaseUntil.ToDateTimeOffset() < permit.DeliveryDeadline.ToDateTimeOffset()
            ? permit.LeaseUntil.ToDateTimeOffset()
            : permit.DeliveryDeadline.ToDateTimeOffset();
        return stopAt - DateTimeOffset.UtcNow > FcmTimeout.Add(TimeSpan.FromSeconds(1));
    }

    private static bool IsTerminalOrNotDue(
        Services.ReliableChatPushTarget target,
        ReliableChatPushRecipient recipient)
    {
        var previous = recipient.DeviceStates.FirstOrDefault(device => device.DeviceId == target.DeviceId.ToString("D"));
        if (previous is null || previous.TokenFingerprint != target.TokenFingerprint)
            return false;
        if (previous.Status is 1 or 2)
            return true;
        return previous.NextAttemptAt is not null && previous.NextAttemptAt.ToDateTimeOffset() > DateTimeOffset.UtcNow;
    }

    private static string Fingerprint(string token) =>
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(token))).ToLowerInvariant();

    private async Task<Services.ReliableChatPushPayload> BuildPayloadAsync(
        ReliableChatPushJob job,
        Guid chatGuid,
        CancellationToken cancellationToken)
    {
        var senderName = "Unknown";
        var senderAvatarUrl = string.Empty;
        if (job.Message.SenderId > 0)
        {
            var senderCall = usersClient.GetByIdAsync(
                new GetByIdRequest { UserId = job.Message.SenderId },
                deadline: DateTime.UtcNow.Add(RpcTimeout),
                cancellationToken: cancellationToken);
            var chatCall = messagesApiClient.GetChatInfoAsync(
                new GetChatInfoRequest { ChatId = chatGuid.ToString("D") },
                deadline: DateTime.UtcNow.Add(RpcTimeout),
                cancellationToken: cancellationToken);
            await Task.WhenAll(senderCall.ResponseAsync, chatCall.ResponseAsync);
            var user = senderCall.ResponseAsync.Result.User;
            if (user is not null)
            {
                senderName = $"{user.FirstName} {user.LastName}".Trim();
                if (string.IsNullOrWhiteSpace(senderName))
                    senderName = string.IsNullOrWhiteSpace(user.Username) ? "Unknown" : user.Username;
                senderAvatarUrl = user.ProfilePicturePreview;
            }

            return MakePayload(job, senderName, senderAvatarUrl, chatCall.ResponseAsync.Result);
        }

        var remoteChat = await messagesApiClient.GetChatInfoAsync(
            new GetChatInfoRequest { ChatId = chatGuid.ToString("D") },
            deadline: DateTime.UtcNow.Add(RpcTimeout),
            cancellationToken: cancellationToken);
        return MakePayload(job, senderName, senderAvatarUrl, remoteChat);
    }

    private static Services.ReliableChatPushPayload MakePayload(
        ReliableChatPushJob job,
        string senderName,
        string senderAvatarUrl,
        GetChatInfoResponse chat)
    {
        return new Services.ReliableChatPushPayload(
            Guid.Parse(job.EventId),
            job.LocalOriginAt.ToDateTimeOffset(),
            job.ChatId,
            job.MessageId,
            job.Message.SenderId,
            senderName,
            senderAvatarUrl,
            chat.Title ?? string.Empty,
            chat.Picture ?? string.Empty,
            chat.IsGroupChat,
            Services.ChatPushContent.From(job.Message, job.AttachmentCount));
    }

    private async Task ClearUnregisteredTokenAsync(
        Services.ReliableChatPushTarget target,
        CancellationToken cancellationToken)
    {
        try
        {
            await usersClient.ClearFirebaseTokenIfMatchesAsync(
                new ClearFirebaseTokenIfMatchesRequest
                {
                    DeviceId = target.DeviceId.ToString("D"),
                    UserId = target.UserId,
                    ExpectedToken = target.Token,
                },
                deadline: DateTime.UtcNow.Add(RpcTimeout),
                cancellationToken: cancellationToken);
        }
        catch (Exception exception) when (exception is not OperationCanceledException)
        {
            logger.LogWarning(
                "Unable to clear an unregistered token for DeviceId={DeviceId}, UserId={UserId}, ErrorType={ErrorType}",
                target.DeviceId, target.UserId, exception.GetType().Name);
        }
    }

}
