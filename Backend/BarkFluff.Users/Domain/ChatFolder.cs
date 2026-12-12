using System.ComponentModel.DataAnnotations;

namespace BarkFluff.Users.Domain;

public class ChatFolder
{
    [Key]
    public long Id { get; set; }

    public long OwnerUserId { get; set; }

    public User? User { get; set; }

    public Guid FolderId { get; set; }

    public string FolderName { get; set; } = string.Empty;

    public string? FolderIcon { get; set; }

    // Имя векторной иконки из пака Icons/ без расширения; NULL — не задана. См. ChatFolderIconKey.
    public string? FolderIconKey { get; set; }

    public Guid[] ChatList { get; set; } = [];

    public int SortOrder { get; set; }
}
