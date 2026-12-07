using BarkFluff.Identity.Domain;
using BarkFluff.Identity.Security;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Identity.Services;

public sealed partial class AuthenticationService
{
    public async Task<SecuritySettingsResponse> GetSecuritySettings(CancellationToken ct)
    {
        var userId = AuthenticatedUser();
        var settings = await Settings(userId, ct);
        var contacts = await users.GetUserContactsAsync(new GetUserContactsRequest { UserId = userId }, cancellationToken: ct);
        return new SecuritySettingsResponse
        {
            LoginMode = AuthenticationPolicy.Mode(settings), PreferredFactor = PreferredAvailableFactor(settings),
            AuthenticatorEnabled = settings?.OtpEnabled == true, EmailEnabled = settings?.EmailOtpEnabled == true,
            TelegramLinked = settings?.TelegramId.HasValue == true, TelegramEnabled = settings?.TelegramEnabled == true,
            TelegramOtpEnabled = settings?.TelegramOtpEnabled == true, FastAuthTelegramEnabled = settings?.FastAuthTelegramEnabled == true,
            TelegramUsername = settings?.TelegramUsername ?? "", VerifiedEmail = contacts.Contact?.Email ?? "",
            RemainingRecoveryCodes = await db.RecoveryCodes.CountAsync(x => x.UserId == userId && x.UsedAt == null, ct)
        };
    }

    internal async Task ConsumeProof(AuthChallengeReference reference, long userId, CancellationToken ct)
    {
        var proof = await Load(reference, ct);
        await RefreshState(proof, ct);
        if (proof.Purpose != AuthenticationPurpose.Reauthentication || proof.UserId != userId ||
            proof.State != AuthChallengeState.Completed || proof.ProofConsumed) throw Denied();
        proof.ProofConsumed = true;
    }

    internal async Task InvalidatePending(AuthUserProperty settings, Guid except, CancellationToken ct)
    {
        settings.PolicyVersion++;
        var pending = await db.AuthenticationChallenges.Where(x => x.UserId == settings.UserId && x.Id != except &&
            (x.State == AuthChallengeState.Waiting || x.State == AuthChallengeState.Approved ||
                (x.State == AuthChallengeState.Completed && x.Purpose == AuthenticationPurpose.Reauthentication))).ToListAsync(ct);
        foreach (var challenge in pending) challenge.State = AuthChallengeState.Cancelled;
    }

    public async Task<SecuritySettingsResponse> UpdateSecuritySettings(UpdateSecuritySettingsRequest input, bool unlink, CancellationToken ct)
    {
        var userId = AuthenticatedUser();
        await GuardRequest($"user:{userId}", false, ct);
        var recoveryCodes = await store.ForUser(userId, async () =>
        {
            var settings = await EnsureSettings(userId, ct);
            var hasTelegram = !unlink && settings.TelegramId.HasValue;
            var enabled = hasTelegram && input.TelegramEnabled;
            if (!enabled || unlink)
            {
                var channels = await LoginNotificationAvailability(userId, settings, ct);
                if (!channels.EmailAvailable)
                    throw Invalid("Add and verify an email before disabling or unlinking Telegram; at least one login alert channel must remain available");
                if (settings.NotificationChannel == LoginNotificationChannel.Telegram && channels.EmailAvailable)
                    settings.NotificationChannel = LoginNotificationChannel.Email;
            }
            if (input.TelegramEnabled && (!hasTelegram || !telegram.Configured)) throw Unavailable("Link Telegram first");
            if (input.LoginMode == AuthLoginMode.TelegramLogin && !enabled) throw Invalid("Choose a mode that does not require Telegram");
            if (input.LoginMode is not (AuthLoginMode.Password or AuthLoginMode.TelegramLogin or AuthLoginMode.PasswordSecondFactor))
                throw Invalid("Invalid sign-in mode");
            var factorAvailable = input.PreferredFactor switch
            {
                OtpTypeId.Authenticator => settings.OtpEnabled,
                OtpTypeId.Email => settings.EmailOtpEnabled && EmailAvailable,
                OtpTypeId.Telegram => enabled && input.TelegramOtpEnabled,
                _ => false
            };
            if (input.LoginMode == AuthLoginMode.PasswordSecondFactor && !factorAvailable)
                throw Invalid("Enable a second factor before selecting this mode");
            if (input.LoginMode != AuthLoginMode.TelegramLogin && string.IsNullOrWhiteSpace(await passwords.GetUserPasswordHash(userId)))
                throw Invalid("Set a password first");
            await ConsumeProof(input.SecurityProof, userId, ct);
            settings.LoginMode = input.LoginMode; settings.PreferredFactor = (OtpType)input.PreferredFactor;
            settings.TelegramEnabled = enabled; settings.TelegramOtpEnabled = enabled && input.TelegramOtpEnabled;
            settings.FastAuthTelegramEnabled = enabled && input.FastAuthTelegramEnabled;
            if (unlink) { settings.TelegramId = null; settings.TelegramUsername = null; }
            await InvalidatePending(settings, Guid.Empty, ct);
            return input.LoginMode != AuthLoginMode.Password && !await db.RecoveryCodes.AnyAsync(x => x.UserId == userId, ct)
                ? await ReplaceRecoveryCodes(userId, ct) : Array.Empty<string>();
        }, ct);
        var response = await GetSecuritySettings(ct);
        response.RecoveryCodes.AddRange(recoveryCodes);
        return response;
    }

    public async Task<AuthChallengeResponse> BeginTelegramBinding(SecurityProofRequest input, CancellationToken ct)
    {
        var userId = AuthenticatedUser();
        if (!telegram.Configured) throw Unavailable("Telegram is unavailable");
        await GuardRequest($"user:{userId}", true, ct);
        return await store.ForUser(userId, async () =>
        {
            var settings = await Settings(userId, ct);
            if (settings?.TelegramId.HasValue == true) throw Unavailable("Unlink the previous Telegram account first");
            await ConsumeProof(input.SecurityProof, userId, ct);
            var account = await users.GetByIdAsync(new GetByIdRequest { UserId = userId }, cancellationToken: ct);
            var (c, reference) = NewChallenge(AuthenticationPurpose.TelegramBinding, userId, account.User.Username, settings);
            c.Factor = OtpTypeId.Telegram;
            var url = await Deliver(c, ct);
            db.AuthenticationChallenges.Add(c);
            var response = await Describe(c, reference, ct); response.TelegramUrl = url;
            return response;
        }, ct);
    }

    public async Task<AuthChallengeResponse> BeginEmailBinding(BeginEmailBindingRequest input, CancellationToken ct)
    {
        var userId = AuthenticatedUser();
        if (!EmailAvailable || !ValidEmail(input.Email.Trim())) throw Invalid("A valid email and enabled email delivery are required");
        await GuardRequest($"user:{userId}", true, ct);
        return await store.ForUser(userId, async () =>
        {
            await ConsumeProof(input.SecurityProof, userId, ct);
            var account = await users.GetByIdAsync(new GetByIdRequest { UserId = userId }, cancellationToken: ct);
            var (c, reference) = NewChallenge(AuthenticationPurpose.EmailBinding, userId, account.User.Username, await Settings(userId, ct));
            c.Email = input.Email.Trim(); c.Factor = OtpTypeId.Email;
            await Deliver(c, ct);
            db.AuthenticationChallenges.Add(c);
            return await Describe(c, reference, ct);
        }, ct);
    }

    internal async Task<string[]> ReplaceRecoveryCodes(long userId, CancellationToken ct)
    {
        db.RecoveryCodes.RemoveRange(await db.RecoveryCodes.Where(x => x.UserId == userId).ToListAsync(ct));
        var codes = Enumerable.Range(0, 10).Select(_ => Convert.ToHexString(System.Security.Cryptography.RandomNumberGenerator.GetBytes(16)).ToLowerInvariant()).ToArray();
        db.RecoveryCodes.AddRange(codes.Select(code => new RecoveryCode { Id = Guid.NewGuid(), UserId = userId, Hash = secrets.Hash("recovery:" + code) }));
        return codes;
    }

}
