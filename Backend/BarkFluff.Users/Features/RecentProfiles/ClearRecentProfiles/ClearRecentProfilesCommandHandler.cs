using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Users;
using BarkFluff.Users.Persistence.Services;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.ClearRecentProfiles;

public class ClearRecentProfilesCommandHandler : IRequestHandler<ClearRecentProfilesCommand, ClearRecentProfilesResponse>
{
    private readonly UserContext _userContext;
    private readonly RecentProfileStorage _recentProfileStorage;

    public ClearRecentProfilesCommandHandler(UserContext userContext, RecentProfileStorage recentProfileStorage)
    {
        _userContext = userContext;
        _recentProfileStorage = recentProfileStorage;
    }

    public async Task<ClearRecentProfilesResponse> Handle(ClearRecentProfilesCommand request, CancellationToken cancellationToken)
    {
        await _recentProfileStorage.ClearAsync(_userContext.UserId, cancellationToken);
        return new ClearRecentProfilesResponse();
    }
}
