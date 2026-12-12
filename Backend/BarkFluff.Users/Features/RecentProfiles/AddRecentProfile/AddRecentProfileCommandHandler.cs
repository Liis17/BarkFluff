using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Users;
using BarkFluff.Users.Persistence.Services;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.AddRecentProfile;

public class AddRecentProfileCommandHandler : IRequestHandler<AddRecentProfileCommand, AddRecentProfileResponse>
{
    private readonly UserContext _userContext;
    private readonly RecentProfileStorage _recentProfileStorage;

    public AddRecentProfileCommandHandler(UserContext userContext, RecentProfileStorage recentProfileStorage)
    {
        _userContext = userContext;
        _recentProfileStorage = recentProfileStorage;
    }

    public async Task<AddRecentProfileResponse> Handle(AddRecentProfileCommand request, CancellationToken cancellationToken)
    {
        if (request.UserId == _userContext.UserId)
        {
            throw new RecentProfileCannotBeSelfException();
        }

        await _recentProfileStorage.AddOrUpdateAsync(_userContext.UserId, request.UserId, cancellationToken);
        return new AddRecentProfileResponse();
    }
}
