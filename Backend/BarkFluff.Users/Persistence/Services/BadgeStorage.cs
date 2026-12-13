using BarkFluff.Users.Domain;
using BarkFluff.Users.Features.Badges;
using BarkFluff.Users.Persistence.Contexts;

using Grpc.Core;
using Microsoft.EntityFrameworkCore;
using Npgsql;

namespace BarkFluff.Users.Persistence.Services;

public class BadgeStorage
{
    private readonly UsersContext _usersContext;

    public BadgeStorage(UsersContext usersContext)
    {
        _usersContext = usersContext;
    }

    public async Task<List<UserBadge>> GetUserBadgesAsync(long userId, int? limit = null)
    {
        var query = _usersContext.UserBadges
            .Include(ub => ub.Badge)
            .Where(ub => ub.UserId == userId && ub.Badge.IsActive)
            .OrderBy(ub => ub.Priority)
            .ThenBy(ub => ub.AssignedDate);

        if (limit.HasValue)
        {
            query = (IOrderedQueryable<UserBadge>)query.Take(limit.Value);
        }

        return await query.ToListAsync();
    }

    public async Task<Dictionary<long, List<UserBadge>>> GetBadgesForUsersAsync(List<long> userIds)
    {
        if (userIds.Count == 0)
            return new Dictionary<long, List<UserBadge>>();

        var badges = await _usersContext.UserBadges
            .Include(ub => ub.Badge)
            .Where(ub => userIds.Contains(ub.UserId) && ub.Badge.IsActive)
            .OrderBy(ub => ub.Priority)
            .ThenBy(ub => ub.AssignedDate)
            .ToListAsync();

        return badges
            .GroupBy(ub => ub.UserId)
            .ToDictionary(g => g.Key, g => g.ToList());
    }

    public async Task<UserBadge> AssignBadgeToUserAsync(long userId, int badgeId, int priority)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);
        AccountRestrictionGuard.EnsureActive(user);
        var userBadge = new UserBadge
        {
            UserId = userId,
            BadgeId = badgeId,
            Priority = priority,
            AssignedDate = DateTime.UtcNow
        };

        await _usersContext.UserBadges.AddAsync(userBadge);
        await _usersContext.SaveChangesAsync();

        // Загружаем связанный бадж для возврата
        await _usersContext.Entry(userBadge).Reference(ub => ub.Badge).LoadAsync();

        return userBadge;
    }

    public async Task<bool> RemoveBadgeFromUserAsync(long userId, int badgeId)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);
        AccountRestrictionGuard.EnsureActive(user);
        var userBadge = await _usersContext.UserBadges
            .FirstOrDefaultAsync(ub => ub.UserId == userId && ub.BadgeId == badgeId);

        if (userBadge == null)
        {
            return false;
        }

        _usersContext.UserBadges.Remove(userBadge);
        await _usersContext.SaveChangesAsync();

        return true;
    }

    public async Task<UserBadge?> SetPrimaryBadgeAsync(long userId, int badgeId, CancellationToken cancellationToken = default)
    {
        var user = await _usersContext.Users.AsNoTracking()
            .FirstOrDefaultAsync(x => x.Id == userId, cancellationToken);
        AccountRestrictionGuard.EnsureActive(user);

        if (badgeId == 0)
        {
            await _usersContext.UserBadges
                .Where(ub => ub.UserId == userId && ub.IsPrimary)
                .ExecuteUpdateAsync(update => update.SetProperty(ub => ub.IsPrimary, false), cancellationToken);

            return null;
        }

        var strategy = _usersContext.Database.CreateExecutionStrategy();
        return await strategy.ExecuteAsync(() => SetPrimaryBadgeWithRetryAsync(userId, badgeId, cancellationToken));
    }

    private async Task<UserBadge?> SetPrimaryBadgeWithRetryAsync(long userId, int badgeId, CancellationToken cancellationToken)
    {
        for (var attempt = 1; attempt <= 2; attempt++)
        {
            await using var transaction = await _usersContext.Database.BeginTransactionAsync(cancellationToken);
            try
            {
                // Блокировка строки синхронизирует выбор с параллельной деактивацией бейджа.
                var activeBadge = await _usersContext.Badges
                    .FromSqlInterpolated($"SELECT * FROM \"Badges\" WHERE \"Id\" = {badgeId} AND \"IsActive\" = TRUE FOR SHARE")
                    .AsNoTracking()
                    .ToListAsync(cancellationToken);
                if (activeBadge.Count == 0)
                {
                    throw new BadgeException(StatusCode.NotFound, "Активный бейдж не найден у пользователя");
                }

                await _usersContext.UserBadges
                    .Where(ub => ub.UserId == userId && ub.IsPrimary)
                    .ExecuteUpdateAsync(update => update.SetProperty(ub => ub.IsPrimary, false), cancellationToken);

                var updated = await _usersContext.UserBadges
                    .Where(ub => ub.UserId == userId && ub.BadgeId == badgeId && ub.Badge.IsActive)
                    .ExecuteUpdateAsync(update => update.SetProperty(ub => ub.IsPrimary, true), cancellationToken);

                if (updated == 0)
                {
                    throw new BadgeException(StatusCode.NotFound, "Активный бейдж не найден у пользователя");
                }

                var primaryBadge = await _usersContext.UserBadges
                    .AsNoTracking()
                    .Include(ub => ub.Badge)
                    .SingleAsync(ub => ub.UserId == userId && ub.BadgeId == badgeId, cancellationToken);

                await transaction.CommitAsync(cancellationToken);
                return primaryBadge;
            }
            catch (Exception ex) when (IsPrimaryBadgeUniqueViolation(ex))
            {
                await transaction.RollbackAsync(cancellationToken);
                if (attempt == 2)
                {
                    throw new BadgeException(StatusCode.Aborted, "Основной бейдж изменился параллельно; повторите запрос");
                }
            }
        }

        throw new BadgeException(StatusCode.Aborted, "Не удалось установить основной бейдж");
    }

    public async Task<UserBadge?> UpdateUserBadgePriorityAsync(long userId, int badgeId, int newPriority)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);
        AccountRestrictionGuard.EnsureActive(user);
        var userBadge = await _usersContext.UserBadges
            .Include(ub => ub.Badge)
            .FirstOrDefaultAsync(ub => ub.UserId == userId && ub.BadgeId == badgeId);

        if (userBadge == null)
        {
            return null;
        }

        userBadge.Priority = newPriority;
        await _usersContext.SaveChangesAsync();

        return userBadge;
    }

    public async Task<Badge> CreateBadgeAsync(Badge badge)
    {
        badge.CreatedDate = DateTime.UtcNow;
        badge.IsActive = true;

        await _usersContext.Badges.AddAsync(badge);
        await _usersContext.SaveChangesAsync();

        return badge;
    }

    public async Task<List<Badge>> GetAllBadgesAsync(bool includeInactive = false)
    {
        var query = _usersContext.Badges.AsQueryable();

        if (!includeInactive)
        {
            query = query.Where(b => b.IsActive);
        }

        return await query.OrderBy(b => b.Name).ToListAsync();
    }

    public Task<Badge?> UpdateBadgeAsync(
        int id,
        string name,
        string description,
        string imageUrl,
        bool isActive,
        string? miniImageUrl,
        CancellationToken cancellationToken = default)
    {
        if (!_usersContext.Database.IsRelational())
        {
            return UpdateBadgeInMemoryAsync(id, name, description, imageUrl, isActive, miniImageUrl, cancellationToken);
        }

        var strategy = _usersContext.Database.CreateExecutionStrategy();
        return strategy.ExecuteAsync(async () =>
        {
            await using var transaction = await _usersContext.Database.BeginTransactionAsync(cancellationToken);
            // Читаем состояние под блокировкой, чтобы конкурентное обновление не пропустило сброс основного бейджа.
            var badges = await _usersContext.Badges
                .FromSqlInterpolated($"SELECT * FROM \"Badges\" WHERE \"Id\" = {id} FOR UPDATE")
                .AsNoTracking()
                .ToListAsync(cancellationToken);
            var badge = badges.SingleOrDefault();
            if (badge is null)
            {
                return null;
            }

            var activeStateChanged = badge.IsActive != isActive;

            var miniImageUrlToSet = string.IsNullOrWhiteSpace(miniImageUrl) ? null : miniImageUrl;
            var updated = await _usersContext.Badges
                .Where(candidate => candidate.Id == id)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(candidate => candidate.Name, name)
                    .SetProperty(candidate => candidate.Description, description)
                    .SetProperty(candidate => candidate.ImageUrl, imageUrl)
                    .SetProperty(candidate => candidate.IsActive, isActive)
                    .SetProperty(candidate => candidate.MiniImageUrl, candidate => miniImageUrlToSet ?? candidate.MiniImageUrl),
                    cancellationToken);

            if (updated == 0)
            {
                return null;
            }

            if (activeStateChanged)
            {
                await _usersContext.UserBadges
                    .Where(userBadge => userBadge.BadgeId == id && userBadge.IsPrimary)
                    .ExecuteUpdateAsync(update => update.SetProperty(userBadge => userBadge.IsPrimary, false), cancellationToken);
            }

            await transaction.CommitAsync(cancellationToken);

            return await _usersContext.Badges
                .AsNoTracking()
                .FirstOrDefaultAsync(candidate => candidate.Id == id, cancellationToken);
        });
    }

    private async Task<Badge?> UpdateBadgeInMemoryAsync(
        int id,
        string name,
        string description,
        string imageUrl,
        bool isActive,
        string? miniImageUrl,
        CancellationToken cancellationToken)
    {
        // Провайдер InMemory используется для быстрых unit-тестов, не для проверки транзакций PostgreSQL.
        var badge = await _usersContext.Badges.FirstOrDefaultAsync(candidate => candidate.Id == id, cancellationToken);
        if (badge is null)
        {
            return null;
        }

        var activeStateChanged = badge.IsActive != isActive;
        badge.Name = name;
        badge.Description = description;
        badge.ImageUrl = imageUrl;
        badge.IsActive = isActive;
        if (!string.IsNullOrWhiteSpace(miniImageUrl))
        {
            badge.MiniImageUrl = miniImageUrl;
        }

        if (activeStateChanged)
        {
            foreach (var userBadge in _usersContext.UserBadges.Where(userBadge => userBadge.BadgeId == id && userBadge.IsPrimary))
            {
                userBadge.IsPrimary = false;
            }
        }

        await _usersContext.SaveChangesAsync(cancellationToken);
        return badge;
    }

    public async Task<bool> DeleteBadgeAsync(int id)
    {
        var badge = await _usersContext.Badges.FindAsync(id);

        if (badge is null)
            return false;

        _usersContext.Badges.Remove(badge);
        await _usersContext.SaveChangesAsync();

        return true;
    }

    private static bool IsPrimaryBadgeUniqueViolation(Exception exception)
    {
        var postgresException = exception switch
        {
            PostgresException postgres => postgres,
            DbUpdateException { InnerException: PostgresException postgres } => postgres,
            _ => null
        };

        return postgresException?.SqlState == PostgresErrorCodes.UniqueViolation &&
               postgresException.ConstraintName == "IX_UserBadges_UserId_Primary";
    }

}
