using BarkFluff.Users.Persistence.Services;

using MediatR;

namespace BarkFluff.Users.Features.Devices.ClearFirebaseTokenIfMatches;

public sealed class ClearFirebaseTokenIfMatchesCommandHandler(DevicesStorage devicesStorage)
    : IRequestHandler<ClearFirebaseTokenIfMatchesCommand, bool>
{
    public Task<bool> Handle(ClearFirebaseTokenIfMatchesCommand request, CancellationToken cancellationToken)
    {
        return devicesStorage.ClearFirebaseTokenIfMatches(
            request.DeviceId,
            request.UserId,
            request.ExpectedToken,
            cancellationToken);
    }
}
