using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Calls;
using BarkFluff.Shared.Queue.Messages;

using Google.Protobuf.WellKnownTypes;

using Grpc.Core;

using MassTransit;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Calls.Features.CallLifecycle;

public sealed class InitiateCallHandler
{
    private static readonly TimeSpan GroupCallRestartDelay = TimeSpan.FromSeconds(10);

    private readonly CallsContext _db;
    private readonly LiveKitTokenService _tokens;
    private readonly ICallEventDispatcher _dispatcher;
    private readonly CallQualityStore _quality;
    private readonly IPublishEndpoint _publish;
    private readonly UserContext _userContext;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<InitiateCallHandler> _logger;
    private readonly CallAccess _access;
    private readonly CallNotifications _notifications;

    public InitiateCallHandler(
        CallsContext db,
        LiveKitTokenService tokens,
        ICallEventDispatcher dispatcher,
        CallQualityStore quality,
        IPublishEndpoint publish,
        UserContext userContext,
        MetricsCollector metrics,
        ILogger<InitiateCallHandler> logger,
        CallAccess access,
        CallNotifications notifications)
    {
        _db = db;
        _tokens = tokens;
        _dispatcher = dispatcher;
        _quality = quality;
        _publish = publish;
        _userContext = userContext;
        _metrics = metrics;
        _logger = logger;
        _access = access;
        _notifications = notifications;
    }

    public async Task<InitiateCallResponse> InitiateAsync(InitiateCallRequest request, CancellationToken ct)
    {
        var callerId = _userContext.UserId;
        var media = request.MediaType.ToDomain();

        var session = new CallSession
        {
            Id = Guid.NewGuid(),
            CallerUserId = callerId,
            Media = media,
            Status = CallStatus.Ringing,
            EndReason = CallEndReasonKind.None,
            StartedAt = DateTime.UtcNow,
        };

        switch (request.TargetCase)
        {
            case InitiateCallRequest.TargetOneofCase.CalleeUserId:
                if (request.CalleeUserId == callerId)
                {
                    throw new RpcException(new Status(StatusCode.InvalidArgument, "Нельзя позвонить самому себе"));
                }

                await _access.EnsureUserActiveAsync(request.CalleeUserId, ct);
                session.CalleeUserId = request.CalleeUserId;
                break;

            case InitiateCallRequest.TargetOneofCase.ChatId:
                var chatId = CallAccess.ParseGuid(request.ChatId, "chat_id");
                await _access.EnsureChatMemberAsync(callerId, chatId, ct);
                await EnsureGroupCallCanBeInitiatedAsync(chatId, ct);
                session.ChatId = chatId;
                break;

            default:
                throw new RpcException(new Status(StatusCode.InvalidArgument, "Не указан получатель звонка"));
        }

        session.RoomName = $"call:{session.Id}";

        _db.CallSessions.Add(session);
        try
        {
            await _db.SaveChangesAsync(ct);
        }
        catch (DbUpdateException ex) when (session.IsGroup && IsActiveGroupCallConstraintViolation(ex))
        {
            throw new RpcException(new Status(StatusCode.FailedPrecondition, "В этом чате уже идёт звонок"));
        }

        // Таймаут ринга обрабатывает durable-sweeper (CallRingTimeoutSweeper) — переживает перезапуск инстанса.

        var incoming = new CallEvent
        {
            Incoming = new IncomingCallEvent
            {
                CallId = session.Id.ToString(),
                CallerUserId = callerId,
                ChatId = session.ChatId?.ToString() ?? string.Empty,
                MediaType = media.ToProto(),
                StartedAt = Timestamp.FromDateTime(session.StartedAt),
            }
        };

        var recipients = await _notifications.GetRingRecipientsAsync(session, ct);
        await _dispatcher.SendToUsersAsync(recipients, incoming);

        // Push для background/killed app: ринг по in-process стриму доходит только до foreground-устройств.
        if (recipients.Count > 0)
        {
            await _publish.Publish(new IncomingCallPushEvent
            {
                CallId = session.Id,
                CallerUserId = callerId,
                RecipientUserIds = recipients.ToList(),
                ChatId = session.ChatId,
                MediaType = (int)media.ToProto(),
                StartedAt = session.StartedAt,
            }, ct);
        }

        _metrics.Increment("calls_initiated");
        _metrics.Increment(session.IsGroup ? "calls_initiated_group" : "calls_initiated_direct");
        _logger.LogInformation("Звонок {CallId} инициирован пользователем {UserId} ({Kind})",
            session.Id, callerId, session.IsGroup ? "group" : "direct");

        return new InitiateCallResponse
        {
            CallId = session.Id.ToString(),
            LivekitUrl = _tokens.Url,
            AccessToken = _tokens.CreateRoomToken(session.RoomName, callerId.ToString(), displayName: null),
            AudioQuality = _quality.GetAudio(session.Id).ToProto(),
        };
    }

    private async Task EnsureGroupCallCanBeInitiatedAsync(Guid chatId, CancellationToken ct)
    {
        var now = DateTime.UtcNow;
        var calls = _db.CallSessions.AsNoTracking().Where(c => c.ChatId == chatId);

        if (await calls.AnyAsync(c => c.Status == CallStatus.Ringing || c.Status == CallStatus.Active, ct))
        {
            throw new RpcException(new Status(StatusCode.FailedPrecondition, "В этом чате уже идёт звонок"));
        }

        if (await calls.AnyAsync(c => c.StartedAt > now - GroupCallRestartDelay, ct))
        {
            throw new RpcException(new Status(StatusCode.ResourceExhausted, "Новый звонок в этом чате можно начать через 10 секунд после предыдущего"));
        }
    }

    private static bool IsActiveGroupCallConstraintViolation(DbUpdateException ex)
        => ex.InnerException is Npgsql.PostgresException
        {
            SqlState: "23505",
            ConstraintName: "IX_CallSessions_OneActiveGroupCall",
        };
}
