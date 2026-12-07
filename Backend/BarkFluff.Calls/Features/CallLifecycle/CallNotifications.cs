using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Calls;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Queue.Messages;

using MassTransit;

namespace BarkFluff.Calls.Features.CallLifecycle;

public sealed class CallNotifications
{
    private readonly ICallEventDispatcher _dispatcher;
    private readonly CallQualityStore _quality;
    private readonly MessagesServerApi.MessagesServerApiClient _messagesClient;
    private readonly IPublishEndpoint _publish;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<CallNotifications> _logger;
    private readonly CallAccess _access;

    public CallNotifications(
        ICallEventDispatcher dispatcher,
        CallQualityStore quality,
        MessagesServerApi.MessagesServerApiClient messagesClient,
        IPublishEndpoint publish,
        MetricsCollector metrics,
        ILogger<CallNotifications> logger,
        CallAccess access)
    {
        _dispatcher = dispatcher;
        _quality = quality;
        _messagesClient = messagesClient;
        _publish = publish;
        _metrics = metrics;
        _logger = logger;
        _access = access;
    }

    public async Task<IReadOnlyList<long>> GetRingRecipientsAsync(CallSession session, CancellationToken ct)
    {
        if (session.IsGroup)
        {
            var members = await _access.GetGroupMembersAsync(session.ChatId!.Value, ct);
            return members.Where(id => id != session.CallerUserId).ToList();
        }

        return new[] { session.CalleeUserId!.Value };
    }

    public async Task PublishDismissAsync(CallSession session, IReadOnlyList<long> recipients, string reason, CancellationToken ct)
    {
        if (recipients.Count == 0)
        {
            return;
        }

        await _publish.Publish(new CallDismissPushEvent
        {
            CallId = session.Id,
            RecipientUserIds = recipients.ToList(),
            Reason = reason,
        }, ct);
    }

    public async Task NotifyEndedAsync(CallSession session, CancellationToken ct)
    {
        _quality.Remove(session.Id);

        var evt = new CallEvent
        {
            Ended = new CallEndedEvent
            {
                CallId = session.Id.ToString(),
                Reason = session.EndReason.ToProto(),
                DurationSeconds = session.DurationSeconds,
            }
        };

        await _dispatcher.SendToUsersAsync(await _access.GetParticipantsAsync(session), evt);
    }

    public async Task PostCallSystemMessageAsync(CallSession session, CancellationToken ct)
    {
        var result = session.EndReason switch
        {
            CallEndReasonKind.Rejected => CallSystemResult.Rejected,
            CallEndReasonKind.Missed => CallSystemResult.Missed,
            _ => session.DurationSeconds > 0
                ? CallSystemResult.Ended
                : CallSystemResult.Missed,
        };

        var request = new PostCallSystemMessageRequest
        {
            SenderUserId = session.CallerUserId,
            Result = result,
            DurationSeconds = session.DurationSeconds,
        };

        if (session.IsGroup)
        {
            request.ChatId = session.ChatId!.Value.ToString();
        }
        else
        {
            request.Person = new PersonCallTarget
            {
                CallerUserId = session.CallerUserId,
                CalleeUserId = session.CalleeUserId!.Value,
            };
        }

        try
        {
            await _messagesClient.PostCallSystemMessageAsync(request, cancellationToken: ct);
        }
        catch (Exception ex)
        {
            _metrics.Increment("call_system_message_errors");
            _logger.LogWarning(ex, "Не удалось записать системное сообщение о звонке {CallId}", session.Id);
        }
    }
}
