using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Features.Shared;

internal static class SecretInviteGroupCloser
{
    /// <summary>
    /// Закрывает группу инвайтов, на которую ответило устройство (accept или reject).
    /// Инвайт без группы не затрагивается. Атомарный DEL группы в Redis выигрывает только первое устройство:
    /// остальные получают SecretInviteNotFoundException. Инвайты остальных устройств удаляются из буфера,
    /// каждому такому устройству публикуется resolved_elsewhere. Вызывать после ConsumeInviteAsync собственного инвайта.
    /// </summary>
    public static async Task CloseAsync(
        SecretMessageBuffer buffer,
        SecretMessageQueueSender queueSender,
        SecretInviteRecord invite,
        bool accepted)
    {
        if (string.IsNullOrEmpty(invite.InviteGroupId))
        {
            return;
        }

        var group = await buffer.GetInviteGroupAsync(invite.InviteGroupId);
        if (group is null || !await buffer.TryClaimInviteGroupAsync(invite.InviteGroupId))
        {
            throw new SecretInviteNotFoundException();
        }

        var otherMembers = group.Members
            .Where(member => member.RecipientDeviceId != invite.RecipientDeviceId)
            .ToList();

        await buffer.RemoveInvitesAsync(otherMembers);

        foreach (var member in otherMembers)
        {
            await queueSender.SendInviteResolvedElsewhere(
                group.GroupId,
                member.InviteId,
                invite.RecipientUserId,
                member.RecipientDeviceId,
                invite.RecipientDeviceId,
                accepted);
        }
    }
}
