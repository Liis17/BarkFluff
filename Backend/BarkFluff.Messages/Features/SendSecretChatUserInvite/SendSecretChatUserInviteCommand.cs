using BarkFluff.Proto.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.SendSecretChatUserInvite;

public class SendSecretChatUserInviteCommand : IRequest<SendSecretChatUserInviteResponse>
{
    public long RecipientUserId { get; set; }

    public List<SecretInviteDeviceEnvelope> Envelopes { get; set; } = new();
}

public record SecretInviteDeviceEnvelope(Guid RecipientDeviceId, byte[] InitialEnvelope);
