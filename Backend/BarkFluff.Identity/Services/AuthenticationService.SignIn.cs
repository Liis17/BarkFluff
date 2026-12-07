using BarkFluff.Identity.Domain;
using BarkFluff.Identity.Infrastructure;
using BarkFluff.Identity.Persistence.Contexts;
using BarkFluff.Identity.Persistence.Services;
using BarkFluff.Identity.Security;
using BarkFluff.Identity.Settings;
using BarkFluff.GrpcServer.Tracker;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Identity;
using BarkFluff.Shared.Queue.Identity;
using BarkFluff.Shared.Queue.Notifications;
using Google.Protobuf.WellKnownTypes;
using Grpc.Core;
using Microsoft.EntityFrameworkCore;
using OtpNet;
using MassTransit;
using OtpType = BarkFluff.Identity.Domain.OtpType;
using User = BarkFluff.Proto.Users.User;

namespace BarkFluff.Identity.Services;

public sealed partial class SignInScenarioService(
    AuthenticationService authentication,
    IdentityContext db,
    AuthenticationStore store,
    AuthenticationSecrets secrets,
    UsersServerApi.UsersServerApiClient users,
    JwtService jwt,
    PasswordsStorage passwords,
    LoginNotificationService loginNotifications,
    LocationClient locationClient,
    RequestContext request,
    IIdentityAbuseGuard guard,
    IPublishEndpoint publishEndpoint,
    JwtSettings jwtSettings)
{
    private DateTime Now => authentication.Now;
    private bool EmailAvailable => authentication.EmailAvailable;
    private bool TelegramConfigured => authentication.TelegramConfigured;
    private Task<AuthUserProperty?> Settings(long userId, CancellationToken ct) => authentication.Settings(userId, ct);
    private Task<AuthUserProperty> EnsureSettings(long userId, CancellationToken ct) => authentication.EnsureSettings(userId, ct);
    private IEnumerable<OtpTypeId> AvailableFactors(AuthUserProperty? settings) => authentication.AvailableFactors(settings);
    private OtpTypeId PreferredAvailableFactor(AuthUserProperty? settings) => authentication.PreferredAvailableFactor(settings);
    private string DeviceId() => authentication.DeviceId();
    private Task GuardRequest(string subject, bool sending, CancellationToken ct) => authentication.GuardRequest(subject, sending, ct);
    private (AuthenticationChallenge Challenge, AuthChallengeReference Reference) NewChallenge(
        AuthenticationPurpose purpose, long userId, string username, AuthUserProperty? settings) =>
        authentication.NewChallenge(purpose, userId, username, settings);
    private Task<AuthChallengeResponse> Describe(AuthenticationChallenge challenge, AuthChallengeReference reference, CancellationToken ct) =>
        authentication.Describe(challenge, reference, ct);
    private Task<string> Deliver(AuthenticationChallenge challenge, CancellationToken ct) => authentication.Deliver(challenge, ct);
    private Task RefreshState(AuthenticationChallenge challenge, CancellationToken ct) => authentication.RefreshState(challenge, ct);
    private static RpcException Invalid(string text) => AuthenticationService.Invalid(text);
    private static RpcException Unavailable(string text) => AuthenticationService.Unavailable(text);
    private static RpcException Denied() => AuthenticationService.Denied();

    internal async Task VerifyPassword(long userId, string login, string password, CancellationToken ct,
        bool notifyFailure = false, string? username = null)
    {
        await guard.EnsureLoginAllowedAsync(login, request.TrustedIpAddress, ct);
        if (userId != 0) await guard.EnsureUserAllowedAsync(userId, ct);
        var hash = userId == 0 ? null : await passwords.GetUserPasswordHash(userId);
        if (string.IsNullOrEmpty(password) || !PasswordHasher.VerifyPassword(password, hash))
        {
            var failure = await guard.RegisterLoginFailureAsync(login, request.TrustedIpAddress, userId == 0 ? null : userId, ct);
            await guard.DelayAfterFailureAsync(failure.Attempts, ct);
            if (notifyFailure && userId != 0 && !failure.Locked)
                await loginNotifications.SendAsync(userId, NotificationType.FailedLogin, username ?? login,
                    request.TrustedIpAddress ?? request.IpAddress ?? string.Empty, request.DeviceName ?? "Unknown",
                    request.OperationSystem ?? string.Empty, $"{request.AppName} v.{request.AppVersion}",
                    "неизвестно", Now, ct);
            throw new InvalidLoginOrPasswordException();
        }
    }

    public async Task<AuthChallengeResponse> BeginRegistration(BeginRegistrationRequest input, CancellationToken ct)
    {
        AuthenticationService.ValidatePassword(input.Password);
        DeviceId();
        await GuardRequest(input.Username, true, ct);
        if (input.ConfirmationMethod is not (OtpTypeId.Email or OtpTypeId.Telegram)) throw Invalid("Choose email or Telegram");
        if (input.ConfirmationMethod == OtpTypeId.Email && (!EmailAvailable || !AuthenticationService.ValidEmail(input.Email))) throw Invalid("A valid email is required");
        if (input.ConfirmationMethod == OtpTypeId.Telegram && !TelegramConfigured) throw Unavailable("Telegram is unavailable");
        var mode = input.LoginMode == AuthLoginMode.LoginModeUnspecified
            ? (input.ConfirmationMethod == OtpTypeId.Telegram ? AuthLoginMode.PasswordSecondFactor : AuthLoginMode.Password)
            : input.LoginMode;
        if (mode is not (AuthLoginMode.Password or AuthLoginMode.PasswordSecondFactor or AuthLoginMode.TelegramLogin) ||
            (mode == AuthLoginMode.TelegramLogin && input.ConfirmationMethod != OtpTypeId.Telegram)) throw Invalid("Invalid login mode");
        var exists = await users.CheckExistUsernameAsync(new CheckExistUsernameRequest { Username = input.Username.Trim() }, cancellationToken: ct);
        if (exists.Exist) throw new UsernameExistException();

        var (c, reference) = NewChallenge(AuthenticationPurpose.Registration, 0, input.Username.Trim(), null);
        c.PasswordHash = PasswordHasher.HashPassword(input.Password);
        c.FirstName = input.FirstName.Trim(); c.LastName = input.LastName.Trim();
        c.Email = input.ConfirmationMethod == OtpTypeId.Email ? input.Email.Trim() : null;
        c.Factor = input.ConfirmationMethod; c.LoginMode = mode;
        var url = await Deliver(c, ct);
        db.AuthenticationChallenges.Add(c);
        await db.SaveChangesAsync(ct);
        var response = await Describe(c, reference, ct); response.TelegramUrl = url;
        return response;
    }

    public async Task<AuthChallengeResponse> BeginSignIn(BeginSignInRequest input, CancellationToken ct)
    {
        DeviceId();
        await GuardRequest(input.Login, true, ct);
        var user = await authentication.FindUser(input.Login, ct);
        return await store.ForUser(user?.Id ?? 0, async () =>
        {
            var settings = user == null ? null : await Settings(user.Id, ct);
            if (input.ReportLoginModeMismatch)
            {
                if (user == null) return new AuthChallengeResponse { ErrorCode = "account_not_found" };
                if (input.LoginMode != AuthenticationPolicy.Mode(settings))
                    return new AuthChallengeResponse { ErrorCode = "login_mode_disabled" };
            }
            if (input.LoginMode != AuthLoginMode.TelegramLogin)
                await VerifyPassword(user?.Id ?? 0, input.Login, input.Password, ct,
                    notifyFailure: true, username: user?.Username ?? input.Login);
            else if (user != null) await guard.EnsureUserAllowedAsync(user.Id, ct);

            // Identical waiting response for an unknown/unavailable Telegram login.
            if (input.LoginMode == AuthLoginMode.TelegramLogin &&
                (user == null || AuthenticationPolicy.Mode(settings) != AuthLoginMode.TelegramLogin || !AuthenticationPolicy.TelegramAvailable(settings)))
            {
                var (decoy, reference) = NewChallenge(AuthenticationPurpose.SignIn, 0, input.Login, null);
                decoy.LoginMode = AuthLoginMode.TelegramLogin; decoy.Factor = OtpTypeId.Telegram;
                decoy.UseRecoveryCode = input.UseRecoveryCode;
                db.AuthenticationChallenges.Add(decoy);
                return await Describe(decoy, reference, ct);
            }
            if (input.LoginMode != AuthenticationPolicy.Mode(settings))
                return new AuthChallengeResponse { ErrorCode = "login_mode_disabled" };

            var (c, challengeReference) = NewChallenge(AuthenticationPurpose.SignIn, user?.Id ?? 0, user?.Username ?? input.Login, settings);
            await PrepareSignIn(c, settings, input.Factor, input.UseRecoveryCode, ct);
            db.AuthenticationChallenges.Add(c);
            return await Describe(c, challengeReference, ct);
        }, ct);
    }

    public async Task<ResolveSignInResponse> ResolveSignIn(ResolveSignInRequest input, CancellationToken ct)
    {
        DeviceId();
        var login = input.Login?.Trim() ?? "";
        await GuardRequest(login, false, ct);
        var user = await authentication.FindUser(login, ct);
        if (user == null)
            return new ResolveSignInResponse { LoginMode = AuthLoginMode.LoginModeUnspecified, ErrorCode = "account_not_found" };

        var settings = await Settings(user.Id, ct);
        return new ResolveSignInResponse { LoginMode = AuthenticationPolicy.Mode(settings) };
    }

    internal async Task PrepareSignIn(AuthenticationChallenge c, AuthUserProperty? settings, OtpTypeId requestedFactor, bool recovery, CancellationToken ct)
    {
        c.UseRecoveryCode = recovery;
        if (c.LoginMode == AuthLoginMode.Password)
        {
            c.State = AuthChallengeState.Approved;
            return;
        }
        c.Factor = c.LoginMode == AuthLoginMode.TelegramLogin ? OtpTypeId.Telegram :
            requestedFactor == OtpTypeId.Unknown ? PreferredAvailableFactor(settings) : requestedFactor;
        if (c.LoginMode == AuthLoginMode.PasswordSecondFactor && !recovery)
        {
            var available = AvailableFactors(settings).ToArray();
            if (requestedFactor == OtpTypeId.Unknown && !available.Contains(c.Factor))
                c.Factor = available.FirstOrDefault();
            if (!available.Contains(c.Factor)) throw Unavailable("No enabled second factor is available on this node");
        }
        if (recovery) return;
        c.TelegramId = settings?.TelegramId;
        if (c.Factor == OtpTypeId.Email && !recovery)
            c.Email = (await users.GetAccountRestrictionAsync(
                new GetAccountRestrictionRequest { UserId = c.UserId }, cancellationToken: ct)).Email;
        await Deliver(c, ct);
    }

    internal async Task<CompleteAuthChallengeResponse> CompleteSignInOrRegistration(AuthenticationChallenge c, CancellationToken ct)
    {
        var response = new CompleteAuthChallengeResponse { State = AuthChallengeState.Completed };
        if (c.Purpose == AuthenticationPurpose.Registration && c.State != AuthChallengeState.Completed)
        {
            if (c.Factor == OtpTypeId.Telegram && (!TelegramConfigured || !c.TelegramId.HasValue)) throw Denied();
            if (c.TelegramId.HasValue && await db.AuthUserProperties.AnyAsync(x => x.TelegramId == c.TelegramId, ct))
                throw Unavailable("Telegram is already linked to an account on this node");
            var draft = await users.AddDraftUserAsync(new AddDraftUserRequest
            {
                Username = c.Username, FirstName = c.FirstName, LastName = c.LastName,
                Email = c.Email ?? "", RegistrationId = c.Id.ToString()
            }, cancellationToken: ct);
            c.UserId = draft.UserId;
            var settings = await EnsureSettings(c.UserId, ct);
            settings.LoginMode = c.LoginMode;
            settings.PreferredFactor = (OtpType)c.Factor;
            settings.EmailOtpEnabled = c.Factor == OtpTypeId.Email && c.LoginMode == AuthLoginMode.PasswordSecondFactor;
            if (c.Factor == OtpTypeId.Telegram)
            {
                settings.TelegramId = c.TelegramId; settings.TelegramUsername = c.TelegramUsername;
                settings.TelegramEnabled = true; settings.TelegramOtpEnabled = true; settings.FastAuthTelegramEnabled = true;
                settings.NotificationChannel = LoginNotificationChannel.Telegram;
            }
            await passwords.UpdateUserPasswordHash(c.UserId, c.PasswordHash!);
            await users.ConfirmUserAsync(new ConfirmUserRequest { UserId = c.UserId }, cancellationToken: ct);
            if (c.LoginMode != AuthLoginMode.Password)
                response.RecoveryCodes.AddRange(await authentication.ReplaceRecoveryCodes(c.UserId, ct));
            c.PasswordHash = null;
        }

        var restriction = await users.GetAccountRestrictionAsync(
            new GetAccountRestrictionRequest { UserId = c.UserId }, cancellationToken: ct);
        if (restriction.Restriction.Status != BarkFluff.Proto.Users.AccountStatus.Active)
        {
            c.State = AuthChallengeState.Rejected;
            c.CodeHash = null;
            c.TelegramTokenHash = null;
            return new CompleteAuthChallengeResponse
            {
                State = AuthChallengeState.Rejected,
                ErrorCode = restriction.Restriction.Status == BarkFluff.Proto.Users.AccountStatus.Blocked
                    ? "account_blocked"
                    : "account_pending_deletion",
                AccountRestriction = new IdentityAccountRestrictionInfo
                {
                    Status = restriction.Restriction.Status,
                    Reason = restriction.Restriction.Reason,
                    DeletionScheduledAt = restriction.Restriction.DeletionScheduledAt,
                },
            };
        }

        response.Session = await Session(c, ct);
        await guard.ClearLoginFailuresAsync(c.Username, request.TrustedIpAddress, c.UserId, ct);
        return response;
    }

    private async Task<AuthResponse> Session(AuthenticationChallenge c, CancellationToken ct)
    {
        var createNewSession = !c.SessionId.HasValue;
        RefreshToken? token;
        if (c.SessionId.HasValue)
        {
            token = await db.RefreshTokens.SingleOrDefaultAsync(x => x.Id == c.SessionId && x.ExpiresAt > Now, ct) ?? throw Denied();
            var restriction = await users.GetAccountRestrictionAsync(
                new GetAccountRestrictionRequest { UserId = c.UserId }, cancellationToken: ct);
            AccountRestrictionStatusGuard.ThrowIfInactive(restriction.Restriction.Status);
        }
        else
        {
            var precheck = await users.GetAccountRestrictionAsync(
                new GetAccountRestrictionRequest { UserId = c.UserId }, cancellationToken: ct);
            AccountRestrictionStatusGuard.ThrowIfInactive(precheck.Restriction.Status);

            var account = await users.GetByIdAsync(new GetByIdRequest { UserId = c.UserId }, cancellationToken: ct);
            if (account.User == null || account.User.IsBot) throw Denied();
            var old = await db.RefreshTokens.Where(x => x.UserId == c.UserId && x.DeviceId == c.DeviceId).ToListAsync(ct);
            db.RefreshTokens.RemoveRange(old);
            token = new RefreshToken { Value = RefreshTokenGenerator.GenerateRefreshToken(), UserId = c.UserId,
                DeviceId = c.DeviceId, CreatedAt = Now, ExpiresAt = Now.AddDays(9999) };
            db.RefreshTokens.Add(token);
            await db.SaveChangesAsync(ct);
            c.SessionId = token.Id;
            await users.RegisterDeviceAsync(new RegisterDeviceRequest { UserId = c.UserId, DeviceId = c.DeviceId,
                OriginalName = c.DeviceName, OperationSystem = c.OperationSystem, AppName = c.AppName, Location = "" }, cancellationToken: ct);
            var restriction = await users.GetAccountRestrictionAsync(
                new GetAccountRestrictionRequest { UserId = c.UserId }, cancellationToken: ct);
            if (restriction.Restriction.Status != BarkFluff.Proto.Users.AccountStatus.Active)
            {
                try
                {
                    await publishEndpoint.Publish(new SessionRevokedEvent
                    {
                        UserId = c.UserId,
                        DeviceId = c.DeviceId,
                        AccessTokenExpiresAt = Now.AddMinutes(jwtSettings.ExpiryMinutes + 2),
                    }, ct);
                }
                finally
                {
                    db.RefreshTokens.Remove(token);
                    await db.SaveChangesAsync(CancellationToken.None);
                    await users.DeleteUserDeviceAsync(new DeleteUserDeviceRequest { UserId = c.UserId, DeviceId = c.DeviceId },
                        cancellationToken: CancellationToken.None);
                }

                AccountRestrictionStatusGuard.ThrowIfInactive(restriction.Restriction.Status);
            }

            if (createNewSession && c.Purpose == AuthenticationPurpose.SignIn)
            {
                using var locationTimeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
                locationTimeout.CancelAfter(TimeSpan.FromSeconds(2));
                var location = await locationClient.GetLocationString(c.IpAddress, "неизвестно", locationTimeout.Token);
                await loginNotifications.SendAsync(c.UserId, NotificationType.SuccessfulLogin, c.Username,
                    c.IpAddress, c.DeviceName, c.OperationSystem, c.AppName, location, Now, ct);
            }
        }
        if (c.ExpiresAt <= Now) throw Denied();
        return new AuthResponse { AccessToken = jwt.GenerateUserToken(c.UserId, c.DeviceId),
            RefreshToken = new Token { Value = token.Value, ExpirationDate = Timestamp.FromDateTime(token.ExpiresAt) } };
    }

}
