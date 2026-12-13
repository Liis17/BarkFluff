using BarkFluff.Messages.Domain;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;

namespace BarkFluff.Messages.Persistence.Configurations;

public sealed class ReliableChatPushRecipientConfiguration : IEntityTypeConfiguration<ReliableChatPushRecipient>
{
    public void Configure(EntityTypeBuilder<ReliableChatPushRecipient> builder)
    {
        builder.ToTable("ReliableChatPushRecipients");
        builder.HasKey(recipient => recipient.Id);
        builder.Property(recipient => recipient.Status).HasConversion<int>().IsRequired();
        builder.Property(recipient => recipient.LastErrorCode).HasMaxLength(100);
        builder.HasIndex(recipient => new { recipient.EventId, recipient.UserId }).IsUnique();
        builder.HasIndex(recipient => new { recipient.Status, recipient.NextAttemptAtUtc, recipient.LeaseUntilUtc });
        builder.HasMany(recipient => recipient.Devices)
            .WithOne(device => device.Recipient)
            .HasForeignKey(device => device.RecipientId)
            .OnDelete(DeleteBehavior.Cascade);
    }
}
