namespace BarkFluff.Updates.Features.SubscribeChatListStateChanged;

using MediatR;

/// <summary>Сохранённое состояние чата в списке одного пользователя; рассылается всем его стримам.</summary>
public record ChatListStateChangedNotification(
    long UserId,
    Guid ChatId,
    bool Archived,
    bool Pinned,
    DateTime? PinnedAt,
    bool MarkedUnread) : INotification;
