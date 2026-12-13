using System.Net;

using Barkfluff.AdminPanel.Services;

using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.Logging.Abstractions;

using Xunit;

namespace BarkFluff.AdminPanel.Tests.Services;

public sealed class CandidateReadinessProbeTests
{
    [Fact]
    public async Task Probe_calls_the_port_overridden_in_configuration()
    {
        var handler = new RecordingHandler();
        var configuration = new ConfigurationBuilder()
            .AddInMemoryCollection(new Dictionary<string, string?> { ["MessagesService:Host"] = "http://messages:7107" })
            .Build();
        var probe = new CandidateReadinessProbe(new StubHttpClientFactory(handler), configuration, NullLogger<CandidateReadinessProbe>.Instance);

        var observation = await probe.ProbeAsync("messages", "172.20.0.5", CancellationToken.None);

        Assert.Equal("http://172.20.0.5:7107/health/ready", handler.RequestedUri);
        Assert.Equal("healthy", observation?.Status);
    }

    [Fact]
    public async Task Probe_without_override_calls_the_default_port()
    {
        var handler = new RecordingHandler();
        var probe = new CandidateReadinessProbe(
            new StubHttpClientFactory(handler),
            new ConfigurationBuilder().Build(),
            NullLogger<CandidateReadinessProbe>.Instance);

        await probe.ProbeAsync("messages", "172.20.0.5", CancellationToken.None);

        Assert.Equal("http://172.20.0.5:7007/health/ready", handler.RequestedUri);
    }

    private sealed class StubHttpClientFactory(HttpMessageHandler handler) : IHttpClientFactory
    {
        public HttpClient CreateClient(string name) => new(handler, disposeHandler: false);
    }

    private sealed class RecordingHandler : HttpMessageHandler
    {
        public string? RequestedUri { get; private set; }

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            RequestedUri = request.RequestUri?.ToString();
            var response = new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent("""{"status":"healthy","checkedAtUtc":"2026-12-04T10:00:05Z"}""")
            };
            return Task.FromResult(response);
        }
    }
}
