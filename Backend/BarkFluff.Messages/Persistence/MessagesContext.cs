using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Persistence.Configurations;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.Persistence;

public partial class MessagesContext : DbContext
{
    public MessagesContext(DbContextOptions<MessagesContext> options) : base(options) { }

    public DbSet<Chat> Chats { get; set; }

    public DbSet<Message> Messages { get; set; }

    public DbSet<MessageHistoryState> MessageHistoryStates { get; set; }

    public DbSet<MessageChunkHash> MessageChunkHashes { get; set; }

    public DbSet<MessageOutboxEntry> MessageOutbox { get; set; }

    public DbSet<ChatMember> ChatMembers { get; set; }

    public DbSet<GroupChatInfo> GroupChatInfos { get; set; }

    public DbSet<MessageAttachment> MessageAttachments { get; set; }

    public DbSet<PinnedMessage> PinnedMessages { get; set; }

    public DbSet<EncryptedMessage> EncryptedMessages { get; set; }

    public DbSet<PrivateChatReadState> PrivateChatReadStates { get; set; }

    public DbSet<FederatedMessageEvent> FederatedMessageEvents { get; set; }

    public DbSet<FederatedReadState> FederatedReadStates { get; set; }

    public DbSet<ChatDraft> ChatDrafts { get; set; }

    public DbSet<ReliableChatPushMessage> ReliableChatPushMessages { get; set; }

    public DbSet<ReliableChatPushRecipient> ReliableChatPushRecipients { get; set; }

    public DbSet<ReliableChatPushDevice> ReliableChatPushDevices { get; set; }

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasPostgresExtension("pg_trgm");
        modelBuilder.Entity<MessageHistoryState>().HasKey(x => new { x.ChatId, x.ChatType });
        modelBuilder.Entity<MessageChunkHash>().HasKey(x => new { x.ChatId, x.ChatType, x.ChunkId });
        modelBuilder.Entity<MessageChunkHash>().Property(x => x.Hash).HasMaxLength(64);
        modelBuilder.ApplyConfiguration(new ChatConfiguration());
        modelBuilder.ApplyConfiguration(new ChatMemberConfiguration());
        modelBuilder.ApplyConfiguration(new MessageConfiguration());
        modelBuilder.ApplyConfiguration(new MessageOutboxConfiguration());
        modelBuilder.ApplyConfiguration(new PinnedMessageConfiguration());
        modelBuilder.ApplyConfiguration(new EncryptedMessageConfiguration());
        modelBuilder.ApplyConfiguration(new PrivateChatReadStateConfiguration());
        modelBuilder.ApplyConfiguration(new FederatedMessageEventConfiguration());
        modelBuilder.ApplyConfiguration(new FederatedReadStateConfiguration());
        modelBuilder.ApplyConfiguration(new ChatDraftConfiguration());
        modelBuilder.ApplyConfiguration(new ReliableChatPushMessageConfiguration());
        modelBuilder.ApplyConfiguration(new ReliableChatPushRecipientConfiguration());
        modelBuilder.ApplyConfiguration(new ReliableChatPushDeviceConfiguration());

        base.OnModelCreating(modelBuilder);
    }
}
