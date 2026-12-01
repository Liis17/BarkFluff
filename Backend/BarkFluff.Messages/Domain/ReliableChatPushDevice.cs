namespace BarkFluff.Messages.Domain;

public class ReliableChatPushDevice
{
    public long Id { get; set; }

    public long RecipientId { get; set; }

    public ReliableChatPushRecipient Recipient { get; set; } = null!;

    public Guid DeviceId { get; set; }

    public string TokenFingerprint { get; set; } = string.Empty;

    public ReliableChatPushDeviceStatus Status { get; set; }

    public int Attempts { get; set; }

    public Guid? LastAttemptLeaseToken { get; set; }

    public DateTime? NextAttemptAtUtc { get; set; }

    public DateTime? LastAttemptAtUtc { get; set; }

    public string? LastErrorCode { get; set; }
}

public enum ReliableChatPushDeviceStatus
{
    Transient = 0,
    Accepted = 1,
    Permanent = 2,
    Suppressed = 3,
}
