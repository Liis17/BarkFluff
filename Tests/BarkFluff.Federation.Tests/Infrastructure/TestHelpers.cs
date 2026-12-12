using System.Diagnostics;

using BarkFluff.Federation.Domain.Entities;
using BarkFluff.Federation.Persistence.Contexts;
using BarkFluff.Federation.Services;
using BarkFluff.GrpcServer.Metrics;

using Grpc.Core;

using MassTransit;

using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.EntityFrameworkCore.Storage;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;

using Moq;

namespace BarkFluff.Federation.Tests.Infrastructure;

// Общие хелперы юнит-тестов Federation: InMemory-БД с шарингом между контекстами,
// конфигурация, DI-провайдер по образцу Program.cs, gRPC-заглушки, ожидание фоновых циклов.
public static class TestHelpers
{
    public const string OwnServerName = "node-a.test";

    // EF InMemory: разные экземпляры контекста видят одну «базу» только через общий
    // InMemoryDatabaseRoot — без него контекст из DI и контекст сидирования в тесте изолированы.
    public sealed record TestDatabase(
        string Name,
        InMemoryDatabaseRoot Root,
        string? SqliteConnectionString = null,
        string? PostgresConnectionString = null);

    public static TestDatabase CreateDatabase() => new(Guid.NewGuid().ToString(), new InMemoryDatabaseRoot());

    public static TestDatabase CreateSqliteDatabase(string connectionString)
        => new(Guid.NewGuid().ToString(), new InMemoryDatabaseRoot(), connectionString);

    public static TestDatabase CreatePostgresDatabase(string connectionString)
        => new(Guid.NewGuid().ToString(), new InMemoryDatabaseRoot(), PostgresConnectionString: connectionString);

    public static FederationContext CreateContext(TestDatabase db)
    {
        var options = new DbContextOptionsBuilder<FederationContext>();
        if (db.PostgresConnectionString is { } postgresConnectionString)
            options.UseNpgsql(postgresConnectionString);
        else if (db.SqliteConnectionString is { } sqliteConnectionString)
            options.UseSqlite(sqliteConnectionString);
        else
            options.UseInMemoryDatabase(db.Name, db.Root);
        return new FederationContext(options.Options);
    }

    public static FederationContext CreateContext() => CreateContext(CreateDatabase());

    public static IConfiguration CreateConfiguration(IDictionary<string, string?>? overrides = null)
    {
        var values = new Dictionary<string, string?>
        {
            ["Federation:ServerName"] = OwnServerName,
            ["Federation:Enabled"] = "true",
        };

        if (overrides != null)
        {
            foreach (var (key, value) in overrides)
                values[key] = value;
        }

        return new ConfigurationBuilder().AddInMemoryCollection(values).Build();
    }

    public static SigningKeyService CreateSigningKeyService(FederationContext context, IConfiguration? configuration = null)
        => new(context, configuration ?? CreateConfiguration(), NullLogger<SigningKeyService>.Instance);

    public static FederationSwitch CreateFederationSwitch(IConfiguration? configuration = null)
        => new(configuration ?? CreateConfiguration());

    /// <summary>Опции presence-моста (этап 4.3); по умолчанию — продовые дефолты.</summary>
    public static PresenceOptions CreatePresenceOptions(IDictionary<string, string?>? overrides = null)
        => new(CreateConfiguration(overrides));

    // Генерирует (или возвращает существующий) активный signing-ключ в InMemory-БД.
    public static async Task<FederationSigningKey> EnsureActiveKeyAsync(FederationContext context)
    {
        var service = CreateSigningKeyService(context);
        await service.EnsureActiveKeyAsync();
        return await service.GetActiveKeyAsync();
    }

    // DI по минимальному образцу Program.cs: scoped FederationContext/SigningKeyService/ServerResolver
    // поверх общей TestDatabase. Discovery-фейки без сети, если реальные не переданы.
    public static ServiceProvider CreateProvider(
        TestDatabase db,
        IConfiguration? configuration = null,
        IWellKnownClient? wellKnownClient = null,
        INavigatorClient? navigatorClient = null,
        ServernameValidator? servernameValidator = null,
        IPublishEndpoint? publishEndpoint = null,
        DbCommandInterceptor? commandInterceptor = null)
    {
        var services = new ServiceCollection();
        services.AddLogging();
        services.AddSingleton(configuration ?? CreateConfiguration());
        services.AddDbContext<FederationContext>(o =>
        {
            if (commandInterceptor is not null)
                o.AddInterceptors(commandInterceptor);
            if (db.PostgresConnectionString is { } postgresConnectionString)
                o.UseNpgsql(postgresConnectionString);
            else if (db.SqliteConnectionString is { } sqliteConnectionString)
                o.UseSqlite(sqliteConnectionString);
            else
                o.UseInMemoryDatabase(db.Name, db.Root);
        });
        services.AddScoped<SigningKeyService>();
        services.AddSingleton<MetricsCollector>();
        services.AddSingleton<FederationSwitch>();
        services.AddSingleton(wellKnownClient ?? new FakeWellKnownClient());
        services.AddSingleton(navigatorClient ?? new FakeNavigatorClient());
        services.AddSingleton(servernameValidator ?? new LoopbackServernameValidator());
        services.AddSingleton<ActiveSigningKeyCache>();
        services.AddSingleton<S2SChannelFactory>();
        services.AddSingleton<IS2SChannelInvalidator>(sp => sp.GetRequiredService<S2SChannelFactory>());
        services.AddScoped<ServerResolver>();
        services.AddSingleton<IDiscoveryTriggerRateLimiter>(new FakeDiscoveryTriggerRateLimiter());
        // OutboxDispatcher (2.5) публикует FederatedChatRejectedEvent на privacy-DeadLetter.
        services.AddSingleton(publishEndpoint ?? Mock.Of<IPublishEndpoint>());
        return services.BuildServiceProvider();
    }

    public static AsyncUnaryCall<T> UnaryCall<T>(T response)
        => new(
            Task.FromResult(response),
            Task.FromResult(new Metadata()),
            () => Status.DefaultSuccess,
            () => new Metadata(),
            () => { });

    // ServerCallContext с UserState["xfed-origin"] — то, что XFedServerInterceptor кладёт после проверки.
    public static ServerCallContext CreateCallContext(
        string? xfedOrigin = null,
        CancellationToken cancellationToken = default)
        => new TestServerCallContext(xfedOrigin, cancellationToken);

    // Фоновые сервисы (диспетчер/janitor/refresh) выполняют первую итерацию сразу при StartAsync —
    // ждём наблюдаемый эффект в БД вместо фиксированного Sleep.
    public static async Task WaitUntilAsync(Func<Task<bool>> condition, string because, int timeoutMs = 5000)
    {
        var stopwatch = Stopwatch.StartNew();
        while (stopwatch.ElapsedMilliseconds < timeoutMs)
        {
            if (await condition())
                return;
            await Task.Delay(25);
        }

        (await condition()).Should().BeTrue(because);
    }
}
