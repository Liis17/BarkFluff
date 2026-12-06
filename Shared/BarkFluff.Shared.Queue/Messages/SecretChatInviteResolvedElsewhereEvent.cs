namespace BarkFluff.Shared.Queue.Messages;

/// <summary>
/// Группа инвайтов закрыта другим устройством получателя (первый accept/reject).
/// Updates рассылает по device-scope подписке SubscribeSecretChatResolutions на TargetDeviceId.
/// InviteId — инвайт именно этого устройства, его нужно удалить локально.
/// </summary>
public class SecretChatInviteResolvedElsewhereEvent
{
    public string InviteGroupId { get; set; } = string.Empty;

    public string InviteId { get; set; } = string.Empty;

    public long RecipientUserId { get; set; }

    public Guid TargetDeviceId { get; set; }

    public Guid WinnerDeviceId { get; set; }

    public bool Accepted { get; set; }
}
