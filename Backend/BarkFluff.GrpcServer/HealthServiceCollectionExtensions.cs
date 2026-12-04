using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Options;

namespace BarkFluff.GrpcServer;

public static class HealthServiceCollectionExtensions
{
    /// <summary>
    /// Регистрирует фоновый ReadinessMonitorService (проверка EF/MassTransit/Redis/S3 раз в 15 c).
    /// Пара к app.MapHealthEndpoints().
    /// </summary>
    public static IServiceCollection AddBarkFluffHealth(this IServiceCollection services)
    {
        services.AddOptions<ReadinessStartupGateOptions>();
        services.TryAddSingleton<ReadinessStartupGateState>();
        services.AddSingleton<ReadinessCheckService>();
        services.AddSingleton<ReadinessMonitorService>();
        services.AddHostedService(sp => sp.GetRequiredService<ReadinessMonitorService>());
        return services;
    }

    /// <summary>Blocks the web host from opening its listener until dependencies are healthy.</summary>
    public static IServiceCollection AddBarkFluffStartupGate(this IServiceCollection services)
    {
        services.Configure<ReadinessStartupGateOptions>(options => options.Enabled = true);
        services.Configure<HostOptions>(options => options.ServicesStartConcurrently = false);
        services.AddHostedService<ReadinessStartupGate>();
        return services;
    }
}
