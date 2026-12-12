namespace BarkFluff.Messages.Domain;

// One node-local namespace and allocation lock per chat and stored history type.
public class MessageHistoryState
{
    public Guid ChatId { get; set; }
    public ChatType ChatType { get; set; }
    public Guid ScopeId { get; set; } = Guid.NewGuid();
    public long LastSequence { get; set; }
    public long Revision { get; set; }
}

public class MessageChunkHash
{
    public Guid ChatId { get; set; }
    public ChatType ChatType { get; set; }
    public long ChunkId { get; set; }
    public string Hash { get; set; } = string.Empty;
}
