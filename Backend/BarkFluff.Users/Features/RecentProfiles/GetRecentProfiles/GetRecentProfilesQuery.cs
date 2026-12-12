using BarkFluff.Proto.Users;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.GetRecentProfiles;

public class GetRecentProfilesQuery : IRequest<GetRecentProfilesResponse>
{
    public int Limit { get; init; }
}
