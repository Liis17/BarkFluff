using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Calls;

using Grpc.Core;

namespace BarkFluff.Calls.Features.CallLifecycle;

public sealed class CallParticipationHandler
{
    private readonly CallsContext _db;
    private readonly LiveKitTokenService _tokens;
    private readonly ICallEventDispatcher _dispatcher;
    private readonly CallQualityStore _quality;
    private readonly UserContext _userContext;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<CallParticipationHandler> _logger;
    private readonly CallAccess _access;
    private readonly CallNotifications _notifications;

    public CallParticipationHandler(
        CallsContext db,
        LiveKitTokenService tokens,
        ICallEventDispatcher dispatcher,
        CallQualityStore quality,
        UserContext userContext,
        MetricsCollector metrics,
        ILogger<CallParticipationHandler> logger,
        CallAccess access,
        CallNotifications notifications)
    {
        _db = db;
        _tokens = tokens;
        _dispatcher = dispatcher;
        _quality = quality;
        _userContext = userContext;
        _metrics = metrics;
        _logger = logger;
        _access = access;
        _notifications = notifications;
    }

    public async Task<AcceptCallResponse> AcceptAsync(string callId, CancellationToken ct)
    {
        var userId = _userContext.UserId;
        var deviceId = _access.RequireDeviceId();
        var session = await _access.LoadAsync(callId, ct);

        if (session.Status == CallStatus.Ended)
        {
            throw new RpcException(new Status(StatusCode.FailedPrecondition, "Звонок уже завершён"));
        }

        await _access.EnsureCanAnswerAsync(session, userId, ct);
        await _access.EnsureDirectPeerActiveAsync(session, userId, ct);

        if (session.Status == CallStatus.Ringing)
        {
            session.Status = CallStatus.Active;
            session.AnsweredAt = DateTime.UtcNow;
            await _db.SaveChangesAsync(ct);
            _metrics.Increment("calls_answered");
        }

        var accepted = new CallEvent { Accepted = new CallAcceptedEvent { CallId = session.Id.ToString(), AcceptedByUserId = userId } };

        // Уведомляем инициатора и гасим ринг на остальных устройствах ответившего.
        await _dispatcher.SendToUserAsync(session.CallerUserId, accepted);
        await _dispatcher.SendToUserExceptDeviceAsync(userId, deviceId, accepted);

        // Гасим push-нотификацию входящего звонка на всех устройствах получателей.
        await _notifications.PublishDismissAsync(session, await _notifications.GetRingRecipientsAsync(session, ct), "accepted", ct);

        _logger.LogInformation("Звонок {CallId} принят пользователем {UserId}", session.Id, userId);

        return new AcceptCallResponse
        {
            LivekitUrl = _tokens.Url,
            AccessToken = _tokens.CreateRoomToken(session.RoomName, userId.ToString(), displayName: null),
            AudioQuality = _quality.GetAudio(session.Id).ToProto(),
        };
    }

    public async Task<JoinCallResponse> JoinAsync(string callId, CancellationToken ct)
    {
        var userId = _userContext.UserId;
        var deviceId = _access.RequireDeviceId();
        var session = await _access.LoadAsync(callId, ct);

        if (session.Status != CallStatus.Active)
        {
            throw new RpcException(new Status(StatusCode.FailedPrecondition, "Звонок не идёт"));
        }

        await _access.EnsureParticipantAsync(session, userId, ct);
        await _access.EnsureDirectPeerActiveAsync(session, userId, ct);

        // Гасим ринг на остальных устройствах присоединившегося.
        var accepted = new CallEvent { Accepted = new CallAcceptedEvent { CallId = session.Id.ToString(), AcceptedByUserId = userId } };
        await _dispatcher.SendToUserExceptDeviceAsync(userId, deviceId, accepted);

        _metrics.Increment("calls_joined");
        _logger.LogInformation("Пользователь {UserId} присоединился к звонку {CallId}", userId, session.Id);

        return new JoinCallResponse
        {
            LivekitUrl = _tokens.Url,
            AccessToken = _tokens.CreateRoomToken(session.RoomName, userId.ToString(), displayName: null),
            AudioQuality = _quality.GetAudio(session.Id).ToProto(),
        };
    }

    public async Task<SetCallAudioQualityResponse> SetAudioQualityAsync(SetCallAudioQualityRequest request, CancellationToken ct)
    {
        var userId = _userContext.UserId;
        var session = await _access.LoadAsync(request.CallId, ct);

        if (session.Status != CallStatus.Active)
        {
            throw new RpcException(new Status(StatusCode.FailedPrecondition, "Звонок не идёт"));
        }

        await _access.EnsureParticipantAsync(session, userId, ct);

        var quality = request.Quality.ToDomain();
        _quality.SetAudio(session.Id, quality);

        var evt = new CallEvent
        {
            AudioQuality = new CallAudioQualityChangedEvent
            {
                CallId = session.Id.ToString(),
                Quality = quality.ToProto(),
                ChangedByUserId = userId,
            }
        };

        // Рассылаем всем участникам, включая инициатора смены — единый источник истины.
        await _dispatcher.SendToUsersAsync(await _access.GetParticipantsAsync(session), evt);

        _logger.LogInformation("Качество голоса звонка {CallId} → {Quality} (сменил {UserId})",
            session.Id, quality, userId);

        return new SetCallAudioQualityResponse();
    }
}
