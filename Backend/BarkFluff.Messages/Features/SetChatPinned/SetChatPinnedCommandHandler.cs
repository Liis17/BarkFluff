using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Shared.Exceptions.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.SetChatPinned;

public sealed class SetChatPinnedCommandHandler : IRequestHandler<SetChatPinnedCommand>
{
    private readonly ChatsStorage _chatsStorage;
    private readonly UserContext _userContext;
    private readonly MessageQueueSender _queueSender;

    public SetChatPinnedCommandHandler(
        ChatsStorage chatsStorage,
        UserContext userContext,
        MessageQueueSender queueSender)
    {
        _chatsStorage = chatsStorage;
        _userContext = userContext;
        _queueSender = queueSender;
    }

    public async Task Handle(SetChatPinnedCommand request, CancellationToken cancellationToken)
    {
        var userId = _userContext.UserId;
        var chat = await _chatsStorage.GetChatForUser(request.ChatId, userId, cancellationToken)
            ?? throw new NoAccessToChatException();
        if (chat.Type == ChatType.Secret)
            throw new ChatTypeMismatchException();

        var member = chat.Members!.First(m => m.UserId == userId);
        if (request.Pinned == (member.PinnedAt is not null))
            return;

        if (request.Pinned)
        {
            // Чат ещё не закреплён, поэтому в подсчёт он не попадает.
            var pinnedCount = await _chatsStorage.CountPinnedChatsAsync(userId, cancellationToken);
            if (pinnedCount >= ChatListStateService.MaxPinnedChats)
                throw new ChatPinLimitExceededException();

            member.PinnedAt = DateTime.UtcNow;
        }
        else
        {
            member.PinnedAt = null;
        }

        await _chatsStorage.SaveChangesAsync(cancellationToken);

        await _queueSender.SendChatListStateChanged(
            userId, chat.Id, member.ArchivedAt is not null, member.PinnedAt, member.MarkedUnread);
    }
}
