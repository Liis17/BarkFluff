using BarkFluff.Bots.Domain;
using BarkFluff.Bots.Persistence.Services;

using Microsoft.Extensions.DependencyInjection;

namespace BarkFluff.Bots.Services;

public sealed class BotUpdatesStreamService
{
    private readonly IServiceScopeFactory _scopeFactory;

    public BotUpdatesStreamService(IServiceScopeFactory scopeFactory)
    {
        _scopeFactory = scopeFactory;
    }

    public async Task ConfirmAsync(long botId, long offset)
    {
        await using var scope = _scopeFactory.CreateAsyncScope();
        await scope.ServiceProvider.GetRequiredService<BotUpdatesStorage>().Confirm(botId, offset);
    }

    public async Task<List<BotUpdate>> GetBacklogAsync(long botId, long fromUpdateId, int limit)
    {
        await using var scope = _scopeFactory.CreateAsyncScope();
        return await scope.ServiceProvider.GetRequiredService<BotUpdatesStorage>()
            .GetBacklog(botId, fromUpdateId, limit);
    }
}
