using BarkFluff.Messages.Domain;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;

namespace BarkFluff.Messages.Persistence.Configurations;

public sealed class ReliableChatPushDeviceConfiguration : IEntityTypeConfiguration<ReliableChatPushDevice>
{
    public void Configure(EntityTypeBuilder<ReliableChatPushDevice> builder)
    {
        builder.ToTable("ReliableChatPushDevices");
        builder.HasKey(device => device.Id);
        builder.Property(device => device.TokenFingerprint).HasMaxLength(64).IsRequired();
        builder.Property(device => device.Status).HasConversion<int>().IsRequired();
        builder.Property(device => device.LastErrorCode).HasMaxLength(100);
        builder.HasIndex(device => new { device.RecipientId, device.DeviceId }).IsUnique();
        builder.HasIndex(device => new { device.RecipientId, device.Status, device.NextAttemptAtUtc });
    }
}
