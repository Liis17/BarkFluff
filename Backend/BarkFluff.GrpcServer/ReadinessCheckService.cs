using System.Diagnostics;

using MassTransit;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using StackExchange.Redis;

using BarkFluff.GrpcServer.XAuth;

namespace BarkFluff.GrpcServer;

/// <summary>Readiness state for one external dependency.</summary>
public sealed record DependencyCheck(string Name, string Status, long? LatencyMs, string? Error);

/// <summary>Cached readiness state exposed by /health/ready.</summary>
public sealed record ReadinessSnapshot(
    string Status,
    DateTime CheckedAtUtc,
    IReadOnlyList<DependencyCheck> Checks,
    string InstanceId);

/// <summary>Runs one readiness pass and owns its latest snapshot.</summary>
public sealed class ReadinessCheckService
{
    private static readonly TimeSpan CheckTimeout = TimeSpan.FromSeconds(5);
    private static volatile Type[]? _dbContextTypes;

    private readonly IServiceProvider _provider;
    private readonly ILogger<ReadinessCheckService> _logger;

    public ReadinessCheckService(IServiceProvider provider, ILogger<ReadinessCheckService> logger)
    {
        _provider = provider;
        _logger = logger;
    }

    public ReadinessSnapshot Snapshot { get; private set; } =
        new("starting", DateTime.UtcNow, [], InstanceId.Current);

    public async Task<ReadinessSnapshot> CollectAsync(CancellationToken ct)
    {
        try
        {
            var checks = new List<DependencyCheck>();

            using var scope = _provider.CreateScope();
            var sp = scope.ServiceProvider;

            foreach (var contextType in GetDbContextTypes(sp))
            {
                if (sp.GetService(contextType) is not DbContext context)
                    continue;

                var stopwatch = Stopwatch.StartNew();
                try
                {
                    using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    cts.CancelAfter(CheckTimeout);
                    var connected = await context.Database.CanConnectAsync(cts.Token);
                    checks.Add(new DependencyCheck(
                        context.GetType().Name,
                        connected ? "healthy" : "down",
                        stopwatch.ElapsedMilliseconds,
                        connected ? null : "database is not accepting connections"));
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                {
                    checks.Add(new DependencyCheck(context.GetType().Name, "down", null, "connection check timed out"));
                }
                catch (Exception ex)
                {
                    checks.Add(new DependencyCheck(context.GetType().Name, "down", null, ex.Message));
                }
            }

            var bus = sp.GetService<IBusControl>();
            if (bus is not null)
            {
                var busHealth = bus.CheckHealth();
                checks.Add(new DependencyCheck(
                    "RabbitMQ",
                    busHealth.Status == BusHealthStatus.Healthy ? "healthy" : "down",
                    null,
                    null));
            }

            foreach (var redis in sp.GetServices<IConnectionMultiplexer>())
            {
                var stopwatch = Stopwatch.StartNew();
                try
                {
                    await WithTimeout(redis.GetDatabase().PingAsync(), CheckTimeout, ct);
                    checks.Add(new DependencyCheck("Redis", "healthy", stopwatch.ElapsedMilliseconds, null));
                }
                catch (Exception ex) when (ex is not OperationCanceledException || !ct.IsCancellationRequested)
                {
                    checks.Add(new DependencyCheck("Redis", "down", null, ex.Message));
                }
            }

            var s3 = sp.GetService<Amazon.S3.IAmazonS3>();
            if (s3 is not null)
            {
                var stopwatch = Stopwatch.StartNew();
                try
                {
                    using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    cts.CancelAfter(CheckTimeout);
                    await s3.ListBucketsAsync(cts.Token);
                    checks.Add(new DependencyCheck("S3", "healthy", stopwatch.ElapsedMilliseconds, null));
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                {
                    checks.Add(new DependencyCheck("S3", "down", null, "check timed out"));
                }
                catch (Exception ex)
                {
                    checks.Add(new DependencyCheck("S3", "down", null, ex.Message));
                }
            }

            foreach (var contributor in sp.GetServices<IBarkFluffReadinessContributor>())
            {
                try
                {
                    checks.Add(await contributor.CheckAsync(ct));
                }
                catch (Exception ex)
                {
                    checks.Add(new DependencyCheck(contributor.GetType().Name, "down", null, ex.Message));
                }
            }

            var status = checks.Count == 0 || checks.All(c => c.Status == "healthy")
                ? "healthy"
                : checks.All(c => c.Status == "down")
                    ? "down"
                    : "degraded";

            return Snapshot = new ReadinessSnapshot(status, DateTime.UtcNow, checks, InstanceId.Current);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "ReadinessMonitor: check cycle failed");
            return Snapshot = new ReadinessSnapshot("unknown", DateTime.UtcNow, [], InstanceId.Current);
        }
    }

    private static Type[] GetDbContextTypes(IServiceProvider scopedProvider)
    {
        var types = _dbContextTypes;
        if (types is not null)
            return types;

        types = AppDomain.CurrentDomain.GetAssemblies()
            .Where(a => !a.IsDynamic)
            .SelectMany(SafeGetTypes)
            .Where(t => t.IsClass && !t.IsAbstract && typeof(DbContext).IsAssignableFrom(t))
            .Where(t => scopedProvider.GetService(t) is not null)
            .ToArray();

        _dbContextTypes = types;
        return types;
    }

    private static Type[] SafeGetTypes(System.Reflection.Assembly assembly)
    {
        try { return assembly.GetTypes(); }
        catch (System.Reflection.ReflectionTypeLoadException ex) { return ex.Types.Where(t => t is not null).ToArray()!; }
        catch { return Type.EmptyTypes; }
    }

    private static async Task<TResult> WithTimeout<TResult>(Task<TResult> task, TimeSpan timeout, CancellationToken ct)
    {
        try
        {
            return await task.WaitAsync(timeout, ct);
        }
        catch (TimeoutException)
        {
            throw new TimeoutException($"check timed out after {timeout.TotalSeconds:0}s");
        }
    }
}
