using BarkFluff.Proto.Users;

namespace Barkfluff.CloudMessaging.Services;

public sealed record ReliableChatPushTarget(
    long UserId,
    Guid DeviceId,
    string Token,
    string TokenFingerprint,
    PushPlatform PushPlatform,
    int Attempts = 0);

public sealed record ReliableChatPushPayload(
    Guid EventId,
    DateTimeOffset LocalOriginAt,
    string ChatId,
    long MessageId,
    long SenderId,
    string SenderName,
    string SenderAvatarUrl,
    string ChatTitle,
    string ChatAvatarUrl,
    bool IsGroupChat,
    int AttachmentType,
    string ImagePreviewUrl,
    string MessageText,
    int AttachmentCount);

public enum ReliableChatPushSendStatus
{
    Accepted,
    Transient,
    Permanent,
}

public sealed record ReliableChatPushSendResult(
    ReliableChatPushTarget Target,
    ReliableChatPushSendStatus Status,
    int RetryDelaySeconds = 0,
    string? ErrorCode = null)
{
    public static ReliableChatPushSendResult Accepted(ReliableChatPushTarget target) =>
        new(target, ReliableChatPushSendStatus.Accepted);

    public static ReliableChatPushSendResult Transient(
        ReliableChatPushTarget target,
        int retryDelaySeconds,
        string errorCode) =>
        new(target, ReliableChatPushSendStatus.Transient, retryDelaySeconds, errorCode);

    public static ReliableChatPushSendResult Permanent(ReliableChatPushTarget target, string errorCode) =>
        new(target, ReliableChatPushSendStatus.Permanent, ErrorCode: errorCode);
}
