using System.Security;

using BarkFluff.GrpcServer.XAuth;

namespace BarkFluff.GrpcServer;

internal sealed class LogBufferSlot : IDisposable
{
    private readonly IReadOnlyList<IDisposable> _locks;
    private int _disposed;

    private LogBufferSlot(string logBufferDirectory, string? agentSpoolDirectory, IReadOnlyList<IDisposable> locks)
    {
        LogBufferDirectory = logBufferDirectory;
        AgentSpoolDirectory = agentSpoolDirectory;
        _locks = locks;
    }

    public string LogBufferDirectory { get; }
    public string? AgentSpoolDirectory { get; }

    public static LogBufferSlot Acquire(
        string logDirectory,
        string? agentSpoolDirectory,
        Action<string> warning,
        Func<string, IDisposable>? openLock = null)
    {
        var logRoot = Path.GetFullPath(logDirectory);
        var spoolRoot = string.IsNullOrWhiteSpace(agentSpoolDirectory) ? null : Path.GetFullPath(agentSpoolDirectory);
        var roots = new List<string> { logRoot };
        if (spoolRoot is not null && !string.Equals(logRoot, spoolRoot, StringComparison.Ordinal))
            roots.Add(spoolRoot);

        for (var index = 0; index < 2; index++)
        {
            var locks = new List<IDisposable>();
            try
            {
                foreach (var root in roots)
                {
                    var slotDirectory = Path.Combine(root, $"slot-{index}");
                    Directory.CreateDirectory(slotDirectory);
                    // Блокировка лежит рядом со слотом, а не внутри: агент Lognara сам блокирует <spool>/.lock
                    locks.Add((openLock ?? OpenLock)(Path.Combine(root, $"slot-{index}.lock")));
                }

                return new LogBufferSlot(
                    Path.Combine(logRoot, $"slot-{index}"),
                    spoolRoot is null ? null : Path.Combine(spoolRoot, $"slot-{index}"),
                    locks);
            }
            catch (Exception exception) when (exception is IOException or UnauthorizedAccessException or NotSupportedException or SecurityException)
            {
                foreach (var fileLock in locks)
                    fileLock.Dispose();
                if (index == 1)
                    warning($"Unable to lock Lognara buffer slots; using instance-specific directories ({exception.GetType().Name}).");
            }
        }

        var suffix = $"instance-{InstanceId.Current}";
        var fallbackLogs = Path.Combine(logRoot, suffix);
        Directory.CreateDirectory(fallbackLogs);
        string? fallbackSpool = null;
        if (spoolRoot is not null)
        {
            fallbackSpool = Path.Combine(spoolRoot, suffix);
            Directory.CreateDirectory(fallbackSpool);
        }

        return new LogBufferSlot(fallbackLogs, fallbackSpool, []);
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0)
            return;

        foreach (var fileLock in _locks)
            fileLock.Dispose();
    }

    private static FileStream OpenLock(string path) =>
        new(path, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None);
}
