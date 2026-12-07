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

        // Архивация всегда фиксирует текущий момент. Старая метка не сохраняется: иначе повторная архивация
        // чата, у которого ArchivedAt не сброшен (например, Users был недоступен при возврате), ничего бы не делала.
        // Разархивация чата вне архива — no-op.
        if (!request.Archived && member.ArchivedAt is null)
            return;

        member.ArchivedAt = request.Archived ? DateTime.UtcNow : null;
        _chatsStorage.EnqueueChatListStateChanged(userId, chat.Id, member.ArchivedAt, member.PinnedAt, member.MarkedUnread);
        await _chatsStorage.SaveChangesAsync(cancellationToken);
    }
}
