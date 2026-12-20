using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Services;

using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;

using System.Collections.Concurrent;
using System.Net;
using System.Reflection;

using Xunit;

namespace BarkFluff.AdminPanel.Tests.Services;

[Collection("LiteDb")]
public class HealthCollectorServiceTests
{
    [Fact]
    public async Task Developers_health_probe_uses_http1_client()
    {
        var httpClientFactory = new RecordingHttpClientFactory();
        using var serviceProvider = new ServiceCollection().BuildServiceProvider();
        using var db = new RemoteDockerDbContext(Path.Combine(Path.GetTempPath(), $"health-{Guid.NewGuid():N}.db"));
        var collector = new HealthCollectorService(
            serviceProvider,
            new RemoteDockerService(db, new FakeSshClient(), new MemoryCache(new MemoryCacheOptions()), NullLogger<RemoteDockerService>.Instance),
            new S3BrowserService(serviceProvider),
            httpClientFactory,
            new ConfigurationBuilder().Build(),
            NullLogger<HealthCollectorService>.Instance);

        var probeMethod = typeof(HealthCollectorService).GetMethod("ProbeAllAsync", BindingFlags.Instance | BindingFlags.NonPublic);
        Assert.NotNull(probeMethod);
        await (Task)probeMethod!.Invoke(collector, [CancellationToken.None])!;

        var developersRequests = httpClientFactory.Requests.Where(request => request.Uri.Host == "developers").ToArray();
        Assert.NotEmpty(developersRequests);
        Assert.All(developersRequests, request =>
        {
            Assert.Equal("health-probes-http1", request.ClientName);
            Assert.Equal(HttpVersion.Version11, request.Version);
        });
    }

    [Fact]
    public async Task SeqDisabled_UsesOnlyConfiguredSshComposeStatusesForServiceAndInfrastructureHealth()
    {
        var directory = Path.Combine(Path.GetTempPath(), $"health-{Guid.NewGuid():N}");
        Directory.CreateDirectory(directory);
        using var db = new RemoteDockerDbContext(Path.Combine(directory, "remote.db"));
        db.Servers.Insert(new RemoteServer
        {
            Name = "Node",
            Host = "host",
            Username = "barkfluff-admin",
            HostKeyFingerprint = "SHA256:" + new string('A', 43),
            Password = "test-password",
            ProjectName = "barkfluff",
            ProjectDirectory = "/srv/barkfluff",
            ComposeFiles = ["compose.yml"]
        });
        var ssh = new FakeSshClient();
        var remote = new RemoteDockerService(db, ssh, new MemoryCache(new MemoryCacheOptions()), NullLogger<RemoteDockerService>.Instance);
        var services = new ServiceCollection();
        services.AddSingleton(new SeqService(
            new HttpClient(),
            Options.Create(new SeqSettings { Enabled = false, ServerUrl = "" }),
            NullLogger<SeqService>.Instance));
        using var serviceProvider = services.BuildServiceProvider();
        var collector = new HealthCollectorService(
            serviceProvider,
            remote,
            new S3BrowserService(serviceProvider),
            new RecordingHttpClientFactory(),
            new ConfigurationBuilder().Build(),
            NullLogger<HealthCollectorService>.Instance);

        try
        {
            var collectMethod = typeof(HealthCollectorService).GetMethod("CollectAsync", BindingFlags.Instance | BindingFlags.NonPublic);
            Assert.NotNull(collectMethod);
            await (Task)collectMethod!.Invoke(collector, [CancellationToken.None])!;

            var snapshot = Assert.IsType<Barkfluff.AdminPanel.Models.Dtos.HealthSnapshot>(collector.GetSnapshot());
            Assert.False(snapshot.SeqEnabled);
            var worker = Assert.Single(snapshot.Services, service => service.Name == "BarkFluff.CloudMessaging");
            Assert.Equal("cloud-messaging", worker.Container);
            Assert.Equal("running", worker.ComposeState);
            Assert.Equal("healthy", worker.Status);
            Assert.Equal("healthy", Assert.Single(snapshot.Infrastructure, item => item.Name == "PostgreSQL").Status);
            Assert.Equal("healthy", Assert.Single(snapshot.Infrastructure, item => item.Name == "Redis").Status);
            Assert.Equal("healthy", Assert.Single(snapshot.Infrastructure, item => item.Name == "RabbitMQ").Status);
            Assert.All(ssh.Commands, command => Assert.Contains("--project-name 'barkfluff'", command));
        }
        finally
        {
            try { Directory.Delete(directory, recursive:true); } catch (IOException) { }
        }
    }

    private sealed record ProbeRequest(string ClientName, Uri Uri, Version Version);

    private sealed class RecordingHttpClientFactory : IHttpClientFactory
    {
        private readonly HttpClient _h2cClient;
        private readonly HttpClient _http1Client;
        public ConcurrentQueue<ProbeRequest> Requests { get; } = new();

        public RecordingHttpClientFactory()
        {
            _h2cClient = CreateClient("health-probes", HttpVersion.Version20);
            _http1Client = CreateClient("health-probes-http1", HttpVersion.Version11);
        }

        public HttpClient CreateClient(string name) => name == "health-probes-http1" ? _http1Client : _h2cClient;

        private HttpClient CreateClient(string name, Version version) => new(new RecordingHandler(name, Requests))
        {
            DefaultRequestVersion = version,
            DefaultVersionPolicy = HttpVersionPolicy.RequestVersionExact
        };
    }

    private sealed class RecordingHandler(string clientName, ConcurrentQueue<ProbeRequest> requests) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            requests.Enqueue(new ProbeRequest(clientName, request.RequestUri!, request.Version));
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent("{\"status\":\"healthy\",\"checks\":[]}")
            });
        }
    }

    private sealed class FakeSshClient : IRemoteSshClient
    {
        public List<string> Commands { get; } = [];
        public Task TestConnectionAsync(RemoteServer server, CancellationToken cancellationToken = default) => Task.CompletedTask;

        public Task<RemoteSshCommandResult> RunAsync(RemoteServer server, string command, CancellationToken cancellationToken = default)
        {
            Commands.Add(command);
            var output = "cloud-messaging\npostgres\nredis\nrabbitmq\n__BARKFLUFF_COMPOSE_PS__\n" +
                         "{\"Service\":\"cloud-messaging\",\"State\":\"running\",\"Status\":\"Up\",\"Image\":\"example:latest\"}\n" +
                         "{\"Service\":\"postgres\",\"State\":\"running\",\"Status\":\"Up\",\"Image\":\"postgres:17\"}\n" +
                         "{\"Service\":\"redis\",\"State\":\"running\",\"Status\":\"Up\",\"Image\":\"redis:7\"}\n" +
                         "{\"Service\":\"rabbitmq\",\"State\":\"running\",\"Status\":\"Up\",\"Image\":\"rabbitmq:4\"}";
            return Task.FromResult(new RemoteSshCommandResult(output, string.Empty, 0));
        }

        public Task<IRemoteSshShell> OpenShellAsync(RemoteServer server, CancellationToken cancellationToken = default) =>
            Task.FromResult<IRemoteSshShell>(new FakeShell());
    }

    private sealed class FakeShell : IRemoteSshShell
    {
        public Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken = default) => Task.FromResult(0);
        public Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken = default) => Task.CompletedTask;
        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }
}
