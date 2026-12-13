using System.ComponentModel.DataAnnotations;

namespace BarkFluff.Users.Domain;

public class RecentProfile
{
    [Key]
    public long Id { get; set; }

    public long OwnerUserId { get; set; }

    public long TargetUserId { get; set; }

    public DateTime OpenedAt { get; set; }

    public User? OwnerUser { get; set; }

    public User? TargetUser { get; set; }
}
