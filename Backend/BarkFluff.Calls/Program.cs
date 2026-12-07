using BarkFluff.Calls.BackgroundServices;
using BarkFluff.Calls.Consumers;
using BarkFluff.Calls.Features.CallLifecycle;
using BarkFluff.Calls.Host;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Services;
using BarkFluff.Calls.Settings;
using BarkFluff.GrpcServer;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Auth;
using BarkFluff.Shared.Exceptions.Interceptors;
using BarkFluff.Shared.Identity;
using Livekit.Server.Sdk.Dotnet;

using MassTransit;

using Microsoft.EntityFrameworkCore;

using Serilog;

namespace BarkFluff.Calls;

public class Program
{
    public static void Main(string[] args)
    {
        var builder = WebApplication.CreateBuilder(args);

        builder.LoadConfiguration(ServiceId.Calls);
        builder.AddBarkFluffSerilog("BarkFluff.Calls");
        builder.SetRunningAddress(builder.Configuration);

        builder.Services.AddGrpc(options =>
        {
            options.Interceptors.Add<ServerExceptionInterceptor>();
        });
        builder.Services.AddBarkFluffMetrics("BarkFluff.Calls");
        if (builder.Environment.IsDevelopment())
            builder.Services.AddGrpcReflection();

        builder.Services.AddDbContext<CallsContext>(c
            => c.UseNpgsql(builder.Configuration["CallsDb"], npgsql =>
            {
                npgsql.EnableRetryOnFailure(3);
                npgsql.CommandTimeout(30);
            }));

        builder.Services.AddSettings<LiveKitSettings>(builder.Configuration, "LiveKit");
        builder.Services.AddSingleton<LiveKitTokenService>();
        builder.Services.AddSingleton<CallEventSubscriptionsManager>();
        builder.Services.AddSingleton<CallQualityStore>();
        // Durable-таймаут ринга: опрос БД + атомарный захват (переживает рестарт, ровно-однократно при N инстансах).
        builder.Services.AddHostedService<CallRingTimeoutSweeper>();
        builder.Services.AddSingleton(sp =>
        {
            var settings = sp.GetRequiredService<LiveKitSettings>();
            return new WebhookReceiver(settings.ApiKey, settings.ApiSecret);
        });
        builder.Services.AddSingleton(sp =>
        {
            // RoomServiceClient — Twirp/HTTP, а LiveKit:Url задан как ws(s):// для клиентского входа в комнату.
            var settings = sp.GetRequiredService<LiveKitSettings>();
            var httpUrl = settings.Url
                .Replace("wss://", "https://", StringComparison.OrdinalIgnoreCase)
                .Replace("ws://", "http://", StringComparison.OrdinalIgnoreCase);
            return new RoomServiceClient(httpUrl, settings.ApiKey, settings.ApiSecret);
        });
        builder.Services.AddCallLifecycle();
        // Доставка событий звонка — через RabbitMQ fan-out (корректно при нескольких инстансах).
        builder.Services.AddScoped<ICallEventDispatcher, CallEventDispatcher>();

        builder.Services.AddXAuth(builder.Configuration);

        builder.Services.AddGrpcClient<MessagesServerApi.MessagesServerApiClient>(o =>
            {
                o.Address = new Uri(builder.Configuration["MessagesService:Host"]);
            }).AddBarkFluffServiceInterceptors(() => new JwtClientInterceptor(builder.Configuration["MessagesService:Token"]));

        builder.Services.AddGrpcClient<UsersServerApi.UsersServerApiClient>(o =>
            {
                o.Address = new Uri(builder.Configuration["UsersService:Host"]);
            }).AddBarkFluffServiceInterceptors(() => new JwtClientInterceptor(builder.Configuration["UsersService:Token"]));

        builder.Services.AddMassTransit(x =>
        {
            x.AddConsumer<SessionRevokedConsumer>();
            x.AddConsumer<ChatMemberKickedConsumer>();
            x.AddConsumer<CallEventDeliveryConsumer>();

            x.UsingRabbitMq((context, cfg) =>
            {
                cfg.ConfigureBarkFluffRabbitMqHost(builder.Configuration);

                cfg.ReceiveEndpoint($"session-revoked-calls-{InstanceId.Current}", e =>
                {
                    e.AutoDelete = true;
                    e.Durable = false;
                    e.ConfigureConsumer<SessionRevokedConsumer>(context);
                });

                cfg.ReceiveEndpoint("chat-member-kicked-calls", e =>
                {
                    e.ConfigureConsumer<ChatMemberKickedConsumer>(context);
                });

                // Fan-out: каждый инстанс получает копию события звонка и доставляет своим
                // локальным gRPC-подпискам (стрим клиента живёт на одном инстансе).
                cfg.ReceiveEndpoint($"call-event-delivery-{InstanceId.Current}", e =>
                {
                    e.AutoDelete = true;
                    e.Durable = false;
                    e.ConfigureConsumer<CallEventDeliveryConsumer>(context);
                });
            });
        });

        builder.Services.AddBarkFluffHealth();
        builder.Services.AddBarkFluffStartupGate();

        var app = builder.Build();

        using (var scope = app.Services.CreateScope())
        {
            var ctx = scope.ServiceProvider.GetRequiredService<CallsContext>();
            ctx.Database.Migrate();
        }

        if (app.Environment.IsDevelopment())
            app.MapGrpcReflectionService();
        app.UseRouting();

        app.UseXAuth();
        app.MapHealthEndpoints();

        app.MapGrpcService<CallsApiService>();

        app.MapLiveKitWebhook();

        var startupMetrics = app.Services.GetRequiredService<MetricsCollector>();
        startupMetrics.SetServiceStartedUnix();
        startupMetrics.Set("call_events_subscriptions_active", 0);

        app.Lifetime.ApplicationStopped.Register(Log.CloseAndFlush);
        app.Run();
    }
}
