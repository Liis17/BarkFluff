using System.Net;
using System.Text;
using BarkFluff.Web.Infrastructure;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Xunit;

namespace BarkFluff.Web.Tests;

public sealed class GatewayModuleTests
{
    [Theory]
    [InlineData(false, false, 22, 12)]
    [InlineData(true, false, 1, 1)]
    [InlineData(false, true, 1, 1)]
    public void ModesPreserveRoutesAndClusters(bool shell, bool proxy, int routes, int clusters)
    {
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Web:Proxy:Target"] = "https://node.example"
        }).Build();
        Assert.Equal(routes, GatewayConfiguration.BuildRoutes(shell, proxy).Count);
        var configuredClusters = GatewayConfiguration.BuildClusters(configuration, shell, proxy);
        Assert.Equal(clusters, configuredClusters.Count);
        if (!shell && !proxy)
        {
            Assert.Equal(TimeSpan.FromHours(24), configuredClusters.Single(c => c.ClusterId == "messages").HttpRequest!.ActivityTimeout);
            Assert.Equal("http://navigator:7010", configuredClusters.Single(c => c.ClusterId == "navigator-health").Destinations!.Single().Value.Address);
        }
    }

    [Theory]
    [InlineData(null)]
    [InlineData("ftp://node.example")]
    public void ProxyRejectsMissingOrInvalidTarget(string? target)
    {
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Web:Proxy:Target"] = target
        }).Build();
        Assert.Throws<InvalidOperationException>(() => new ServiceCollection().AddWebGateway(configuration, false, true));
    }

    [Fact]
    public async Task NodeForwardsPingAndUploadUsingTheirOriginalPaths()
    {
        await using var upstream = NewApp(HttpProtocols.Http1AndHttp2);
        upstream.MapPost("/upload/{id}", async (HttpContext ctx, string id) =>
            Results.Text(id + ":" + await new StreamReader(ctx.Request.Body).ReadToEndAsync()));
        await upstream.StartAsync();
        // Ping clusters require HTTP/2, unlike the Files HTTP upload cluster.
        await using var health = NewApp(HttpProtocols.Http2);
        health.MapGet("/ping", () => Results.Text("pong"));
        await health.StartAsync();
        await using var gateway = NewGateway(false, false, new()
        {
            ["FilesService:HttpHost"] = Address(upstream),
            ["NavigatorService:HealthHost"] = Address(health)
        });
        await gateway.StartAsync();
        using var client = Client(gateway);
        Assert.Equal("pong", await client.GetStringAsync("/ping/navigator"));
        using var response = await client.PostAsync("/api/files/upload/token", new StringContent("payload"));
        Assert.Equal("token:payload", await response.Content.ReadAsStringAsync());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task GrpcWebConvertsFramesAndPreservesTrailers(bool text)
    {
        await using var upstream = NewApp(HttpProtocols.Http2);
        byte[] frame = [0, 0, 0, 0, 1, 42];
        upstream.MapPost("/barkfluff.users.UsersApi/Test", async (HttpContext ctx) =>
        {
            Assert.Equal("application/grpc", ctx.Request.ContentType);
            using var body = new MemoryStream();
            await ctx.Request.Body.CopyToAsync(body);
            Assert.Equal(frame, body.ToArray());
            ctx.Response.ContentType = "application/grpc";
            ctx.Response.DeclareTrailer("grpc-status");
            ctx.Response.DeclareTrailer("x-error-code");
            await ctx.Response.Body.WriteAsync(frame);
            ctx.Response.AppendTrailer("grpc-status", "7");
            ctx.Response.AppendTrailer("x-error-code", "denied");
        });
        await upstream.StartAsync();
        await using var gateway = NewGateway(false, false, new() { ["UsersService:Host"] = Address(upstream) });
        await gateway.StartAsync();
        using var client = Client(gateway);
        using var content = new ByteArrayContent(text ? Encoding.ASCII.GetBytes(Convert.ToBase64String(frame)) : frame);
        content.Headers.ContentType = new(text ? "application/grpc-web-text" : "application/grpc-web");
        using var response = await client.PostAsync("/barkfluff.users.UsersApi/Test", content);
        response.EnsureSuccessStatusCode();
        var bytes = await response.Content.ReadAsByteArrayAsync();
        // Each write is an independent base64 segment, including its padding.
        var decoded = text ? DecodeSegments(Encoding.ASCII.GetString(bytes)) : bytes;
        Assert.Equal(frame, decoded[..frame.Length]);
        Assert.Equal(0x80, decoded[frame.Length]);
        var trailers = Encoding.UTF8.GetString(decoded[(frame.Length + 5)..]);
        Assert.Contains("grpc-status: 7\r\n", trailers);
        Assert.Contains("x-error-code: denied\r\n", trailers);
        Assert.Equal("no", response.Headers.GetValues("X-Accel-Buffering").Single());
    }

    [Fact]
    public async Task GrpcWebRejectsOversizedRequests()
    {
        await using var gateway = NewGateway(true, false);
        await gateway.StartAsync();
        using var client = Client(gateway);
        using var content = new ByteArrayContent(new byte[4 * 1024 * 1024 + 1]);
        content.Headers.ContentType = new("application/grpc-web");
        using var response = await client.PostAsync("/barkfluff.navigator.NavigatorApi/Test", content);
        Assert.Equal(HttpStatusCode.RequestEntityTooLarge, response.StatusCode);
    }

    [Fact]
    public async Task ProxyPassesGrpcWebThroughAndPreservesUpstreamErrors()
    {
        await using var upstream = NewApp();
        upstream.MapPost("/api/test", async (HttpContext ctx) =>
        {
            Assert.Equal("application/grpc-web-text", ctx.Request.ContentType);
            ctx.Response.StatusCode = 503;
            await ctx.Response.WriteAsync(await new StreamReader(ctx.Request.Body).ReadToEndAsync());
        });
        await upstream.StartAsync();
        await using var gateway = NewGateway(false, true, new() { ["Web:Proxy:Target"] = Address(upstream) });
        await gateway.StartAsync();
        using var client = Client(gateway);
        using var content = new StringContent("unchanged");
        content.Headers.ContentType = new("application/grpc-web-text");
        using var response = await client.PostAsync("/api/test", content);
        Assert.Equal(HttpStatusCode.ServiceUnavailable, response.StatusCode);
        Assert.Equal("unchanged", await response.Content.ReadAsStringAsync());
        using var denied = await client.GetAsync("/media/forbidden.example/file");
        Assert.Equal(HttpStatusCode.Forbidden, denied.StatusCode);
    }

    [Fact]
    public async Task StaticFilesAndSpaFallbackKeepCachePoliciesAndApiErrors()
    {
        var root = Path.Combine(Path.GetTempPath(), "barkfluff-web-tests-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(Path.Combine(root, "js/app"));
        try
        {
            await File.WriteAllTextAsync(Path.Combine(root, "index.html"), "shell");
            await File.WriteAllTextAsync(Path.Combine(root, "messenger.html"), "messenger");
            await File.WriteAllTextAsync(Path.Combine(root, "js/app/app-test.js"), "bundle");
            await File.WriteAllTextAsync(Path.Combine(root, "js/app/app-manifest.json"), "{}");
            await using var gateway = NewGateway(true, false, webRoot: root);
            await gateway.StartAsync();
            using var client = Client(gateway);
            Assert.Equal("shell", await client.GetStringAsync("/unknown"));
            Assert.Equal("messenger", await client.GetStringAsync("/messenger"));
            using var bundle = await client.GetAsync("/js/app/app-test.js");
            Assert.Equal("bundle", await bundle.Content.ReadAsStringAsync());
            Assert.Contains("immutable", bundle.Headers.CacheControl!.ToString());
            using var manifest = await client.GetAsync("/js/app/app-manifest.json");
            Assert.True(manifest.Headers.CacheControl!.NoStore);
            using var page = await client.GetAsync("/messenger.html");
            Assert.True(page.Headers.CacheControl!.NoCache);
            using var config = await client.GetAsync("/node-config.js");
            Assert.Contains("\"navigatorProxy\":true", await config.Content.ReadAsStringAsync());
            Assert.True(config.Headers.CacheControl!.NoStore);
            foreach (var path in new[] { "/api/missing", "/health", "/ping", "/ping/users" })
            {
                using var result = await client.PostAsync(path, null);
                Assert.Equal(HttpStatusCode.NotFound, result.StatusCode);
            }
        }
        finally { Directory.Delete(root, true); }
    }

    private static WebApplication NewApp(HttpProtocols protocol = HttpProtocols.Http1, string? webRoot = null)
    {
        var builder = WebApplication.CreateBuilder(new WebApplicationOptions { WebRootPath = webRoot });
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(o => o.Listen(IPAddress.Loopback, 0, l => l.Protocols = protocol));
        return builder.Build();
    }

    private static WebApplication NewGateway(bool shell, bool proxy, Dictionary<string, string?>? settings = null, string? webRoot = null)
    {
        var builder = WebApplication.CreateBuilder(new WebApplicationOptions { WebRootPath = webRoot });
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(o => o.Listen(IPAddress.Loopback, 0));
        builder.Configuration.AddInMemoryCollection(settings ?? new());
        builder.Services.AddWebGateway(builder.Configuration, shell, proxy);
        builder.Services.AddMediaRelay(proxy);
        var app = builder.Build();
        app.UseGrpcWebGateway(proxy);
        app.UseWebClientStaticFiles();
        app.MapWebClientEndpoints(shell, proxy);
        app.MapMediaRelay(proxy, null);
        app.MapReverseProxy();
        app.MapWebClientFallback();
        return app;
    }

    private static string Address(WebApplication app) => app.Services.GetRequiredService<IServer>()
        .Features.Get<IServerAddressesFeature>()!.Addresses.Single();
    private static HttpClient Client(WebApplication app) => new(new HttpClientHandler { AllowAutoRedirect = false })
    { BaseAddress = new Uri(Address(app)), Timeout = TimeSpan.FromSeconds(15) };

    private static byte[] DecodeSegments(string encoded)
    {
        using var result = new MemoryStream();
        for (var start = 0; start < encoded.Length;)
        {
            var padding = encoded.IndexOf('=', start);
            var end = padding < 0 ? encoded.Length : padding + 1;
            while (end < encoded.Length && encoded[end] == '=') end++;
            result.Write(Convert.FromBase64String(encoded[start..end]));
            start = end;
        }
        return result.ToArray();
    }
}
