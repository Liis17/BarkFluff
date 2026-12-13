using System.ComponentModel.DataAnnotations;

namespace BarkFluff.Messages.Domain;

public class ChatMember
{
    [Key]
    public long Id { get; set; }

    // NULL для remote-участника fed-DM (этап 2.3) — у него нет локального аккаунта.
    public long? UserId { get; set; }

    public DateTime JoinedAt { get; set; }

    public Guid ChatId { get; set; }

    public Chat Chat { get; set; }

    public Guid? UserUuid { get; set; }

    // Домен ноды remote-участника (punycode A-label lowercase); NULL для локального участника.
    public string? ServerName { get; set; }

    // Момент, с которого чат скрыт у этого участника (DeleteChat). NULL = не скрыт.
    // Чат снова становится видимым сам, как только появляется неудалённое сообщение
    // с SentAt позже этой метки — отдельного действия "разскрыть" не требуется.
    public DateTime? HiddenAt { get; set; }

    // Состояние чата в списке только для этого участника (см. ChatListStateService).
    // ArchivedAt — момент архивации; NULL = не в архиве. Чат возвращается из архива сам,
    // когда появляется видимое сообщение новее этой метки и чат не заглушён; тогда поле обнуляется.
    public DateTime? ArchivedAt { get; set; }

    // Момент закрепления в списке; NULL = не закреплён.
    public DateTime? PinnedAt { get; set; }

    // Отметка «непрочитанный», ставится вручную; снимается при чтении чата этим участником.
    public bool MarkedUnread { get; set; }
}