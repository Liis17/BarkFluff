using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Options;

namespace BarkFluff.GrpcServer;

/// <summary>
/// Publishes readiness checks periodically. On services with a startup gate, the gate's first
/// successful snapshot is reused and this monitor starts periodic checks only after the gate opens.
/// </summary>
public sealed class ReadinessMonitorService : BackgroundService
{
    private static readonly TimeSpan Interval = TimeSpan.FromSeconds(15);

    private readonly ReadinessCheckService _checks;
    private readonly ReadinessStartupGateState _gateState;
    private readonly ReadinessStartupGateOptions _gateOptions;

    public ReadinessMonitorService(
        ReadinessCheckService checks,
        ReadinessStartupGateState gateState,
        IOptions<ReadinessStartupGateOptions> gateOptions)
    {
        _checks = checks;
        _gateState = gateState;
        _gateOptions = gateOptions.Value;
    }

    public ReadinessSnapshot Snapshot => _checks.Snapshot;

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        if (_gateOptions.Enabled)
            await _gateState.WaitUntilReadyAsync(stoppingToken);
        else
            await _checks.CollectAsync(stoppingToken);

        using var timer = new PeriodicTimer(Interval);
        while (await timer.WaitForNextTickAsync(stoppingToken))
            await _checks.CollectAsync(stoppingToken);
    }
}
