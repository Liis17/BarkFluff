using MediatR;

namespace BarkFluff.Messages.Features.SetChatMarkedUnread;

public sealed class SetChatMarkedUnreadCommand : IRequest
{
    public Guid ChatId { get; set; }

    public bool MarkedUnread { get; set; }
}
