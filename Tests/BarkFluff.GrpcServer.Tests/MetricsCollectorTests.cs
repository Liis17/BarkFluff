using BarkFluff.GrpcServer.Metrics;

namespace BarkFluff.GrpcServer.Tests;

public class MetricsCollectorTests
{
    [Fact]
    public void SnapshotAndResetDetailed_SeparatesCounterDeltasFromGauges()
    {
        var collector = new MetricsCollector();
        collector.Add("messages_sent", 3);
        collector.Set("online_users_count", 17);

        var snapshot = collector.SnapshotAndResetDetailed(out var hadActivity);

        hadActivity.Should().BeTrue();
        snapshot.Counters.Should().ContainSingle();
        snapshot.Counters["messages_sent"].Should().Be(3);
        snapshot.Gauges.Should().ContainSingle();
        snapshot.Gauges["online_users_count"].Should().Be(17);

        var next = collector.SnapshotAndResetDetailed(out var nextHadActivity);
        nextHadActivity.Should().BeFalse();
        next.Counters.Should().BeEmpty();
        next.Gauges.Should().ContainSingle();
        next.Gauges["online_users_count"].Should().Be(17);
    }

    [Fact]
    public void ImmediateMetric_IsPublishedWithoutWaitingForBufferedFlush()
    {
        var collector = new MetricsCollector(MetricsExportProfile.ImmediateByDefault());

        collector.Increment("auth_login_success");

        collector.ImmediateSnapshots.TryRead(out var snapshot).Should().BeTrue();
        snapshot.Counters.Should().ContainSingle().Which.Value.Should().Be(1);
        collector.TakeBufferedSnapshot().Counters.Should().BeEmpty();
    }

    [Fact]
    public void BufferedMetric_IsSummedAndIdleSnapshotIsEmpty()
    {
        var collector = new MetricsCollector(MetricsExportProfile.ImmediateByDefault("messages_sent"));

        collector.Add("messages_sent", 2);
        collector.Add("messages_sent", 3);

        var snapshot = collector.TakeBufferedSnapshot();
        snapshot.Counters["messages_sent"].Should().Be(5);
        collector.TakeBufferedSnapshot().Counters.Should().BeEmpty();
        collector.TakeBufferedSnapshot().Gauges.Should().BeEmpty();
    }

    [Fact]
    public void Gauge_IsExportedOnlyWhenItChanges()
    {
        var collector = new MetricsCollector(MetricsExportProfile.ImmediateByDefault());

        collector.Set("online_users_count", 10);
        collector.TakeBufferedSnapshot().Gauges["online_users_count"].Should().Be(10);
        collector.Set("online_users_count", 10);

        collector.TakeBufferedSnapshot().Gauges.Should().BeEmpty();
    }

    [Fact]
    public void SetMany_PublishesRelatedGaugesInOneSnapshot()
    {
        var collector = new MetricsCollector();

        collector.SetMany(
            new("upload_buffering_ms", 5),
            new("upload_hashing_ms", 7),
            new("upload_s3_ms", 11));

        collector.TakeBufferedSnapshot().Gauges.Should().BeEquivalentTo(new Dictionary<string, long>
        {
            ["upload_buffering_ms"] = 5,
            ["upload_hashing_ms"] = 7,
            ["upload_s3_ms"] = 11
        });
    }

    [Fact]
    public void ObserveDurationMilliseconds_ExportsBoundedWindowP50AndP95Gauges()
    {
        var collector = new MetricsCollector();
        foreach (var sample in new long[] { 1, 2, 10, 10, 100 })
            collector.ObserveDurationMilliseconds("push_send_ms", sample);

        var gauges = collector.TakeBufferedSnapshot().Gauges;

        gauges["push_send_ms_p50"].Should().Be(15);
        gauges["push_send_ms_p95"].Should().Be(127);
        collector.TakeBufferedSnapshot().Gauges.Should().BeEmpty();
    }
}
