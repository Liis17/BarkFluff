using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Identity.Persistence.Services;
using BarkFluff.Proto.Identity;

using MediatR;

namespace BarkFluff.Identity.Features.ListOtpVerification;

public class ListOtpVerificationCommandHandler : IRequestHandler<ListOtpVerificationCommand, ListOtpVerificationResponse>
{
    private readonly UserContext _userContext;
    private readonly AuthPropertiesStorage _authPropertiesStorage;
    private readonly ILogger<ListOtpVerificationCommandHandler> _logger;

    public ListOtpVerificationCommandHandler(UserContext userContext, AuthPropertiesStorage authPropertiesStorage,
        ILogger<ListOtpVerificationCommandHandler> logger)
    {
        _userContext = userContext;
        _authPropertiesStorage = authPropertiesStorage;
        _logger = logger;
    }

    public async Task<ListOtpVerificationResponse> Handle(ListOtpVerificationCommand request, CancellationToken cancellationToken)
    {
        _logger.LogDebug("Получение статуса 2FA для пользователя {UserId}", _userContext.UserId);

        var otpAuth = await _authPropertiesStorage.GetUserAuthProperties(_userContext.UserId);

        if (otpAuth is null)
        {
            return new ListOtpVerificationResponse
            {
                AuthenticatorEnabled = false,
                EmailEnabled = false
            };
        }

        _logger.LogInformation(
            "Статус 2FA для пользователя {UserId}: Authenticator={AuthEnabled}, Email={EmailEnabled}",
            _userContext.UserId,
            otpAuth.OtpEnabled,
            otpAuth.EmailOtpEnabled
        );

        return new ListOtpVerificationResponse()
        {
            EmailEnabled = otpAuth.EmailOtpEnabled,
            AuthenticatorEnabled = otpAuth.OtpEnabled,
            TelegramEnabled = otpAuth.TelegramOtpEnabled,
        };
    }
}
