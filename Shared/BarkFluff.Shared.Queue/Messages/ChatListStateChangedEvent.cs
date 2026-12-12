namespace BarkFluff.Shared.Queue.Messages;

/// <summary>
/// Состояние чата в списке пользователя изменилось (архив, закрепление, отметка «непрочитанный»).
/// Событие несёт сохранённое состояние, а не дельту: повторная доставка даёт тот же результат.
/// Updates рассылает его на все устройства пользователя (user-scope), включая инициатора.
/// </summary>
public class ChatListStateChangedEvent
{
    public long UserId { get; set; }

    public Guid ChatId { get; set; }

    public bool Archived { get; set; }

    public bool Pinned { get; set; }

    public DateTime? PinnedAt { get; set; }

    public bool MarkedUnread { get; set; }
}
