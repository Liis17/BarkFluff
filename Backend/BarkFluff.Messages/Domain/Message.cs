using System.ComponentModel.DataAnnotations;

namespace BarkFluff.Messages.Domain;

public class Message
{
    [Key]
    public long Id { get; set; }

    public long ServerSequence { get; set; }

    public long HistoryRevision { get; set; }

    // NULL для импортированных fed-сообщений (этап 2.3) — автор на другой ноде, см. SenderUuid.
    public long? SenderId { get; set; }

    public Guid? ClientOperationId { get; set; }

    public List<long> ReadBy { get; set; }

    public Guid ChatId { get; set; }

    public DateTime SentAt { get; set; }

    public MessageContent? Content { get; set; }

    public MessageContentType Type { get; set; }

    public bool IsDeleted { get; set; }

    public bool IsEdited { get; set; }

    public DateTime? EditedAt { get; set; }

    public DateTime LastChangeAt { get; set; }

    public Guid? FederatedId { get; set; }

    public Guid? SenderUuid { get; set; }

    /// <summary>
    /// Сообщение этого же чата, на которое отвечает данное. Хранится ссылкой, а не снапшотом:
    /// превью резолвится при каждой выдаче, поэтому правка оригинала видна, а удаление скрывает текст.
    /// NULL = не ответ (в том числе у всех сообщений, отправленных до разделения reply/forward).
    /// </summary>
    public long? ReplyToMessageId { get; set; }

    /// <summary>
    /// Процитированный отрезок исходного текста оригинала. В отличие от превью это снапшот: правка
    /// оригинала его не меняет, удаление оригинала стирает (см. MessagesContext.SaveChangesAsync).
    /// </summary>
    public string? ReplyQuoteText { get; set; }

    /// <summary>Начало отрезка в тексте оригинала, в единицах UTF-16.</summary>
    public int? ReplyQuoteOffset { get; set; }

    public void ClearReplyQuote()
    {
        ReplyQuoteText = null;
        ReplyQuoteOffset = null;
    }

    public void ClearContent()
    {
        ClearReplyQuote();

        if (Content is null)
        {
            return;
        }

        Content.Text = string.Empty;
        Content.Attachments?.Clear();
    }
}
