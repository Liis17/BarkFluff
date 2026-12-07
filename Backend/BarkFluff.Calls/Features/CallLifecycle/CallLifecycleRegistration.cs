namespace BarkFluff.Calls.Features.CallLifecycle;

public static class CallLifecycleRegistration
{
    public static IServiceCollection AddCallLifecycle(this IServiceCollection services)
    {
        services.AddScoped<CallAccess>();
        services.AddScoped<CallNotifications>();
        services.AddScoped<InitiateCallHandler>();
        services.AddScoped<CallParticipationHandler>();
        services.AddScoped<CallTerminationHandler>();
        services.AddScoped<CallQueriesHandler>();
        return services;
    }
}
