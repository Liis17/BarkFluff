using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Models.Dtos;
using Barkfluff.AdminPanel.Services;

using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.Logging.Abstractions;

using System.Text.Json;

using Xunit;

namespace BarkFluff.AdminPanel.Tests.Services;

[Collection("LiteDb")]
public class RemoteDockerServiceTests : IDisposable
{
    private readonly string _dbPath = Path.Combine(Path.GetTempPath(), $"barkfluff-remote-{Guid.NewGuid():N}.db");

    [Fact]
    public async Task CreateServerAsync_StoresProjectAndDoesNotExposePassword()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var ssh = new FakeSshClient();
        var service = CreateService(db, ssh);

        var result = await service.CreateServerAsync(Request());

        Assert.True(ssh.ConnectionWasTested);
        Assert.True(result.IsPasswordConfigured);
        Assert.Equal("barkfluff", result.ProjectName);
        Assert.Equal("/srv/barkfluff", result.ProjectDirectory);
        Assert.Equal(["docker-compose.yml", "docker-compose.lognara.yml"], result.ComposeFiles);
        Assert.Equal("Node", db.Servers.FindById(result.Id)!.Name);
        Assert.Contains("--project-name 'barkfluff'", Assert.Single(ssh.Commands));
        using var document = JsonDocument.Parse(JsonSerializer.Serialize(result));
        Assert.False(document.RootElement.TryGetProperty("Password", out _));
    }

    [Fact]
    public async Task UpdateServerAsync_DoesNotForwardStoredPasswordToDifferentHost()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var ssh = new FakeSshClient();
        var server = SeedServer(db);
        var request = Request();
        request.Host = "other-host";
        request.Password = null;
        await Assert.ThrowsAsync<ArgumentException>(() => CreateService(db, ssh).UpdateServerAsync(server.Id, request));
        Assert.False(ssh.ConnectionWasTested);
    }

    [Fact]
    public async Task CreateServerAsync_RejectsRootWithoutTryingConnection()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var ssh = new FakeSshClient();
        var service = CreateService(db, ssh);

        var request = Request();
        request.Username = "root";
        var error = await Assert.ThrowsAsync<ArgumentException>(() => service.CreateServerAsync(request));

        Assert.Contains("не root", error.Message);
        Assert.False(ssh.ConnectionWasTested);
        Assert.Empty(db.Servers.FindAll());
    }

    [Fact]
    public async Task CreateServerAsync_RejectsComposePathTraversal()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var service = CreateService(db, new FakeSshClient());

        var request = Request();
        request.ComposeFiles = ["../other/docker-compose.yml"];
        var error = await Assert.ThrowsAsync<ArgumentException>(() => service.CreateServerAsync(request));

        Assert.Contains("от 1 до 8", error.Message);
    }

    [Fact]
    public async Task GetServicesAsync_ListsOnlyConfiguredComposeServicesAndMergesStatus()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var server = SeedServer(db);
        var ssh = new FakeSshClient();
        var service = CreateService(db, ssh);

        var services = await service.GetServicesAsync(server.Id);

        Assert.Equal(["files", "postgres"], services.Select(item => item.Name));
        Assert.Equal("running", services[0].State);
        Assert.Equal("Up 2 minutes", services[0].Status);
        var command = Assert.Single(ssh.Commands);
        Assert.Contains("--project-name 'barkfluff'", command);
        Assert.Contains("--project-directory '/srv/barkfluff'", command);
        Assert.Contains("-f '/srv/barkfluff/docker-compose.yml'", command);
        Assert.Contains("-f '/srv/barkfluff/docker-compose.lognara.yml'", command);
        Assert.Contains("ps --all --format json", command);
    }

    [Fact]
    public async Task ExecuteServiceActionAsync_RequiresServiceInConfiguredProjectAndScopesCommand()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var server = SeedServer(db);
        var ssh = new FakeSshClient();
        var service = CreateService(db, ssh);

        var missing = await service.ExecuteServiceActionAsync(server.Id, "outside-project", "restart");
        Assert.False(missing.Success);
        Assert.DoesNotContain(ssh.Commands, command => command.Contains(" restart '", StringComparison.Ordinal));

        var result = await service.ExecuteServiceActionAsync(server.Id, "files", "restart");

        Assert.True(result.Success);
        Assert.Contains("docker compose --project-name 'barkfluff' --project-directory '/srv/barkfluff'", ssh.Commands[^1]);
        Assert.EndsWith(" restart 'files'", ssh.Commands[^1], StringComparison.Ordinal);
    }

    [Fact]
    public async Task ExecuteProjectUpdateAsync_PullsRegistryImagesAndBuildsWithFreshBaseImages()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var server = SeedServer(db);
        var ssh = new FakeSshClient();
        var service = CreateService(db, ssh);

        var result = await service.ExecuteProjectActionAsync(server.Id, "update");

        Assert.True(result.Success);
        var command = Assert.Single(ssh.Commands);
        Assert.Contains("pull --ignore-buildable", command);
        Assert.Contains("build --pull --build-arg LOGNARA_REFRESH=", command);
        Assert.Contains("up -d --pull never", command);
        Assert.Equal(3, command.Split("--project-name 'barkfluff'", StringSplitOptions.None).Length - 1);
    }

    [Fact]
    public async Task StoredRootServer_IsListedAsBlockedAndCannotOpenShell()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var server = new RemoteServer { Name = "Old", Host = "host", Username = "root", Password = "stored" };
        db.Servers.Insert(server);
        var ssh = new FakeSshClient();
        var service = CreateService(db, ssh);

        var listed = Assert.Single(service.GetServers());
        Assert.False(listed.CanConnect);
        Assert.Contains("root", listed.BlockedReason, StringComparison.OrdinalIgnoreCase);
        await Assert.ThrowsAsync<InvalidOperationException>(() => service.OpenShellAsync(server.Id));
        Assert.False(ssh.ShellWasOpened);
    }

    [Fact]
    public async Task OpenShellAsync_UsesConfiguredLimitedUser()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var server = SeedServer(db);
        var ssh = new FakeSshClient();
        var service = CreateService(db, ssh);

        await using var shell = await service.OpenShellAsync(server.Id);

        Assert.True(ssh.ShellWasOpened);
        Assert.Equal("barkfluff-admin", ssh.LastServer?.Username);
    }

    [Fact]
    public async Task Discovery_DeduplicatesContainersAndRejectsPathsOutsideProject()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var ssh = new FakeSshClient { DiscoveryOutput = """
            ["node","/srv/node","/srv/node/base.yml,/srv/node/conf/extra.yaml"]
            ["node","/srv/node","/srv/node/base.yml,/srv/node/conf/extra.yaml"]
            ["other","/srv/node","/srv/node2/base.yml"]
            ["unsafe","/srv/node","/srv/node/../base.yml"]
            ["broken","",""]
            """ };
        var service = CreateService(db, ssh);
        var project = Assert.Single(await service.DiscoverProjectsAsync(Request(), default));
        Assert.Equal("node", project.ProjectName);
        Assert.Equal(new[] { "base.yml", "conf/extra.yaml" }, project.ComposeFiles);
        Assert.Empty(service.GetServers());
        Assert.Equal(Request().HostKeyFingerprint, ssh.LastServer!.HostKeyFingerprint);
    }

    [Fact]
    public async Task Discovery_RequiresConfirmedKeyBeforeSsh()
    {
        using var db = new RemoteDockerDbContext(_dbPath);
        var ssh = new FakeSshClient();
        var request = Request();
        request.HostKeyFingerprint = "";
        await Assert.ThrowsAsync<ArgumentException>(() => CreateService(db, ssh).DiscoverProjectsAsync(request, default));
        Assert.Empty(ssh.Commands);
    }

    public void Dispose()
    {
        if (File.Exists(_dbPath)) File.Delete(_dbPath);
    }

    private static SaveRemoteServerRequest Request() => new()
    {
        Name = "Node",
        Host = "host",
        Port = 22,
        Username = "barkfluff-admin",
        Password = "secret",
        HostKeyFingerprint = "SHA256:" + new string('A', 43),
        ProjectName = "barkfluff",
        ProjectDirectory = "/srv/barkfluff",
        ComposeFiles = ["docker-compose.yml", "docker-compose.lognara.yml"]
    };

    private static RemoteServer SeedServer(RemoteDockerDbContext db)
    {
        var request = Request();
        var server = new RemoteServer
        {
            Name = request.Name,
            Host = request.Host,
            Port = request.Port,
            Username = request.Username,
            HostKeyFingerprint = request.HostKeyFingerprint,
            Password = request.Password!,
            ProjectName = request.ProjectName,
            ProjectDirectory = request.ProjectDirectory,
            ComposeFiles = request.ComposeFiles
        };
        db.Servers.Insert(server);
        return server;
    }

    private static RemoteDockerService CreateService(RemoteDockerDbContext db, FakeSshClient ssh) =>
        new(db, ssh, new MemoryCache(new MemoryCacheOptions()), NullLogger<RemoteDockerService>.Instance);

    private sealed class FakeSshClient : IRemoteSshClient
    {
        public string DiscoveryOutput { get; init; } = "";
        public bool ConnectionWasTested { get; private set; }
        public List<string> Commands { get; } = [];
        public bool ShellWasOpened { get; private set; }
        public RemoteServer? LastServer { get; private set; }

        public Task TestConnectionAsync(RemoteServer server, CancellationToken cancellationToken = default)
        {
            ConnectionWasTested = true;
            LastServer = server;
            return Task.CompletedTask;
        }

        public Task<RemoteSshCommandResult> RunAsync(RemoteServer server, string command, CancellationToken cancellationToken = default)
        {
            LastServer = server;
            Commands.Add(command);
            if (command.StartsWith("docker ps -a ", StringComparison.Ordinal))
                return Task.FromResult(new RemoteSshCommandResult(DiscoveryOutput, "", 0));
            var output = command.Contains("__BARKFLUFF_COMPOSE_PS__", StringComparison.Ordinal)
                ? "files\npostgres\n__BARKFLUFF_COMPOSE_PS__\n" +
                  "{\"Service\":\"files\",\"State\":\"running\",\"Status\":\"Up 2 minutes\",\"Image\":\"files:test\"}\n" +
                  "{\"Service\":\"postgres\",\"State\":\"exited\",\"Status\":\"Exited (1)\",\"Image\":\"postgres:17\"}\n" +
                  "{\"Service\":\"other-project\",\"State\":\"running\",\"Status\":\"Up\",\"Image\":\"private:latest\"}"
                : command.EndsWith("config --services", StringComparison.Ordinal)
                    ? "files\npostgres\n"
                    : string.Empty;
            return Task.FromResult(new RemoteSshCommandResult(output, string.Empty, 0));
        }

        public Task<IRemoteSshShell> OpenShellAsync(RemoteServer server, CancellationToken cancellationToken = default)
        {
            ShellWasOpened = true;
            LastServer = server;
            return Task.FromResult<IRemoteSshShell>(new FakeSshShell());
        }
    }

    private sealed class FakeSshShell : IRemoteSshShell
    {
        public Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken = default) => Task.FromResult(0);
        public Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken = default) => Task.CompletedTask;
        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }
}
