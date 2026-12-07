using BarkFluff.Identity.Domain;
using BarkFluff.Identity.Infrastructure;
using BarkFluff.Identity.Persistence.Contexts;
using BarkFluff.Identity.Persistence.Services;
using BarkFluff.Identity.Security;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Identity.Services;

public sealed class OtpVerificationScenarioService(
    AuthenticationService authentication,
    IdentityContext db,
    AuthenticationStore store,
    UsersServerApi.UsersServerApiClient users)
{
    public async Task ValidateFactorRemoval(OtpTypeId factor, CancellationToken ct)
    {
        var settings = await authentication.Settings(authentication.AuthenticatedUser(), ct);
        if (AuthenticationPolicy.Mode(settings) == AuthLoginMode.PasswordSecondFactor &&
            !authentication.AvailableFactors(settings).Any(f => f != factor))
            throw AuthenticationService.Invalid("Select a different sign-in mode before removing the last factor");
    }

    public async Task<T> SetupFactor<T>(AuthChallengeReference reference, OtpTypeId factor, Func<Task<T>> action, CancellationToken ct)
    {
        var userId = authentication.AuthenticatedUser();
        await authentication.GuardRequest($"user:{userId}", true, ct);
        return await store.ForUser(userId, async () =>
        {
            var settings = await authentication.Settings(userId, ct);
            if (factor is not (OtpTypeId.Authenticator or OtpTypeId.Email) || AuthenticationPolicy.FactorEnabled(settings, factor))
                throw AuthenticationService.Invalid("Choose a factor that is not already enabled");
            if (factor == OtpTypeId.Email)
            {
                var contact = await users.GetUserContactsAsync(new GetUserContactsRequest { UserId = userId }, cancellationToken: ct);
                if (!authentication.EmailAvailable || string.IsNullOrWhiteSpace(contact.Contact?.Email))
                    throw AuthenticationService.Unavailable("Verify an email first");
            }
            await authentication.ConsumeProof(reference, userId, ct);
            var proof = await authentication.Load(reference, ct);
            proof.ProofScope = "otp_setup:" + factor;
            return await action();
        }, ct);
    }

    public async Task<ConfirmOtpVerificationResponse> ConfirmFactorSetup(
        AuthChallengeReference reference,
        Func<Task<ConfirmOtpVerificationResponse>> action,
        CancellationToken ct)
    {
        var userId = authentication.AuthenticatedUser();
        return await store.ForUser(userId, async () =>
        {
            var proof = await authentication.Load(reference, ct);
            await authentication.RefreshState(proof, ct);
            var settings = await authentication.Settings(userId, ct) ?? throw AuthenticationService.Denied();
            if (proof.UserId != userId || proof.Purpose != AuthenticationPurpose.Reauthentication ||
                proof.State != AuthChallengeState.Completed || !proof.ProofConsumed ||
                proof.ProofScope != "otp_setup:" + (OtpTypeId)settings.SelectedOtpType) throw AuthenticationService.Denied();
            var result = await action();
            proof.ProofScope = "otp_setup_completed";
            await authentication.InvalidatePending(settings, proof.Id, ct);
            if (!await db.RecoveryCodes.AnyAsync(x => x.UserId == userId, ct))
                result.RecoveryCodes.AddRange(await authentication.ReplaceRecoveryCodes(userId, ct));
            return result;
        }, ct);
    }

    public async Task<T> RemoveFactor<T>(AuthChallengeReference reference, OtpTypeId factor, Func<Task<T>> action, CancellationToken ct)
    {
        var userId = authentication.AuthenticatedUser();
        return await store.ForUser(userId, async () =>
        {
            await ValidateFactorRemoval(factor, ct);
            await authentication.ConsumeProof(reference, userId, ct);
            var result = await action();
            var settings = await authentication.EnsureSettings(userId, ct);
            await authentication.InvalidatePending(settings, Guid.Empty, ct);
            return result;
        }, ct);
    }

    public Task<DisableOtpVerificationResponse> DisableFactor(DisableOtpVerificationRequest input, CancellationToken ct) =>
        RemoveFactor(input.SecurityProof, input.OtpType, async () =>
        {
            var settings = await authentication.EnsureSettings(authentication.AuthenticatedUser(), ct);
            if (input.OtpType == OtpTypeId.Authenticator) { settings.OtpEnabled = false; settings.OtpSecret = null; }
            else if (input.OtpType == OtpTypeId.Email) { settings.EmailOtpEnabled = false; settings.LastEmailAuthCode = null; }
            else throw AuthenticationService.Invalid("Use Telegram settings to disable Telegram");
            settings.PreferredFactor = (OtpType)authentication.PreferredAvailableFactor(settings);
            return new DisableOtpVerificationResponse();
        }, ct);

    public async Task<RecoveryCodesResponse> GenerateRecoveryCodes(SecurityProofRequest input, CancellationToken ct)
    {
        var userId = authentication.AuthenticatedUser();
        await authentication.GuardRequest($"user:{userId}", false, ct);
        return await store.ForUser(userId, async () =>
        {
            await authentication.ConsumeProof(input.SecurityProof, userId, ct);
            var result = new RecoveryCodesResponse();
            result.Codes.AddRange(await authentication.ReplaceRecoveryCodes(userId, ct));
            return result;
        }, ct);
    }

    public async Task<AuthChallengeResponse> BeginReauthentication(BeginReauthenticationRequest input, CancellationToken ct)
    {
        var userId = authentication.AuthenticatedUser();
        await authentication.GuardRequest($"user:{userId}", true, ct);
        return await store.ForUser(userId, async () =>
        {
            var settings = await authentication.Settings(userId, ct);
            var account = await users.GetByIdAsync(new GetByIdRequest { UserId = userId }, cancellationToken: ct);
            if (AuthenticationPolicy.Mode(settings) != AuthLoginMode.TelegramLogin)
                await authentication.VerifyPassword(userId, account.User.Username, input.Password, ct);
            var (challenge, reference) = authentication.NewChallenge(
                AuthenticationPurpose.Reauthentication, userId, account.User.Username, settings);
            await authentication.PrepareSignIn(challenge, settings, input.Factor, input.UseRecoveryCode, ct);
            db.AuthenticationChallenges.Add(challenge);
            return await authentication.Describe(challenge, reference, ct);
        }, ct);
    }

    internal CompleteAuthChallengeResponse CompleteReauthentication(
        AuthenticationChallenge challenge, AuthChallengeReference reference)
    {
        if (challenge.ProofConsumed || authentication.AuthenticatedUser() != challenge.UserId)
            throw AuthenticationService.Denied();
        return new CompleteAuthChallengeResponse { State = AuthChallengeState.Completed, SecurityProof = reference };
    }
}
