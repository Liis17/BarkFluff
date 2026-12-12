using BarkFluff.Proto.Users;
using BarkFluff.Users.Mapping;
using BarkFluff.Users.Persistence.Services;

using Google.Protobuf.WellKnownTypes;

using MediatR;

namespace BarkFluff.Users.Features.SearchUsersServer;

public class SearchUsersServerQueryHandler : IRequestHandler<SearchUsersServerQuery, SearchUsersServerResponse>
{
    private readonly UsersStorage _usersStorage;
    private readonly BadgeStorage _badgeStorage;
    private readonly ILogger<SearchUsersServerQueryHandler> _logger;

    public SearchUsersServerQueryHandler(UsersStorage usersStorage, BadgeStorage badgeStorage, ILogger<SearchUsersServerQueryHandler> logger)
    {
        _usersStorage = usersStorage;
        _badgeStorage = badgeStorage;
        _logger = logger;
    }

    public async Task<SearchUsersServerResponse> Handle(SearchUsersServerQuery request, CancellationToken cancellationToken)
    {
        if (request.Size <= 0)
            return new SearchUsersServerResponse();

        if (request.Size > 50)
            request.Size = 50;

        var statusFilters = ResolveStatusFilters(request);

        List<Domain.User> users;
        int totalCount;

        if (string.IsNullOrWhiteSpace(request.Query))
        {
            var allResult = await _usersStorage.GetAllUsersDescending(request.Offset, request.Size, statusFilters);
            users = allResult.Users;
            totalCount = allResult.TotalCount;
        }
        else if (long.TryParse(request.Query.Trim(), out var userId))
        {
            var user = await _usersStorage.GetById(userId);

            if (user is null || user.IsDraft || user.IsBot
                || (statusFilters is not null && !statusFilters.Contains(user.AccountStatus)))
                return new SearchUsersServerResponse { TotalCount = 0 };

            users = new List<Domain.User> { user };
            totalCount = 1;
        }
        else
        {
            // Админ-панели требуется полная видимость — настройки приватности (SearchVisible)
            // здесь сознательно игнорируются.
            var usersResult = await _usersStorage.SearchUsersByTrigram(
                request.Query, request.Offset, request.Size,
                respectSearchVisibility: false, excludeBots: true,
                statusFilters: statusFilters);
            users = usersResult.Users;
            totalCount = Math.Max(usersResult.TotalCount, 0);
        }

        // Конвертируем и загружаем бейджи всех пользователей одним батч-запросом
        var badgesByUser = await _badgeStorage.GetBadgesForUsersAsync(users.Select(u => u.Id).ToList());

        var protoUsers = new List<User>();
        foreach (var user in users)
        {
            var protoUser = user.ToGrpc();

            if (user.AccountStatus == Domain.AccountStatus.Active && badgesByUser.TryGetValue(user.Id, out var badges))
            {
                foreach (var ub in badges)
                {
                    protoUser.Badges.Add(new UserBadge
                    {
                        Badge = new Badge
                        {
                            Id = ub.Badge.Id,
                            Name = ub.Badge.Name,
                            Description = ub.Badge.Description ?? string.Empty,
                            ImageUrl = ub.Badge.ImageUrl ?? string.Empty,
                            MiniImageUrl = ub.Badge.MiniImageUrl ?? string.Empty,
                            IsActive = ub.Badge.IsActive,
                            CreatedDate = Timestamp.FromDateTime(DateTime.SpecifyKind(ub.Badge.CreatedDate, DateTimeKind.Utc))
                        },
                        Priority = ub.Priority,
                        AssignedDate = Timestamp.FromDateTime(DateTime.SpecifyKind(ub.AssignedDate, DateTimeKind.Utc)),
                        IsPrimary = ub.IsPrimary
                    });
                }
            }

            protoUsers.Add(protoUser);
        }

        var results = users.Select((user, index) => new SearchUserServerResult
        {
            User = protoUsers[index],
            Restriction = user.ToRestrictionInfo(),
        });

        return new SearchUsersServerResponse
        {
            Users = { protoUsers },
            TotalCount = totalCount,
            Results = { results },
        };
    }

    // Непустой StatusFilters задаёт набор статусов; иначе действует одиночный StatusFilter; без обоих фильтра нет.
    private static IReadOnlyCollection<Domain.AccountStatus>? ResolveStatusFilters(SearchUsersServerQuery request)
    {
        if (request.StatusFilters.Count > 0)
            return request.StatusFilters.Select(ToDomainStatus).Distinct().ToArray();

        return request.StatusFilter is { } status ? [ToDomainStatus(status)] : null;
    }

    private static Domain.AccountStatus ToDomainStatus(BarkFluff.Proto.Users.AccountStatus status) =>
        (Domain.AccountStatus)(int)status;
}
