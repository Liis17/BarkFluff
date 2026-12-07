using MediatR;

namespace BarkFluff.Messages.Features.SetChatArchived;

public sealed class SetChatArchivedCommand : IRequest
{
    public Guid ChatId { get; set; }

    public bool Archived { get; set; }
}
