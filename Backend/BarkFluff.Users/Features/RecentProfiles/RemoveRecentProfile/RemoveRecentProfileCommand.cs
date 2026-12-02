using BarkFluff.Proto.Users;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.RemoveRecentProfile;

public class RemoveRecentProfileCommand : IRequest<RemoveRecentProfileResponse>
{
    public long UserId { get; init; }
}
