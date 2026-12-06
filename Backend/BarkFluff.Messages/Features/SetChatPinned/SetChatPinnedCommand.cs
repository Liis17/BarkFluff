using MediatR;

namespace BarkFluff.Messages.Features.SetChatPinned;

public sealed class SetChatPinnedCommand : IRequest
{
    public Guid ChatId { get; set; }

    public bool Pinned { get; set; }
}
