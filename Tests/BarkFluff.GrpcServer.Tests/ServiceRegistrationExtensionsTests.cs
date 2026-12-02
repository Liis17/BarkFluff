using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.Tests.Proto;
using BarkFluff.Shared.Auth;
using BarkFluff.Shared.Exceptions.Messages;

using Grpc.Core;

using MassTransit;

using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;

using Moq;

namespace BarkFluff.GrpcServer.Tests;

public class ServiceRegistrationExtensionsTests
{
    [Fact]
    public async Task AddBarkFluffServiceInterceptors_UsesClientFactoryAndRealInterceptors()
    {
        var tokenReceived = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        var configuration = new ConfigurationBuilder()
            .AddInMemoryCollection(new Dictionary<string, string?> { ["UsersService:Token"] = "initial-token" })
            .Build();
        IHost? host = null;

        var hostBuilder = new HostBuilder().ConfigureWebHost(webHost => webHost
            .UseTestServer()
            .ConfigureServices(services =>
            {
                services.AddSingleton(tokenReceived);
                services.AddGrpc(options => options.Interceptors.Add<ServerExceptionInterceptor>());
                services.AddGrpcClient<TraceProbeApi.TraceProbeApiClient>(options =>
                    options.Address = new Uri("http://localhost"))
                    .ConfigurePrimaryHttpMessageHandler(() => host!.GetTestServer().CreateHandler())
                    .AddBarkFluffServiceInterceptors(() =>
                        new JwtClientInterceptor(configuration["UsersService:Token"]!));
            })
            .Configure(app =>
            {
                app.UseRouting();
                app.UseEndpoints(endpoints => endpoints.MapGrpcService<ProbeService>());
            }));

        var runningHost = await hostBuilder.StartAsync();
        host = runningHost;
        using (runningHost)
        {
            configuration["UsersService:Token"] = "resolved-token";
            var client = runningHost.Services.GetRequiredService<TraceProbeApi.TraceProbeApiClient>();
            using var call = client.UnaryAsync(new ProbeRequest { Fail = true });

            await Assert.ThrowsAsync<ChatNotFoundException>(() => call.ResponseAsync);
            Assert.Equal("resolved-token", await tokenReceived.Task.WaitAsync(TimeSpan.FromSeconds(5)));
        }
    }

    [Fact]
    public void ConfigureBarkFluffRabbitMqHost_UsesConfiguredHostAndCredentials()
    {
        RabbitMqHostSettings? capturedSettings = null;
        var configurator = new Mock<IRabbitMqBusFactoryConfigurator>();
        configurator.Setup(x => x.Host(It.IsAny<RabbitMqHostSettings>()))
            .Callback<RabbitMqHostSettings>(settings => capturedSettings = settings);
        var configuration = new ConfigurationBuilder()
            .AddInMemoryCollection(new Dictionary<string, string?>
            {
                ["RabbitMQ:Host"] = "rabbitmq.test",
                ["RabbitMQ:Username"] = "service-user",
                ["RabbitMQ:Password"] = "service-password"
            })
            .Build();

        configurator.Object.ConfigureBarkFluffRabbitMqHost(configuration);

        configurator.Verify(x => x.Host(It.IsAny<RabbitMqHostSettings>()), Times.Once);
        Assert.NotNull(capturedSettings);
        Assert.Equal("rabbitmq.test", capturedSettings.Host);
        Assert.Equal("/", capturedSettings.VirtualHost);
        Assert.Equal("service-user", capturedSettings.Username);
        Assert.Equal("service-password", capturedSettings.Password);
    }

    [Fact]
    public void SetServiceStartedUnix_UsesCurrentUtcUnixTime()
    {
        var metrics = new MetricsCollector();
        var before = DateTimeOffset.UtcNow.ToUnixTimeSeconds();

        metrics.SetServiceStartedUnix();

        var startedAt = metrics.SnapshotAndResetDetailed(out _).Gauges["service_started_unix"];
        var after = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        Assert.InRange(startedAt, before, after);
    }

    private sealed class ProbeService(TaskCompletionSource<string> tokenReceived) : TraceProbeApi.TraceProbeApiBase
    {
        public override Task<ProbeReply> Unary(ProbeRequest request, ServerCallContext context)
        {
            var token = context.RequestHeaders.Single(header => header.Key == MetadataKeys.Token).Value;
            tokenReceived.TrySetResult(token);

            if (request.Fail)
                throw new ChatNotFoundException();

            return Task.FromResult(new ProbeReply());
        }
    }
}
