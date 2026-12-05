using BarkFluff.GrpcServer;

namespace BarkFluff.GrpcServer.Tests;

public sealed class LogBufferSlotTests
{
    [Fact]
    public void Concurrent_instances_use_different_slots_for_logs_and_agent_spool()
    {
        var root = CreateTempDirectory();
        try
        {
            using var first = LogBufferSlot.Acquire(Path.Combine(root, "logs"), Path.Combine(root, "spool"), _ => { });
            using var second = LogBufferSlot.Acquire(Path.Combine(root, "logs"), Path.Combine(root, "spool"), _ => { });

            Assert.EndsWith("slot-0", first.LogBufferDirectory);
            Assert.EndsWith("slot-0", first.AgentSpoolDirectory);
            Assert.EndsWith("slot-1", second.LogBufferDirectory);
            Assert.EndsWith("slot-1", second.AgentSpoolDirectory);
        }
        finally
        {
            Directory.Delete(root, recursive: true);
        }
    }

    [Fact]
    public void Released_slot_can_be_reused()
    {
        var root = CreateTempDirectory();
        try
        {
            var first = LogBufferSlot.Acquire(Path.Combine(root, "logs"), null, _ => { });
            using var second = LogBufferSlot.Acquire(Path.Combine(root, "logs"), null, _ => { });
            first.Dispose();
            using var third = LogBufferSlot.Acquire(Path.Combine(root, "logs"), null, _ => { });

            Assert.EndsWith("slot-0", first.LogBufferDirectory);
            Assert.EndsWith("slot-1", second.LogBufferDirectory);
            Assert.EndsWith("slot-0", third.LogBufferDirectory);
        }
        finally
        {
            Directory.Delete(root, recursive: true);
        }
    }

    [Fact]
    public void Lock_failure_uses_instance_specific_directory_and_warns()
    {
        var root = CreateTempDirectory();
        var warnings = new List<string>();
        try
        {
            using var slot = LogBufferSlot.Acquire(
                Path.Combine(root, "logs"),
                Path.Combine(root, "spool"),
                warnings.Add,
                _ => throw new IOException("file locking unavailable"));

            Assert.Contains(Path.Combine("logs", "instance-"), slot.LogBufferDirectory);
            Assert.Contains(Path.Combine("spool", "instance-"), slot.AgentSpoolDirectory);
            Assert.Contains(warnings, warning => warning.Contains("Unable to lock", StringComparison.Ordinal));
        }
        finally
        {
            Directory.Delete(root, recursive: true);
        }
    }

    [Fact]
    public void Held_slot_leaves_agent_lock_file_inside_slot_free()
    {
        var root = CreateTempDirectory();
        try
        {
            using var slot = LogBufferSlot.Acquire(Path.Combine(root, "logs"), Path.Combine(root, "spool"), _ => { });

            // Агент Lognara берёт эксклюзивную блокировку <LOGNARA_SPOOL_DIR>/.lock в выданном ему каталоге слота
            using var agentLock = new FileStream(
                Path.Combine(slot.AgentSpoolDirectory!, ".lock"), FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None);
        }
        finally
        {
            Directory.Delete(root, recursive: true);
        }
    }

    private static string CreateTempDirectory()
    {
        var path = Path.Combine(Path.GetTempPath(), "barkfluff-log-slot-tests", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(path);
        return path;
    }
}
