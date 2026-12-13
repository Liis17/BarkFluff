using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Features.Shared;

internal static class SecretInviteGroupCloser
{
    /// <summary>
    /// Закрывает группу инвайтов, на которую ответило устройство (accept или reject). Инвайт без группы не затрагивается
    /// (возвращает null). Атомарный DEL группы в Redis выигрывает только первое устройство: остальные получают
    /// SecretInviteNotFoundException. Вызывать после ConsumeInviteAsync собственного инвайта и до резолюции отправителю.
    /// </summary>
    public static async Task<SecretInviteGroupRecord?> ClaimAsync(SecretMessageBuffer buffer, SecretInviteRecord invite)
    {
        if (string.IsNullOrEmpty(invite.InviteGroupId))
        {
            return null;
        }

        var group = await buffer.GetInviteGroupAsync(invite.InviteGroupId);
        if (group is null || !await buffer.TryClaimInviteGroupAsync(invite.InviteGroupId))
        {
            throw new SecretInviteNotFoundException();
        }

        return group;
    }

    /// <summary>
    /// Best-effort после резолюции отправителю: удаляет инвайты остальных устройств группы из буфера и публикует
    /// каждому resolved_elsewhere. Сбой не отменяет уже принятый ответ: оставшиеся инвайты истекут по TTL, а клиенты
    /// сверяют свои приглашения через ListPendingSecretChatInvites.
    /// </summary>
    public static async Task NotifyOtherDevicesAsync(
        SecretMessageBuffer buffer,
        SecretMessageQueueSender queueSender,
        SecretInviteGroupRecord? group,
        SecretInviteRecord invite,
        bool accepted,
        ILogger logger)
    {
        if (group is null)
        {
            return;
        }

        var otherMembers = group.Members
            .Where(member => member.RecipientDeviceId != invite.RecipientDeviceId)
            .ToList();

        try
        {
            await buffer.RemoveInvitesAsync(otherMembers);
        }
        catch (Exception ex)
        {
            logger.LogWarning(ex, "Не удалось удалить инвайты других устройств группы {GroupId}", group.GroupId);
        }

        foreach (var member in otherMembers)
        {
            try
            {
                await queueSender.SendInviteResolvedElsewhere(
                    group.GroupId,
                    member.InviteId,
                    invite.RecipientUserId,
                    member.RecipientDeviceId,
                    invite.RecipientDeviceId,
                    accepted);
            }
            catch (Exception ex)
            {
                logger.LogWarning(ex, "Не удалось уведомить устройство {DeviceId} о закрытии группы {GroupId}",
                    member.RecipientDeviceId, group.GroupId);
            }
        }
    }
}
