using BarkFluff.Shared.Exceptions.Identity;
using BarkFluff.Users.Domain;
using BarkFluff.Users.Persistence.Contexts;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Users.Persistence.Services;

public class AccountDeletionStorage
{
    private readonly UsersContext _usersContext;

    public AccountDeletionStorage(UsersContext usersContext)
    {
        _usersContext = usersContext;
    }

    public async Task<List<long>> ClaimAccountsForDeletion(int limit, CancellationToken cancellationToken)
    {
        if (limit <= 0)
            return [];

        // В Program.cs включён EnableRetryOnFailure: пользовательская транзакция допустима
        // только внутри execution strategy, повтор выполняет весь блок заново.
        var strategy = _usersContext.Database.CreateExecutionStrategy();
        return await strategy.ExecuteAsync(() => ClaimAccountsForDeletionCore(limit, cancellationToken));
    }

    private async Task<List<long>> ClaimAccountsForDeletionCore(int limit, CancellationToken cancellationToken)
    {
        _usersContext.ChangeTracker.Clear();
        await using var transaction = await _usersContext.Database.BeginTransactionAsync(cancellationToken);
        var now = DateTime.UtcNow;
        var candidateIds = await _usersContext.Users
            .Where(u => u.AccountStatus == AccountStatus.PendingDeletion && u.DeletionScheduledAt <= now)
            .OrderBy(u => u.DeletionScheduledAt)
            .ThenBy(u => u.Id)
            .Take(limit)
            .Select(u => u.Id)
            .ToListAsync(cancellationToken);

        if (candidateIds.Count > 0)
        {
            await _usersContext.Users
                .Where(u => candidateIds.Contains(u.Id)
                    && u.AccountStatus == AccountStatus.PendingDeletion
                    && u.DeletionScheduledAt <= now)
                .ExecuteUpdateAsync(update => update
                    .SetProperty(u => u.AccountStatus, AccountStatus.Deleted)
                    .SetProperty(u => u.PreDeletionAccountStatus, (AccountStatus?)null)
                    .SetProperty(u => u.PreDeletionRestrictionReason, (string?)null)
                    .SetProperty(u => u.PreDeletionRestrictedAt, (DateTime?)null)
                    .SetProperty(u => u.CleanupCompletedAt, (DateTime?)null), cancellationToken);
        }

        _usersContext.ChangeTracker.Clear();

        var incompleteIds = await _usersContext.Users
            .Where(u => u.AccountStatus == AccountStatus.Deleted && u.CleanupCompletedAt == null)
            .Select(u => u.Id)
            .ToListAsync(cancellationToken);

        if (incompleteIds.Count == 0)
        {
            await transaction.CommitAsync(cancellationToken);
            return [];
        }

        var users = await _usersContext.Users
            .Where(u => incompleteIds.Contains(u.Id))
            .ToListAsync(cancellationToken);
        foreach (var user in users)
        {
            user.Username = $"deleted-{user.Uuid:N}";
            user.FirstName = string.Empty;
            user.LastName = string.Empty;
            user.Bio = null;
            user.ProfilePicture = null;
            user.ProfilePicturePreviewUrl = null;
            user.RestrictionReason = null;
            user.PreDeletionAccountStatus = null;
            user.PreDeletionRestrictionReason = null;
            user.PreDeletionRestrictedAt = null;
            user.StorageLimitGb = 1;
            user.AcceptedLegalRevision = null;
            user.AcceptedLegalAt = null;
        }

        await _usersContext.UserContacts.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.UserSettings.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.Privacies.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.UserPersonalizations.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.UserChatSettings.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.ChatFolders.Where(x => incompleteIds.Contains(x.OwnerUserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.RecentProfiles
            .Where(x => incompleteIds.Contains(x.OwnerUserId) || incompleteIds.Contains(x.TargetUserId))
            .ExecuteDeleteAsync(cancellationToken);
        await _usersContext.ChatMutes.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.UserBadges.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.UserDevices.Where(x => incompleteIds.Contains(x.UserId)).ExecuteDeleteAsync(cancellationToken);
        await _usersContext.SaveChangesAsync(cancellationToken);
        await transaction.CommitAsync(cancellationToken);

        return incompleteIds;
    }

    public async Task CompleteAccountCleanup(long userId, CancellationToken cancellationToken)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId, cancellationToken);
        if (user is null)
            throw new UserNotFoundException();
        if (user.AccountStatus != AccountStatus.Deleted)
            throw new BarkFluff.Shared.Exceptions.Identity.InvalidAccountRestrictionTransitionException();
        if (user.CleanupCompletedAt.HasValue)
            return;

        user.CleanupCompletedAt = DateTime.UtcNow;
        await _usersContext.SaveChangesAsync(cancellationToken);
    }

}
