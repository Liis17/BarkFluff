using System.Net;
using System.Security.Cryptography;
using System.Text;

using BarkFluff.Calls.BackgroundServices;
using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Features.CallLifecycle;
using BarkFluff.Calls.Host;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Services;
using BarkFluff.Calls.Settings;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;

using Grpc.Core;

using Livekit.Server.Sdk.Dotnet;

using MassTransit;

using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Calls.Tests;

public class CallSystemPathsTests
{
    private const string ApiKey = "test-key";
    private const string ApiSecret = "0123456789abcdef0123456789abcdef";

    [Fact]
    public async Task SignedRoomFinishedTwice_EndsCallAndPostsSystemMessageOnce()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var messages = CreateMessagesClient();
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseTestServer();
        ConfigureServices(builder.Services, connection, messages.Object);
        builder.Services.AddSingleton(new WebhookReceiver(ApiKey, ApiSecret));
        await using var app = builder.Build();
        app.MapLiveKitWebhook();
        await app.StartAsync();
        var callId = await SeedCallAsync(app.Services, CallStatus.Active);
        using var client = app.GetTestClient();
        const string body = "{\"event\":\"room_finished\",\"room\":{\"name\":\"call:test\"}}";
        var signature = new AccessToken(ApiKey, ApiSecret)
            .WithSha256(Convert.ToBase64String(SHA256.HashData(Encoding.UTF8.GetBytes(body))))
            .ToJwt();

        for (var i = 0; i < 2; i++)
        {
            using var request = new HttpRequestMessage(HttpMethod.Post, "/livekit/webhook");
            request.Headers.TryAddWithoutValidation("Authorization", signature);
            request.Content = new StringContent(body, Encoding.UTF8, "application/webhook+json");
            using var response = await client.SendAsync(request);
            response.StatusCode.Should().Be(HttpStatusCode.OK);
        }

        using var scope = app.Services.CreateScope();
        var persisted = await scope.ServiceProvider.GetRequiredService<CallsContext>().CallSessions.SingleAsync();
        persisted.Id.Should().Be(callId);
        persisted.Status.Should().Be(CallStatus.Ended);
        persisted.EndReason.Should().Be(CallEndReasonKind.Hangup);
        VerifyOneSystemMessage(messages);
        await app.StopAsync();
    }

    [Fact]
    public async Task SweeperThenRepeatedTimeout_ClaimsRingingCallOnlyOnce()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var messagePosted = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var messages = CreateMessagesClient(() => messagePosted.TrySetResult(true));
        var services = new ServiceCollection();
        ConfigureServices(services, connection, messages.Object);
        await using var provider = services.BuildServiceProvider(new ServiceProviderOptions
        {
            ValidateScopes = true, ValidateOnBuild = true,
        });
        var callId = await SeedCallAsync(provider, CallStatus.Ringing);
        using var sweeper = new CallRingTimeoutSweeper(provider.GetRequiredService<IServiceScopeFactory>(),
            NullLogger<CallRingTimeoutSweeper>.Instance);

        await sweeper.StartAsync(CancellationToken.None);
        try
        {
            await messagePosted.Task.WaitAsync(TimeSpan.FromSeconds(15));
        }
        finally
        {
            await sweeper.StopAsync(CancellationToken.None);
        }
        using (var scope = provider.CreateScope())
        {
            await scope.ServiceProvider.GetRequiredService<CallTerminationHandler>().TimeoutAsync(callId);
        }

        using var verificationScope = provider.CreateScope();
        var persisted = await verificationScope.ServiceProvider.GetRequiredService<CallsContext>().CallSessions.SingleAsync();
        persisted.Status.Should().Be(CallStatus.Ended);
        persisted.EndReason.Should().Be(CallEndReasonKind.Missed);
        persisted.EndedAt.Should().NotBeNull();
        VerifyOneSystemMessage(messages);
    }

    private static void ConfigureServices(IServiceCollection services, SqliteConnection connection,
        MessagesServerApi.MessagesServerApiClient messages)
    {
        services.AddLogging();
        services.AddDbContext<CallsContext>(options => options.UseSqlite(connection));
        services.AddCallLifecycle();
        services.AddSingleton(messages);
        services.AddSingleton(Mock.Of<UsersServerApi.UsersServerApiClient>());
        services.AddSingleton(TestHelper.CreateUserContext(1));
        services.AddSingleton<MetricsCollector>();
        services.AddSingleton<CallQualityStore>();
        services.AddSingleton<CallEventSubscriptionsManager>();
        services.AddScoped<ICallEventDispatcher, LocalCallEventDispatcher>();
        services.AddSingleton(Mock.Of<IPublishEndpoint>());
        services.AddSingleton(new LiveKitTokenService(new LiveKitSettings
        {
            ApiKey = ApiKey, ApiSecret = ApiSecret,
        }));
    }

    private static async Task<Guid> SeedCallAsync(IServiceProvider services, CallStatus status)
    {
        using var scope = services.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<CallsContext>();
        await db.Database.EnsureCreatedAsync();
        var call = TestHelper.AddDirectCall(db, 1, 2, status);
        call.StartedAt = DateTime.UtcNow.AddMinutes(-1);
        await db.SaveChangesAsync();
        return call.Id;
    }

    private static Mock<MessagesServerApi.MessagesServerApiClient> CreateMessagesClient(Action? onMessage = null)
    {
        var messages = new Mock<MessagesServerApi.MessagesServerApiClient>();
        messages.Setup(c => c.PostCallSystemMessageAsync(
                It.IsAny<PostCallSystemMessageRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(() =>
            {
                onMessage?.Invoke();
                return new AsyncUnaryCall<PostCallSystemMessageResponse>(
                    Task.FromResult(new PostCallSystemMessageResponse()), Task.FromResult(new Metadata()),
                    () => Status.DefaultSuccess, () => new Metadata(), () => { });
            });
        return messages;
    }

    private static void VerifyOneSystemMessage(Mock<MessagesServerApi.MessagesServerApiClient> messages)
        => messages.Verify(c => c.PostCallSystemMessageAsync(
            It.IsAny<PostCallSystemMessageRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Once);
}
