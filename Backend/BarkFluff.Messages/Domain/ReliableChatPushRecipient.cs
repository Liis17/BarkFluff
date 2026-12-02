namespace BarkFluff.Messages.Domain;

public class ReliableChatPushRecipient
{
    public long Id { get; set; }

    public Guid EventId { get; set; }

    public ReliableChatPushMessage Message { get; set; } = null!;

    public long UserId { get; set; }

    public ReliableChatPushRecipientStatus Status { get; set; }

    public int Attempts { get; set; }

    public DateTime NextAttemptAtUtc { get; set; }

    public DateTime? LeaseUntilUtc { get; set; }

    public Guid? LeaseToken { get; set; }

    public string? LastErrorCode { get; set; }

    public List<ReliableChatPushDevice> Devices { get; set; } = [];
}

public enum ReliableChatPushRecipientStatus
{
    Pending = 0,
    Completed = 1,
    Suppressed = 2,
    Expired = 3,
}
