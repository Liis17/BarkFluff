using BarkFluff.Shared.Exceptions.Identity;
using BarkFluff.Users.Features.Badges;
using BarkFluff.Users.Domain;
using BarkFluff.Users.Persistence.Contexts;

using Grpc.Core;

using Microsoft.EntityFrameworkCore;

using Npgsql;
using Npgsql.EntityFrameworkCore.PostgreSQL;
using NpgsqlTypes;

namespace BarkFluff.Users.Persistence.Services;

public class UsersStorage
{
    private readonly UsersContext _usersContext;

    public UsersStorage(UsersContext usersContext)
    {
        _usersContext = usersContext;
    }

    public async Task<(List<long> LocalUserIds, List<Guid> PeerUuids)> MatchChatPeers(
        string query,
        IReadOnlyCollection<long> localUserIds,
        IReadOnlyCollection<Guid> peerUuids,
        CancellationToken cancellationToken)
    {
        var pattern = $"%{EscapeLikePattern(query)}%";
        var localMatches = localUserIds.Count == 0
            ? new List<long>()
            : await _usersContext.Users
                .AsNoTracking()
                .Where(user => localUserIds.Contains(user.Id)
                    && !user.IsDraft
                    && user.AccountStatus == AccountStatus.Active
                    && (EF.Functions.ILike(user.FirstName, pattern, "\\")
                        || EF.Functions.ILike(user.LastName, pattern, "\\")
                        || EF.Functions.ILike(user.FirstName + " " + user.LastName, pattern, "\\")
                        || EF.Functions.ILike(user.Username, pattern, "\\")))
                .Select(user => user.Id)
                .ToListAsync(cancellationToken);

        var remoteMatches = peerUuids.Count == 0
            ? new List<Guid>()
            : await _usersContext.RemoteUsers
                .AsNoTracking()
                .Where(user => peerUuids.Contains(user.Uuid)
                    && !user.IsDeactivated
                    && (EF.Functions.ILike(user.FirstName ?? string.Empty, pattern, "\\")
                        || EF.Functions.ILike(user.LastName ?? string.Empty, pattern, "\\")
                        || EF.Functions.ILike((user.FirstName ?? string.Empty) + " " + (user.LastName ?? string.Empty), pattern, "\\")
                        || EF.Functions.ILike(user.Username, pattern, "\\")))
                .Select(user => user.Uuid)
                .ToListAsync(cancellationToken);

        return (localMatches, remoteMatches);
    }

    private static string EscapeLikePattern(string value) =>
        value.Replace("\\", "\\\\", StringComparison.Ordinal)
            .Replace("%", "\\%", StringComparison.Ordinal)
            .Replace("_", "\\_", StringComparison.Ordinal);

    public async Task<User?> GetUserByUsername(string username)
    {
        var user = await _usersContext.Users.Include(u => u.Contact)
            .FirstOrDefaultAsync(x => string.Equals(x.Username.ToLower(), username.ToLower()));

        return user;
    }

    public async Task<User?> GetUserByEmail(string? email)
    {
        if (string.IsNullOrWhiteSpace(email)) return null;
        var userContact = await _usersContext.UserContacts.Include(u => u.User)
            .FirstOrDefaultAsync(x => string.Equals(x.Email.ToLower(), email.ToLower()));

        return userContact?.User;
    }

    public async Task<User?> GetById(long id)
    {
        var user = await _usersContext.Users.Include(u => u.Contact).FirstOrDefaultAsync(x => x.Id == id);

        return user;
    }

    public Task<User?> GetAccountRestrictionUser(long id, CancellationToken cancellationToken) =>
        _usersContext.Users.AsNoTracking().Include(u => u.Contact)
            .FirstOrDefaultAsync(x => x.Id == id, cancellationToken);

    public Task<AccountStatus?> GetAccountStatus(long id, CancellationToken cancellationToken) =>
        _usersContext.Users.AsNoTracking()
            .Where(user => user.Id == id)
            .Select(user => (AccountStatus?)user.AccountStatus)
            .FirstOrDefaultAsync(cancellationToken);

    public Task<int> TouchAccountRestrictionStatus(long userId, AccountStatus status, CancellationToken cancellationToken) =>
        _usersContext.Users
            .Where(u => u.Id == userId && !u.IsDraft && !u.IsBot && u.AccountStatus == status)
            .ExecuteUpdateAsync(update => update.SetProperty(u => u.AccountStatus, u => u.AccountStatus), cancellationToken);

    public Task<int> TrySetAccountRestriction(
        long userId,
        AccountStatus expectedStatus,
        AccountStatus status,
        string reason,
        DateTime restrictedAt,
        DateTime? deletionScheduledAt,
        AccountStatus? preDeletionAccountStatus,
        string? preDeletionRestrictionReason,
        DateTime? preDeletionRestrictedAt,
        CancellationToken cancellationToken) =>
        _usersContext.Users
            .Where(u => u.Id == userId && !u.IsDraft && !u.IsBot && u.AccountStatus == expectedStatus)
            .ExecuteUpdateAsync(update => update
                .SetProperty(u => u.AccountStatus, status)
                .SetProperty(u => u.RestrictionReason, status == AccountStatus.Active ? null : reason)
                .SetProperty(u => u.RestrictedAt, status == AccountStatus.Active ? null : restrictedAt)
                .SetProperty(u => u.DeletionScheduledAt, deletionScheduledAt)
                .SetProperty(u => u.PreDeletionAccountStatus, status == AccountStatus.PendingDeletion ? preDeletionAccountStatus : null)
                .SetProperty(u => u.PreDeletionRestrictionReason, status == AccountStatus.PendingDeletion ? preDeletionRestrictionReason : null)
                .SetProperty(u => u.PreDeletionRestrictedAt, status == AccountStatus.PendingDeletion ? preDeletionRestrictedAt : null), cancellationToken);

    public async Task<List<User>> GetByIds(List<long> ids)
    {
        var users = await _usersContext.Users
            .AsNoTracking()
            .Include(u => u.Contact)
            .Where(x => ids.Contains(x.Id) && !x.IsDraft)
            .ToListAsync();

        return users;
    }

    public Task<User?> GetByUuid(Guid uuid)
    {
        return _usersContext.Users
            .AsNoTracking()
            .Include(u => u.Contact)
            .FirstOrDefaultAsync(x => x.Uuid == uuid);
    }

    public async Task<List<User>> GetByUuids(IReadOnlyCollection<Guid> uuids)
    {
        if (uuids.Count == 0)
            return new List<User>();

        return await _usersContext.Users
            .AsNoTracking()
            .Include(u => u.Contact)
            .Where(x => uuids.Contains(x.Uuid))
            .ToListAsync();
    }

    /// <summary>
    /// Метод для поиска пользователей по имени, фамилии или имени пользователя.
    /// Использует полнотекстовый поиск PostgreSQL для эффективного поиска с учетом нечеткого соответствия.
    /// </summary>
    /// <param name="searchTerm">Поисковый запрос</param>
    /// <param name="page">Номер страницы (начинается с 1)</param>
    /// <param name="pageSize">Размер страницы</param>
    /// <returns>Список пользователей и общее количество найденных пользователей</returns>
    public async Task<(List<User> Users, int TotalCount)> SearchUsers(string searchTerm, int page = 1, int pageSize = 10)
    {
        if (string.IsNullOrWhiteSpace(searchTerm))
        {
            return (new List<User>(), 0);
        }

        // Используем сырой SQL запрос для полнотекстового поиска
        // Это самый эффективный способ для полнотекстового поиска в PostgreSQL
        // Не требует настройки специальных функций в EF Core
        var skip = (page - 1) * pageSize;
        var normalizedSearchTerm = searchTerm.Trim().ToLower();

        var sql = @"
            SELECT u.""Id"", u.""Uuid"", u.""FirstName"", u.""LastName"", u.""Username"", u.""RegistrationDate"",
                   u.""ProfilePicture"", u.""ProfilePicturePreviewUrl"", u.""Bio"", u.""IsDraft"", u.""StorageLimitGb"",
                   u.""IsBot"", u.""AccountStatus"", u.""RestrictionReason"", u.""RestrictedAt"", u.""DeletionScheduledAt"", u.""CleanupCompletedAt"",
                   u.""PreDeletionAccountStatus"", u.""PreDeletionRestrictionReason"", u.""PreDeletionRestrictedAt"",
                   u.""AcceptedLegalRevision"", u.""AcceptedLegalAt"",
                   uc.""Email"", uc.""UserId""
            FROM ""Users"" u
            LEFT JOIN ""UserContacts"" uc ON u.""Id"" = uc.""UserId""
            WHERE to_tsvector('russian', u.""FirstName"" || ' ' || u.""LastName"" || ' ' || u.""Username"") @@ plainto_tsquery('russian', @searchTerm)
            AND u.""IsDraft"" = false
            AND u.""AccountStatus"" = 0
            ORDER BY ts_rank(to_tsvector('russian', u.""FirstName"" || ' ' || u.""LastName"" || ' ' || u.""Username""), plainto_tsquery('russian', @searchTerm)) DESC
            LIMIT @pageSize OFFSET @skip";

        var users = await _usersContext.Users
            .FromSqlRaw(sql,
                new NpgsqlParameter("@searchTerm", normalizedSearchTerm),
                new NpgsqlParameter("@pageSize", pageSize),
                new NpgsqlParameter("@skip", skip))
            .Include(u => u.Contact)
            .ToListAsync();

        // Получение общего количества результатов для пагинации
        var countSql = @"
            SELECT COUNT(*)
            FROM ""Users"" u
            WHERE to_tsvector('russian', u.""FirstName"" || ' ' || u.""LastName"" || ' ' || u.""Username"") @@ plainto_tsquery('russian', @searchTerm)
            AND u.""IsDraft"" = false
            AND u.""AccountStatus"" = 0";

        var totalCount = await _usersContext.Database.ExecuteSqlRawAsync(countSql,
            new NpgsqlParameter("@searchTerm", normalizedSearchTerm));

        return (users, totalCount);
    }

    /// <summary>
    /// Альтернативный метод поиска пользователей, использующий триграммы PostgreSQL
    /// для нахождения похожих строк (например, с опечатками).
    /// </summary>
    /// <param name="searchTerm">Поисковый запрос</param>
    /// <param name="page">Номер страницы (начинается с 1)</param>
    /// <param name="pageSize">Размер страницы</param>
    /// <param name="similarityThreshold">Порог схожести (от 0 до 1, рекомендуется 0.3)</param>
    /// <returns>Список пользователей и общее количество найденных пользователей</returns>
    public async Task<(List<User> Users, int TotalCount)> SearchUsersByTrigram(string searchTerm, int skip = 0, int pageSize = 10, double similarityThreshold = 0.3, long? currentUserId = null, bool respectSearchVisibility = true, bool excludeBots = false, IReadOnlyCollection<AccountStatus>? statusFilters = null)
    {
        if (string.IsNullOrWhiteSpace(searchTerm))
        {
            return (new List<User>(), 0);
        }

        var normalizedSearchTerm = searchTerm.Trim();

        // Фильтр приватности: пользователь, скрывший себя из поиска (Privacies.SearchVisible=false),
        // должен исключаться из выдачи — но всегда видеть сам себя.
        // Если строки Privacies ещё нет — считаем пользователя видимым (LEFT JOIN + IS NULL).
        var privacyFilter = respectSearchVisibility
            ? @" AND (p.""SearchVisible"" IS NULL OR p.""SearchVisible"" = true OR u.""Id"" = @currentUserId)"
            : string.Empty;
        var botFilter = excludeBots ? @" AND u.""IsBot"" = false" : string.Empty;
        var statusValues = statusFilters?.Select(status => (int)status).ToArray();

        // Один запрос: данные + общий счёт через оконную функцию COUNT(*) OVER().
        // Убирает второй тяжёлый trigram-скан и прежний баг, когда ExecuteSqlRawAsync
        // возвращал число затронутых строк (-1 для SELECT) вместо реального COUNT(*).
        var sql = @"
            SELECT u.""Id"", u.""Uuid"", u.""FirstName"", u.""LastName"", u.""Username"", u.""RegistrationDate"",
                   u.""ProfilePicture"", u.""ProfilePicturePreviewUrl"", u.""Bio"", u.""IsDraft"", u.""IsBot"", u.""StorageLimitGb"",
                   u.""AccountStatus"", u.""RestrictionReason"", u.""RestrictedAt"", u.""DeletionScheduledAt"", u.""CleanupCompletedAt"",
                   u.""PreDeletionAccountStatus"", u.""PreDeletionRestrictionReason"", u.""PreDeletionRestrictedAt"",
                   uc.""Email"", uc.""UserId"",
                   COUNT(*) OVER() AS ""TotalCount""
            FROM ""Users"" u
            LEFT JOIN ""UserContacts"" uc ON u.""Id"" = uc.""UserId""
            LEFT JOIN ""Privacies"" p ON u.""Id"" = p.""UserId""
            WHERE (similarity(u.""FirstName"", @searchTerm) > @threshold
               OR similarity(u.""LastName"", @searchTerm) > @threshold
               OR similarity(u.""Username"", @searchTerm) > @threshold)
            AND u.""IsDraft"" = false
            AND (@statusFilters IS NULL OR u.""AccountStatus"" = ANY(@statusFilters))" + privacyFilter + botFilter + @"
            ORDER BY GREATEST(
                similarity(u.""FirstName"", @searchTerm),
                similarity(u.""LastName"", @searchTerm),
                similarity(u.""Username"", @searchTerm)
            ) DESC
            LIMIT @pageSize OFFSET @skip";

        var rows = await _usersContext.Database
            .SqlQueryRaw<TrigramSearchRow>(sql,
                new NpgsqlParameter("@searchTerm", normalizedSearchTerm),
                new NpgsqlParameter("@threshold", similarityThreshold),
                new NpgsqlParameter("@pageSize", pageSize),
                new NpgsqlParameter("@skip", skip),
                new NpgsqlParameter("@currentUserId", (object?)currentUserId ?? DBNull.Value),
                new NpgsqlParameter("@statusFilters", NpgsqlDbType.Array | NpgsqlDbType.Integer) { Value = (object?)statusValues ?? DBNull.Value })
            .ToListAsync();

        // COUNT(*) OVER() одинаков во всех строках; при пустой выдаче — 0.
        var totalCount = rows.Count > 0 ? (int)rows[0].TotalCount : 0;

        var users = rows.Select(r => new User
        {
            Id = r.Id,
            Uuid = r.Uuid,
            FirstName = r.FirstName,
            LastName = r.LastName,
            Username = r.Username,
            RegistrationDate = r.RegistrationDate,
            ProfilePicture = r.ProfilePicture,
            ProfilePicturePreviewUrl = r.ProfilePicturePreviewUrl,
            Bio = r.Bio,
            IsDraft = r.IsDraft,
            IsBot = r.IsBot,
            StorageLimitGb = r.StorageLimitGb,
            AccountStatus = (AccountStatus)r.AccountStatus,
            RestrictionReason = r.RestrictionReason,
            RestrictedAt = r.RestrictedAt,
            DeletionScheduledAt = r.DeletionScheduledAt,
            CleanupCompletedAt = r.CleanupCompletedAt,
            PreDeletionAccountStatus = r.PreDeletionAccountStatus.HasValue ? (AccountStatus?)r.PreDeletionAccountStatus.Value : null,
            PreDeletionRestrictionReason = r.PreDeletionRestrictionReason,
            PreDeletionRestrictedAt = r.PreDeletionRestrictedAt,
            Contact = new UserContact { Email = r.Email ?? string.Empty, UserId = r.UserId ?? r.Id }
        }).ToList();

        return (users, totalCount);
    }

    // DTO для one-shot trigram-поиска: поля User + Email/UserId контакта + COUNT(*) OVER().
    // Немаппированный тип читается через Database.SqlQueryRaw (EF Core 8+).
    private sealed class TrigramSearchRow
    {
        public long Id { get; set; }
        public Guid Uuid { get; set; }
        public string FirstName { get; set; } = string.Empty;
        public string LastName { get; set; } = string.Empty;
        public string Username { get; set; } = string.Empty;
        public DateTime RegistrationDate { get; set; }
        public string? ProfilePicture { get; set; }
        public string? ProfilePicturePreviewUrl { get; set; }
        public string? Bio { get; set; }
        public bool IsDraft { get; set; }
        public bool IsBot { get; set; }
        public int StorageLimitGb { get; set; }
        public int AccountStatus { get; set; }
        public string? RestrictionReason { get; set; }
        public DateTime? RestrictedAt { get; set; }
        public DateTime? DeletionScheduledAt { get; set; }
        public DateTime? CleanupCompletedAt { get; set; }
        public int? PreDeletionAccountStatus { get; set; }
        public string? PreDeletionRestrictionReason { get; set; }
        public DateTime? PreDeletionRestrictedAt { get; set; }
        public string? Email { get; set; }
        public long? UserId { get; set; }
        public long TotalCount { get; set; }
    }

    public async Task<User> CreateUser(string username, string firstName, string lastName, string email, Guid? registrationId = null)
    {
        var contactUser = string.IsNullOrWhiteSpace(email) ? null : new UserContact { Email = email.Trim() };

        var user = new User
        {
            Id = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            Uuid = registrationId ?? Guid.NewGuid(),
            Username = username,
            FirstName = firstName,
            LastName = lastName,
            RegistrationDate = DateTime.UtcNow,
            Contact = contactUser,
            IsDraft = true,
        };

        await _usersContext.Users.AddAsync(user);

        try
        {
            await _usersContext.SaveChangesAsync();
        }
        catch (DbUpdateException ex) when (ex.InnerException is PostgresException { SqlState: "23505" } pg)
        {
            // Страховка от гонки check-then-act: уникальный индекс LOWER(Email)/LOWER(Username) сработал.
            if (pg.ConstraintName?.Contains("email", StringComparison.OrdinalIgnoreCase) == true)
                throw new EmailExistException();
            if (pg.ConstraintName?.Contains("username", StringComparison.OrdinalIgnoreCase) == true)
                throw new UsernameExistException();
            throw; // прочие нарушения уникальности (например PK по Id) — пробрасываем как есть
        }

        return user;
    }

    /// <summary>
    /// Создаёт бот-пользователя: сразу подтверждён (IsDraft=false), IsBot=true, без UserContact (у ботов нет email).
    /// </summary>
    public async Task<User> CreateBotUser(string username, string firstName)
    {
        var user = new User
        {
            Id = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            Uuid = Guid.NewGuid(),
            Username = username,
            FirstName = firstName,
            LastName = string.Empty,
            RegistrationDate = DateTime.UtcNow,
            Contact = null,
            IsDraft = false,
            IsBot = true,
        };

        await _usersContext.Users.AddAsync(user);

        try
        {
            await _usersContext.SaveChangesAsync();
        }
        catch (DbUpdateException ex) when (ex.InnerException is PostgresException { SqlState: "23505" } pg)
        {
            if (pg.ConstraintName?.Contains("username", StringComparison.OrdinalIgnoreCase) == true)
                throw new UsernameExistException();
            throw;
        }

        return user;
    }

    public async Task ChangeDraftStatus(long userId, bool isDraft)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);

        if (user is null)
        {
            throw new UserNotFoundException();
        }

        user.IsDraft = isDraft;

        await _usersContext.SaveChangesAsync();
    }

    public async Task UpdateProfilePicture(long userId, string profilePictureUrl, string profilePicturePreviewUrl)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);

        if (user is null)
        {
            throw new UserNotFoundException();
        }

        AccountRestrictionGuard.EnsureActive(user);
        user.ProfilePicture = profilePictureUrl;
        user.ProfilePicturePreviewUrl = profilePicturePreviewUrl;
        await _usersContext.SaveChangesAsync();
    }


    public async Task UpdateTrackedUser(User user)
    {
        _usersContext.Users.Update(user);

        await _usersContext.SaveChangesAsync();
    }

    public async Task ChangeName(long userId, string firstName, string lastName)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);

        if (user is null)
        {
            throw new UserNotFoundException();
        }

        AccountRestrictionGuard.EnsureActive(user);
        user.FirstName = firstName;
        user.LastName = lastName;

        await _usersContext.SaveChangesAsync();
    }

    public async Task ChangeUsername(long userId, string username)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);
        if (user is null)
        {
            throw new UserNotFoundException();
        }

        AccountRestrictionGuard.EnsureActive(user);
        user.Username = username;

        try
        {
            await _usersContext.SaveChangesAsync();
        }
        catch (DbUpdateException ex) when (ex.InnerException is PostgresException { SqlState: "23505" } pg &&
                                            pg.ConstraintName?.Contains("username", StringComparison.OrdinalIgnoreCase) == true)
        {
            // CheckExistUsername и запись разделены, поэтому уникальный индекс остаётся
            // последней защитой от гонки при параллельной смене username.
            throw new UsernameExistException();
        }
    }

    public async Task ChangeBio(long userId, string newBio)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);

        if (user is null)
        {
            throw new UserNotFoundException();
        }

        AccountRestrictionGuard.EnsureActive(user);
        user.Bio = newBio;

        await _usersContext.SaveChangesAsync();
    }

    public async Task AcceptLegalConsent(long userId, string revision)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);

        if (user is null)
        {
            throw new UserNotFoundException();
        }

        user.AcceptedLegalRevision = revision;
        user.AcceptedLegalAt = DateTime.UtcNow;

        await _usersContext.SaveChangesAsync();
    }

    // Методы для работы с баджами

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

    /// <param name="statusFilters">Набор статусов в выборке; null — без фильтра по статусу. Применяется до Skip/Take и в total.</param>
    public async Task<(List<User> Users, int TotalCount)> GetAllUsersDescending(int offset, int size, IReadOnlyCollection<AccountStatus>? statusFilters = null)
    {
        var query = _usersContext.Users
            .Include(u => u.Contact)
            .Where(u => !u.IsDraft && !u.IsBot && (statusFilters == null || statusFilters.Contains(u.AccountStatus)))
            .OrderByDescending(u => u.Id);

        var totalCount = await query.CountAsync();
        var users = await query.Skip(offset).Take(size).ToListAsync();

        return (users, totalCount);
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

    public async Task UpdateStorageLimitGb(long userId, int limitGb)
    {
        var user = await _usersContext.Users.FirstOrDefaultAsync(x => x.Id == userId);

        if (user is null)
            throw new UserNotFoundException();

        user.StorageLimitGb = limitGb;

        await _usersContext.SaveChangesAsync();
    }
}
