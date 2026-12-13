using MassTransit;

using Microsoft.Extensions.Configuration;

namespace BarkFluff.GrpcServer;

public static class RabbitMqHostConfigurationExtensions
{
    public static void ConfigureBarkFluffRabbitMqHost(
        this IRabbitMqBusFactoryConfigurator configurator,
        IConfiguration configuration)
    {
        configurator.Host(configuration["RabbitMQ:Host"], "/", host =>
        {
            host.Username(configuration["RabbitMQ:Username"]!);
            host.Password(configuration["RabbitMQ:Password"]!);
        });
    }
}
