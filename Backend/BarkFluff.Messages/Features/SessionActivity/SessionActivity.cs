using System.Threading.Channels;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Identity;
using MediatR;
using StackExchange.Redis;

namespace BarkFluff.Messages.Features.SessionActivity;

public interface ISessionActivity
{
    void Record(UserContext user);
    Task<bool> HasOtherSessionAsync(UserContext user, CancellationToken cancellationToken);
}

public sealed record GetOtherSessionActivityQuery : IRequest<GetOtherSessionActivityResponse>;

public sealed class GetOtherSessionActivityHandler(ISessionActivity activity, UserContext user)
    : IRequestHandler<GetOtherSessionActivityQuery, GetOtherSessionActivityResponse>
{
    public async Task<GetOtherSessionActivityResponse> Handle(GetOtherSessionActivityQuery request, CancellationToken cancellationToken) =>
        new() { Active = await activity.HasOtherSessionAsync(user, cancellationToken) };
}

public sealed class RedisSessionActivity(IServiceProvider services, ILogger<RedisSessionActivity> logger)
    : BackgroundService, ISessionActivity
{
    private const long WindowMs = 30_000;
    private readonly Channel<(long UserId, string DeviceId, long Time)> _pending =
        Channel.CreateBounded<(long, string, long)>(new BoundedChannelOptions(2048)
        {
            SingleReader = true, FullMode = BoundedChannelFullMode.DropOldest
        });
    private volatile IDatabase? _database;

    private static bool IsUserDevice(UserContext user) =>
        user.TokenType == TokenType.User && user.UserId > 0 && !string.IsNullOrWhiteSpace(user.DeviceId);

    private static RedisKey Key(long id) => $"Messages_activity:{id}";

    public void Record(UserContext user)
    {
        if (IsUserDevice(user))
            _pending.Writer.TryWrite((user.UserId, user.DeviceId!, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()));
    }

    public async Task<bool> HasOtherSessionAsync(UserContext user, CancellationToken cancellationToken)
    {
        if (!IsUserDevice(user) || _database is not { } db) return false;
        try
        {
            // Достаточно двух устройств, одно из которых может быть текущим.
            var devices = await db.SortedSetRangeByScoreAsync(Key(user.UserId),
                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - WindowMs, exclude: Exclude.Start, take: 2)
                .WaitAsync(TimeSpan.FromMilliseconds(300), cancellationToken);
            return devices.Any(id => id != user.DeviceId);
        }
        catch (Exception ex) when (ex is RedisException or TimeoutException or ObjectDisposedException)
        {
            return false;
        }
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        // Используем время действия, а не доставки. Запоздалое обновление не сдвигает метку назад.
        const string script = """
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[3])
            redis.call('ZADD', KEYS[1], 'GT', ARGV[1], ARGV[2])
            redis.call('EXPIRE', KEYS[1], 30)
            return 1
            """;
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                // Первичное подключение Redis может блокироваться и падать. Не разрешаем его в RPC.
                var db = services.GetRequiredService<IConnectionMultiplexer>().GetDatabase();
                _database = db;
                await foreach (var item in _pending.Reader.ReadAllAsync(stoppingToken))
                {
                    var cutoff = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - WindowMs;
                    if (item.Time <= cutoff) continue;
                    await db.ScriptEvaluateAsync(script, [Key(item.UserId)], [item.Time, item.DeviceId, cutoff])
                        .WaitAsync(stoppingToken);
                }
            }
            catch (Exception ex) when (!stoppingToken.IsCancellationRequested)
            {
                _database = null;
                logger.LogWarning("Session activity unavailable ({ErrorType})", ex.GetType().Name);
                await Task.Delay(TimeSpan.FromSeconds(2), stoppingToken);
            }
        }
    }
}
