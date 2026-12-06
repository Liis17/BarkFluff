namespace BarkFluff.Updates.Features.SubscribeSecretChatResolutions;

using MediatR;

public record SecretChatInviteResolvedElsewhereNotification(
    string InviteGroupId,
    string InviteId,
    long RecipientUserId,
    Guid TargetDeviceId,
    Guid WinnerDeviceId,
    bool Accepted) : INotification;
