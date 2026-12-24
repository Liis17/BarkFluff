using Barkfluff.AdminPanel.Models;

using LiteDB;

namespace Barkfluff.AdminPanel.Data;

public class RemoteDockerDbContext : IDisposable
{
    private readonly LiteDatabase _db;

    public RemoteDockerDbContext(string? dbPath = null)
    {
        dbPath ??= Path.Combine(AppContext.BaseDirectory, "db", "remote_docker.db");
        Directory.CreateDirectory(Path.GetDirectoryName(dbPath)!);

        _db = new LiteDatabase(dbPath);
        Servers = _db.GetCollection<RemoteServer>("remote_servers");
        Servers.EnsureIndex(x => x.Name, true);
        QuickActions = _db.GetCollection<RemoteSshQuickAction>("remote_ssh_quick_actions");
        QuickActions.EnsureIndex(x => x.ServerId);
    }

    public ILiteCollection<RemoteServer> Servers { get; }
    public ILiteCollection<RemoteSshQuickAction> QuickActions { get; }

    public void Dispose() => _db.Dispose();
}
