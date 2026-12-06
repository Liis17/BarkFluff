using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Exceptions.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.ListPendingSecretChatInvites;

public class ListPendingSecretChatInvitesQueryHandler : IRequestHandler<ListPendingSecretChatInvitesQuery, ListPendingSecretChatInvitesResponse>
{
    private readonly SecretMessageBuffer _buffer;
    private readonly UserContext _userContext;

    public ListPendingSecretChatInvitesQueryHandler(SecretMessageBuffer buffer, UserContext userContext)
    {
        _buffer = buffer;
        _userContext = userContext;
    }

    public async Task<ListPendingSecretChatInvitesResponse> Handle(ListPendingSecretChatInvitesQuery request, CancellationToken cancellationToken)
    {
        if (string.IsNullOrEmpty(_userContext.DeviceId) || !Guid.TryParse(_userContext.DeviceId, out var deviceId))
        {
            throw new DeviceIdRequiredException();
        }

        var invites = await _buffer.ListPendingInvitesAsync(deviceId);

        var response = new ListPendingSecretChatInvitesResponse();
        response.InviteIds.AddRange(invites
            .Where(invite => invite.RecipientUserId == _userContext.UserId)
            .Select(invite => invite.InviteId));

        return response;
    }
}
