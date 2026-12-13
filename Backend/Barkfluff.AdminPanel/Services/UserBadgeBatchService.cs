using BarkFluff.Proto.Users;

namespace Barkfluff.AdminPanel.Services;

public sealed record UserBadgeData(int Id, string Name, string Description, string ImageUrl, string MiniImageUrl);

public sealed record AssignedUserBadgeData(
    UserBadgeData Badge,
    int Priority,
    DateTime? AssignedDate,
    bool IsPrimary);

public sealed record UserBadgeBatchFailure(int BadgeId, string Operation, string Message);

public sealed record UserBadgeBatchResult(
    IReadOnlyList<AssignedUserBadgeData> Added,
    IReadOnlyList<int> Removed,
    IReadOnlyList<UserBadgeBatchFailure> Failed);

public sealed class UserBadgeBatchService(UsersServerApi.UsersServerApiClient usersClient)
{
    public async Task<UserBadgeBatchResult> ApplyAsync(
        long userId,
        IReadOnlyList<int> add,
        IReadOnlyList<int> remove,
        CancellationToken cancellationToken = default)
    {
        var removed = new List<int>();
        var added = new List<AssignedUserBadgeData>();
        var failed = new List<UserBadgeBatchFailure>();

        foreach (var badgeId in remove)
        {
            try
            {
                var response = await usersClient.RemoveUserBadgeAsync(
                    new RemoveUserBadgeRequest { UserId = userId, BadgeId = badgeId },
                    cancellationToken: cancellationToken);
                if (response.Success)
                    removed.Add(badgeId);
                else
                    failed.Add(new UserBadgeBatchFailure(badgeId, "remove", "Бейдж не снят"));
            }
            catch (Grpc.Core.RpcException ex) when (ex.StatusCode != Grpc.Core.StatusCode.Cancelled)
            {
                failed.Add(new UserBadgeBatchFailure(badgeId, "remove", ex.Status.Detail));
            }
        }

        foreach (var badgeId in add)
        {
            try
            {
                var response = await usersClient.AssignUserBadgeAsync(
                    new AssignUserBadgeRequest { UserId = userId, BadgeId = badgeId, Priority = 1000 },
                    cancellationToken: cancellationToken);
                added.Add(new AssignedUserBadgeData(
                    new UserBadgeData(
                        response.UserBadge.Badge.Id,
                        response.UserBadge.Badge.Name,
                        response.UserBadge.Badge.Description,
                        response.UserBadge.Badge.ImageUrl,
                        response.UserBadge.Badge.MiniImageUrl),
                    response.UserBadge.Priority,
                    response.UserBadge.AssignedDate?.ToDateTime(),
                    response.UserBadge.IsPrimary));
            }
            catch (Grpc.Core.RpcException ex) when (ex.StatusCode != Grpc.Core.StatusCode.Cancelled)
            {
                failed.Add(new UserBadgeBatchFailure(badgeId, "add", ex.Status.Detail));
            }
        }

        return new UserBadgeBatchResult(added, removed, failed);
    }
}
