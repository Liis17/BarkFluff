using System.Text.Json;
using System.Text.RegularExpressions;
using BarkFluff.GrpcServer.Tracker;
using BarkFluff.Identity.Domain;
using BarkFluff.Identity.Infrastructure;
using BarkFluff.Identity.Host;
using BarkFluff.GrpcServer.Metrics;
using Microsoft.Extensions.DependencyInjection;
using BarkFluff.Identity.Persistence.Contexts;
using BarkFluff.Identity.Persistence.Services;
using BarkFluff.Identity.Security;
using BarkFluff.Identity.Services;
using BarkFluff.Identity.Settings;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Identity;
using BarkFluff.Shared.Queue.Identity;
using BarkFluff.Shared.Queue.Notifications;
using Grpc.Core;
using MassTransit;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.EntityFrameworkCore;
using Moq;
using Xunit;

namespace BarkFluff.Identity.Tests.Features;

public class AuthenticationFlowTests
{
    [Theory]
    [InlineData(AccountStatus.Blocked, "account_blocked")]
    [InlineData(AccountStatus.PendingDeletion, "account_pending_deletion")]
    public async Task Complete_RestrictedAccountAfterFactorProofReturnsRestrictionWithoutSession(
        AccountStatus status, string errorCode)
    {
        using var h = new Harness();
        await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        var messagesBeforeComplete = h.Bot.Messages.Count;
        var code = h.Bot.LastCode;
        var deletionDate = DateTime.UtcNow.AddDays(4);
        h.SetRestriction(status, "node policy", status == AccountStatus.PendingDeletion ? deletionDate : null);

        var result = await h.Complete(pending, code);

        Assert.Equal(AuthChallengeState.Rejected, result.State);
        Assert.Equal(errorCode, result.ErrorCode);
        Assert.Equal(status, result.AccountRestriction.Status);
        Assert.Equal("node policy", result.AccountRestriction.Reason);
        if (status == AccountStatus.PendingDeletion)
            Assert.Equal(deletionDate, result.AccountRestriction.DeletionScheduledAt.ToDateTime());
        Assert.Null(result.Session);
        Assert.Equal(1, h.RegisteredDevices);
        Assert.Equal(messagesBeforeComplete, h.Bot.Messages.Count);

        var repeated = await h.Complete(pending, code);
        Assert.Equal(AuthChallengeState.Rejected, repeated.State);
        Assert.Null(repeated.Session);
    }

    [Fact]
    public async Task Complete_StatusChangesBeforeSessionCreation_DoesNotCreateTokenOrDevice()
    {
        using var h = new Harness();
        await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        h.BlockRestrictionOnCheck = h.RestrictionCheckCount + 2;

        await Assert.ThrowsAsync<AccountBlockedException>(() => h.Complete(pending, h.Bot.LastCode));

        Assert.Single(h.Db.RefreshTokens);
        Assert.Equal(1, h.RegisteredDevices);
        Assert.Equal(0, h.DeletedDevices);
        Assert.Equal(0, h.SessionRevocations);
    }

    [Fact]
    public async Task Complete_StatusChangesAfterSessionCreation_RemovesOrphanedToken()
    {
        using var h = new Harness();
        await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        h.BlockRestrictionOnCheck = h.RestrictionCheckCount + 3;

        await Assert.ThrowsAsync<AccountBlockedException>(() => h.Complete(pending, h.Bot.LastCode));

        Assert.Empty(h.Db.RefreshTokens);
        Assert.Equal(2, h.RegisteredDevices);
        Assert.Equal(1, h.DeletedDevices);
        Assert.Equal(1, h.SessionRevocations);
    }

    [Fact]
    public async Task Complete_StatusChangesAfterSessionCreation_StillRemovesTokenWhenRevocationPublishFails()
    {
        using var h = new Harness();
        await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        h.BlockRestrictionOnCheck = h.RestrictionCheckCount + 3;
        h.FailRevocationPublish = true;

        await Assert.ThrowsAsync<InvalidOperationException>(() => h.Complete(pending, h.Bot.LastCode));

        Assert.Empty(h.Db.RefreshTokens);
        Assert.Equal(2, h.RegisteredDevices);
    }

    [Fact]
    public async Task TelegramRegistration_WithoutSmtp_RequiresButtonAndReturnsOneSession()
    {
        using var h = new Harness();
        var pending = await h.Service.BeginRegistration(h.Registration(), default);
        Assert.StartsWith("https://t.me/test_bot?start=", pending.TelegramUrl);
        await h.StartBot(pending);
        Assert.Equal(AuthChallengeState.Waiting, (await h.Service.Status(pending.Challenge, default)).State);
        await h.Approve(999); // A different Telegram account cannot approve.
        Assert.Equal(AuthChallengeState.Waiting, (await h.Service.Status(pending.Challenge, default)).State);
        await h.Approve();
        var result = await h.Complete(pending);
        Assert.NotEmpty(result.Session.RefreshToken.Value);
        Assert.Equal(10, result.RecoveryCodes.Count);
        Assert.Empty(h.Emails);
        var repeated = await h.Complete(pending);
        Assert.Equal(result.Session.RefreshToken.Value, repeated.Session.RefreshToken.Value);
        Assert.Empty(repeated.RecoveryCodes);
        Assert.Equal(1, h.RegisteredDevices);
        Assert.Equal("", h.LastDraft!.Email);
    }

    [Fact]
    public async Task TelegramApproval_UsesEmojisAndEditsOriginalMessageAfterApproval()
    {
        using var h = new Harness();
        var pending = await h.Service.BeginRegistration(h.Registration(), default);
        await h.StartBot(pending);

        var message = h.Bot.Messages.Last(x => x.Token != null);
        Assert.Contains("🔐", message.Text);
        Assert.Contains("👤 Аккаунт:", message.Text);

        await h.Approve(999);
        Assert.Empty(h.Bot.Edits);

        await h.Approve();

        var edit = Assert.Single(h.Bot.Edits);
        Assert.Equal(123, edit.Chat);
        Assert.Equal(456, edit.MessageId);
        Assert.StartsWith("✅ Запрос подтверждён · ", edit.Text);
    }

    [Fact]
    public async Task TelegramRejection_EditsOriginalMessageWithRejectedStatus()
    {
        using var h = new Harness();
        var pending = await h.Service.BeginRegistration(h.Registration(), default);
        await h.StartBot(pending);

        await h.Reject();

        var edit = Assert.Single(h.Bot.Edits);
        Assert.StartsWith("❌ Запрос отклонён · ", edit.Text);
        Assert.Equal(AuthChallengeState.Rejected, (await h.Service.Status(pending.Challenge, default)).State);
    }

    [Fact]
    public async Task WrongPassword_DoesNotSendTelegramSecondFactorCode()
    {
        using var h = new Harness();
        await h.Register();
        var before = h.Bot.Messages.Count;
        await Assert.ThrowsAsync<InvalidLoginOrPasswordException>(() => h.Service.BeginSignIn(h.SignIn(password: "incorrect"), default));
        var newMessages = h.Bot.Messages.Skip(before).ToArray();
        Assert.Contains(newMessages, x => x.Text.Contains("Неудачная попытка входа"));
        Assert.DoesNotContain(newMessages, x => x.Text.Contains("Действует 5 минут"));
    }

    [Fact]
    public async Task WrongPassword_SendsLoginAttemptAlertToSelectedTelegramChannel()
    {
        using var h = new Harness();
        await h.Register();
        var before = h.Bot.Messages.Count;

        await Assert.ThrowsAsync<InvalidLoginOrPasswordException>(() => h.Service.BeginSignIn(h.SignIn(password: "incorrect"), default));

        var alert = Assert.Single(h.Bot.Messages.Skip(before), x => x.Text.Contains("Неудачная попытка входа"));
        Assert.Equal(123, alert.Chat);
        Assert.Null(alert.Token);
    }

    [Fact]
    public async Task SignIn_SendsOneSelectedTelegramAlertEvenWhenChallengeIsCompletedAgain()
    {
        using var h = new Harness();
        await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);

        await h.Complete(pending, h.Bot.LastCode);
        var alertCount = h.Bot.Messages.Count(x => x.Text.StartsWith("🔐 Вход в аккаунт · "));
        await h.Complete(pending, h.Bot.LastCode);

        Assert.Equal(1, alertCount);
        Assert.Equal(alertCount, h.Bot.Messages.Count(x => x.Text.StartsWith("🔐 Вход в аккаунт · ")));
    }

    [Fact]
    public async Task LoginNotificationChannel_AlwaysUsesOneAvailableMethodAndCannotBeDisabled()
    {
        using var h = new Harness(emailEnabled: true);
        await h.Register();

        var current = await h.Service.GetLoginNotificationSettings(default);
        Assert.True(current.EmailAvailable);
        Assert.True(current.TelegramAvailable);
        Assert.Equal(LoginNotificationChannel.Telegram, current.Channel);

        var changed = await h.Service.SetLoginNotificationChannel(new SetLoginNotificationChannelRequest
        { Channel = LoginNotificationChannel.Email }, default);
        Assert.Equal(LoginNotificationChannel.Email, changed.Channel);

        await Assert.ThrowsAsync<RpcException>(() => h.Service.SetLoginNotificationChannel(
            new SetLoginNotificationChannelRequest { Channel = (LoginNotificationChannel)0 }, default));
    }

    [Fact]
    public async Task SelectedEmailChannel_SendsLoginAttemptToEmailOnly()
    {
        using var h = new Harness(emailEnabled: true);
        await h.Register();
        await h.Service.SetLoginNotificationChannel(new SetLoginNotificationChannelRequest
        { Channel = LoginNotificationChannel.Email }, default);
        var telegramMessages = h.Bot.Messages.Count;

        await Assert.ThrowsAsync<InvalidLoginOrPasswordException>(() => h.Service.BeginSignIn(h.SignIn(password: "incorrect"), default));

        Assert.Contains(h.Emails, x => x.Type == NotificationType.FailedLogin);
        Assert.DoesNotContain(h.Bot.Messages.Skip(telegramMessages), x => x.Text.Contains("Неудачная попытка входа"));
    }

    [Fact]
    public async Task LoginNotificationChannel_FallsBackToTelegramWhenEmailIsUnavailable()
    {
        using var h = new Harness();
        await h.Register();

        var settings = await h.Service.GetLoginNotificationSettings(default);

        Assert.False(settings.EmailAvailable);
        Assert.True(settings.TelegramAvailable);
        Assert.Equal(LoginNotificationChannel.Telegram, settings.Channel);
    }

    [Fact]
    public async Task ResolveSignIn_ReturnsEffectiveModesAndDoesNotCreateSideEffects()
    {
        using var h = new Harness(emailEnabled: true);
        await h.Register(AuthLoginMode.Password);
        var challengeCount = await h.Db.AuthenticationChallenges.CountAsync();
        var telegramCount = h.Bot.Messages.Count;
        var emailCount = h.Emails.Count;
        var guardCalls = h.AbuseGuard.RequestAllowedCalls;

        var password = await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "  newuser  " }, default);
        Assert.Equal(AuthLoginMode.Password, password.LoginMode);
        Assert.Equal("newuser", h.LastFindByLogin!.Username);
        Assert.Equal(AuthLoginMode.Password,
            (await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "  owner@example.com  " }, default)).LoginMode);
        Assert.Equal("owner@example.com", h.LastFindByLogin!.Email);

        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        settings.LoginMode = AuthLoginMode.TelegramLogin;
        await h.Db.SaveChangesAsync();
        Assert.Equal(AuthLoginMode.TelegramLogin,
            (await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "newuser" }, default)).LoginMode);

        settings.LoginMode = AuthLoginMode.PasswordSecondFactor;
        settings.OtpEnabled = true;
        await h.Db.SaveChangesAsync();
        Assert.Equal(AuthLoginMode.PasswordSecondFactor,
            (await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "newuser" }, default)).LoginMode);

        settings.LoginMode = AuthLoginMode.LoginModeUnspecified;
        settings.OtpEnabled = true;
        settings.EmailOtpEnabled = false;
        await h.Db.SaveChangesAsync();
        Assert.Equal(AuthLoginMode.PasswordSecondFactor,
            (await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "newuser" }, default)).LoginMode);

        settings.OtpEnabled = false;
        settings.EmailOtpEnabled = true;
        await h.Db.SaveChangesAsync();
        Assert.Equal(AuthLoginMode.PasswordSecondFactor,
            (await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "newuser" }, default)).LoginMode);

        Assert.Equal(challengeCount, await h.Db.AuthenticationChallenges.CountAsync());
        Assert.Equal(telegramCount, h.Bot.Messages.Count);
        Assert.Equal(emailCount, h.Emails.Count);
        Assert.Equal(guardCalls + 6, h.AbuseGuard.RequestAllowedCalls);
        Assert.Equal("newuser", h.AbuseGuard.LastSubject);
        Assert.False(h.AbuseGuard.LastCountSubject);
        Assert.Equal(0, h.AbuseGuard.LoginFailureCalls);
        Assert.Equal(0, h.AbuseGuard.SubjectRequestCalls);
    }

    [Fact]
    public async Task ResolveSignIn_UnknownDraftAndBotReturnUnspecifiedMode()
    {
        using var h = new Harness();
        await h.Register();
        var challengeCount = await h.Db.AuthenticationChallenges.CountAsync();
        var telegramCount = h.Bot.Messages.Count;
        h.SetLoginNotFound(true); // Users returns UserNotFound for both absent and draft users.

        var missing = await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "unknown" }, default);
        Assert.Equal("account_not_found", missing.ErrorCode);
        Assert.Equal(AuthLoginMode.LoginModeUnspecified, missing.LoginMode);

        h.SetLoginNotFound(false);
        h.SetLoginUser(new User { Id = 43, Username = "helper", IsBot = true });
        var bot = await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "helper" }, default);
        Assert.Equal("account_not_found", bot.ErrorCode);
        Assert.Equal(AuthLoginMode.LoginModeUnspecified, bot.LoginMode);
        Assert.Equal(challengeCount, await h.Db.AuthenticationChallenges.CountAsync());
        Assert.Equal(telegramCount, h.Bot.Messages.Count);
        Assert.Equal(0, h.AbuseGuard.LoginFailureCalls);
        Assert.False(h.AbuseGuard.LastCountSubject);
    }

    [Fact]
    public async Task ResolveSignIn_RateGuardDenialStopsAccountLookup()
    {
        using var h = new Harness();
        var guard = new Mock<IIdentityAbuseGuard>();
        guard.Setup(x => x.EnsureRequestAllowedAsync(IdentityAbuseOperation.Auth, "127.0.0.1", "newuser", false,
                It.IsAny<CancellationToken>()))
            .ThrowsAsync(new IdentityLockoutException());
        var service = h.CreateServiceWithGuard(h.Db, guard.Object);

        await Assert.ThrowsAsync<IdentityLockoutException>(() => service.ResolveSignIn(
            new ResolveSignInRequest { Login = "  newuser  " }, default));

        guard.Verify(x => x.EnsureRequestAllowedAsync(IdentityAbuseOperation.Auth, "127.0.0.1", "newuser", false,
            It.IsAny<CancellationToken>()), Times.Once);
        Assert.Null(h.LastFindByLogin);
        Assert.Empty(h.Bot.Messages);
    }

    [Fact]
    public async Task ResolveSignIn_RejectsBlankAndOverlongLogin()
    {
        using var h = new Harness();

        foreach (var login in new[] { "", "   ", new string('a', 255) })
        {
            var error = await Assert.ThrowsAsync<RpcException>(() => h.Service.ResolveSignIn(
                new ResolveSignInRequest { Login = login }, default));
            Assert.Equal(StatusCode.InvalidArgument, error.StatusCode);
        }

        Assert.Null(h.LastFindByLogin);
        Assert.Equal(3, h.AbuseGuard.RequestAllowedCalls);
        Assert.False(h.AbuseGuard.LastCountSubject);
    }

    [Fact]
    public async Task BeginSignIn_OptInReportsModeChangesWithoutPasswordChecksOrChallenges()
    {
        using var h = new Harness();
        await h.Register(AuthLoginMode.TelegramLogin);
        var resolved = await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "newuser" }, default);
        Assert.Equal(AuthLoginMode.TelegramLogin, resolved.LoginMode);

        var challengeCount = await h.Db.AuthenticationChallenges.CountAsync();
        var telegramCount = h.Bot.Messages.Count;
        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        settings.LoginMode = AuthLoginMode.Password;
        await h.Db.SaveChangesAsync();

        var oldTelegramSelection = new BeginSignInRequest
        {
            Login = "newuser", LoginMode = AuthLoginMode.TelegramLogin, ReportLoginModeMismatch = true
        };
        Assert.Equal("login_mode_disabled", (await h.Service.BeginSignIn(oldTelegramSelection, default)).ErrorCode);

        settings.LoginMode = AuthLoginMode.TelegramLogin;
        await h.Db.SaveChangesAsync();
        var oldPasswordSelection = new BeginSignInRequest
        {
            Login = "newuser", Password = "incorrect", LoginMode = AuthLoginMode.Password,
            ReportLoginModeMismatch = true
        };
        Assert.Equal("login_mode_disabled", (await h.Service.BeginSignIn(oldPasswordSelection, default)).ErrorCode);

        Assert.Equal(challengeCount, await h.Db.AuthenticationChallenges.CountAsync());
        Assert.Equal(telegramCount, h.Bot.Messages.Count);
        Assert.Equal(0, h.AbuseGuard.LoginFailureCalls);
    }

    [Fact]
    public async Task BeginSignIn_OptInUnknownAccountDoesNotCreateTelegramDecoy()
    {
        using var h = new Harness();
        h.SetLoginNotFound(true);
        var response = await h.Service.BeginSignIn(new BeginSignInRequest
        {
            Login = "unknown", LoginMode = AuthLoginMode.TelegramLogin, ReportLoginModeMismatch = true
        }, default);

        Assert.Equal("account_not_found", response.ErrorCode);
        Assert.Equal(0, await h.Db.AuthenticationChallenges.CountAsync());
        Assert.Empty(h.Bot.Messages);
        Assert.Equal(0, h.AbuseGuard.LoginFailureCalls);
    }

    [Fact]
    public async Task BeginSignIn_OptInStillRequiresPasswordBeforeRecoveryCode()
    {
        using var h = new Harness();
        var registration = await h.Register();
        var input = h.SignIn();
        input.UseRecoveryCode = true;
        input.ReportLoginModeMismatch = true;

        var pending = await h.Service.BeginSignIn(input, default);
        Assert.NotNull((await h.Complete(pending, registration.RecoveryCodes[0], recovery: true)).Session);

        input.Password = "";
        await Assert.ThrowsAsync<InvalidLoginOrPasswordException>(() => h.Service.BeginSignIn(input, default));
    }

    [Fact]
    public async Task BeginSignIn_OptInWrongPasswordDoesNotSendSecondFactorCode()
    {
        using var h = new Harness();
        await h.Register();
        var before = h.Bot.Messages.Count;
        var request = h.SignIn(password: "incorrect");
        request.ReportLoginModeMismatch = true;

        await Assert.ThrowsAsync<InvalidLoginOrPasswordException>(() => h.Service.BeginSignIn(request, default));

        var newMessages = h.Bot.Messages.Skip(before).ToArray();
        Assert.Contains(newMessages, x => x.Text.Contains("Неудачная попытка входа"));
        Assert.DoesNotContain(newMessages, x => x.Text.Contains("Действует 5 минут"));
    }

    [Fact]
    public async Task CorrectPasswordWithDisabledSignInMode_ReturnsTypedErrorWithoutCreatingChallenge()
    {
        using var h = new Harness();
        await h.Register();
        var challengeCount = await h.Db.AuthenticationChallenges.CountAsync();
        var messageCount = h.Bot.Messages.Count;
        var request = h.SignIn();
        request.LoginMode = AuthLoginMode.Password;

        var response = await h.Service.BeginSignIn(request, default);

        Assert.Equal("login_mode_disabled", response.ErrorCode);
        Assert.Equal(challengeCount, await h.Db.AuthenticationChallenges.CountAsync());
        Assert.Equal(messageCount, h.Bot.Messages.Count);
    }

    [Fact]
    public async Task WrongPasswordWithDisabledSignInMode_DoesNotRevealConfiguredMode()
    {
        using var h = new Harness();
        await h.Register();
        var request = h.SignIn(password: "incorrect");
        request.LoginMode = AuthLoginMode.Password;

        await Assert.ThrowsAsync<InvalidLoginOrPasswordException>(() => h.Service.BeginSignIn(request, default));
    }

    [Fact]
    public async Task PasswordAndTelegramCode_RejectsWrongCodesAndAcceptsDeliveredCode()
    {
        using var h = new Harness(); await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        var wrong = await h.Complete(pending, "invalid");
        Assert.Null(wrong.Session);
        Assert.Equal("invalid_code", wrong.ErrorCode);
        var result = await h.Complete(pending, h.Bot.LastCode);
        Assert.NotNull(result.Session);
    }

    [Fact]
    public async Task PreferredEmailUnavailableOnNode_FallsBackToEnabledTelegramFactor()
    {
        using var h = new Harness(); await h.Register();
        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        settings.EmailOtpEnabled = true;
        settings.PreferredFactor = BarkFluff.Identity.Domain.OtpType.Email;
        await h.Db.SaveChangesAsync();

        Assert.Equal(OtpTypeId.Telegram, (await h.Service.GetSecuritySettings(default)).PreferredFactor);
        var input = h.SignIn(); input.Factor = OtpTypeId.Unknown;
        var pending = await h.Service.BeginSignIn(input, default);
        Assert.Equal(OtpTypeId.Telegram, pending.Factor);
        Assert.True(pending.NeedsCode);
    }

    [Fact]
    public async Task DisablingAuthenticator_PrefersTelegramWhenEmailIsDisabledOnNode()
    {
        using var h = new Harness(); await h.Register();
        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        settings.OtpEnabled = true;
        settings.EmailOtpEnabled = true;
        settings.PreferredFactor = BarkFluff.Identity.Domain.OtpType.Email;
        await h.Db.SaveChangesAsync();

        var reauthentication = await h.Service.BeginReauthentication(new BeginReauthenticationRequest
        { Password = "password123", Factor = OtpTypeId.Telegram }, default);
        var proof = (await h.Complete(reauthentication, h.Bot.LastCode)).SecurityProof;
        await h.Service.DisableFactor(new DisableOtpVerificationRequest
        { OtpType = OtpTypeId.Authenticator, SecurityProof = proof }, default);

        Assert.Equal(BarkFluff.Identity.Domain.OtpType.Telegram,
            (await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42)).PreferredFactor);
        var signIn = h.SignIn(); signIn.Factor = OtpTypeId.Unknown;
        Assert.Equal(OtpTypeId.Telegram, (await h.Service.BeginSignIn(signIn, default)).Factor);
    }

    [Fact]
    public async Task SecondFactorModeWithoutEnabledFactors_SignsInWithPasswordOnly()
    {
        using var h = new Harness(); await h.Register();
        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        Assert.Equal(AuthLoginMode.PasswordSecondFactor, settings.LoginMode);
        settings.TelegramOtpEnabled = false;
        await h.Db.SaveChangesAsync();

        Assert.Equal(AuthLoginMode.Password,
            (await h.Service.ResolveSignIn(new ResolveSignInRequest { Login = "newuser" }, default)).LoginMode);
        var request = h.SignIn(); request.LoginMode = AuthLoginMode.Password; request.Factor = OtpTypeId.Unknown;
        var pending = await h.Service.BeginSignIn(request, default);

        Assert.Equal(AuthChallengeState.Approved, pending.State);
        Assert.NotNull((await h.Complete(pending)).Session);
    }

    [Fact]
    public async Task EnabledFactorUnavailableOnNode_DoesNotAllowPasswordOnlySignIn()
    {
        using var h = new Harness(); await h.Register();
        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        settings.TelegramOtpEnabled = false;
        settings.EmailOtpEnabled = true; // SMTP is disabled on this node.
        await h.Db.SaveChangesAsync();
        var request = h.SignIn(); request.Factor = OtpTypeId.Unknown;

        var error = await Assert.ThrowsAsync<RpcException>(() => h.Service.BeginSignIn(request, default));
        Assert.Equal(StatusCode.FailedPrecondition, error.StatusCode);
        request.LoginMode = AuthLoginMode.Password;
        Assert.Equal("login_mode_disabled", (await h.Service.BeginSignIn(request, default)).ErrorCode);
    }

    [Fact]
    public async Task RecoveryCodeSignIn_DoesNotSendAnotherFactorCode()
    {
        using var h = new Harness(); var registered = await h.Register();
        var messageCount = h.Bot.Messages.Count;
        var request = h.SignIn(); request.UseRecoveryCode = true;
        var pending = await h.Service.BeginSignIn(request, default);
        Assert.Equal(messageCount, h.Bot.Messages.Count);
        Assert.True(pending.NeedsCode);
        Assert.NotNull((await h.Complete(pending, registered.RecoveryCodes[0], recovery: true)).Session);
    }

    [Fact]
    public async Task RemovingAuthenticatorCannotLeaveOnlyEmailDisabledOnNode()
    {
        using var h = new Harness();
        h.Db.AuthUserProperties.Add(new AuthUserProperty
        {
            UserId = 42, LoginMode = AuthLoginMode.PasswordSecondFactor,
            OtpEnabled = true, EmailOtpEnabled = true
        });
        await h.Db.SaveChangesAsync();
        await Assert.ThrowsAsync<RpcException>(() => h.Service.ValidateFactorRemoval(OtpTypeId.Authenticator, default));
    }

    [Fact]
    public async Task FiveWrongCodes_InvalidateChallenge()
    {
        using var h = new Harness(); await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        var valid = h.Bot.LastCode;
        for (var i = 0; i < 5; i++) await h.Complete(pending, "incorrect");
        var result = await h.Complete(pending, valid);
        Assert.Equal(AuthChallengeState.Rejected, result.State);
        Assert.Null(result.Session);
    }

    [Fact]
    public async Task RecoveryCode_IsSingleUse_AndDoesNotReplaceRequiredPassword()
    {
        using var h = new Harness(); var registration = await h.Register();
        var request = h.SignIn(); request.UseRecoveryCode = true;
        var first = await h.Service.BeginSignIn(request, default);
        Assert.NotNull((await h.Complete(first, registration.RecoveryCodes[0], true)).Session);
        var second = await h.Service.BeginSignIn(request, default);
        Assert.Null((await h.Complete(second, registration.RecoveryCodes[0], true)).Session);
        request.Password = "";
        await Assert.ThrowsAsync<InvalidLoginOrPasswordException>(() => h.Service.BeginSignIn(request, default));
    }

    [Fact]
    public async Task PasswordlessTelegram_RequiresApprovalFromBoundAccount()
    {
        using var h = new Harness(); await h.Register(AuthLoginMode.TelegramLogin);
        var beforeSignIn = h.Bot.Messages.Count;
        var pending = await h.Service.BeginSignIn(new BeginSignInRequest { Login = "newuser", LoginMode = AuthLoginMode.TelegramLogin }, default);
        var approval = Assert.Single(h.Bot.Messages.Skip(beforeSignIn));
        Assert.Equal(123, approval.Chat);
        Assert.NotNull(approval.Token);
        Assert.False(pending.NeedsCode);
        await h.Approve(999);
        Assert.Equal(AuthChallengeState.Waiting, (await h.Service.Status(pending.Challenge, default)).State);
        await h.Approve();
        Assert.NotNull((await h.Complete(pending)).Session);
        Assert.Equal("login_mode_disabled", (await h.Service.BeginSignIn(h.SignIn(), default)).ErrorCode);
    }

    [Fact]
    public async Task TelegramButtonLogin_WithDifferentAccountModeReturnsGenericPendingChallengeWithoutNotification()
    {
        using var h = new Harness(); await h.Register();
        var beforeSignIn = h.Bot.Messages.Count;

        var pending = await h.Service.BeginSignIn(new BeginSignInRequest
        { Login = "newuser", LoginMode = AuthLoginMode.TelegramLogin }, default);

        Assert.Equal(AuthChallengeState.Waiting, pending.State);
        Assert.False(pending.NeedsCode);
        var resent = await h.Service.Resend(pending.Challenge, default);
        Assert.Equal(AuthChallengeState.Waiting, resent.State);
        Assert.Equal(beforeSignIn, h.Bot.Messages.Count);
    }

    [Fact]
    public async Task TelegramSecondFactor_SendsCodeAfterTitleAndBeforeRequestDetails()
    {
        using var h = new Harness(); await h.Register();

        await h.Service.BeginSignIn(h.SignIn(), default);

        var message = h.Bot.Messages.Last(x => x.Token == null);
        Assert.StartsWith("<b>🔐 Код подтверждения ·", message.Text);
        Assert.Matches(@"^<b>[^<]*</b>\n\n<code>\d{6}</code>\n\n👤 Аккаунт: newuser", message.Text);
        Assert.Contains("🧭 Действие: Вход в аккаунт", message.Text);
        Assert.Contains("⏳ Действует 5 минут.", message.Text);
    }

    [Fact]
    public async Task PasswordOnlyMode_CompletesWithoutSecondFactor()
    {
        using var h = new Harness(); await h.Register(AuthLoginMode.Password);
        var request = h.SignIn(); request.LoginMode = AuthLoginMode.Password;
        var pending = await h.Service.BeginSignIn(request, default);
        Assert.Equal(AuthChallengeState.Approved, pending.State);
        Assert.NotNull((await h.Complete(pending)).Session);
    }

    [Theory]
    [InlineData(true, "Russia, Moscow, Moscow")]
    [InlineData(false, "неизвестно")]
    public async Task PasswordSignIn_EmailIncludesLocationOfCapturedIpAddress(bool locationAvailable, string expectedLocation)
    {
        using var h = new Harness(emailEnabled: true, locationAvailable: locationAvailable);
        await h.Register(AuthLoginMode.Password);
        await h.Service.SetLoginNotificationChannel(new SetLoginNotificationChannelRequest
        { Channel = LoginNotificationChannel.Email }, default);
        var request = h.SignIn();
        request.LoginMode = AuthLoginMode.Password;

        var pending = await h.Service.BeginSignIn(request, default);
        Assert.NotNull((await h.Complete(pending)).Session);

        var email = Assert.Single(h.Emails, x => x.Type == NotificationType.SuccessfulLogin);
        Assert.Equal("127.0.0.1", email.Payload["ip"]);
        Assert.Equal(expectedLocation, email.Payload["location"]);
    }

    [Fact]
    public async Task EmailSecondFactor_UsesVerifiedRegistrationAddress()
    {
        using var h = new Harness(emailEnabled: true);
        var registration = h.Registration(); registration.ConfirmationMethod = OtpTypeId.Email; registration.Email = "owner@example.com";
        var pendingRegistration = await h.Service.BeginRegistration(registration, default);
        var registrationCode = h.Emails.Last().Payload["confirmation_code"];
        Assert.NotNull((await h.Complete(pendingRegistration, registrationCode)).Session);

        var input = h.SignIn(); input.Factor = OtpTypeId.Unknown;
        var pending = await h.Service.BeginSignIn(input, default);
        Assert.Equal(OtpTypeId.Email, pending.Factor);
        var emailCode = h.Emails.Last(x => x.Type == NotificationType.ConfirmationAuth).Payload["confirmation_code"];
        Assert.NotNull((await h.Complete(pending, emailCode)).Session);
    }

    [Fact]
    public async Task BlockedEmailSecondFactor_BeginIsGenericAndCompleteReturnsRestriction()
    {
        async Task<AuthChallengeResponse> RegisterAndBegin(Harness harness, bool blocked)
        {
            var registration = harness.Registration();
            registration.ConfirmationMethod = OtpTypeId.Email;
            registration.Email = "verified@example.com";
            var pendingRegistration = await harness.Service.BeginRegistration(registration, default);
            var registrationCode = harness.Emails.Last().Payload["confirmation_code"];
            await harness.Complete(pendingRegistration, registrationCode);
            if (blocked)
                harness.SetRestriction(AccountStatus.Blocked, "manual review", null);
            var request = harness.SignIn();
            request.Factor = OtpTypeId.Email;
            return await harness.Service.BeginSignIn(request, default);
        }

        using var active = new Harness(emailEnabled: true);
        var activePending = await RegisterAndBegin(active, blocked: false);
        using var blocked = new Harness(emailEnabled: true);
        var blockedPending = await RegisterAndBegin(blocked, blocked: true);

        Assert.Equal(activePending.State, blockedPending.State);
        Assert.Equal(activePending.Factor, blockedPending.Factor);
        Assert.Equal(activePending.NeedsCode, blockedPending.NeedsCode);
        Assert.Equal(activePending.ErrorCode, blockedPending.ErrorCode);
        Assert.Equal(AuthChallengeState.Waiting, blockedPending.State);
        Assert.Equal(OtpTypeId.Email, blockedPending.Factor);
        Assert.True(blockedPending.NeedsCode);

        var code = blocked.Emails.Last(x => x.Type == NotificationType.ConfirmationAuth).Payload["confirmation_code"];
        var complete = await blocked.Complete(blockedPending, code);

        Assert.Equal(AuthChallengeState.Rejected, complete.State);
        Assert.Equal("account_blocked", complete.ErrorCode);
        Assert.Equal(AccountStatus.Blocked, complete.AccountRestriction.Status);
        Assert.Equal("manual review", complete.AccountRestriction.Reason);
        Assert.Null(complete.Session);
    }

    [Fact]
    public async Task AuthenticatorSecondFactor_UsesTotpChallenge()
    {
        using var h = new Harness(); await h.Register();
        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        settings.OtpEnabled = true;
        settings.OtpSecret = OtpNet.Base32Encoding.ToString(OtpNet.KeyGeneration.GenerateRandomKey(20));
        settings.PreferredFactor = BarkFluff.Identity.Domain.OtpType.Authenticator;
        await h.Db.SaveChangesAsync();

        var input = h.SignIn(); input.Factor = OtpTypeId.Unknown;
        var pending = await h.Service.BeginSignIn(input, default);
        Assert.Equal(OtpTypeId.Authenticator, pending.Factor);
        var code = new OtpNet.Totp(OtpNet.Base32Encoding.ToBytes(settings.OtpSecret))
            .ComputeTotp(h.Clock.GetUtcNow().UtcDateTime);
        Assert.NotNull((await h.Complete(pending, code)).Session);
    }

    [Fact]
    public async Task DisablingTelegram_CancelsPendingLogin_AndRetainsPasswordMode()
    {
        using var h = new Harness(emailEnabled: true); await h.Register();
        var waiting = await h.Service.BeginSignIn(h.SignIn(), default);
        var reauth = await h.Service.BeginReauthentication(new BeginReauthenticationRequest { Password = "password123", Factor = OtpTypeId.Telegram }, default);
        var proof = (await h.Complete(reauth, h.Bot.LastCode)).SecurityProof;
        var settings = await h.Service.UpdateSecuritySettings(new UpdateSecuritySettingsRequest
        { SecurityProof = proof, LoginMode = AuthLoginMode.Password }, false, default);
        Assert.False(settings.TelegramEnabled);
        Assert.True(settings.TelegramLinked);
        Assert.Equal(LoginNotificationChannel.Email, (await h.Service.GetLoginNotificationSettings(default)).Channel);
        Assert.Equal(AuthChallengeState.Cancelled, (await h.Service.Status(waiting.Challenge, default)).State);
        var signIn = h.SignIn(); signIn.LoginMode = AuthLoginMode.Password;
        Assert.NotNull((await h.Complete(await h.Service.BeginSignIn(signIn, default))).Session);
    }

    [Fact]
    public async Task DisablingOnlyLoginNotificationChannel_IsRejected()
    {
        using var h = new Harness();
        await h.Register();
        var reauth = await h.Service.BeginReauthentication(new BeginReauthenticationRequest
        { Password = "password123", Factor = OtpTypeId.Telegram }, default);
        var proof = (await h.Complete(reauth, h.Bot.LastCode)).SecurityProof;

        await Assert.ThrowsAsync<RpcException>(() => h.Service.UpdateSecuritySettings(new UpdateSecuritySettingsRequest
        { SecurityProof = proof, LoginMode = AuthLoginMode.Password }, false, default));

        var current = await h.Service.GetLoginNotificationSettings(default);
        Assert.True(current.TelegramAvailable);
        Assert.False(current.EmailAvailable);
        Assert.Equal(LoginNotificationChannel.Telegram, current.Channel);
    }

    [Fact]
    public async Task DisablingTelegramWhenNoAlertChannelIsAvailable_IsRejected()
    {
        using var h = new Harness();
        await h.Register();
        var settings = await h.Db.AuthUserProperties.SingleAsync(x => x.UserId == 42);
        settings.TelegramEnabled = false;
        settings.NotificationChannel = LoginNotificationChannel.Email;
        await h.Db.SaveChangesAsync();

        var error = await Assert.ThrowsAsync<RpcException>(() => h.Service.UpdateSecuritySettings(
            new UpdateSecuritySettingsRequest { LoginMode = AuthLoginMode.Password }, false, default));

        Assert.Equal(StatusCode.InvalidArgument, error.StatusCode);
    }

    [Fact]
    public async Task EmailRecovery_OnlyChangesPassword_StillRequiresTelegram()
    {
        using var h = new Harness(emailEnabled: true); await h.Register();
        var pending = await h.Service.BeginPasswordRecovery(new BeginPasswordRecoveryRequest { Login = "newuser" }, default);
        var verified = await h.Complete(pending, h.Emails.Last().Payload["confirmation_code"]);
        Assert.Null(verified.Session);
        Assert.NotNull(verified.SecurityProof);
        await h.Service.SetRecoveredPassword(new SetRecoveredPasswordRequest { SecurityProof = verified.SecurityProof, Password = "new-password123" }, default);
        var signIn = await h.Service.BeginSignIn(h.SignIn(password: "new-password123"), default);
        Assert.Equal(AuthChallengeState.Waiting, signIn.State);
        Assert.True(signIn.NeedsCode);
        await Assert.ThrowsAsync<RpcException>(() => h.Service.SetRecoveredPassword(new SetRecoveredPasswordRequest
        { SecurityProof = verified.SecurityProof, Password = "another-password" }, default));
    }

    [Fact]
    public async Task PasswordRecoveryProof_IsConsumedAcrossFreshContexts()
    {
        using var h = new Harness(emailEnabled: true);
        await h.Register();
        var pending = await h.Service.BeginPasswordRecovery(new BeginPasswordRecoveryRequest { Login = "newuser" }, default);
        var verified = await h.Complete(pending, h.Emails.Last().Payload["confirmation_code"]);
        var request = new SetRecoveredPasswordRequest { SecurityProof = verified.SecurityProof, Password = "new-password123" };

        await using (var firstContext = new IdentityContext(h.Options))
            await h.CreateService(firstContext).SetRecoveredPassword(request, default);

        await using (var repeatedContext = new IdentityContext(h.Options))
            await Assert.ThrowsAsync<RpcException>(() => h.CreateService(repeatedContext).SetRecoveredPassword(request, default));
    }

    [Fact]
    public async Task ExpiredRequest_CannotBeApprovedOrCompleted()
    {
        using var h = new Harness(); var pending = await h.Service.BeginRegistration(h.Registration(), default);
        await h.StartBot(pending); h.Clock.Advance(TimeSpan.FromMinutes(6)); await h.Approve();
        var result = await h.Complete(pending);
        Assert.Equal(AuthChallengeState.Expired, result.State);
        Assert.Null(result.Session);
    }

    [Fact]
    public async Task TelegramFailure_DoesNotIssueSession()
    {
        using var h = new Harness(); await h.Register(); h.Bot.FailDelivery = true;
        await Assert.ThrowsAsync<RpcException>(() => h.Service.BeginSignIn(h.SignIn(), default));
        Assert.Equal(1, h.RegisteredDevices);
    }

    [Fact]
    public async Task Resend_InvalidatesPreviousCode_AndKeepsOriginalDeadline()
    {
        using var h = new Harness(); await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        var firstCode = h.Bot.LastCode;
        await Assert.ThrowsAsync<RpcException>(() => h.Service.Resend(pending.Challenge, default));
        h.Clock.Advance(TimeSpan.FromSeconds(61));
        var resent = await h.Service.Resend(pending.Challenge, default);
        Assert.Equal(pending.ExpiresAt, resent.ExpiresAt);
        Assert.Null((await h.Complete(pending, firstCode)).Session);
        Assert.NotNull((await h.Complete(pending, h.Bot.LastCode)).Session);
    }

    [Fact]
    public async Task BrowserSecret_IsRequired_AndIsNotTheBotToken()
    {
        using var h = new Harness(); var pending = await h.Service.BeginRegistration(h.Registration(), default);
        var forged = pending.Challenge.Clone(); forged.Secret = pending.TelegramUrl.Split("start=")[1];
        await Assert.ThrowsAsync<RpcException>(() => h.Service.Status(forged, default));
        await h.StartBot(pending); h.Bot.FailAnswer = true; await h.Approve(); await h.Approve();
        Assert.NotNull((await h.Complete(pending)).Session);
        Assert.Equal(1, h.RegisteredDevices);
    }

    [Fact]
    public async Task RecoveryCodeRegeneration_ConsumesProofAndInvalidatesOldCodes()
    {
        using var h = new Harness(); var original = await h.Register();
        var pending = await h.Service.BeginReauthentication(new BeginReauthenticationRequest { Password = "password123" }, default);
        var proof = (await h.Complete(pending, h.Bot.LastCode)).SecurityProof;
        var replacement = await h.Service.GenerateRecoveryCodes(new SecurityProofRequest { SecurityProof = proof }, default);
        Assert.Equal(10, replacement.Codes.Count);
        await Assert.ThrowsAsync<RpcException>(() => h.Service.GenerateRecoveryCodes(new SecurityProofRequest { SecurityProof = proof }, default));
        var input = h.SignIn(); input.UseRecoveryCode = true;
        var login = await h.Service.BeginSignIn(input, default);
        Assert.Null((await h.Complete(login, original.RecoveryCodes[0], true)).Session);
        Assert.NotNull((await h.Complete(login, replacement.Codes[0], true)).Session);
    }

    [Fact]
    public async Task FastAuth_RequiresTelegram_AndRepeatedApprovalReturnsSameSession()
    {
        using var h = new Harness(); await h.Register();
        var input = new CreateSessionForUserServerRequest { UserId = 42, DeviceId = Guid.NewGuid().ToString(),
            AttemptId = Guid.NewGuid().ToString(), ExpiresAt = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(h.Clock.GetUtcNow().UtcDateTime.AddMinutes(5)),
            DeviceName = "New browser", OperationSystem = "Test", AppName = "Web" };
        var pending = await h.Service.CreateFastAuthSession(input, default);
        Assert.Equal(AuthChallengeState.Waiting, pending.ConfirmationState);
        Assert.Null(pending.AccessToken);
        var count = h.Bot.Messages.Count;
        Assert.Equal(AuthChallengeState.Waiting, (await h.Service.CreateFastAuthSession(input, default)).ConfirmationState);
        Assert.Equal(count, h.Bot.Messages.Count);
        await h.Approve();
        var completed = await h.Service.CreateFastAuthSession(input, default);
        var repeat = await h.Service.CreateFastAuthSession(input, default);
        Assert.Equal(AuthChallengeState.Completed, completed.ConfirmationState);
        Assert.Equal(completed.RefreshToken.Value, repeat.RefreshToken.Value);
        Assert.Equal(2, h.RegisteredDevices);
        input.AttemptId = "";
        await Assert.ThrowsAsync<RpcException>(() => h.Service.CreateFastAuthSession(input, default));
    }

    [Fact]
    public async Task FastAuth_ExpiredApprovalCannotCreateSession()
    {
        using var h = new Harness(); await h.Register();
        var input = new CreateSessionForUserServerRequest { UserId = 42, DeviceId = Guid.NewGuid().ToString(),
            AttemptId = Guid.NewGuid().ToString(), ExpiresAt = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(h.Clock.GetUtcNow().UtcDateTime.AddSeconds(20)),
            DeviceName = "New browser", OperationSystem = "Test", AppName = "Web" };
        await h.Service.CreateFastAuthSession(input, default);
        h.Clock.Advance(TimeSpan.FromSeconds(21)); await h.Approve();
        var result = await h.Service.CreateFastAuthSession(input, default);
        Assert.Equal(AuthChallengeState.Expired, result.ConfirmationState);
        Assert.Null(result.AccessToken);
        Assert.Equal(1, h.RegisteredDevices);
    }

    [Fact]
    public async Task ParallelCompletionAcrossInstances_ReturnsOneRefreshSession()
    {
        using var h = new Harness(); await h.Register();
        var pending = await h.Service.BeginSignIn(h.SignIn(), default);
        var code = h.Bot.LastCode;
        var results = await Task.WhenAll(Enumerable.Range(0, 6).Select(async _ =>
        {
            await using var context = new IdentityContext(h.Options);
            return await h.CreateService(context).Complete(new CompleteAuthChallengeRequest { Challenge = pending.Challenge, Code = code }, default);
        }));
        Assert.Single(results.Select(x => x.Session.RefreshToken.Value).Distinct());
        Assert.Equal(2, h.RegisteredDevices);
    }

    [Fact]
    public async Task ParallelRecoveryCodeAcrossInstances_IsConsumedOnlyOnce()
    {
        using var h = new Harness(); var registered = await h.Register();
        var request = h.SignIn(); request.UseRecoveryCode = true;
        var first = await h.Service.BeginSignIn(request, default);
        var second = await h.Service.BeginSignIn(request, default);
        var results = await Task.WhenAll(new[] { first, second }.Select(async pending =>
        {
            await using var context = new IdentityContext(h.Options);
            return await h.CreateService(context).Complete(new CompleteAuthChallengeRequest
            { Challenge = pending.Challenge, Code = registered.RecoveryCodes[0], UseRecoveryCode = true }, default);
        }));
        Assert.Single(results, x => x.Session != null);
    }

    [Fact]
    public async Task OtpRequiredException_CommitsEmailChallengeState()
    {
        using var h = new Harness();
        var challengeId = Guid.NewGuid();
        var store = new AuthenticationStore(h.Db);
        await Assert.ThrowsAsync<OtpCodeNeedException>(() => store.ForUserPreserving<bool>(42, async () =>
        {
            h.Db.AuthenticationChallenges.Add(new AuthenticationChallenge
            {
                Id = challengeId, Purpose = AuthenticationPurpose.SignIn, UserId = 42,
                CreatedAt = h.Clock.GetUtcNow().UtcDateTime, ExpiresAt = h.Clock.GetUtcNow().UtcDateTime.AddMinutes(5)
            });
            await Task.Yield();
            throw new OtpCodeNeedException();
        }, default, typeof(OtpCodeNeedException)));

        h.Db.ChangeTracker.Clear();
        Assert.True(await h.Db.AuthenticationChallenges.AnyAsync(x => x.Id == challengeId));
    }

    [Fact]
    public async Task OtpSetupAndConfirmation_RequireProofAndRejectReplayThroughRpc()
    {
        using var h = new Harness();
        await h.Register();
        var pending = await h.Service.BeginReauthentication(new BeginReauthenticationRequest { Password = "password123" }, default);
        var proof = (await h.Complete(pending, h.Bot.LastCode)).SecurityProof;
        await Assert.ThrowsAsync<RpcException>(() => h.Service.EnableOtpVerification(
            new EnableOtpVerificationRequest { OtpType = OtpTypeId.Authenticator }, default));
        var setup = await h.Service.EnableOtpVerification(new EnableOtpVerificationRequest
        {
            OtpType = OtpTypeId.Authenticator, SecurityProof = proof,
        }, default);
        await Assert.ThrowsAsync<RpcException>(() => h.Service.EnableOtpVerification(
            new EnableOtpVerificationRequest { OtpType = OtpTypeId.Authenticator, SecurityProof = proof }, default));
        var confirmation = new ConfirmOtpVerificationRequest
        {
            SecurityProof = proof,
            OtpCode = new OtpNet.Totp(OtpNet.Base32Encoding.ToBytes(setup.OtpCode)).ComputeTotp(),
        };
        await using (var context = new IdentityContext(h.Options))
            await h.CreateService(context).ConfirmOtpVerification(confirmation, default);
        await using (var verification = new IdentityContext(h.Options))
            Assert.True((await verification.AuthUserProperties.SingleAsync()).OtpEnabled);
        await using (var repeated = new IdentityContext(h.Options))
            await Assert.ThrowsAsync<RpcException>(() => h.CreateService(repeated).ConfirmOtpVerification(confirmation, default));
    }

    private sealed class ScenarioTestClient(
        IdentityApiService api,
        IdentityServerApiService serverApi,
        AuthenticationService authentication,
        OtpVerificationScenarioService otpVerification,
        IServiceScope scope,
        ServiceProvider provider) : IDisposable
    {
        public Task<AuthChallengeResponse> BeginRegistration(BeginRegistrationRequest input, CancellationToken ct) => api.BeginRegistration(input, new TestServerCallContext(ct));
        public Task<AuthChallengeResponse> BeginSignIn(BeginSignInRequest input, CancellationToken ct) => api.BeginSignIn(input, new TestServerCallContext(ct));
        public Task<ResolveSignInResponse> ResolveSignIn(ResolveSignInRequest input, CancellationToken ct) => api.ResolveSignIn(input, new TestServerCallContext(ct));
        public Task<CompleteAuthChallengeResponse> Complete(CompleteAuthChallengeRequest input, CancellationToken ct) => api.CompleteAuthChallenge(input, new TestServerCallContext(ct));
        public Task<AuthChallengeResponse> BeginPasswordRecovery(BeginPasswordRecoveryRequest input, CancellationToken ct) => api.BeginPasswordRecovery(input, new TestServerCallContext(ct));
        public Task<SetPasswordResponse> SetRecoveredPassword(SetRecoveredPasswordRequest input, CancellationToken ct) => api.SetRecoveredPassword(input, new TestServerCallContext(ct));
        public Task<AuthChallengeResponse> BeginReauthentication(BeginReauthenticationRequest input, CancellationToken ct) => api.BeginReauthentication(input, new TestServerCallContext(ct));
        public Task<DisableOtpVerificationResponse> DisableFactor(DisableOtpVerificationRequest input, CancellationToken ct) => api.DisableOtpVerification(input, new TestServerCallContext(ct));
        public Task<RecoveryCodesResponse> GenerateRecoveryCodes(SecurityProofRequest input, CancellationToken ct) => api.GenerateRecoveryCodes(input, new TestServerCallContext(ct));
        public Task<AuthChallengeResponse> Status(AuthChallengeReference input, CancellationToken ct) => api.GetAuthChallenge(input, new TestServerCallContext(ct));
        public Task<AuthChallengeResponse> Resend(AuthChallengeReference input, CancellationToken ct) => api.ResendAuthChallenge(input, new TestServerCallContext(ct));
        public Task<LoginNotificationSettingsResponse> SetLoginNotificationChannel(SetLoginNotificationChannelRequest input, CancellationToken ct) => api.SetLoginNotificationChannel(input, new TestServerCallContext(ct));
        public Task<EnableOtpVerificationResponse> EnableOtpVerification(EnableOtpVerificationRequest input, CancellationToken ct) => api.EnableOtpVerification(input, new TestServerCallContext(ct));
        public Task<ConfirmOtpVerificationResponse> ConfirmOtpVerification(ConfirmOtpVerificationRequest input, CancellationToken ct) => api.ConfirmOtpVerification(input, new TestServerCallContext(ct));
        public Task<CreateSessionForUserServerResponse> CreateFastAuthSession(CreateSessionForUserServerRequest input, CancellationToken ct) => serverApi.CreateSessionForUserServer(input, new TestServerCallContext(ct));
        public Task ValidateFactorRemoval(OtpTypeId factor, CancellationToken ct) => otpVerification.ValidateFactorRemoval(factor, ct);
        public Task ProcessTelegramUpdate(JsonElement input, CancellationToken ct) => authentication.ProcessTelegramUpdate(input, ct);
        public Task<LoginNotificationSettingsResponse> GetLoginNotificationSettings(CancellationToken ct) => api.GetLoginNotificationSettings(new GetLoginNotificationSettingsRequest(), new TestServerCallContext(ct));
        public Task<SecuritySettingsResponse> GetSecuritySettings(CancellationToken ct) => api.GetSecuritySettings(new GetSecuritySettingsRequest(), new TestServerCallContext(ct));
        public Task<SecuritySettingsResponse> UpdateSecuritySettings(UpdateSecuritySettingsRequest input, bool unlink, CancellationToken ct) =>
            unlink ? api.UnlinkTelegram(input, new TestServerCallContext(ct)) : api.UpdateSecuritySettings(input, new TestServerCallContext(ct));
        public void Dispose() { scope.Dispose(); provider.Dispose(); }
    }

    private sealed class Harness : IDisposable
    {
        public DbContextOptions<IdentityContext> Options { get; }
        public IdentityContext Db { get; }
        public Func<IdentityContext, ScenarioTestClient> CreateService { get; private set; } = null!;
        public Func<IdentityContext, IIdentityAbuseGuard, ScenarioTestClient> CreateServiceWithGuard { get; private set; } = null!;
        public FakeClock Clock { get; } = new();
        public FakeBot Bot { get; } = new();
        public List<EmailNotification> Emails { get; } = [];
        public ScenarioTestClient Service { get; }
        public AddDraftUserRequest? LastDraft { get; private set; }
        public int RegisteredDevices { get; private set; }
        public int DeletedDevices { get; private set; }
        public int SessionRevocations { get; private set; }
        public int RestrictionCheckCount { get; private set; }
        public int? BlockRestrictionOnCheck { get; set; }
        public bool FailRevocationPublish { get; set; }
        public TestHelper.TestIdentityAbuseGuard AbuseGuard { get; } = TestHelper.CreateAbuseGuard();
        public FindByLoginRequest? LastFindByLogin { get; private set; }
        private readonly Mock<UsersServerApi.UsersServerApiClient> _users = new();
        private readonly System.Collections.Concurrent.ConcurrentBag<ScenarioTestClient> _clients = new();
        private bool _registered;
        private User? _loginUser;
        private bool _loginUserNotFound;
        private AccountStatus _accountStatus = AccountStatus.Active;
        private string _restrictionReason = "";
        private Google.Protobuf.WellKnownTypes.Timestamp? _deletionScheduledAt;

        public Harness(bool emailEnabled = false, bool locationAvailable = true)
        {
            var connection = Environment.GetEnvironmentVariable("BARKFLUFF_TEST_POSTGRES");
            var builder = new DbContextOptionsBuilder<IdentityContext>();
            if (connection != null)
            {
                var value = new Npgsql.NpgsqlConnectionStringBuilder(connection) { Database = "bf_auth_" + Guid.NewGuid().ToString("N") };
                builder.UseNpgsql(value.ConnectionString);
            }
            else builder.UseInMemoryDatabase(Guid.NewGuid().ToString());
            Options = builder.Options; Db = new IdentityContext(Options);
            if (Db.Database.IsNpgsql()) Db.Database.Migrate();
            var user = new BarkFluff.Proto.Users.User { Id = 42, Username = "newuser" };
            _loginUser = user;
            _users.Setup(x => x.CheckExistUsernameAsync(It.IsAny<CheckExistUsernameRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Returns(() => Unary(new CheckExistResponse { Exist = _registered }));
            _users.Setup(x => x.AddDraftUserAsync(It.IsAny<AddDraftUserRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Callback<AddDraftUserRequest, Metadata, DateTime?, CancellationToken>((r, _, _, _) => LastDraft = r)
                .Returns(() => Unary(new AddDraftUserResponse { UserId = 42 }));
            _users.Setup(x => x.ConfirmUserAsync(It.IsAny<ConfirmUserRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Callback(() => _registered = true).Returns(() => Unary(new ConfirmUserResponse()));
            _users.Setup(x => x.FindByLoginAsync(It.IsAny<FindByLoginRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Callback<FindByLoginRequest, Metadata, DateTime?, CancellationToken>((r, _, _, _) => LastFindByLogin = r.Clone())
                .Returns(() => _loginUserNotFound
                    ? throw new UserNotFoundException()
                    : Unary(new FindByLoginResponse { User = _loginUser }));
            _users.Setup(x => x.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Returns(() => Unary(new GetByIdResponse { User = user }));
            _users.Setup(x => x.RegisterDeviceAsync(It.IsAny<RegisterDeviceRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Callback(() => RegisteredDevices++).Returns(() => Unary(new RegisterDeviceResponse()));
            _users.Setup(x => x.DeleteUserDeviceAsync(It.IsAny<DeleteUserDeviceRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Callback(() => DeletedDevices++).Returns(() => Unary(new DeleteUserDeviceResponse()));
            _users.Setup(x => x.GetUserContactsAsync(It.IsAny<GetUserContactsRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Returns(() => Unary(new GetUserContactsResponse { User = user, Contact = new UserContact { Email = emailEnabled ? "verified@example.com" : "" } }));
            _users.Setup(x => x.GetAccountRestrictionAsync(It.IsAny<GetAccountRestrictionRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Callback<GetAccountRestrictionRequest, Metadata, DateTime?, CancellationToken>((_, _, _, _) =>
                {
                    RestrictionCheckCount++;
                    if (BlockRestrictionOnCheck == RestrictionCheckCount)
                        SetRestriction(AccountStatus.Blocked, "node policy", null);
                })
                .Returns(() => Unary(new GetAccountRestrictionResponse
                {
                Email = emailEnabled ? "verified@example.com" : string.Empty,
                    Restriction = new AccountRestrictionInfo
                    {
                        Status = _accountStatus,
                        Reason = _restrictionReason,
                        DeletionScheduledAt = _deletionScheduledAt,
                    }
                }));
            var publish = new Mock<IPublishEndpoint>();
            publish.Setup(x => x.Publish(It.IsAny<SessionRevokedEvent>(), It.IsAny<CancellationToken>()))
                .Callback<SessionRevokedEvent, CancellationToken>((_, _) => SessionRevocations++)
                .Returns(() => FailRevocationPublish
                    ? Task.FromException(new InvalidOperationException("broker unavailable"))
                    : Task.CompletedTask);
            publish.Setup(x => x.Publish(It.IsAny<EmailNotification>(), It.IsAny<CancellationToken>()))
                .Callback<EmailNotification, CancellationToken>((message, _) => Emails.Add(message)).Returns(Task.CompletedTask);
            var deviceId = Guid.NewGuid().ToString();
            var request = new RequestContext { DeviceId = deviceId, DeviceName = "Browser", AppName = "Web", AppVersion = "1", OperationSystem = "Test", TrustedIpAddress = "127.0.0.1" };
            var notificationQueue = new NotificationQueueSender(publish.Object);
            var telegramOptions = new TelegramAuthOptions { Enabled = true, BotToken = "test-only-token" };
            var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?> { ["Email:Enabled"] = emailEnabled.ToString() }).Build();
            var locationClient = TestHelper.CreateLocationClient(locationAvailable);
            CreateServiceWithGuard = (context, abuseGuard) =>
            {
                var services = new ServiceCollection();
                services.AddLogging();
                services.AddSingleton(context);
                services.AddAuthenticationScenarios();
                services.AddScoped<AuthenticationStore>();
                services.AddScoped<PasswordsStorage>();
                services.AddScoped<AuthPropertiesStorage>();
                services.AddScoped<LoginNotificationService>();
                services.AddSingleton(new AuthenticationSecrets(new JwtSettings { SecretKey = "test-auth-secret" }));
                services.AddSingleton(_users.Object);
                services.AddSingleton(TestHelper.CreateJwtService());
                services.AddSingleton(notificationQueue);
                services.AddSingleton<ITelegramAuthBot>(Bot);
                services.AddSingleton(telegramOptions);
                services.AddSingleton<IConfiguration>(configuration);
                services.AddSingleton(request);
                services.AddSingleton(TestHelper.CreateUserContext(42, deviceId));
                services.AddSingleton(abuseGuard);
                services.AddSingleton<TimeProvider>(Clock);
                services.AddSingleton(locationClient);
                services.AddSingleton(publish.Object);
                services.AddSingleton(new JwtSettings());
                services.AddSingleton<MetricsCollector>();
                services.AddMediatR(cfg =>
                {
                    cfg.RegisterServicesFromAssemblyContaining<BarkFluff.Identity.Program>();
                    cfg.AddOpenBehavior(typeof(IdentityAbuseGuardBehavior<,>));
                });
                services.AddTransient<IdentityApiService>();
                services.AddTransient<IdentityServerApiService>();
                var provider = services.BuildServiceProvider(new ServiceProviderOptions { ValidateScopes = true });
                var scope = provider.CreateScope();
                var client = new ScenarioTestClient(scope.ServiceProvider.GetRequiredService<IdentityApiService>(),
                    scope.ServiceProvider.GetRequiredService<IdentityServerApiService>(),
                    scope.ServiceProvider.GetRequiredService<AuthenticationService>(),
                    scope.ServiceProvider.GetRequiredService<OtpVerificationScenarioService>(), scope, provider);
                _clients.Add(client);
                return client;
            };
            CreateService = context => CreateServiceWithGuard(context, AbuseGuard);
            Service = CreateService(Db);
        }

        public BeginRegistrationRequest Registration(AuthLoginMode mode = AuthLoginMode.PasswordSecondFactor) => new()
        { Username = "newuser", Password = "password123", FirstName = "New", LastName = "User", ConfirmationMethod = OtpTypeId.Telegram, LoginMode = mode };
        public BeginSignInRequest SignIn(string password = "password123") => new()
        { Login = "newuser", Password = password, LoginMode = AuthLoginMode.PasswordSecondFactor, Factor = OtpTypeId.Telegram };
        public void SetLoginUser(User? user) => _loginUser = user;
        public void SetLoginNotFound(bool notFound) => _loginUserNotFound = notFound;
        public void SetRestriction(AccountStatus status, string reason, DateTime? deletionScheduledAt)
        {
            _accountStatus = status;
            _restrictionReason = reason;
            _deletionScheduledAt = deletionScheduledAt.HasValue
                ? Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(DateTime.SpecifyKind(deletionScheduledAt.Value, DateTimeKind.Utc))
                : null;
        }
        public async Task<CompleteAuthChallengeResponse> Register(AuthLoginMode mode = AuthLoginMode.PasswordSecondFactor)
        {
            var pending = await Service.BeginRegistration(Registration(mode), default);
            await StartBot(pending); await Approve(); return await Complete(pending);
        }
        public Task StartBot(AuthChallengeResponse pending) => Service.ProcessTelegramUpdate(JsonSerializer.SerializeToElement(new
        { message = new { text = "/start " + pending.TelegramUrl.Split("start=")[1], from = new { id = 123L, username = "owner", is_bot = false }, chat = new { id = 123L, type = "private" } } }), default);
        public Task Approve(long actor = 123) => Respond(true, actor);
        public Task Reject(long actor = 123) => Respond(false, actor);
        private Task Respond(bool approve, long actor)
        {
            var message = Bot.Messages.Last(x => x.Token != null);
            return Service.ProcessTelegramUpdate(JsonSerializer.SerializeToElement(new
            { callback_query = new { id = "callback", data = (approve ? "yes:" : "no:") + message.Token, from = new { id = actor, is_bot = false }, message = new { message_id = 456L, text = message.Text, chat = new { id = actor, type = "private" } } } }), default);
        }
        public Task<CompleteAuthChallengeResponse> Complete(AuthChallengeResponse c, string code = "", bool recovery = false) =>
            Service.Complete(new CompleteAuthChallengeRequest { Challenge = c.Challenge, Code = code, UseRecoveryCode = recovery }, default);
        public void Dispose() { foreach (var client in _clients) client.Dispose(); if (Db.Database.IsNpgsql()) Db.Database.EnsureDeleted(); Db.Dispose(); }
    }

    private static AsyncUnaryCall<T> Unary<T>(T result) => new(Task.FromResult(result), Task.FromResult(new Metadata()), () => Status.DefaultSuccess, () => new Metadata(), () => { });
    private sealed class FakeClock : TimeProvider
    {
        private DateTimeOffset _now = DateTimeOffset.UtcNow;
        public override DateTimeOffset GetUtcNow() => _now;
        public void Advance(TimeSpan by) => _now += by;
    }
    private sealed class FakeBot : ITelegramAuthBot
    {
        public List<(long Chat, string Text, string? Token)> Messages { get; } = [];
        public List<(long Chat, long MessageId, string Text)> Edits { get; } = [];
        public bool FailDelivery { get; set; }
        public bool FailAnswer { get; set; }
        public string LastCode => Regex.Match(Messages.Last().Text, @"<code>(\d{6})</code>").Groups[1].Value;
        public Task<TelegramBotIdentity> GetIdentity(CancellationToken ct) => Task.FromResult(new TelegramBotIdentity(1, "test_bot"));
        public Task<JsonElement[]> GetUpdates(long offset, CancellationToken ct) => Task.FromResult(Array.Empty<JsonElement>());
        public Task Send(long chatId, string text, string? approvalToken, CancellationToken ct)
        {
            if (FailDelivery) throw new RpcException(new Status(StatusCode.Unavailable, "Telegram unavailable"));
            Messages.Add((chatId, text, approvalToken)); return Task.CompletedTask;
        }
        public Task SendCode(long chatId, string title, string code, string details, CancellationToken ct)
        {
            if (FailDelivery) throw new RpcException(new Status(StatusCode.Unavailable, "Telegram unavailable"));
            Messages.Add((chatId, $"<b>{title}</b>\n\n<code>{code}</code>\n\n{details}", null));
            return Task.CompletedTask;
        }
        public Task Answer(string callbackId, string text, CancellationToken ct) => FailAnswer
            ? Task.FromException(new RpcException(new Status(StatusCode.Unavailable, "Callback is too old"))) : Task.CompletedTask;
        public Task EditMessage(long chatId, long messageId, string text, CancellationToken ct)
        {
            Edits.Add((chatId, messageId, text));
            return Task.CompletedTask;
        }
    }
}
