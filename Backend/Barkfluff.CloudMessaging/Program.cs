using Barkfluff.CloudMessaging.Consumers;
using Barkfluff.CloudMessaging.BackgroundServices;
using Barkfluff.CloudMessaging.Services;

using BarkFluff.GrpcServer;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Auth;
using BarkFluff.Shared.Identity;

using MassTransit;

using Serilog;

var builder = WebApplication.CreateBuilder(args);

builder.LoadConfiguration(ServiceId.CloudMessaging);
builder.AddBarkFluffSerilog("BarkFluff.CloudMessaging");
builder.Services.AddBarkFluffMetrics("BarkFluff.CloudMessaging");
builder.SetRunningAddress(builder.Configuration);

// Firebase service
builder.Services.AddSingleton<FirebaseService>();

// gRPC клиент к Users сервису
builder.Services.AddGrpcClient<UsersServerApi.UsersServerApiClient>(o =>
    {
        o.Address = new Uri(builder.Configuration["UsersService:Host"] ?? throw new InvalidOperationException("UsersService:Host not configured"));
    })
    .AddBarkFluffServiceInterceptors(() => new JwtClientInterceptor(builder.Configuration["UsersService:Token"] ?? throw new InvalidOperationException("UsersService:Token not configured")));

// gRPC клиент к Messages сервису
builder.Services.AddGrpcClient<MessagesApi.MessagesApiClient>(o =>
    {
        o.Address = new Uri(builder.Configuration["MessagesService:Host"] ?? throw new InvalidOperationException("MessagesService:Host not configured"));
    })
    .AddBarkFluffServiceInterceptors(() => new JwtClientInterceptor(builder.Configuration["MessagesService:Token"] ?? throw new InvalidOperationException("MessagesService:Token not configured")));

// gRPC client к внутреннему API Messages для durable push работы.
builder.Services.AddGrpcClient<MessagesServerApi.MessagesServerApiClient>(o =>
    {
        o.Address = new Uri(builder.Configuration["MessagesService:Host"] ?? throw new InvalidOperationException("MessagesService:Host not configured"));
    })
    .AddBarkFluffServiceInterceptors(() => new JwtClientInterceptor(
        !string.IsNullOrWhiteSpace(builder.Configuration["MessagesService:NotificationToken"])
            ? builder.Configuration["MessagesService:NotificationToken"]!
            : builder.Configuration["MessagesService:Token"] ?? throw new InvalidOperationException("MessagesService:Token not configured")));

builder.Services.AddTransient<NotificationSnapshots>();
builder.Services.AddHostedService<ReliableChatPushDispatcher>();

// MassTransit RabbitMQ
builder.Services.AddMassTransit(x =>
{
    x.AddConsumer<PushNotificationConsumer>();
    x.AddConsumer<DismissPushConsumer>();
    x.AddConsumer<NotificationUpdateConsumer>();
    x.AddConsumer<AdminBroadcastConsumer>();
    x.AddConsumer<IncomingCallPushConsumer>();
    x.AddConsumer<CallDismissPushConsumer>();
    x.AddConsumer<PrivateChatInvitePushConsumer>();
    x.AddConsumer<NewEncryptedMessagePushConsumer>();
    x.AddConsumer<NewSecretMessagePushConsumer>();
    x.AddConsumer<ReliableChatPushEnqueueConsumer>();

    x.UsingRabbitMq((context, cfg) =>
    {
        cfg.Host(builder.Configuration["RabbitMQ:Host"] ?? throw new InvalidOperationException("RabbitMQ:Host not configured"), "/", h =>
        {
            h.Username(builder.Configuration["RabbitMQ:Username"] ?? throw new InvalidOperationException("RabbitMQ:Username not configured"));
            h.Password(builder.Configuration["RabbitMQ:Password"] ?? throw new InvalidOperationException("RabbitMQ:Password not configured"));
        });

        cfg.ReceiveEndpoint("push-notifications-handler", e =>
        {
            e.ConfigureConsumer<PushNotificationConsumer>(context);
        });

        cfg.ReceiveEndpoint("chat-notification-updates-handler", e =>
        {
            e.UseMessageRetry(r => r.Intervals(TimeSpan.FromSeconds(1), TimeSpan.FromSeconds(5)));
            e.ConfigureConsumer<NotificationUpdateConsumer>(context);
        });

        cfg.ReceiveEndpoint("dismiss-push-handler", e =>
        {
            e.ConfigureConsumer<DismissPushConsumer>(context);
        });

        cfg.ReceiveEndpoint("admin-broadcast-handler", e =>
        {
            e.ConfigureConsumer<AdminBroadcastConsumer>(context);
        });

        cfg.ReceiveEndpoint("incoming-call-push-handler", e =>
        {
            e.ConfigureConsumer<IncomingCallPushConsumer>(context);
        });

        cfg.ReceiveEndpoint("call-dismiss-push-handler", e =>
        {
            e.ConfigureConsumer<CallDismissPushConsumer>(context);
        });

        cfg.ReceiveEndpoint("private-chat-invite-push-handler", e =>
        {
            e.ConfigureConsumer<PrivateChatInvitePushConsumer>(context);
        });

        cfg.ReceiveEndpoint("new-encrypted-message-push-handler", e =>
        {
            e.ConfigureConsumer<NewEncryptedMessagePushConsumer>(context);
        });

        cfg.ReceiveEndpoint("new-secret-message-push-handler", e =>
        {
            e.ConfigureConsumer<NewSecretMessagePushConsumer>(context);
        });

        cfg.ReceiveEndpoint("reliable-chat-push-enqueue-handler", e =>
        {
            e.Durable = true;
            e.AutoDelete = false;
            e.SetQueueArgument("x-message-ttl", (int)TimeSpan.FromMinutes(15).TotalMilliseconds);
            e.ConfigureConsumer<ReliableChatPushEnqueueConsumer>(context);
        });
    });
});

builder.Services.AddBarkFluffHealth();
builder.Services.AddBarkFluffStartupGate();

var app = builder.Build();

app.MapHealthEndpoints();

app.Lifetime.ApplicationStopped.Register(Log.CloseAndFlush);
app.Run();
