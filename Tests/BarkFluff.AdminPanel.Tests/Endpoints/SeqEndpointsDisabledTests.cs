using Barkfluff.AdminPanel.Endpoints;
using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Services;

using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;

using System.Net;
using System.Text.Json;

using Xunit;

namespace BarkFluff.AdminPanel.Tests.Endpoints;

[Collection("LiteDb")]
public class SeqEndpointsDisabledTests
{
    [Fact]
    public async Task LogsReturnUnavailableAndServiceListLoadsWithoutLocalDocker()
    {
        using var db = new RemoteDockerDbContext(Path.Combine(Path.GetTempPath(), $"seq-status-{Guid.NewGuid():N}.db"));
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseTestServer();
        builder.Services.AddSingleton<SeqService>(_ => new SeqService(
            new HttpClient(new ThrowingHandler()),
            Options.Create(new SeqSettings { Enabled = false, ServerUrl = "" }),
            NullLogger<SeqService>.Instance));
        builder.Services.AddSingleton(new RemoteDockerService(db, new NoSshClient(),
            new MemoryCache(new MemoryCacheOptions()), NullLogger<RemoteDockerService>.Instance));
        builder.Services.AddSingleton(new DockerRegistryService(
            new HttpClient(new ThrowingHandler()),
            new MemoryCache(new MemoryCacheOptions()),
            NullLogger<DockerRegistryService>.Instance));
        builder.Services.AddSingleton<MetricsCacheDbContext>(_ => null!);

        await using var app = builder.Build();
        app.MapSeqEndpoints();
        await app.StartAsync();
        using var client = app.GetTestClient();

        using var unavailable = await client.GetAsync("/api/seq/events");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, unavailable.StatusCode);
        using var unavailableBody = JsonDocument.Parse(await unavailable.Content.ReadAsStringAsync());
        Assert.Equal("Seq отключён", unavailableBody.RootElement.GetProperty("message").GetString());

        using var services = await client.GetAsync("/api/seq/services/status");
        Assert.Equal(HttpStatusCode.OK, services.StatusCode);
        using var servicesBody = JsonDocument.Parse(await services.Content.ReadAsStringAsync());
        var postgres = servicesBody.RootElement.EnumerateArray()
            .Single(item => item.GetProperty("name").GetString() == "PostgreSQL");
        Assert.Equal("postgres", postgres.GetProperty("container").GetString());
    }

    private sealed class NoSshClient : IRemoteSshClient
    {
        public Task TestConnectionAsync(RemoteServer server, CancellationToken cancellationToken = default) => throw new NotSupportedException();
        public Task<RemoteSshCommandResult> RunAsync(RemoteServer server, string command, CancellationToken cancellationToken = default) => throw new NotSupportedException();
        public Task<IRemoteSshShell> OpenShellAsync(RemoteServer server, CancellationToken cancellationToken = default) => throw new NotSupportedException();
    }

    private sealed class ThrowingHandler : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            throw new InvalidOperationException($"Unexpected HTTP call: {request.RequestUri}");
    }
}
