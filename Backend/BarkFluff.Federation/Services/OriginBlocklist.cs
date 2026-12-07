using BarkFluff.Federation.Persistence.Contexts;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Federation.Services;

public sealed class OriginBlocklist(FederationContext context)
{
    public async Task<bool> IsBlockedAsync(string origin, CancellationToken cancellationToken)
    {
        var server = await context.KnownServers
            .AsNoTracking()
            .FirstOrDefaultAsync(s => s.ServerName == origin, cancellationToken);

        return server is { Status: Domain.Enums.KnownServerStatus.Blocked };
    }
}
