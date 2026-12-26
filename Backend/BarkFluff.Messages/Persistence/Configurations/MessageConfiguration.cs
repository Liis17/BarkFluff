using BarkFluff.Messages.Domain;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;

namespace BarkFluff.Messages.Persistence.Configurations;

public class MessageConfiguration : IEntityTypeConfiguration<Message>
{
    public void Configure(EntityTypeBuilder<Message> builder)
    {
        builder.HasKey(x => x.Id);

        builder.HasIndex(x => new { x.ChatId, x.ServerSequence }).IsUnique();

        // Конкурирующие edit/delete не должны записать устаревший снимок поверх нового.
        builder.Property(m => m.HistoryRevision).IsConcurrencyToken();
        builder.Property(m => m.IsDeleted).HasDefaultValue(false);
        builder.Property(m => m.IsEdited).HasDefaultValue(false);

        builder.Property(m => m.ReplyQuoteText).HasMaxLength(ReplyQuote.MaxLength);

        // Все выборки сообщений фильтруют по ChatId и сортируют по SentAt
        // (история чата, последнее сообщение, счётчик непрочитанных).
        // Без этого индекса PostgreSQL делает sequential scan всей таблицы Messages.
        builder.HasIndex(m => new { m.ChatId, m.SentAt });

        builder.HasIndex(m => new { m.SenderId, m.ClientOperationId })
            .IsUnique()
            .HasFilter("\"SenderId\" IS NOT NULL AND \"ClientOperationId\" IS NOT NULL");

        // Идемпотентность будущего импорта федеративных сообщений (Фаза 2):
        // один и тот же FederatedId не может встретиться дважды в одном чате.
        builder.HasIndex(m => new { m.ChatId, m.FederatedId })
            .IsUnique()
            .HasFilter("\"FederatedId\" IS NOT NULL");

        // Удаление оригинала стирает цитаты его ответов; обычных ответов и сообщений в индексе нет.
        builder.HasIndex(m => new { m.ChatId, m.ReplyToMessageId })
            .IsCreatedConcurrently()
            .HasFilter("\"ReplyQuoteText\" IS NOT NULL");

        builder.OwnsOne(m => m.Content, contentBuilder =>
        {
            // Настраиваем свойства MessageContent
            contentBuilder.Property(c => c.Text).HasMaxLength(4096);
            contentBuilder.HasIndex(c => c.Text)
                .HasDatabaseName("IX_Messages_Content_Text_Search")
                .HasMethod("gin")
                .HasOperators("gin_trgm_ops")
                .IsCreatedConcurrently()
                .HasFilter("\"IsDeleted\" = FALSE AND \"Type\" <> 2");

            // Настраиваем отношение с MessageAttachment
            contentBuilder.OwnsMany(c => c.Attachments, attachmentBuilder =>
            {
                attachmentBuilder.WithOwner().HasForeignKey("MessageId");
                attachmentBuilder.HasKey(a => a.Id);

                // Проверки доступа к fed-файлу (этапы 3.2/3.3) ищут вложение по FileId —
                // без индекса это seq scan по всем вложениям ноды на каждое скачивание.
                attachmentBuilder.HasIndex(a => a.FileId);

                attachmentBuilder.OwnsMany(a => a.ForwardedAttachments, forwardedBuilder =>
                {
                    forwardedBuilder.WithOwner().HasForeignKey("MessageAttachmentId");
                    forwardedBuilder.HasKey(fa => fa.Id);
                });
            });
        });

    }
}
