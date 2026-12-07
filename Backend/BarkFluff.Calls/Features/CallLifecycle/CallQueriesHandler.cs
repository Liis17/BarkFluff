using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Services;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Calls;
using BarkFluff.Proto.Messages;

using Google.Protobuf.WellKnownTypes;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Calls.Features.CallLifecycle;

public sealed class CallQueriesHandler
{
    private const int MaxActiveCallsChatIds = 100;

    private readonly CallsContext _db;
    private readonly MessagesServerApi.MessagesServerApiClient _messagesClient;
    private readonly UserContext _userContext;

    public CallQueriesHandler(
        CallsContext db,
        MessagesServerApi.MessagesServerApiClient messagesClient,
        UserContext userContext)
    {
        _db = db;
        _messagesClient = messagesClient;
        _userContext = userContext;
    }

    public async Task<ListCallHistoryResponse> ListCallHistoryAsync(ListCallHistoryRequest request, CancellationToken ct)
    {
        var me = _userContext.UserId;
        var limit = request.Limit is > 0 and <= 50 ? request.Limit : 50;

        // v1: личные звонки, где я участник, + групповые, инициированные мной.
        // TODO: полная групповая история (звонки чатов, где я состою) — нужен серверный lookup чатов пользователя.
        var query = _db.CallSessions.AsNoTracking()
            .Where(c => c.Status == CallStatus.Ended)
            .Where(c => (c.ChatId == null && (c.CallerUserId == me || c.CalleeUserId == me))
                     || (c.ChatId != null && c.CallerUserId == me));

        if (request.Filter == CallHistoryFilter.CallHistoryMissed)
        {
            query = query.Where(c => c.EndReason == CallEndReasonKind.Missed);
        }

        if (request.BeforeStartedAt is not null)
        {
            var before = request.BeforeStartedAt.ToDateTime();
            query = query.Where(c => c.StartedAt < before);
        }

        var rows = await query
            .OrderByDescending(c => c.StartedAt)
            .Take(limit + 1)
            .ToListAsync(ct);

        var response = new ListCallHistoryResponse { HasMore = rows.Count > limit };
        foreach (var c in rows.Take(limit))
        {
            response.Items.Add(ToHistoryItem(c, me));
        }

        return response;
    }

    public async Task<GetActiveCallsResponse> GetActiveCallsAsync(GetActiveCallsRequest request, CancellationToken ct)
    {
        var response = new GetActiveCallsResponse();

        var chatIds = request.ChatIds
            .Select(s => Guid.TryParse(s, out var g) ? g : (Guid?)null)
            .Where(g => g.HasValue)
            .Select(g => g!.Value)
            .Distinct()
            .Take(MaxActiveCallsChatIds)
            .ToList();

        if (chatIds.Count == 0)
        {
            return response;
        }

        // Отдаём только чаты, в которых состоит вызывающий — иначе IDOR на активные звонки чужих чатов.
        var membershipRequest = new CheckChatMembershipRequest { UserId = _userContext.UserId };
        membershipRequest.ChatIds.AddRange(chatIds.Select(id => id.ToString()));
        var membership = await _messagesClient.CheckChatMembershipAsync(membershipRequest, cancellationToken: ct);

        var memberChatIds = chatIds.Where(id => membership.MemberChatIds.Contains(id.ToString())).ToList();
        if (memberChatIds.Count == 0)
        {
            return response;
        }

        var rows = await _db.CallSessions.AsNoTracking()
            .Where(c => c.Status == CallStatus.Active && c.ChatId != null && memberChatIds.Contains(c.ChatId.Value))
            .ToListAsync(ct);

        foreach (var c in rows)
        {
            response.Calls.Add(new ActiveCallItem
            {
                CallId = c.Id.ToString(),
                ChatId = c.ChatId!.Value.ToString(),
                MediaType = c.Media.ToProto(),
                StartedAt = Timestamp.FromDateTime(c.StartedAt),
                // participant_user_ids: в v1 не тянем из LiveKit — клиент делает JoinCall.
            });
        }

        return response;
    }

    private static CallHistoryItem ToHistoryItem(CallSession c, long me)
    {
        var item = new CallHistoryItem
        {
            CallId = c.Id.ToString(),
            ChatId = c.ChatId?.ToString() ?? string.Empty,
            IsGroup = c.IsGroup,
            MediaType = c.Media.ToProto(),
            EndReason = c.EndReason.ToProto(),
            Direction = c.CallerUserId == me ? CallDirection.Outgoing : CallDirection.Incoming,
            StartedAt = Timestamp.FromDateTime(c.StartedAt),
            DurationSeconds = c.DurationSeconds,
        };

        if (!c.IsGroup)
        {
            item.PeerUserId = c.CallerUserId == me ? (c.CalleeUserId ?? 0) : c.CallerUserId;
        }

        if (c.AnsweredAt is { } answered)
        {
            item.AnsweredAt = Timestamp.FromDateTime(answered);
        }

        if (c.EndedAt is { } ended)
        {
            item.EndedAt = Timestamp.FromDateTime(ended);
        }

        return item;
    }
}
