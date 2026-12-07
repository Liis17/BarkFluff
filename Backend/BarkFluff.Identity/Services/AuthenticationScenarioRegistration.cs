namespace BarkFluff.Identity.Services;

public static class AuthenticationScenarioRegistration
{
    public static IServiceCollection AddAuthenticationScenarios(this IServiceCollection services)
    {
        services.AddScoped<AuthenticationService>();
        services.AddScoped<SignInScenarioService>();
        services.AddScoped<PasswordRecoveryScenarioService>();
        services.AddScoped<OtpVerificationScenarioService>();
        services.AddScoped<AuthenticationChallengeCompletionService>();
        return services;
    }
}
