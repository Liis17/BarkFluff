using System.Security.Claims;

using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Features.CallLifecycle;
using BarkFluff.Calls.Host;
using BarkFluff.Calls.Services;
using BarkFluff.Calls.Settings;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Calls;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Identity;

using Grpc.Core;

using MassTransit;

using Microsoft.AspNetCore.Http;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Calls.Tests;

/// <summary>
/// Общие фабрики для тестов Calls: in-memory CDR, UserContext из claims, готовый
/// <see cref="CallsApiService"/> с реальными store/subscriptions и замоканной периферией.
/// </summary>
public static class TestHelper
{
    public const string LiveKitPublicUrl = "wss://livekit.test.example";

    public static CallsContext CreateContext()
    {
        var options = new DbContextOptionsBuilder<CallsContext>()
            .UseInMemoryDatabase(Guid.NewGuid().ToString())
            .Options;
        return new CallsContext(options);
    }

    public static UserContext CreateUserContext(long userId, string? deviceId = null)
    {
        var claims = new List<Claim>
        {
            new(IdentityClaims.UserId, userId.ToString()),
            new(IdentityClaims.TokenType, TokenType.User.ToString()),
        };
        if (deviceId != null)
        {
            claims.Add(new Claim(IdentityClaims.DeviceId, deviceId));
        }

        var principal = new ClaimsPrincipal(new ClaimsIdentity(claims, "TestAuthType"));
        var httpContext = new DefaultHttpContext { User = principal };

        var accessor = new Mock<IHttpContextAccessor>();
        accessor.SetupGet(a => a.HttpContext).Returns(httpContext);

        return new UserContext(accessor.Object);
    }

    public static CallsApiService CreateService(
        CallsContext db,
        long actingUserId,
        CallEventSubscriptionsManager subscriptions,
        CallQualityStore quality,
        string? deviceId = null,
        MessagesServerApi.MessagesServerApiClient? messagesClient = null,
        UsersServerApi.UsersServerApiClient? usersClient = null)
    {
        var settings = new LiveKitSettings
        {
            Url = "ws://test:7880",
            PublicUrl = LiveKitPublicUrl,
            ApiKey = "devkey",
            ApiSecret = "0123456789abcdef0123456789abcdef", // ≥32 байта — требование подписи токена
        };

        if (usersClient is null)
        {
            var usersMock = new Mock<UsersServerApi.UsersServerApiClient>();
            usersMock.Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, null, It.IsAny<CancellationToken>()))
                .Returns((GetByIdRequest request, Metadata? _, DateTime? _, CancellationToken _) =>
                    new AsyncUnaryCall<GetByIdResponse>(
                        Task.FromResult(new GetByIdResponse { User = new User { Id = request.UserId, AccountStatus = AccountStatus.Active } }),
                        Task.FromResult(new Metadata()),
                        () => Status.DefaultSuccess,
                        () => new Metadata(),
                        () => { }));
            usersClient = usersMock.Object;
        }

        var tokens = new LiveKitTokenService(settings);
        var dispatcher = new LocalCallEventDispatcher(subscriptions);
        var messages = messagesClient ?? Mock.Of<MessagesServerApi.MessagesServerApiClient>();
        var publish = Mock.Of<IPublishEndpoint>();
        var userContext = CreateUserContext(actingUserId, deviceId);
        var metrics = new MetricsCollector();
        var access = new CallAccess(db, messages, usersClient, userContext);
        var notifications = new CallNotifications(dispatcher, quality, messages, publish, metrics,
            NullLogger<CallNotifications>.Instance, access);

        return new CallsApiService(
            new InitiateCallHandler(db, tokens, dispatcher, quality, publish, userContext, metrics,
                NullLogger<InitiateCallHandler>.Instance, access, notifications),
            new CallParticipationHandler(db, tokens, dispatcher, quality, userContext, metrics,
                NullLogger<CallParticipationHandler>.Instance, access, notifications),
            new CallTerminationHandler(db, dispatcher, userContext, metrics,
                NullLogger<CallTerminationHandler>.Instance, access, notifications),
            new CallQueriesHandler(db, messages, userContext),
            subscriptions, userContext, metrics);
    }

    public static ServerCallContext CreateCallContext() => Mock.Of<ServerCallContext>();

    public static CallSession AddDirectCall(CallsContext db, long caller, long callee, CallStatus status)
    {
        var session = new CallSession
        {
            Id = Guid.NewGuid(),
            CallerUserId = caller,
            CalleeUserId = callee,
            RoomName = "call:test",
            Media = CallMediaKind.Audio,
            Status = status,
            EndReason = CallEndReasonKind.None,
            StartedAt = DateTime.UtcNow,
            AnsweredAt = status == CallStatus.Active ? DateTime.UtcNow : null,
        };
        db.CallSessions.Add(session);
        db.SaveChanges();
        return session;
    }
}

/// <summary>
/// Тестовый диспетчер: доставляет события напрямую в локальный менеджер (без RabbitMQ),
/// чтобы тесты проверяли сценарии звонков (кому какое событие), а не транспорт.
/// </summary>
public sealed class LocalCallEventDispatcher(CallEventSubscriptionsManager subscriptions) : ICallEventDispatcher
{
    public Task SendToUserAsync(long userId, CallEvent evt)
        => subscriptions.SendToUserAsync(userId, evt);

    public Task SendToUserExceptDeviceAsync(long userId, Guid exceptDeviceId, CallEvent evt)
        => subscriptions.SendToUserExceptDeviceAsync(userId, exceptDeviceId, evt);

    public Task SendToUsersAsync(IEnumerable<long> userIds, CallEvent evt)
        => subscriptions.SendToUsersAsync(userIds, evt);
}

/// <summary>Фейковый device-поток: вместо отправки по сети складывает события в список.</summary>
public sealed class CapturingStreamWriter : IServerStreamWriter<CallEvent>
{
    public List<CallEvent> Events { get; } = new();

    public WriteOptions? WriteOptions { get; set; }

    public Task WriteAsync(CallEvent message)
    {
        Events.Add(message);
        return Task.CompletedTask;
    }
}
