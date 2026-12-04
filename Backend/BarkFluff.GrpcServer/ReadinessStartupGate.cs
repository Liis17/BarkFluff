using System.Diagnostics;

using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

namespace BarkFluff.GrpcServer;

public sealed class ReadinessStartupGateOptions
{
    public bool Enabled { get; set; }
    public TimeSpan Timeout { get; set; } = TimeSpan.FromSeconds(60);
    public TimeSpan RetryInterval { get; set; } = TimeSpan.FromSeconds(2);
}

public sealed class ReadinessStartupGateState
{
    private readonly TaskCompletionSource _ready = new(TaskCreationOptions.RunContinuationsAsynchronously);

    public Task WaitUntilReadyAsync(CancellationToken cancellationToken) => _ready.Task.WaitAsync(cancellationToken);

    public void MarkReady() => _ready.TrySetResult();
}

internal sealed class ReadinessStartupGate : IHostedService
{
    private readonly ReadinessCheckService _checks;
    private readonly ReadinessStartupGateState _state;
    private readonly IHostApplicationLifetime _lifetime;
    private readonly ILogger<ReadinessStartupGate> _logger;
    private readonly ReadinessStartupGateOptions _options;

    public ReadinessStartupGate(
        ReadinessCheckService checks,
        ReadinessStartupGateState state,
        IHostApplicationLifetime lifetime,
        IOptions<ReadinessStartupGateOptions> options,
        ILogger<ReadinessStartupGate> logger)
    {
        _checks = checks;
        _state = state;
        _lifetime = lifetime;
        _logger = logger;
        _options = options.Value;
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        var stopwatch = Stopwatch.StartNew();
        while (stopwatch.Elapsed < _options.Timeout)
        {
            cancellationToken.ThrowIfCancellationRequested();
            var remaining = _options.Timeout - stopwatch.Elapsed;
            using var checkCancellation = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            var checkTask = Task.Run(() => _checks.CollectAsync(checkCancellation.Token), CancellationToken.None);

            ReadinessSnapshot snapshot;
            try
            {
                snapshot = await checkTask.WaitAsync(remaining, cancellationToken);
            }
            catch (TimeoutException)
            {
                checkCancellation.Cancel();
                await FailAsync(cancellationToken);
                return;
            }

            if (snapshot.Status == "healthy")
            {
                _state.MarkReady();
                _logger.LogInformation("Startup readiness gate passed after {ElapsedSeconds:N1}s", stopwatch.Elapsed.TotalSeconds);
                return;
            }

            remaining = _options.Timeout - stopwatch.Elapsed;
            if (remaining <= TimeSpan.Zero)
                break;

            await Task.Delay(remaining < _options.RetryInterval ? remaining : _options.RetryInterval, cancellationToken);
        }

        await FailAsync(cancellationToken);
    }

    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;

    private Task FailAsync(CancellationToken cancellationToken)
    {
        cancellationToken.ThrowIfCancellationRequested();
        const string message = "Dependencies did not become healthy within the startup readiness timeout.";
        Environment.ExitCode = 1;
        _logger.LogCritical("{Message}", message);
        _lifetime.StopApplication();
        throw new TimeoutException(message);
    }
}
