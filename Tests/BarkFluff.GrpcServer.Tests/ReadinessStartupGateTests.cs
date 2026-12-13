using System.Diagnostics;
using System.Net;
using System.Net.Sockets;

using BarkFluff.GrpcServer;

using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.Extensions.DependencyInjection;

namespace BarkFluff.GrpcServer.Tests;

public sealed class ReadinessStartupGateTests
{
    [Fact]
    public async Task Listener_opens_after_the_gate_observes_healthy_dependencies()
    {
        var port = GetFreePort();
        var contributor = new ControlledContributor();
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseUrls($"http://127.0.0.1:{port}");
        builder.Services.AddBarkFluffHealth();
        builder.Services.AddSingleton<IBarkFluffReadinessContributor>(contributor);
        builder.Services.AddBarkFluffStartupGate();
        builder.Services.Configure<ReadinessStartupGateOptions>(options => options.RetryInterval = TimeSpan.FromMilliseconds(20));

        await using var app = builder.Build();
        app.MapHealthEndpoints();
        var start = app.StartAsync();
        try
        {
            await contributor.FirstCheck.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.False(await CanConnectAsync(port));

            contributor.MarkHealthy();
            await start.WaitAsync(TimeSpan.FromSeconds(5));

            Assert.True(await CanConnectAsync(port));
            using var response = await new HttpClient().GetAsync($"http://127.0.0.1:{port}/health/ready");
            Assert.Equal(HttpStatusCode.OK, response.StatusCode);
            // Минимум два вызова: первый вернул down, гейт открылся только после healthy.
            // Точное число зависит от частоты опроса монитора и /health/ready, поэтому не фиксируем его.
            Assert.True(contributor.CheckCount >= 2, $"проверок: {contributor.CheckCount}");
        }
        finally
        {
            if (start.IsCompletedSuccessfully)
                await app.StopAsync();
        }
    }

    [Fact]
    public async Task Async_check_that_never_finishes_times_out_before_listener_starts()
    {
        var previousExitCode = Environment.ExitCode;
        var port = GetFreePort();
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseUrls($"http://127.0.0.1:{port}");
        builder.Services.AddBarkFluffHealth();
        builder.Services.AddSingleton<IBarkFluffReadinessContributor, WaitingContributor>();
        builder.Services.AddBarkFluffStartupGate();
        builder.Services.Configure<ReadinessStartupGateOptions>(options =>
        {
            options.Timeout = TimeSpan.FromMilliseconds(150);
            options.RetryInterval = TimeSpan.FromMilliseconds(10);
        });

        await using var app = builder.Build();
        try
        {
            await Assert.ThrowsAsync<TimeoutException>(() => app.StartAsync());
            Assert.Equal(1, Environment.ExitCode);
            Assert.False(await CanConnectAsync(port));
        }
        finally
        {
            Environment.ExitCode = previousExitCode;
        }
    }

    private static int GetFreePort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        return ((IPEndPoint)listener.LocalEndpoint).Port;
    }

    private static async Task<bool> CanConnectAsync(int port)
    {
        try
        {
            using var client = new TcpClient();
            await client.ConnectAsync(IPAddress.Loopback, port).WaitAsync(TimeSpan.FromMilliseconds(250));
            return true;
        }
        catch (SocketException)
        {
            return false;
        }
        catch (TimeoutException)
        {
            return false;
        }
    }

    private sealed class ControlledContributor : IBarkFluffReadinessContributor
    {
        private readonly TaskCompletionSource _firstCheck = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _checkCount;
        private volatile bool _healthy;

        public Task FirstCheck => _firstCheck.Task;
        public int CheckCount => Volatile.Read(ref _checkCount);

        public Task<DependencyCheck> CheckAsync(CancellationToken cancellationToken = default)
        {
            Interlocked.Increment(ref _checkCount);
            _firstCheck.TrySetResult();
            return Task.FromResult(new DependencyCheck("controlled", _healthy ? "healthy" : "down", 0, null));
        }

        public void MarkHealthy() => _healthy = true;
    }

    private sealed class WaitingContributor : IBarkFluffReadinessContributor
    {
        public async Task<DependencyCheck> CheckAsync(CancellationToken cancellationToken = default)
        {
            await Task.Delay(Timeout.InfiniteTimeSpan, cancellationToken);
            return new DependencyCheck("waiting", "healthy", null, null);
        }
    }
}
