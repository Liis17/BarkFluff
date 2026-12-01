namespace BarkFluff.Messages.Persistence.Services.Dtos;

public sealed record ReliableChatPushClaimedJob(
    Guid EventId,
    Guid ChatId,
    long MessageId,
    byte[] MessagePayload,
    int AttachmentCount,
    DateTime LocalOriginAtUtc,
    DateTime DeliveryDeadlineUtc,
    IReadOnlyList<ReliableChatPushClaimedRecipient> Recipients);

public sealed record ReliableChatPushClaimedRecipient(
    long UserId,
    Guid LeaseToken,
    DateTime LeaseUntilUtc,
    IReadOnlyList<ReliableChatPushClaimedDevice> DeviceStates);

public sealed record ReliableChatPushClaimedDevice(
    Guid DeviceId,
    string TokenFingerprint,
    int Status,
    int Attempts,
    DateTime? NextAttemptAtUtc);

public sealed record ReliableChatPushLeaseData(long UserId, Guid LeaseToken);

public sealed record ReliableChatPushPermitData(
    long UserId,
    Guid LeaseToken,
    bool Eligible,
    DateTime LeaseUntilUtc,
    DateTime DeliveryDeadlineUtc);

public sealed record ReliableChatPushDeviceAttemptResult(
    long UserId,
    Guid LeaseToken,
    Guid DeviceId,
    string TokenFingerprint,
    int Outcome,
    int RetryDelaySeconds,
    string? ErrorCode);

public sealed record ReliableChatPushRecipientCompletionResult(
    long UserId,
    Guid LeaseToken,
    IReadOnlyList<Guid> CurrentDeviceIds,
    bool Suppressed,
    int RetryDelaySeconds,
    string? ErrorCode);
