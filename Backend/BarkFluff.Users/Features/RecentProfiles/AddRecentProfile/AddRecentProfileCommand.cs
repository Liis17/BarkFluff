using BarkFluff.Proto.Users;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.AddRecentProfile;

public class AddRecentProfileCommand : IRequest<AddRecentProfileResponse>
{
    public long UserId { get; init; }
}
