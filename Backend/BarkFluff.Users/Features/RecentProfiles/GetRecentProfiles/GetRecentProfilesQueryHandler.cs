using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Users;
using BarkFluff.Users.Mapping;
using BarkFluff.Users.Persistence.Services;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.GetRecentProfiles;

public class GetRecentProfilesQueryHandler : IRequestHandler<GetRecentProfilesQuery, GetRecentProfilesResponse>
{
    private const int DefaultLimit = 20;

    private readonly UserContext _userContext;
    private readonly RecentProfileStorage _recentProfileStorage;

    public GetRecentProfilesQueryHandler(UserContext userContext, RecentProfileStorage recentProfileStorage)
    {
        _userContext = userContext;
        _recentProfileStorage = recentProfileStorage;
    }

    public async Task<GetRecentProfilesResponse> Handle(GetRecentProfilesQuery request, CancellationToken cancellationToken)
    {
        var limit = request.Limit <= 0
            ? DefaultLimit
            : Math.Min(request.Limit, RecentProfileStorage.MaxProfilesPerOwner);
        var users = await _recentProfileStorage.GetByOwnerAsync(_userContext.UserId, limit, cancellationToken);

        var response = new GetRecentProfilesResponse();
        response.Profiles.AddRange(users.Select(user => user.ToGrpc()));
        return response;
    }
}
