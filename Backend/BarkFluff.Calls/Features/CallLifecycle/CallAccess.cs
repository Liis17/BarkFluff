using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Persistence;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Users;

using Grpc.Core;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Calls.Features.CallLifecycle;

public sealed class CallAccess
{
    private readonly CallsContext _db;
    private readonly MessagesServerApi.MessagesServerApiClient _messagesClient;
    private readonly UsersServerApi.UsersServerApiClient _usersClient;
    private readonly UserContext _userContext;

    public CallAccess(
        CallsContext db,
        MessagesServerApi.MessagesServerApiClient messagesClient,
        UsersServerApi.UsersServerApiClient usersClient,
        UserContext userContext)
    {
        _db = db;
        _messagesClient = messagesClient;
        _usersClient = usersClient;
        _userContext = userContext;
    }

    public async Task<IReadOnlyList<long>> GetParticipantsAsync(CallSession session)
    {
        if (session.IsGroup)
        {
            return await GetGroupMembersAsync(session.ChatId!.Value, CancellationToken.None);
        }

        return new[] { session.CallerUserId, session.CalleeUserId ?? 0 };
    }

    public async Task<IReadOnlyList<long>> GetGroupMembersAsync(Guid chatId, CancellationToken ct)
    {
        var response = await _messagesClient.GetChatMemberIdsAsync(
            new GetChatMemberIdsRequest { ChatId = chatId.ToString() }, cancellationToken: ct);
        return response.UserIds;
    }

    public async Task EnsureCanAnswerAsync(CallSession session, long userId, CancellationToken ct)
    {
        if (session.IsGroup)
        {
            await EnsureChatMemberAsync(userId, session.ChatId!.Value, ct);
        }
        else if (userId != session.CalleeUserId)
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "Звонок адресован не вам"));
        }
    }

    public async Task EnsureDirectPeerActiveAsync(CallSession session, long userId, CancellationToken ct)
    {
        if (!session.IsGroup)
        {
            var peerId = session.CallerUserId == userId ? session.CalleeUserId : session.CallerUserId;
            if (peerId.HasValue)
            {
                await EnsureUserActiveAsync(peerId.Value, ct);
            }
        }
    }

    public async Task EnsureUserActiveAsync(long userId, CancellationToken ct)
    {
        var user = await _usersClient.GetByIdAsync(new GetByIdRequest { UserId = userId }, cancellationToken: ct);
        if (user.User.AccountStatus != AccountStatus.Active)
        {
            throw new UserUnavailableException();
        }
    }

    public async Task EnsureParticipantAsync(CallSession session, long userId, CancellationToken ct)
    {
        if (session.IsGroup)
        {
            await EnsureChatMemberAsync(userId, session.ChatId!.Value, ct);
        }
        else if (userId != session.CallerUserId && userId != session.CalleeUserId)
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "Нет доступа к звонку"));
        }
    }

    public async Task EnsureChatMemberAsync(long userId, Guid chatId, CancellationToken ct)
    {
        var request = new CheckChatMembershipRequest { UserId = userId };
        request.ChatIds.Add(chatId.ToString());

        var response = await _messagesClient.CheckChatMembershipAsync(request, cancellationToken: ct);
        if (!response.MemberChatIds.Contains(chatId.ToString()))
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "Вы не состоите в этом чате"));
        }
    }

    public async Task<CallSession> LoadAsync(string callId, CancellationToken ct)
    {
        var id = ParseGuid(callId, "call_id");
        var session = await _db.CallSessions.FirstOrDefaultAsync(c => c.Id == id, ct);
        return session ?? throw new RpcException(new Status(StatusCode.NotFound, "Звонок не найден"));
    }

    public Guid RequireDeviceId()
    {
        if (string.IsNullOrEmpty(_userContext.DeviceId) || !Guid.TryParse(_userContext.DeviceId, out var deviceId))
        {
            throw new RpcException(new Status(StatusCode.Unauthenticated, "Для звонков требуется device-id в токене"));
        }

        return deviceId;
    }

    public static Guid ParseGuid(string value, string field)
    {
        if (!Guid.TryParse(value, out var guid))
        {
            throw new RpcException(new Status(StatusCode.InvalidArgument, $"Некорректный {field}"));
        }

        return guid;
    }
}
