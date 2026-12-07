using BarkFluff.Identity.Domain;
using BarkFluff.Identity.Infrastructure;
using BarkFluff.Identity.Persistence.Contexts;
using BarkFluff.Identity.Persistence.Services;
using BarkFluff.Identity.Security;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Identity;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Identity.Services;

public sealed class PasswordRecoveryScenarioService(
    AuthenticationService authentication,
    IdentityContext db,
    AuthenticationSecrets secrets,
    UsersServerApi.UsersServerApiClient users,
    PasswordsStorage passwords)
{
    public async Task<AuthChallengeResponse> BeginPasswordRecovery(BeginPasswordRecoveryRequest input, CancellationToken ct)
    {
        authentication.DeviceId();
        if (!authentication.EmailAvailable)
            throw AuthenticationService.Unavailable("Email recovery is unavailable; use an existing session or a recovery code to sign in");
        await authentication.GuardRequest(input.Login, true, ct);
        var account = await authentication.FindUser(input.Login, ct);
        if (account?.AccountStatus != BarkFluff.Proto.Users.AccountStatus.Active)
            account = null;
        var settings = account == null ? null : await authentication.Settings(account.Id, ct);
        var (challenge, reference) = authentication.NewChallenge(AuthenticationPurpose.PasswordRecovery,
            account?.Id ?? 0, account?.Username ?? input.Login, settings);
        challenge.Factor = OtpTypeId.Email;
        if (account != null)
        {
            challenge.Email = (await users.GetUserContactsAsync(
                new GetUserContactsRequest { UserId = account.Id }, cancellationToken: ct)).Contact?.Email;
            if (!string.IsNullOrWhiteSpace(challenge.Email)) await authentication.Deliver(challenge, ct);
        }
        // Even a missing account has a code-entry screen, but can never yield a proof.
        challenge.CodeHash ??= secrets.Hash(AuthenticationSecrets.NewSecret());
        db.AuthenticationChallenges.Add(challenge);
        await db.SaveChangesAsync(ct);
        return await authentication.Describe(challenge, reference, ct);
    }

    public async Task<SetPasswordResponse> SetRecoveredPassword(SetRecoveredPasswordRequest input, CancellationToken ct)
    {
        AuthenticationService.ValidatePassword(input.Password);
        await authentication.GuardRequest(input.SecurityProof?.Id ?? "", false, ct);
        return await authentication.WithChallenge(input.SecurityProof!, async challenge =>
        {
            if (challenge.Purpose != AuthenticationPurpose.PasswordRecovery ||
                challenge.State != AuthChallengeState.Completed || challenge.ProofConsumed || challenge.UserId == 0)
                throw AuthenticationService.Denied();
            var restriction = await users.GetAccountRestrictionAsync(
                new GetAccountRestrictionRequest { UserId = challenge.UserId }, cancellationToken: ct);
            AccountRestrictionStatusGuard.ThrowIfInactive(restriction.Restriction.Status);
            await passwords.UpdateUserPasswordHash(challenge.UserId, PasswordHasher.HashPassword(input.Password));
            challenge.ProofConsumed = true;
            await authentication.InvalidatePending(await authentication.EnsureSettings(challenge.UserId, ct), challenge.Id, ct);
            return new SetPasswordResponse();
        }, ct);
    }

    internal CompleteAuthChallengeResponse CompleteRecovery(
        AuthenticationChallenge challenge,
        AuthChallengeReference reference)
    {
        if (challenge.ProofConsumed) throw AuthenticationService.Denied();
        return new CompleteAuthChallengeResponse { State = AuthChallengeState.Completed, SecurityProof = reference };
    }
}
