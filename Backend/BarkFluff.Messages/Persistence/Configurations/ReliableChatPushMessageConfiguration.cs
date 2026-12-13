using BarkFluff.Messages.Domain;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;

namespace BarkFluff.Messages.Persistence.Configurations;

public sealed class ReliableChatPushMessageConfiguration : IEntityTypeConfiguration<ReliableChatPushMessage>
{
    public void Configure(EntityTypeBuilder<ReliableChatPushMessage> builder)
    {
        builder.ToTable("ReliableChatPushMessages");
        builder.HasKey(message => message.EventId);
        builder.Property(message => message.MessagePayload).HasColumnType("bytea").IsRequired();
        builder.Property(message => message.AttachmentCount).IsRequired();
        builder.HasIndex(message => new { message.ChatId, message.MessageId }).IsUnique();
        builder.HasIndex(message => message.EnqueuedAtUtc);
        builder.HasIndex(message => message.LocalOriginAtUtc);
        builder.HasIndex(message => new { message.PayloadRetained, message.EnqueuedAtUtc });
        builder.HasMany(message => message.Recipients)
            .WithOne(recipient => recipient.Message)
            .HasForeignKey(recipient => recipient.EventId)
            .OnDelete(DeleteBehavior.Cascade);
    }
}
