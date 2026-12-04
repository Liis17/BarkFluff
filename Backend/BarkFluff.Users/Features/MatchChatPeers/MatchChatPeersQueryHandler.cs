using BarkFluff.Proto.Users;
using BarkFluff.Users.Persistence.Services;

using Grpc.Core;

using MediatR;

namespace BarkFluff.Users.Features.MatchChatPeers;

public sealed class MatchChatPeersQueryHandler(UsersStorage usersStorage)
    : IRequestHandler<MatchChatPeersQuery, MatchChatPeersResponse>
{
    public async Task<MatchChatPeersResponse> Handle(MatchChatPeersQuery query, CancellationToken cancellationToken)
    {
        var request = query.Request;
        if (request.LocalUserIds.Count + request.PeerUuids.Count > 200)
            throw new RpcException(new Status(StatusCode.InvalidArgument, "too_many_chat_peer_candidates"));

        var value = request.Query.Trim();
        if (value.Length > 200)
            throw new RpcException(new Status(StatusCode.InvalidArgument, "chat_peer_query_too_long"));

        if (value.Length == 0 || request.LocalUserIds.Count + request.PeerUuids.Count == 0)
            return new MatchChatPeersResponse();

        var uuids = request.PeerUuids
            .Select(raw => Guid.TryParse(raw, out var uuid) ? uuid : (Guid?)null)
            .Where(uuid => uuid.HasValue)
            .Select(uuid => uuid!.Value)
            .Distinct()
            .ToArray();
        var localIds = request.LocalUserIds.Distinct().ToArray();

        var matches = await usersStorage.MatchChatPeers(value, localIds, uuids, cancellationToken);
        var response = new MatchChatPeersResponse();
        response.LocalUserIds.Add(matches.LocalUserIds);
        response.PeerUuids.Add(matches.PeerUuids.Select(uuid => uuid.ToString()));
        return response;
    }
}
