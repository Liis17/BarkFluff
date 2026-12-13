using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Calls;

using Grpc.Core;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Calls.Features.CallLifecycle;

public sealed class CallTerminationHandler
{
    private readonly CallsContext _db;
    private readonly ICallEventDispatcher _dispatcher;
    private readonly UserContext _userContext;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<CallTerminationHandler> _logger;
    private readonly CallAccess _access;
    private readonly CallNotifications _notifications;

    public CallTerminationHandler(
        CallsContext db,
        ICallEventDispatcher dispatcher,
        UserContext userContext,
        MetricsCollector metrics,
        ILogger<CallTerminationHandler> logger,
        CallAccess access,
        CallNotifications notifications)
    {
        _db = db;
        _dispatcher = dispatcher;
        _userContext = userContext;
        _metrics = metrics;
        _logger = logger;
        _access = access;
        _notifications = notifications;
    }

    public async Task<RejectCallResponse> RejectAsync(string callId, CancellationToken ct)
    {
        var userId = _userContext.UserId;
        var session = await _access.LoadAsync(callId, ct);

        var rejected = new CallEvent { Rejected = new CallRejectedEvent { CallId = session.Id.ToString(), RejectedByUserId = userId } };

        if (session.IsGroup)
        {
            await _access.EnsureParticipantAsync(session, userId, ct);
            // В группе один отказ не завершает звонок — лишь гасим ринг на устройствах отказавшегося.
            await _dispatcher.SendToUserAsync(userId, rejected);
        }
        else
        {
            if (userId != session.CalleeUserId)
            {
                throw new RpcException(new Status(StatusCode.PermissionDenied, "Нет доступа к звонку"));
            }

            if (session.Status != CallStatus.Ended)
            {
                Finalize(session, CallEndReasonKind.Rejected, userId);
                await _db.SaveChangesAsync(ct);
                await _notifications.PostCallSystemMessageAsync(session, ct);
            }

            // Инициатору — «отклонён»; всем устройствам получателя — гасим ринг.
            await _dispatcher.SendToUserAsync(session.CallerUserId, rejected);
            await _dispatcher.SendToUserAsync(userId, rejected);
            _metrics.Increment("calls_rejected");
        }

        // Гасим push-нотификацию на устройствах отклонившего получателя.
        await _notifications.PublishDismissAsync(session, new[] { userId }, "rejected", ct);

        _logger.LogInformation("Звонок {CallId} отклонён пользователем {UserId}", session.Id, userId);
        return new RejectCallResponse();
    }

    public async Task<EndCallResponse> EndAsync(string callId, CancellationToken ct)
    {
        var userId = _userContext.UserId;
        var session = await _access.LoadAsync(callId, ct);

        await _access.EnsureParticipantAsync(session, userId, ct);

        if (session.Status != CallStatus.Ended)
        {
            var reason = session.AnsweredAt.HasValue ? CallEndReasonKind.Hangup : CallEndReasonKind.Missed;
            Finalize(session, reason, userId);
            await _db.SaveChangesAsync(ct);
            await _notifications.NotifyEndedAsync(session, ct);
            await _notifications.PublishDismissAsync(session, await _notifications.GetRingRecipientsAsync(session, ct), "ended", ct);
            await _notifications.PostCallSystemMessageAsync(session, ct);
            _metrics.Increment("calls_ended");
        }

        _logger.LogInformation("Звонок {CallId} завершён пользователем {UserId}", session.Id, userId);
        return new EndCallResponse();
    }

    public async Task TimeoutAsync(Guid callId, CancellationToken ct = default)
    {
        // Атомарный захват: ровно один инстанс переведёт Ringing→Ended (условие Status=Ringing в UPDATE).
        // Остальные (или повторные проходы) получат 0 строк и выйдут — доставка событий и системного
        // сообщения происходит ровно один раз даже при параллельных sweeper'ах нескольких инстансов.
        var claimed = await _db.CallSessions
            .Where(c => c.Id == callId && c.Status == CallStatus.Ringing)
            .ExecuteUpdateAsync(s => s
                .SetProperty(c => c.Status, CallStatus.Ended)
                .SetProperty(c => c.EndReason, CallEndReasonKind.Missed)
                .SetProperty(c => c.EndedAt, DateTime.UtcNow), ct);

        if (claimed == 0)
        {
            return; // уже не Ringing (принят/завершён) или обработан другим инстансом
        }

        var session = await _db.CallSessions.AsNoTracking().FirstAsync(c => c.Id == callId, ct);
        await _notifications.NotifyEndedAsync(session, ct);
        await _notifications.PublishDismissAsync(session, await _notifications.GetRingRecipientsAsync(session, ct), "timeout", ct);
        await _notifications.PostCallSystemMessageAsync(session, ct);
        _metrics.Increment("calls_missed");
        _logger.LogInformation("Звонок {CallId} помечен пропущенным (таймаут)", callId);
    }

    public async Task HandleRoomFinishedAsync(string roomName)
    {
        var session = await _db.CallSessions.FirstOrDefaultAsync(c => c.RoomName == roomName);
        if (session is null || session.Status == CallStatus.Ended)
        {
            return;
        }

        var reason = session.AnsweredAt.HasValue ? CallEndReasonKind.Hangup : CallEndReasonKind.Missed;
        Finalize(session, reason, endedByUserId: null);
        await _db.SaveChangesAsync();
        await _notifications.NotifyEndedAsync(session, CancellationToken.None);
        await _notifications.PublishDismissAsync(session, await _notifications.GetRingRecipientsAsync(session, CancellationToken.None), "ended", CancellationToken.None);
        await _notifications.PostCallSystemMessageAsync(session, CancellationToken.None);
        _metrics.Increment("calls_room_finished");
        _logger.LogInformation("Звонок {CallId} завершён по room_finished", session.Id);
    }

    public async Task HandleParticipantAsync(string roomName, string identity, bool joined)
    {
        var session = await _db.CallSessions.FirstOrDefaultAsync(c => c.RoomName == roomName);
        if (session is null || !long.TryParse(identity, out var userId))
        {
            return;
        }

        var evt = new CallEvent
        {
            Member = new ParticipantEvent
            {
                CallId = session.Id.ToString(),
                UserId = userId,
                Action = joined ? ParticipantAction.ParticipantJoined : ParticipantAction.ParticipantLeft,
            }
        };

        var recipients = (await _access.GetParticipantsAsync(session)).Where(id => id != userId);
        await _dispatcher.SendToUsersAsync(recipients, evt);
    }

    private static void Finalize(CallSession session, CallEndReasonKind reason, long? endedByUserId)
    {
        session.Status = CallStatus.Ended;
        session.EndReason = reason;
        session.EndedAt = DateTime.UtcNow;
        session.EndedByUserId = endedByUserId;
    }
}
