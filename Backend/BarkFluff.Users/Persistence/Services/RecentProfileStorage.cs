using BarkFluff.Users.Domain;
using BarkFluff.Users.Persistence.Contexts;

using Microsoft.EntityFrameworkCore;

using Npgsql;

namespace BarkFluff.Users.Persistence.Services;

public class RecentProfileStorage
{
    public const int MaxProfilesPerOwner = 30;

    private readonly UsersContext _usersContext;

    public RecentProfileStorage(UsersContext usersContext)
    {
        _usersContext = usersContext;
    }

    public async Task AddOrUpdateAsync(long ownerUserId, long targetUserId, CancellationToken cancellationToken)
    {
        try
        {
            await TryAddOrUpdateAsync(ownerUserId, targetUserId, cancellationToken);
        }
        catch (DbUpdateException ex) when (ex is DbUpdateConcurrencyException
            || ex.InnerException is PostgresException { SqlState: PostgresErrorCodes.UniqueViolation })
        {
            // Параллельное открытие того же профиля с другого устройства: повторяем по актуальному состоянию.
            _usersContext.ChangeTracker.Clear();
            await TryAddOrUpdateAsync(ownerUserId, targetUserId, cancellationToken);
        }
    }

    private async Task TryAddOrUpdateAsync(long ownerUserId, long targetUserId, CancellationToken cancellationToken)
    {
        var targetExists = await _usersContext.Users.AnyAsync(
            user => user.Id == targetUserId
                && !user.IsDraft
                && user.AccountStatus != AccountStatus.Deleted,
            cancellationToken);
        if (!targetExists)
        {
            throw new Shared.Exceptions.Identity.UserNotFoundException();
        }

        var profiles = await _usersContext.RecentProfiles
            .Where(profile => profile.OwnerUserId == ownerUserId)
            .ToListAsync(cancellationToken);

        var mostRecent = profiles
            .OrderByDescending(profile => profile.OpenedAt)
            .ThenByDescending(profile => profile.Id)
            .FirstOrDefault();
        var openedAt = DateTime.UtcNow;
        if (mostRecent is not null && openedAt <= mostRecent.OpenedAt.AddTicks(10))
        {
            // PostgreSQL stores timestamps at microsecond precision.
            openedAt = mostRecent.OpenedAt.AddTicks(10);
        }

        var profileToUpdate = profiles.SingleOrDefault(profile => profile.TargetUserId == targetUserId);
        if (profileToUpdate is null)
        {
            profileToUpdate = new RecentProfile
            {
                OwnerUserId = ownerUserId,
                TargetUserId = targetUserId,
            };
            profiles.Add(profileToUpdate);
            _usersContext.RecentProfiles.Add(profileToUpdate);
        }

        profileToUpdate.OpenedAt = openedAt;

        var expiredProfiles = profiles
            .OrderByDescending(profile => profile.OpenedAt)
            .ThenByDescending(profile => profile.Id)
            .Skip(MaxProfilesPerOwner)
            .ToList();
        _usersContext.RecentProfiles.RemoveRange(expiredProfiles);

        await _usersContext.SaveChangesAsync(cancellationToken);
    }

    public async Task<List<User>> GetByOwnerAsync(long ownerUserId, int limit, CancellationToken cancellationToken)
    {
        return await (
            from profile in _usersContext.RecentProfiles.AsNoTracking()
            join user in _usersContext.Users.AsNoTracking() on profile.TargetUserId equals user.Id
            where profile.OwnerUserId == ownerUserId
                && !user.IsDraft
                && user.AccountStatus != AccountStatus.Deleted
            orderby profile.OpenedAt descending, profile.Id descending
            select user)
            .Take(limit)
            .ToListAsync(cancellationToken);
    }

    public async Task RemoveAsync(long ownerUserId, long targetUserId, CancellationToken cancellationToken)
    {
        var profile = await _usersContext.RecentProfiles
            .SingleOrDefaultAsync(
                entry => entry.OwnerUserId == ownerUserId && entry.TargetUserId == targetUserId,
                cancellationToken);
        if (profile is null)
        {
            return;
        }

        _usersContext.RecentProfiles.Remove(profile);
        await _usersContext.SaveChangesAsync(cancellationToken);
    }

    public async Task ClearAsync(long ownerUserId, CancellationToken cancellationToken)
    {
        var profiles = await _usersContext.RecentProfiles
            .Where(profile => profile.OwnerUserId == ownerUserId)
            .ToListAsync(cancellationToken);
        if (profiles.Count == 0)
        {
            return;
        }

        _usersContext.RecentProfiles.RemoveRange(profiles);
        await _usersContext.SaveChangesAsync(cancellationToken);
    }
}
