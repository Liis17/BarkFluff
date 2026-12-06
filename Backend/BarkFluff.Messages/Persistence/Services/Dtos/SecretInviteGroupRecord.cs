namespace BarkFluff.Messages.Persistence.Services.Dtos;

/// <summary>
/// Группа инвайтов секретного чата: по одному инвайту на каждое устройство получателя.
/// Хранится в Redis до первого ответа (accept/reject) или истечения TTL.
/// </summary>
public class SecretInviteGroupRecord
{
    public string GroupId { get; set; } = string.Empty;

    public long SenderUserId { get; set; }

    public Guid SenderDeviceId { get; set; }

    public long RecipientUserId { get; set; }

    public DateTime SentAt { get; set; }

    public List<SecretInviteGroupMember> Members { get; set; } = new();
}

public class SecretInviteGroupMember
{
    public Guid RecipientDeviceId { get; set; }

    public string InviteId { get; set; } = string.Empty;
}
