using System.Collections.Concurrent;
using System.Numerics;
using System.Threading.Channels;

namespace BarkFluff.GrpcServer.Metrics;

/// <summary>
/// Потокобезопасный сборщик метрик для сервиса.
/// Хранит счётчики (counters) и показатели (gauges).
/// </summary>
public class MetricsCollector
{
    private readonly ConcurrentDictionary<string, long> _bufferedCounters = new();
    private readonly ConcurrentDictionary<string, long> _gauges = new();
    private readonly ConcurrentDictionary<string, long> _changedGauges = new();
    private readonly ConcurrentDictionary<string, LatencyHistogram> _latencyHistograms = new();
    private readonly object _gaugesLock = new();
    private readonly Channel<MetricsSnapshot> _immediateSnapshots = Channel.CreateUnbounded<MetricsSnapshot>(
        new UnboundedChannelOptions { SingleReader = true, SingleWriter = false });
    private readonly MetricsExportProfile _profile;

    public MetricsCollector() : this(MetricsExportProfile.BufferAll()) { }

    public MetricsCollector(MetricsExportProfile profile)
    {
        _profile = profile;
    }

    /// <summary>
    /// Увеличивает счётчик на 1.
    /// </summary>
    public void Increment(string metricName)
    {
        Add(metricName, 1);
    }

    /// <summary>
    /// Добавляет значение к счётчику.
    /// </summary>
    public void Add(string metricName, long value)
    {
        if (value == 0) return;

        if (_profile.IsBuffered(metricName))
        {
            _bufferedCounters.AddOrUpdate(metricName, value, (_, oldValue) => oldValue + value);
            return;
        }

        _immediateSnapshots.Writer.TryWrite(new MetricsSnapshot(
            new Dictionary<string, long> { [metricName] = value },
            new Dictionary<string, long>()));
    }

    /// <summary>Records a duration in a bounded log-scale histogram for p50/p95 export.</summary>
    public void ObserveDurationMilliseconds(string metricName, long milliseconds)
    {
        var histogram = _latencyHistograms.GetOrAdd(metricName, static _ => new LatencyHistogram());
        histogram.Observe(Math.Max(0, milliseconds));
    }

    /// <summary>
    /// Устанавливает значение показателя (gauge). Не сбрасывается при SnapshotAndReset.
    /// </summary>
    public void Set(string metricName, long value)
    {
        SetMany(new KeyValuePair<string, long>(metricName, value));
    }

    /// <summary>
    /// Атомарно устанавливает связанные показатели, чтобы экспорт не смешивал значения
    /// разных операций в одном снимке.
    /// </summary>
    public void SetMany(params KeyValuePair<string, long>[] gauges)
    {
        lock (_gaugesLock)
        {
            foreach (var (metricName, value) in gauges)
            {
                if (!_gauges.TryGetValue(metricName, out var oldValue) || oldValue != value)
                {
                    _gauges[metricName] = value;
                    _changedGauges[metricName] = value;
                }
            }
        }
    }

    /// <summary>
    /// Возвращает снимок всех метрик и сбрасывает счётчики (gauges сохраняются).
    /// </summary>
    public Dictionary<string, long> SnapshotAndReset() => SnapshotAndReset(out _);

    /// <summary>
    /// Возвращает снимок всех метрик и сбрасывает счётчики (gauges сохраняются).
    /// <paramref name="hadCounterActivity"/> = true, если в снимке был хотя бы один ненулевой counter
    /// (т.е. с прошлого снимка была реальная активность, а не только статичные gauges).
    /// </summary>
    public Dictionary<string, long> SnapshotAndReset(out bool hadCounterActivity)
    {
        var detailed = SnapshotAndResetDetailed(out hadCounterActivity);
        return detailed.Counters
            .Concat(detailed.Gauges)
            .ToDictionary(x => x.Key, x => x.Value);
    }

    /// <summary>
    /// Возвращает снимок с явной семантикой значений.
    /// Counters — дельты с прошлого снимка, gauges — последнее известное состояние.
    /// Этот формат предназначен для внешнего экспорта метрик.
    /// </summary>
    public MetricsSnapshot SnapshotAndResetDetailed(out bool hadCounterActivity)
    {
        UpdateLatencyPercentileGauges();
        var counters = new Dictionary<string, long>();
        Dictionary<string, long> gauges;
        lock (_gaugesLock)
            gauges = new Dictionary<string, long>(_gauges);
        hadCounterActivity = false;

        foreach (var key in _bufferedCounters.Keys)
        {
            var value = _bufferedCounters.TryRemove(key, out var v) ? v : 0;
            if (value == 0) continue;

            counters[key] = value;
            hadCounterActivity = true;
        }

        return new MetricsSnapshot(counters, gauges);
    }

    /// <summary>
    /// Получает накопленные high-throughput counters и gauges, изменившиеся с прошлого flush.
    /// При отсутствии активности возвращает пустой снимок — idle-метрики не экспортируются.
    /// </summary>
    public MetricsSnapshot TakeBufferedSnapshot()
    {
        UpdateLatencyPercentileGauges();
        var counters = new Dictionary<string, long>();
        var gauges = new Dictionary<string, long>();

        foreach (var key in _bufferedCounters.Keys)
        {
            var value = _bufferedCounters.TryRemove(key, out var current) ? current : 0;
            if (value != 0) counters[key] = value;
        }

        lock (_gaugesLock)
        {
            foreach (var key in _changedGauges.Keys)
            {
                if (_changedGauges.TryRemove(key, out var value))
                    gauges[key] = value;
            }
        }

        return new MetricsSnapshot(counters, gauges);
    }

    public ChannelReader<MetricsSnapshot> ImmediateSnapshots => _immediateSnapshots.Reader;

    private void UpdateLatencyPercentileGauges()
    {
        foreach (var (metricName, histogram) in _latencyHistograms)
        {
            if (!histogram.TryTakePercentiles(out var p50, out var p95))
                continue;

            SetMany(
                new($"{metricName}_p50", p50),
                new($"{metricName}_p95", p95));
        }
    }

    private sealed class LatencyHistogram
    {
        private readonly long[] _buckets = new long[64];

        public void Observe(long milliseconds)
        {
            var bucket = milliseconds <= 1 ? 0 : BitOperations.Log2((ulong)milliseconds);
            Interlocked.Increment(ref _buckets[bucket]);
        }

        public bool TryTakePercentiles(out long p50, out long p95)
        {
            var buckets = new long[_buckets.Length];
            long count = 0;
            for (var index = 0; index < _buckets.Length; index++)
            {
                buckets[index] = Interlocked.Exchange(ref _buckets[index], 0);
                count += buckets[index];
            }

            if (count == 0)
            {
                p50 = 0;
                p95 = 0;
                return false;
            }

            p50 = PercentileUpperBound(buckets, (count + 1) / 2);
            p95 = PercentileUpperBound(buckets, (long)Math.Ceiling(count * 0.95));
            return true;
        }

        private static long PercentileUpperBound(IReadOnlyList<long> buckets, long rank)
        {
            long cumulative = 0;
            for (var index = 0; index < buckets.Count; index++)
            {
                cumulative += buckets[index];
                if (cumulative < rank)
                    continue;

                return index == 0 ? 1 : index == 63 ? long.MaxValue : (1L << (index + 1)) - 1;
            }

            return long.MaxValue;
        }
    }
}

public sealed record MetricsSnapshot(
    IReadOnlyDictionary<string, long> Counters,
    IReadOnlyDictionary<string, long> Gauges);

/// <summary>Определяет, какие counters должны агрегироваться перед экспортом в Seq.</summary>
public sealed class MetricsExportProfile
{
    private readonly bool _bufferAll;
    private readonly HashSet<string> _bufferedMetrics;

    private MetricsExportProfile(bool bufferAll, IEnumerable<string>? bufferedMetrics = null)
    {
        _bufferAll = bufferAll;
        _bufferedMetrics = bufferedMetrics?.ToHashSet(StringComparer.Ordinal) ?? [];
    }

    public static MetricsExportProfile BufferAll() => new(true);
    public static MetricsExportProfile ImmediateByDefault(params string[] bufferedMetrics) => new(false, bufferedMetrics);

    public bool IsBuffered(string metricName) =>
        _bufferAll || metricName.Contains("bytes", StringComparison.OrdinalIgnoreCase) || _bufferedMetrics.Contains(metricName);
}
