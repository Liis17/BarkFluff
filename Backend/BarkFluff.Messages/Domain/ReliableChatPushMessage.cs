namespace BarkFluff.Messages.Domain;

public class ReliableChatPushMessage
{
    public Guid EventId { get; set; }

    public Guid ChatId { get; set; }

    public long MessageId { get; set; }

    public byte[] MessagePayload { get; set; } = [];

    public int AttachmentCount { get; set; }

    public bool PayloadRetained { get; set; } = true;

    public DateTime LocalOriginAtUtc { get; set; }

    public DateTime EnqueuedAtUtc { get; set; }

    public List<ReliableChatPushRecipient> Recipients { get; set; } = [];
}
