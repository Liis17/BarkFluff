using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Users;
using BarkFluff.Users.Persistence.Services;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.RemoveRecentProfile;

public class RemoveRecentProfileCommandHandler : IRequestHandler<RemoveRecentProfileCommand, RemoveRecentProfileResponse>
{
    private readonly UserContext _userContext;
    private readonly RecentProfileStorage _recentProfileStorage;

    public RemoveRecentProfileCommandHandler(UserContext userContext, RecentProfileStorage recentProfileStorage)
    {
        _userContext = userContext;
        _recentProfileStorage = recentProfileStorage;
    }

    public async Task<RemoveRecentProfileResponse> Handle(RemoveRecentProfileCommand request, CancellationToken cancellationToken)
    {
        await _recentProfileStorage.RemoveAsync(_userContext.UserId, request.UserId, cancellationToken);
        return new RemoveRecentProfileResponse();
    }
}
