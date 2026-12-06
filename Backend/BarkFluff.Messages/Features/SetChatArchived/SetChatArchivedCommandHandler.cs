using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Shared.Exceptions.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.SetChatArchived;

public sealed class SetChatArchivedCommandHandler : IRequestHandler<SetChatArchivedCommand>
{
    private readonly ChatsStorage _chatsStorage;
    private readonly UserContext _userContext;

    public SetChatArchivedCommandHandler(
        ChatsStorage chatsStorage,
        UserContext userContext)
    {
        _chatsStorage = chatsStorage;
        _userContext = userContext;
    }

    public async Task Handle(SetChatArchivedCommand request, CancellationToken cancellationToken)
    {
        var userId = _userContext.UserId;
        var chat = await _chatsStorage.GetChatForUser(request.ChatId, userId, cancellationToken)
            ?? throw new NoAccessToChatException();
        if (chat.Type == ChatType.Secret)
            throw new ChatTypeMismatchException();

        var member = chat.Members!.First(m => m.UserId == userId);

        // Повторная архивация не меняет момент архивации: ArchivedAt фиксирует первый вызов.
        var targetArchivedAt = request.Archived ? member.ArchivedAt ?? DateTime.UtcNow : (DateTime?)null;
        if (member.ArchivedAt == targetArchivedAt)
            return;

        member.ArchivedAt = targetArchivedAt;
        _chatsStorage.EnqueueChatListStateChanged(userId, chat.Id, member.ArchivedAt, member.PinnedAt, member.MarkedUnread);
        await _chatsStorage.SaveChangesAsync(cancellationToken);
    }
}
