using MediatR;

namespace BarkFluff.Users.Features.Devices.ClearFirebaseTokenIfMatches;

public sealed record ClearFirebaseTokenIfMatchesCommand(
    Guid DeviceId,
    long UserId,
    string ExpectedToken) : IRequest<bool>;
