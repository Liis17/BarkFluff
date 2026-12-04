using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Endpoints;
using Barkfluff.AdminPanel.Middleware;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Services;


using BarkFluff.GrpcServer;
using BarkFluff.Proto.Bots;
using BarkFluff.Proto.FederationInternal;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Auth;
using BarkFluff.Shared.Identity;

using MassTransit;
using Microsoft.AspNetCore.HttpOverrides;
using System.Net;

namespace Barkfluff.AdminPanel;

public class Program
{
    public static readonly DateTime StartedAtUtc = DateTime.UtcNow;

    public static void Main(string[] args)
    {
        var builder = WebApplication.CreateBuilder(args);

        builder.WebHost.UseUrls("http://0.0.0.0:51888");

        // Allow larger uploads for mail attachments (default Kestrel limit is 30 MB; bump to 25 MB explicit for clarity)
        builder.WebHost.ConfigureKestrel(o => o.Limits.MaxRequestBodySize = 25 * 1024 * 1024);

        // Загружаем параметры из Settings service
        builder.LoadConfiguration(ServiceId.Unknown, requireValidSettings: false);

        // Env-переменные контейнера должны иметь приоритет над Settings service
        builder.Configuration.AddEnvironmentVariables();
        builder.AddBarkFluffSerilog("BarkFluff.AdminPanel");

        // Configure Settings
        builder.Services.Configure<TelegramSettings>(builder.Configuration.GetSection("Telegram"));
        builder.Services.Configure<AuthSettings>(builder.Configuration.GetSection("Auth"));
        builder.Services.Configure<LiteDbSettings>(builder.Configuration.GetSection(LiteDbSettings.SectionName));
        builder.Services.Configure<AuditDbSettings>(builder.Configuration.GetSection(AuditDbSettings.SectionName));
        builder.Services.Configure<SeqSettings>(builder.Configuration.GetSection(SeqSettings.SectionName));
        builder.Services.Configure<LogsCompressionSettings>(builder.Configuration.GetSection(LogsCompressionSettings.SectionName));
        builder.Services.Configure<MailSettings>(builder.Configuration.GetSection(MailSettings.SectionName));
        builder.Services.Configure<ForwardedHeadersOptions>(options =>
        {
            options.ForwardedHeaders = ForwardedHeaders.XForwardedFor | ForwardedHeaders.XForwardedProto;
            options.KnownIPNetworks.Clear();
            options.KnownProxies.Clear();
            options.KnownIPNetworks.Add(new System.Net.IPNetwork(IPAddress.Parse("172.16.0.0"), 12));
        });

        // Register LiteDB DbContexts as Singletons
        builder.Services.AddSingleton<TokenDbContext>();

        var metricsCacheSettings = builder.Configuration.GetSection(MetricsCacheSettings.SectionName).Get<MetricsCacheSettings>() ?? new MetricsCacheSettings();
        builder.Services.AddSingleton(metricsCacheSettings);
        builder.Services.AddSingleton<MetricsCacheDbContext>();
        builder.Services.AddSingleton<RemoteDockerDbContext>();
        builder.Services.AddSingleton<AuditDbContext>();
        builder.Services.AddSingleton<DeployJobDbContext>();

        // Register Services
        builder.Services.AddSingleton<PendingAuthService>();
        builder.Services.AddSingleton<TokenService>();
        builder.Services.AddSingleton<AdminService>();
        builder.Services.AddSingleton<AdminInvitationService>();
        builder.Services.AddSingleton<AuthService>();
        builder.Services.AddSingleton<StepUpService>();
        builder.Services.AddSingleton<AuditService>();
        builder.Services.AddScoped<UserSessionRevocationService>();
        builder.Services.AddScoped<UserSearchService>();
        builder.Services.AddScoped<UserDetailsService>();
        builder.Services.AddScoped<UserBadgeBatchService>();
        builder.Services.AddScoped<UserProfileMediaService>();
        builder.Services.AddScoped<NotificationTestService>();

        // Register HttpClient for SeqService
        builder.Services.AddHttpClient<SeqService>();
        builder.Services.AddMemoryCache();

        builder.Services.AddHttpClient<DockerRegistryService>(client =>
        {
            client.BaseAddress = new Uri("https://docker.barkfluff.com");
            client.Timeout = TimeSpan.FromSeconds(5);
        });

        // Liveness-пробы /ping: основные listener'ы сервисов — HTTP/2 без TLS (h2c, prior knowledge)
        builder.Services.AddHttpClient("health-probes", client =>
        {
            client.Timeout = TimeSpan.FromSeconds(3);
            client.DefaultRequestVersion = System.Net.HttpVersion.Version20;
            client.DefaultVersionPolicy = HttpVersionPolicy.RequestVersionExact;
        });

        // Пробы по HTTP/1.1 — для listener'ов с несколькими протоколами без ALPN (Web-шлюз)
        builder.Services.AddHttpClient("health-probes-http1", client =>
        {
            client.Timeout = TimeSpan.FromSeconds(3);
        });

        // Register LogsExportService as Singleton (in-memory job dictionary)
        builder.Services.AddSingleton<LogsExportService>();

        // Register LogsClearService as Singleton (in-memory job dictionary)
        builder.Services.AddSingleton<LogsClearService>();

        // Register S3BrowserService as Singleton
        builder.Services.AddSingleton<S3BrowserService>();

        builder.Services.AddSingleton<IDockerCommandRunner, DockerCommandRunner>();
        builder.Services.AddSingleton<DockerContainerNameResolver>();

        // Register DockerService as Singleton
        builder.Services.AddSingleton<DockerService>();

        // Register ComposeImageService as Singleton
        builder.Services.AddSingleton<ComposeImageService>();

        // Обновление без простоя (секция Deploy): выключено по умолчанию, проба готовности новой версии по сети панели
        builder.Services.Configure<DeployOptions>(builder.Configuration.GetSection(DeployOptions.SectionName));
        builder.Services.AddSingleton<ICandidateReadinessProbe, CandidateReadinessProbe>();

        // Register DeployJobService — серверная очередь деплой-операций (один потребитель: задачи сериализованы)
        builder.Services.AddSingleton<DeployJobService>();
        builder.Services.AddHostedService(sp => sp.GetRequiredService<DeployJobService>());

        // Register Remote Docker management services
        builder.Services.AddSingleton<IRemoteSshClient, SshNetRemoteSshClient>();
        builder.Services.AddSingleton<RemoteDockerService>();

        // Register MetricsCollectorService as background service
        builder.Services.AddHostedService<MetricsCollectorService>();

        // Register HealthCollectorService — фоновый сбор liveness-статусов (/ping + Docker + Seq)
        builder.Services.AddSingleton<HealthCollectorService>();
        builder.Services.AddHostedService(sp => sp.GetRequiredService<HealthCollectorService>());


        // Register MetricsLogCompressorService — ежедневное сжатие логов-метрик в Seq в 03:00 UTC
        builder.Services.AddSingleton<MetricsLogCompressorService>();
        builder.Services.AddHostedService(sp => sp.GetRequiredService<MetricsLogCompressorService>());
        // Register MailService as Singleton (IMAP connection pool per mailbox)
        builder.Services.AddSingleton<MailService>();

        // Register TelegramBotService as Singleton
        builder.Services.AddSingleton<TelegramBotService>();
        builder.Services.AddSingleton<IStepUpSender>(provider => provider.GetRequiredService<TelegramBotService>());

        // Also register it as Hosted Service
        builder.Services.AddHostedService(provider => provider.GetRequiredService<TelegramBotService>());

        // Register gRPC clients for Users and Files services
        builder.Services.AddGrpcClient<UsersServerApi.UsersServerApiClient>(o =>
        {
            o.Address = new Uri(builder.Configuration["UsersService:Host"] ?? "http://users:7001");
        }).AddInterceptor(() => new JwtClientInterceptor(builder.Configuration["UsersService:Token"] ?? string.Empty));

        builder.Services.AddGrpcClient<FilesServerApi.FilesServerApiClient>(o =>
        {
            o.Address = new Uri(builder.Configuration["FilesService:Host"] ?? "http://files:7005");
        })
        .AddInterceptor(() => new JwtClientInterceptor(builder.Configuration["FilesService:Token"] ?? string.Empty))
        .ConfigureChannel(o =>
        {
            // Оригинальные файлы изображений могут быть больше дефолтных 4 МБ
            o.MaxSendMessageSize = 20 * 1024 * 1024;    // 20 МБ
            o.MaxReceiveMessageSize = 20 * 1024 * 1024;  // 20 МБ
        });

        builder.Services.AddGrpcClient<IdentityServerApi.IdentityServerApiClient>(o =>
        {
            o.Address = new Uri(builder.Configuration["IdentityService:Host"] ?? "http://identity:7000");
        }).AddInterceptor(() => new JwtClientInterceptor(builder.Configuration["IdentityService:Token"] ?? string.Empty));

        builder.Services.AddGrpcClient<MessagesServerApi.MessagesServerApiClient>(o =>
        {
            o.Address = new Uri(builder.Configuration["MessagesService:Host"] ?? "http://messages:7007");
        }).AddInterceptor(() => new JwtClientInterceptor(builder.Configuration["MessagesService:Token"] ?? string.Empty));

        builder.Services.AddGrpcClient<BarkFluff.Proto.Configuration.ConfigurationApi.ConfigurationApiClient>(o =>
        {
            o.Address = new Uri(builder.Configuration["SettingsService:Host"]
                ?? builder.Configuration["ConfigurationService:Host"]
                ?? "http://settings:7003");
        });

        builder.Services.AddGrpcClient<BotsServerApi.BotsServerApiClient>(o =>
        {
            o.Address = new Uri(builder.Configuration["BotsService:Host"] ?? "http://bots:7027");
        }).AddInterceptor(() => new JwtClientInterceptor(builder.Configuration["BotsService:Token"] ?? string.Empty));

        builder.Services.AddGrpcClient<FederationInternalApi.FederationInternalApiClient>(o =>
        {
            o.Address = new Uri(builder.Configuration["FederationService:Host"] ?? "http://federation:7030");
        }).AddInterceptor(() => new JwtClientInterceptor(builder.Configuration["FederationService:Token"] ?? string.Empty));

        // MassTransit RabbitMQ — для публикации админских событий (push-рассылки и т.п.)
        builder.Services.AddMassTransit(x =>
        {
            x.UsingRabbitMq((ctx, cfg) =>
            {
                cfg.Host(builder.Configuration["RabbitMQ:Host"] ?? throw new InvalidOperationException("RabbitMQ:Host not configured"), "/", h =>
                {
                    h.Username(builder.Configuration["RabbitMQ:Username"] ?? throw new InvalidOperationException("RabbitMQ:Username not configured"));
                    h.Password(builder.Configuration["RabbitMQ:Password"] ?? throw new InvalidOperationException("RabbitMQ:Password not configured"));
                });
            });
        });

        // Configure and validate TelegramSettings
        builder.Services.AddOptions<TelegramSettings>()
            .PostConfigure(settings =>
            {
                // Parse admins from the string
                settings.ParsedAdmins = AdminUser.Parse(settings.Admins);

                // Validate that we have at least one admin
                if (settings.ParsedAdmins.Count == 0)
                {
                    throw new InvalidOperationException(
                        "No admins configured. Please set 'Telegram:Admins' in appsettings.json or via environment variable 'Telegram__Admins'. " +
                        "Format: 'userId:username'");
                }

                if (settings.ParsedAdmins.Count != 1)
                {
                    throw new InvalidOperationException(
                        "Exactly one 'Telegram:Admins' entry is required; it is the immutable owner identity.");
                }

                // Check for duplicate usernames
                var duplicateUsernames = settings.ParsedAdmins
                    .GroupBy(a => a.Username, StringComparer.OrdinalIgnoreCase)
                    .Where(g => g.Count() > 1)
                    .Select(g => g.Key)
                    .ToList();

                if (duplicateUsernames.Count > 0)
                {
                    throw new InvalidOperationException(
                        $"Duplicate admin usernames found: {string.Join(", ", duplicateUsernames)}");
                }

                // Check for duplicate user IDs
                var duplicateUserIds = settings.ParsedAdmins
                    .GroupBy(a => a.TelegramUserId)
                    .Where(g => g.Count() > 1)
                    .Select(g => g.Key.ToString())
                    .ToList();

                if (duplicateUserIds.Count > 0)
                {
                    throw new InvalidOperationException(
                        $"Duplicate admin Telegram user IDs found: {string.Join(", ", duplicateUserIds)}");
                }
            });

        var app = builder.Build();

        // Bootstrap the immutable owner from Telegram:Admins (idempotent).
        // Accepted administrators are persisted in LiteDB and are not removed here.
        app.Services.GetRequiredService<AdminService>().EnsureBootstrapped();

        // Configure the pipeline
        app.UseForwardedHeaders();
        app.UseHttpsRedirection();
        app.UseWebSockets();

        // Keep the legacy favicon URL backed by the shared icon pack.
        app.MapGet("/favicon.ico", async context =>
        {
            var filePath = Path.Combine(AppContext.BaseDirectory, "Pages", "v2", "assets", "icons", "adminpanel.svg");
            if (File.Exists(filePath))
            {
                context.Response.ContentType = "image/svg+xml";
                await context.Response.SendFileAsync(filePath);
            }
            else
            {
                context.Response.StatusCode = StatusCodes.Status404NotFound;
            }
        });

        // Add Token Authentication Middleware
        app.UseTokenAuth();

        // Map Auth Endpoints
        app.MapAuthEndpoints();

        // Map StepUp Endpoints (Telegram-подтверждение критических действий)
        app.MapStepUpEndpoints();

        // Map Admins Endpoints (управление ролями)
        app.MapAdminsEndpoints();

        // Map Audit Endpoints (аудит-лог критических действий)
        app.MapAuditEndpoints();

        // Map Seq Endpoints
        app.MapSeqEndpoints();

        // Map Health Endpoints (liveness-обзор платформы из кэша HealthCollectorService)
        app.MapHealthEndpoints();

        // Map Logs Export Endpoints
        app.MapLogsExportEndpoints();

        // Map Logs Clear Endpoints
        app.MapLogsClearEndpoints();

        // Map Logs Compression Endpoints (ручной триггер ежедневного сжатия метрик)
        app.MapLogsCompressionEndpoints();

        // Map Docker Endpoints
        app.MapDockerEndpoints();

        // Map Badges Endpoints
        app.MapBadgesEndpoints();

        // Map Stickers Endpoints
        app.MapStickersEndpoints();

        // Map Users Endpoints
        app.MapUsersEndpoints();

        // Map Chats Endpoints (для command palette)
        app.MapChatsEndpoints();

        // Map Files Endpoints (для command palette)
        app.MapFilesEndpoints();

        // Map Bots Endpoints
        app.MapBotsEndpoints();

        // Map Federation Endpoints
        app.MapFederationEndpoints();

        // Map Configuration Endpoints
        app.MapConfigurationEndpoints();

        // Map Reserved Names Endpoints
        app.MapReservedNamesEndpoints();

        // Map S3 Browser Endpoints
        app.MapS3BrowserEndpoints();

        // Map Remote Docker Endpoints
        app.MapRemoteDockerEndpoints();

        // Map Notifications Endpoints (push-рассылки)
        app.MapNotificationsEndpoints();

        // Map Mail Endpoints (IMAP/SMTP для служебных ящиков)
        app.MapMailEndpoints();

        // Static assets (md3.css, sidebar.js) for the MD3 pages, referenced as /assets/*
        app.UseStaticFiles(new StaticFileOptions
        {
            FileProvider = new Microsoft.Extensions.FileProviders.PhysicalFileProvider(
                Path.Combine(AppContext.BaseDirectory, "Pages", "v2", "assets")),
            RequestPath = "/assets"
        });

        // Root path routing based on auth (MD3 pages live in Pages/v2)
        app.MapGet("/", async context =>
        {
            var token = context.Items["AuthToken"] as Barkfluff.AdminPanel.Models.AuthToken;
            if (token != null)
                await ServeHtmlFile(context, Path.Combine("v2", "dashboard.html"));
            else
                await ServeHtmlFile(context, Path.Combine("v2", "Login.html"));
        });

        // Page routes — serve the MD3 (v2) pages.
        // Pages with restricted access redirect to the dashboard when the admin lacks the permission.
        app.MapGet("/services", async context => await ServeHtmlFile(context, Path.Combine("v2", "services.html")));
        app.MapGet("/logs", async context => await ServeHtmlFile(context, Path.Combine("v2", "logs.html")));
        app.MapGet("/badges", RequirePagePermission(AdminPermissions.BadgesManage, "badges.html"));
        app.MapGet("/stickers", RequirePagePermission(AdminPermissions.StickersManage, "stickers.html"));
        app.MapGet("/bots", RequirePagePermission(AdminPermissions.BotsManage, "bots.html"));
        app.MapGet("/federation", RequirePagePermission(AdminPermissions.FederationManage, "federation.html"));
        app.MapGet("/users", RequirePagePermission(AdminPermissions.UsersRead, "users.html"));
        app.MapGet("/notifications", RequirePagePermission(AdminPermissions.NotificationsManage, "notifications.html"));
        app.MapGet("/mail", RequirePagePermission(AdminPermissions.MailManage, "mail.html"));
        app.MapGet("/configuration", RequirePagePermission(AdminPermissions.ConfigRead, "configuration.html"));
        app.MapGet("/settings", RequirePagePermission(AdminPermissions.ConfigRead, "configuration.html"));
        app.MapGet("/s3-storage", RequirePagePermission(AdminPermissions.ConfigRead, "s3-storage.html"));
        app.MapGet("/s3-browser", RequirePagePermission(AdminPermissions.S3Browse, "s3-browser.html"));
        app.MapGet("/admins", RequirePagePermission(AdminPermissions.AdminsRoles, "admins.html"));
        app.MapGet("/audit", RequirePagePermission(AdminPermissions.AuditRead, "audit.html"));
        app.MapGet("/restarting", async context => await ServeHtmlFile(context, Path.Combine("v2", "restarting.html")));
        app.MapGet("/updating", async context => await ServeHtmlFile(context, Path.Combine("v2", "updating.html")));

        app.Run();
    }

    private static Func<HttpContext, Task> RequirePagePermission(string permission, string page)
    {
        return async context =>
        {
            if (!context.HasPermission(permission))
            {
                context.Response.Redirect("/");
                return;
            }

            await ServeHtmlFile(context, Path.Combine("v2", page));
        };
    }

    // Helper function to serve HTML files
    private static async Task ServeHtmlFile(HttpContext context, string fileName)
    {
        var pagesPath = Path.Combine(AppContext.BaseDirectory, "Pages");
        var filePath = Path.Combine(pagesPath, fileName);

        context.Response.Headers.CacheControl = "no-store";
        context.Response.Headers["X-Admin-Panel-Started-At"] = StartedAtUtc.ToString("o");

        if (!File.Exists(filePath))
        {
            context.Response.StatusCode = StatusCodes.Status404NotFound;
            await context.Response.WriteAsync($"Page not found: {fileName}");
            return;
        }

        context.Response.ContentType = "text/html; charset=utf-8";
        var content = await File.ReadAllTextAsync(filePath);
        content = content.Replace("{{SERVER_STARTED_AT_UTC}}", StartedAtUtc.ToString("o"));
        await context.Response.WriteAsync(content);
    }
}

// Settings classes
public class TelegramSettings
{
    public const string SectionName = "Telegram";
    public string BotToken { get; set; } = string.Empty;
    public TelegramProxySettings Proxy { get; set; } = new();

    /// <summary>
    /// String containing the single owner in format "userId:username".
    /// The parser still accepts the historical comma-separated form so startup
    /// can report a clear multiple-owner configuration error.
    /// </summary>
    public string Admins { get; set; } = string.Empty;

    /// <summary>
    /// Parsed list of admins from the Admins string
    /// </summary>
    public List<AdminUser> ParsedAdmins { get; set; } = new();

    /// <summary>
    /// Legacy property for backward compatibility during migration
    /// </summary>
    [Obsolete("Use ParsedAdmins instead")]
    public List<long> AdminUserIds => ParsedAdmins.Select(a => a.TelegramUserId).ToList();
}

public class TelegramProxySettings
{
    public string Url { get; set; } = string.Empty;
    public string? Username { get; set; }
    public string? Password { get; set; }
}

public class AdminUser
{
    public long TelegramUserId { get; set; }
    public string Username { get; set; } = string.Empty;

    public AdminUser(long telegramUserId, string username)
    {
        TelegramUserId = telegramUserId;
        Username = username;
    }

    /// <summary>
    /// Parse a string in format "userId:username" (or the historical comma-separated form).
    /// </summary>
    public static List<AdminUser> Parse(string adminsString)
    {
        var result = new List<AdminUser>();

        if (string.IsNullOrWhiteSpace(adminsString))
            return result;

        var parts = adminsString.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);

        foreach (var part in parts)
        {
            var keyValue = part.Split(':', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            if (keyValue.Length != 2)
                throw new InvalidOperationException($"Invalid admin format: '{part}'. Expected format: 'userId:username'");

            if (!long.TryParse(keyValue[0], out var userId))
                throw new InvalidOperationException($"Invalid Telegram user ID: '{keyValue[0]}' in '{part}'");

            result.Add(new AdminUser(userId, keyValue[1]));
        }

        return result;
    }
}

public static class TelegramSettingsExtensions
{
    /// <summary>
    /// Checks if the given Telegram user ID is an admin
    /// </summary>
    public static bool IsAdmin(this TelegramSettings settings, long telegramUserId)
    {
        return settings.ParsedAdmins.Any(a => a.TelegramUserId == telegramUserId);
    }

    /// <summary>
    /// Gets an admin by their Telegram user ID
    /// </summary>
    public static AdminUser? GetAdminByTelegramId(this TelegramSettings settings, long telegramUserId)
    {
        return settings.ParsedAdmins.FirstOrDefault(a => a.TelegramUserId == telegramUserId);
    }

    /// <summary>
    /// Gets an admin by their username
    /// </summary>
    public static AdminUser? GetAdminByUsername(this TelegramSettings settings, string username)
    {
        return settings.ParsedAdmins.FirstOrDefault(a => a.Username.Equals(username, StringComparison.OrdinalIgnoreCase));
    }

    /// <summary>
    /// Gets the username for a Telegram user ID (if they are an admin)
    /// </summary>
    public static string? GetUsername(this TelegramSettings settings, long telegramUserId)
    {
        return settings.ParsedAdmins.FirstOrDefault(a => a.TelegramUserId == telegramUserId)?.Username;
    }
}

public class AuthSettings
{
    public const string SectionName = "Auth";
    public int TokenExpirationDays { get; set; } = 3;
    public int PendingRequestTimeoutMinutes { get; set; } = 10;
}
