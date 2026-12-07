using BarkFluff.Identity.Domain;
using BarkFluff.Identity.Persistence.Contexts;
using BarkFluff.Identity.Security;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Identity.Services;

public sealed class AuthenticationChallengeCompletionService(
    AuthenticationService authentication,
    SignInScenarioService signIn,
    PasswordRecoveryScenarioService passwordRecovery,
    IdentityContext db,
    UsersServerApi.UsersServerApiClient users,
    IIdentityAbuseGuard guard)
{
    public async Task<CompleteAuthChallengeResponse> Complete(CompleteAuthChallengeRequest input, CancellationToken ct)
    {
        await authentication.GuardRequest(input.Challenge?.Id ?? "", false, ct);
        return await authentication.WithChallenge(input.Challenge!, async challenge =>
        {
            if (challenge.State is not (AuthChallengeState.Waiting or AuthChallengeState.Approved or AuthChallengeState.Completed))
                return new CompleteAuthChallengeResponse { State = challenge.State };
            if (challenge.UserId != 0) await guard.EnsureUserAllowedAsync(challenge.UserId, ct);
            if (challenge.State == AuthChallengeState.Waiting &&
                !await authentication.VerifyChallengeCode(challenge, input.Code, input.UseRecoveryCode, ct))
                return new CompleteAuthChallengeResponse { State = challenge.State, ErrorCode = "invalid_code" };
            if (challenge.Purpose == AuthenticationPurpose.SignIn && challenge.UserId == 0)
                throw AuthenticationService.Denied();

            CompleteAuthChallengeResponse response;
            if (challenge.Purpose is AuthenticationPurpose.SignIn or AuthenticationPurpose.Registration)
            {
                response = await signIn.CompleteSignInOrRegistration(challenge, ct);
                if (response.State == AuthChallengeState.Rejected) return response;
            }
            else
                response = new CompleteAuthChallengeResponse { State = AuthChallengeState.Completed };

            if (challenge.Purpose == AuthenticationPurpose.TelegramBinding && challenge.State != AuthChallengeState.Completed)
            {
                if (authentication.AuthenticatedUser() != challenge.UserId || !authentication.TelegramConfigured || !challenge.TelegramId.HasValue)
                    throw AuthenticationService.Denied();
                if (await db.AuthUserProperties.AnyAsync(x => x.TelegramId == challenge.TelegramId && x.UserId != challenge.UserId, ct))
                    throw AuthenticationService.Unavailable("Telegram is already linked to an account on this node");
                var settings = await authentication.EnsureSettings(challenge.UserId, ct);
                settings.TelegramId = challenge.TelegramId;
                settings.TelegramUsername = challenge.TelegramUsername;
                settings.TelegramEnabled = true;
                settings.TelegramOtpEnabled = true;
                settings.FastAuthTelegramEnabled = true;
                await authentication.InvalidatePending(settings, challenge.Id, ct);
                challenge.PolicyVersion = settings.PolicyVersion;
                if (!await db.RecoveryCodes.AnyAsync(x => x.UserId == challenge.UserId && x.UsedAt == null, ct))
                    response.RecoveryCodes.AddRange(await authentication.ReplaceRecoveryCodes(challenge.UserId, ct));
            }
            else if (challenge.Purpose == AuthenticationPurpose.EmailBinding && challenge.State != AuthChallengeState.Completed)
            {
                if (authentication.AuthenticatedUser() != challenge.UserId) throw AuthenticationService.Denied();
                await users.SetVerifiedEmailAsync(
                    new SetVerifiedEmailRequest { UserId = challenge.UserId, Email = challenge.Email! }, cancellationToken: ct);
                var settings = await authentication.EnsureSettings(challenge.UserId, ct);
                await authentication.InvalidatePending(settings, challenge.Id, ct);
                challenge.PolicyVersion = settings.PolicyVersion;
            }
            else if (challenge.Purpose == AuthenticationPurpose.Reauthentication)
            {
                if (challenge.ProofConsumed || authentication.AuthenticatedUser() != challenge.UserId)
                    throw AuthenticationService.Denied();
                response.SecurityProof = input.Challenge;
            }
            else if (challenge.Purpose == AuthenticationPurpose.PasswordRecovery)
                response = passwordRecovery.CompleteRecovery(challenge, input.Challenge!);
            else if (challenge.Purpose == AuthenticationPurpose.FastAuth)
                throw AuthenticationService.Denied();

            challenge.State = AuthChallengeState.Completed;
            challenge.CodeHash = null;
            challenge.TelegramTokenHash = null;
            return response;
        }, ct);
    }
}
