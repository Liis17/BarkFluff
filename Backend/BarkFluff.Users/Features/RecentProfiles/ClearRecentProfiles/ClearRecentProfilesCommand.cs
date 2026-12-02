using BarkFluff.Proto.Users;

using MediatR;

namespace BarkFluff.Users.Features.RecentProfiles.ClearRecentProfiles;

public class ClearRecentProfilesCommand : IRequest<ClearRecentProfilesResponse> { }
