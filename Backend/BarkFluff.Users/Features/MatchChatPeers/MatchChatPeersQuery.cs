using BarkFluff.Proto.Users;

using MediatR;

namespace BarkFluff.Users.Features.MatchChatPeers;

public sealed class MatchChatPeersQuery : IRequest<MatchChatPeersResponse>
{
    public required MatchChatPeersRequest Request { get; init; }
}
