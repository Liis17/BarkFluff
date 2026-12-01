namespace BarkFluff.GrpcServer.Metrics;

public static class MetricsCollectorExtensions
{
    public static void SetServiceStartedUnix(this MetricsCollector metrics)
    {
        metrics.Set("service_started_unix", DateTimeOffset.UtcNow.ToUnixTimeSeconds());
    }
}
