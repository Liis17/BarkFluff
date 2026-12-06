using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Shared.Exceptions.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.SetChatMarkedUnread;

public sealed class SetChatMarkedUnreadCommandHandler : IRequestHandler<SetChatMarkedUnreadCommand>
{
    private readonly ChatsStorage _chatsStorage;
    private readonly UserContext _userContext;
    private readonly MessageQueueSender _queueSender;

    public SetChatMarkedUnreadCommandHandler(
        ChatsStorage chatsStorage,
        UserContext userContext,
        MessageQueueSender queueSender)
    {
        _chatsStorage = chatsStorage;
        _userContext = userContext;
        _queueSender = queueSender;
    }

    public async Task Handle(SetChatMarkedUnreadCommand request, CancellationToken cancellationToken)
    {
        var userId = _userContext.UserId;
        var chat = await _chatsStorage.GetChatForUser(request.ChatId, userId, cancellationToken)
            ?? throw new NoAccessToChatException();
        if (chat.Type == ChatType.Secret)
            throw new ChatTypeMismatchException();

        var member = chat.Members!.First(m => m.UserId == userId);
        if (member.MarkedUnread == request.MarkedUnread)
            return;

        member.MarkedUnread = request.MarkedUnread;
        await _chatsStorage.SaveChangesAsync(cancellationToken);

        await _queueSender.SendChatListStateChanged(
            userId, chat.Id, member.ArchivedAt is not null, member.PinnedAt, member.MarkedUnread);
    }
}
