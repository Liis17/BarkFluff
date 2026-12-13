using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Users;

namespace BarkFluff.Messages.Features.Shared;

internal static class PrivacyPermissionGuard
{
    /// <summary>
    /// Проверяет разрешение приватности получателя. Разрешено только ALL: FRIENDS трактуется как NONE,
    /// т.к. системы друзей нет. Сам себе действие не запрещается. Вызывать только для локальных пользователей,
    /// у удалённых (федеративных) privacy недоступна.
    /// </summary>
    public static async Task EnsureAllowedAsync(
        UsersServerApi.UsersServerApiClient usersClient,
        long senderUserId,
        long recipientUserId,
        Func<PrivacySettings, ProfileFieldVisibility> permission,
        CancellationToken cancellationToken)
    {
        if (recipientUserId == senderUserId)
        {
            return;
        }

        var response = await usersClient.GetUserPrivacyAsync(
            new GetUserPrivacyRequest { UserId = recipientUserId },
            cancellationToken: cancellationToken);

        if (permission(response.Settings ?? new PrivacySettings()) != ProfileFieldVisibility.All)
        {
            throw new UserPrivacyRestrictedException();
        }
    }
}
