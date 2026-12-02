using BarkFluff.Proto.Users;

namespace Barkfluff.AdminPanel.Services;

public sealed record UserSearchEntry(User User, AccountRestrictionInfo? Restriction);

public sealed record UserSearchResult(IEnumerable<UserSearchEntry> Users, int TotalCount);

public sealed class UserSearchService(UsersServerApi.UsersServerApiClient usersClient)
{
    public async Task<UserSearchResult> SearchAsync(string? query, string? statusFilter, int? offset, int? size)
    {
        var request = new SearchUsersServerRequest
        {
            Query = query ?? string.Empty,
            Offset = offset ?? 0,
            Size = size ?? 50
        };
        // Pending deletion and deleted accounts are shown only in their own filters.
        request.StatusFilters.AddRange(statusFilter switch
        {
            "blocked" => new[] { AccountStatus.Blocked },
            "pending_deletion" => new[] { AccountStatus.PendingDeletion },
            "deleted" => new[] { AccountStatus.Deleted },
            _ => new[] { AccountStatus.Active, AccountStatus.Blocked }
        });

        var response = await usersClient.SearchUsersServerAsync(request);
        var restrictions = response.Results
            .Where(result => result.User is not null)
            .ToDictionary(result => result.User.Id, result => result.Restriction);
        var users = response.Users.Select(user => new UserSearchEntry(user, restrictions.GetValueOrDefault(user.Id)));
        return new UserSearchResult(users, response.TotalCount);
    }
}
