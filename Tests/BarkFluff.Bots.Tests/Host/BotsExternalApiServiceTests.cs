using System.Security.Claims;

using BarkFluff.Bots.Domain;
using BarkFluff.Bots.Host;
using BarkFluff.Bots.Persistence;
using BarkFluff.Bots.Persistence.Services;
using BarkFluff.Bots.Services;
using BarkFluff.Bots.Tests.Fakes;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Shared.Identity;

using Grpc.Core;

using MassTransit;
using MediatR;

using Microsoft.AspNetCore.Http;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;

using Moq;

using Xunit;

namespace BarkFluff.Bots.Tests.Host;

public sealed class BotsExternalApiServiceTests : IDisposable
{
    private const long BotId = 99;

    private readonly SqliteConnection _connection;
    private readonly ActiveDbContextCounter _contextCounter = new();
    private readonly Bot _bot = new() { Id = BotId, Username = "test_bot" };
    private readonly BotRegistryCache _registryCache;
    private readonly ServiceProvider _provider;

    public BotsExternalApiServiceTests()
    {
        _connection = new SqliteConnection("Data Source=:memory:");
        _connection.Open();

        _registryCache = new BotRegistryCache(
            Mock.Of<IBus>(),
            Mock.Of<ILogger<BotRegistryCache>>());
        _registryCache.Load([_bot]);

        var services = new ServiceCollection();
        services.AddLogging();
        services.AddDbContext<BotsContext>(options => options.UseSqlite(_connection));
        services.AddScoped<BotsContext>(serviceProvider => new TrackingBotsContext(
            serviceProvider.GetRequiredService<DbContextOptions<BotsContext>>(),
            _contextCounter));
        services.AddScoped<BotUpdatesStorage>();
        services.AddScoped<BotUpdatesStreamService>();
        services.AddScoped<BotsExternalApiService>();
        services.AddScoped(_ => new BotCallerContext(CreateUserContext(BotId), _registryCache));
        services.AddSingleton(_registryCache);
        services.AddSingleton(new BotUpdateNotifier());
        services.AddSingleton<IBotPollingGuard, InMemoryBotPollingGuard>();
        services.AddSingleton<IMediator>(Mock.Of<IMediator>());
        services.AddSingleton(new MetricsCollector());
        _provider = services.BuildServiceProvider();
    }

    [Fact]
    public async Task SubscribeUpdates_ReconnectConfirmsOnlyAcknowledgedUpdatesAndReplaysFailedWrite()
    {
        await SeedUpdatesAsync();

        using var firstCancellation = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var firstWriter = new TestStreamWriter(_contextCounter, firstCancellation, cancelAfterSuccessfulWrites: 1);
        await SubscribeAsync(offset: 0, firstWriter, firstCancellation.Token);

        Assert.Equal([1L], firstWriter.UpdateIds);
        var afterFirstStream = await ReadStateAsync();
        Assert.Equal([1L, 2L, 3L], afterFirstStream.UpdateIds);
        Assert.Equal(0, afterFirstStream.LastConfirmedUpdateId);

        using var failedCancellation = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var failedWriter = new TestStreamWriter(_contextCounter, failOnWriteNumber: 1);
        await Assert.ThrowsAsync<IOException>(
            () => SubscribeAsync(offset: 2, failedWriter, failedCancellation.Token));

        var afterFailedWrite = await ReadStateAsync();
        Assert.Equal([2L, 3L], afterFailedWrite.UpdateIds);
        Assert.Equal(1, afterFailedWrite.LastConfirmedUpdateId);

        using var retryCancellation = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var retryWriter = new TestStreamWriter(_contextCounter, retryCancellation, cancelAfterSuccessfulWrites: 1);
        await SubscribeAsync(offset: 2, retryWriter, retryCancellation.Token);

        Assert.Equal([2L], retryWriter.UpdateIds);
        var afterRetry = await ReadStateAsync();
        Assert.Equal([2L, 3L], afterRetry.UpdateIds);
        Assert.Equal(1, afterRetry.LastConfirmedUpdateId);

        using var finalCancellation = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var finalWriter = new TestStreamWriter(_contextCounter, finalCancellation, cancelAfterSuccessfulWrites: 1);
        await SubscribeAsync(offset: 3, finalWriter, finalCancellation.Token);

        Assert.Equal([3L], finalWriter.UpdateIds);
        var afterFinalAck = await ReadStateAsync();
        Assert.Equal([3L], afterFinalAck.UpdateIds);
        Assert.Equal(2, afterFinalAck.LastConfirmedUpdateId);
        Assert.Equal(0, _contextCounter.ActiveCount);
    }

    private async Task SeedUpdatesAsync()
    {
        await using var scope = _provider.CreateAsyncScope();
        var context = scope.ServiceProvider.GetRequiredService<BotsContext>();
        await context.Database.EnsureCreatedAsync();
        await context.Bots.AddAsync(_bot);
        await context.BotUpdates.AddRangeAsync(
            new BotUpdate { Id = 1, BotId = BotId, Payload = "{}" },
            new BotUpdate { Id = 2, BotId = BotId, Payload = "{}" },
            new BotUpdate { Id = 3, BotId = BotId, Payload = "{}" });
        await context.SaveChangesAsync();
    }

    private async Task SubscribeAsync(
        long offset,
        IServerStreamWriter<Proto.Bots.BotUpdate> responseStream,
        CancellationToken cancellationToken)
    {
        await using var scope = _provider.CreateAsyncScope();
        var service = scope.ServiceProvider.GetRequiredService<BotsExternalApiService>();
        await service.SubscribeUpdates(
            new Proto.Bots.SubscribeUpdatesRequest { Offset = offset },
            responseStream,
            new TestServerCallContext(cancellationToken));
    }

    private async Task<(List<long> UpdateIds, long LastConfirmedUpdateId)> ReadStateAsync()
    {
        await using var scope = _provider.CreateAsyncScope();
        var context = scope.ServiceProvider.GetRequiredService<BotsContext>();
        var ids = await context.BotUpdates.AsNoTracking()
            .Where(update => update.BotId == BotId)
            .OrderBy(update => update.Id)
            .Select(update => update.Id)
            .ToListAsync();
        var lastConfirmed = await context.Bots.AsNoTracking()
            .Where(bot => bot.Id == BotId)
            .Select(bot => bot.LastConfirmedUpdateId)
            .SingleAsync();
        return (ids, lastConfirmed);
    }

    private static UserContext CreateUserContext(long botId)
    {
        var identity = new ClaimsIdentity(
        [
            new Claim(IdentityClaims.UserId, botId.ToString()),
            new Claim(IdentityClaims.TokenType, TokenType.Bot.ToString()),
        ], "TestAuth");
        var httpContext = new DefaultHttpContext
        {
            User = new ClaimsPrincipal(identity),
        };

        return new UserContext(new HttpContextAccessor { HttpContext = httpContext });
    }

    public void Dispose()
    {
        _provider.Dispose();
        _connection.Dispose();
    }

    private sealed class ActiveDbContextCounter
    {
        private int _activeCount;

        public int ActiveCount => Volatile.Read(ref _activeCount);

        public void Enter() => Interlocked.Increment(ref _activeCount);

        public void Exit() => Interlocked.Decrement(ref _activeCount);
    }

    private sealed class TrackingBotsContext : BotsContext
    {
        private readonly ActiveDbContextCounter _counter;
        private int _disposed;

        public TrackingBotsContext(DbContextOptions<BotsContext> options, ActiveDbContextCounter counter)
            : base(options)
        {
            _counter = counter;
            _counter.Enter();
        }

        public override void Dispose()
        {
            if (Interlocked.Exchange(ref _disposed, 1) == 0)
                _counter.Exit();
            base.Dispose();
        }

        public override async ValueTask DisposeAsync()
        {
            if (Interlocked.Exchange(ref _disposed, 1) == 0)
                _counter.Exit();
            await base.DisposeAsync();
        }
    }

    private sealed class TestStreamWriter : IServerStreamWriter<Proto.Bots.BotUpdate>
    {
        private readonly ActiveDbContextCounter _contextCounter;
        private readonly CancellationTokenSource? _cancelAfterWrite;
        private readonly int? _cancelAfterSuccessfulWrites;
        private readonly int? _failOnWriteNumber;
        private int _writeCount;

        public TestStreamWriter(
            ActiveDbContextCounter contextCounter,
            CancellationTokenSource? cancelAfterWrite = null,
            int? cancelAfterSuccessfulWrites = null,
            int? failOnWriteNumber = null)
        {
            _contextCounter = contextCounter;
            _cancelAfterWrite = cancelAfterWrite;
            _cancelAfterSuccessfulWrites = cancelAfterSuccessfulWrites;
            _failOnWriteNumber = failOnWriteNumber;
        }

        public List<long> UpdateIds { get; } = [];

        public WriteOptions? WriteOptions { get; set; }

        public Task WriteAsync(Proto.Bots.BotUpdate message)
        {
            Assert.Equal(0, _contextCounter.ActiveCount);
            _writeCount++;

            if (_failOnWriteNumber == _writeCount)
                throw new IOException("stream write failed");

            if (_cancelAfterWrite?.IsCancellationRequested == true)
                throw new OperationCanceledException(_cancelAfterWrite.Token);

            UpdateIds.Add(message.UpdateId);
            if (_cancelAfterSuccessfulWrites == _writeCount)
                _cancelAfterWrite!.Cancel();

            return Task.CompletedTask;
        }
    }

    private sealed class TestServerCallContext : ServerCallContext
    {
        private readonly CancellationToken _cancellationToken;
        private Status _status = Status.DefaultSuccess;
        private WriteOptions? _writeOptions;

        public TestServerCallContext(CancellationToken cancellationToken)
        {
            _cancellationToken = cancellationToken;
        }

        protected override string MethodCore => "TestMethod";
        protected override string HostCore => "localhost";
        protected override string PeerCore => "ipv4:127.0.0.1:1";
        protected override DateTime DeadlineCore => DateTime.MaxValue;
        protected override Metadata RequestHeadersCore { get; } = new();
        protected override CancellationToken CancellationTokenCore => _cancellationToken;
        protected override Metadata ResponseTrailersCore { get; } = new();
        protected override Status StatusCore { get => _status; set => _status = value; }
        protected override WriteOptions? WriteOptionsCore { get => _writeOptions; set => _writeOptions = value; }
        protected override AuthContext AuthContextCore => null!;
        protected override IDictionary<object, object> UserStateCore { get; } = new Dictionary<object, object>();
        protected override Task WriteResponseHeadersAsyncCore(Metadata responseHeaders) => Task.CompletedTask;
        protected override ContextPropagationToken CreatePropagationTokenCore(ContextPropagationOptions? options) => null!;
    }
}
