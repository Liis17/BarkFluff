using BarkFluff.GrpcServer;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Shared.Identity;
using BarkFluff.Web.Infrastructure;

using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.HttpOverrides;
using Microsoft.AspNetCore.Server.Kestrel.Core;

using Serilog;

using System.Net;

var builder = WebApplication.CreateBuilder(args);

// Web:Mode = Node (по умолчанию) — хост ноды: все кластеры сервисов, статика, upload.
//            Shell — глобальный web.barkfluff.com: только статика + прокси Navigator.
//            Proxy — зеркало одной ноды на доступном из РФ хосте: статика + pass-through
//            всего трафика (gRPC-Web, upload, ping) на публичный Web-шлюз ноды за
//            Cloudflare + media-relay файловых хостов (Web:Proxy:*).
// Читаем ДО LoadConfiguration: env-переменные CreateBuilder подхватывает сам.
var webMode = builder.Configuration["Web:Mode"];
var isShellMode = string.Equals(webMode, "Shell", StringComparison.OrdinalIgnoreCase);
var isProxyMode = string.Equals(webMode, "Proxy", StringComparison.OrdinalIgnoreCase);

// Шелл и прокси живут вне ноды, рядом с ними нет Settings-сервиса, а
// LoadConfiguration падает без ретраев при недоступном сервисе — поэтому в этих
// режимах его пропускаем и берём конфигурацию только из env/appsettings (тот же
// осознанный выход из платформенного шаблона, что у BarkFluff.Navigator).
if (!isShellMode && !isProxyMode)
    builder.LoadConfiguration(ServiceId.Web);

// Env-переменные контейнера должны иметь приоритет над Settings service
builder.Configuration.AddEnvironmentVariables();

builder.AddBarkFluffSerilog("BarkFluff.Web");

var port = int.TryParse(builder.Configuration["RunSettings:Port"], out var p) ? p : 7016;
builder.WebHost.ConfigureKestrel(options =>
{
    options.ListenAnyIP(port, listenOptions =>
    {
        listenOptions.Protocols = HttpProtocols.Http1AndHttp2;
    });
});

builder.Services.AddBarkFluffMetrics("BarkFluff.Web");

// CORS — веб-клиент раздаётся с глобального web.barkfluff.com, а gRPC-Web ходит
// напрямую в ноду, поэтому origin вызывающего заранее неизвестен и список не ведём.
//
// AllowCredentials не нужен: токен идёт заголовком x-auth-token, куки в API не
// участвуют — значит CSRF нерелевантен, а AllowAnyOrigin допустим. API ноды и так
// публичный и защищён токеном.
//
// AllowAnyHeader вместо списка: он рассинхронизировался с клиентом (разрешался
// x-os, а метадата шлёт x-os-name) и same-origin это не выявлял — preflight'а не было.
//
// Preflight кэшируем на сутки, иначе каждый unary-вызов удваивает RTT.
builder.Services.AddCors(o => o.AddDefaultPolicy(p => p
    .AllowAnyOrigin()
    .WithMethods("GET", "POST", "OPTIONS")
    .AllowAnyHeader()
    .SetPreflightMaxAge(TimeSpan.FromHours(24))
    .WithExposedHeaders(
        "grpc-status",
        "grpc-message",
        "grpc-status-details-bin",
        "x-error-code")));

// Доверенные reverse-proxy (nginx, Docker internal networks) — источник X-Forwarded-For.
builder.Services.Configure<ForwardedHeadersOptions>(options =>
{
    options.ForwardedHeaders = ForwardedHeaders.XForwardedFor | ForwardedHeaders.XForwardedProto;
    options.KnownNetworks.Clear();
    options.KnownProxies.Clear();
    // Docker bridge / internal networks
    options.KnownNetworks.Add(new Microsoft.AspNetCore.HttpOverrides.IPNetwork(IPAddress.Parse("172.16.0.0"), 12));
    options.KnownNetworks.Add(new Microsoft.AspNetCore.HttpOverrides.IPNetwork(IPAddress.Parse("10.0.0.0"), 8));
    options.KnownNetworks.Add(new Microsoft.AspNetCore.HttpOverrides.IPNetwork(IPAddress.Parse("192.168.0.0"), 16));
    options.KnownProxies.Add(IPAddress.Loopback);
    options.KnownProxies.Add(IPAddress.IPv6Loopback);
});

builder.Services.AddWebGateway(builder.Configuration, isShellMode, isProxyMode);
builder.Services.AddMediaRelay(isProxyMode);

builder.Services.AddHealthChecks();

builder.Services.AddBarkFluffHealth();
builder.Services.AddBarkFluffStartupGate();

var app = builder.Build();

// Kestrel по умолчанию ограничивает тело запроса примерно 28.6 МБ.
// Поднимаем лимит только для проксируемой HTTP-загрузки, до первого чтения тела.
app.Use((ctx, next) =>
{
    if (HttpMethods.IsPost(ctx.Request.Method) &&
        ctx.Request.Path.StartsWithSegments("/api/files/upload"))
    {
        var maxRequestBodySize = ctx.Features.Get<IHttpMaxRequestBodySizeFeature>();
        if (maxRequestBodySize is { IsReadOnly: false })
            maxRequestBodySize.MaxRequestBodySize = 512L * 1024 * 1024;
    }

    return next();
});

// Применяем X-Forwarded-For/-Proto только от доверенных прокси (см. KnownNetworks выше).
// После этого ctx.Connection.RemoteIpAddress = реальный IP клиента; подделать нельзя.
app.UseForwardedHeaders();

// Логирование и метрики HTTP-запросов
app.Use(async (ctx, next) =>
{
    var metrics = ctx.RequestServices.GetRequiredService<MetricsCollector>();
    metrics.Increment("http_requests_total");

    var logger = ctx.RequestServices.GetRequiredService<ILogger<Program>>();
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "unknown";

    logger.LogDebug("HTTP {Method} {Path} от {IP}", ctx.Request.Method, ctx.Request.Path, ip);

    try
    {
        await next();
    }
    catch (Exception ex)
    {
        metrics.Increment("http_requests_errors");
        logger.LogError(ex, "Ошибка при обработке {Method} {Path}", ctx.Request.Method, ctx.Request.Path);
        throw;
    }
});

app.UseCors();

// Стандартные security-заголовки для всех ответов.
app.Use(async (ctx, next) =>
{
    ctx.Response.OnStarting(() =>
    {
        var h = ctx.Response.Headers;
        if (!h.ContainsKey("X-Content-Type-Options")) h["X-Content-Type-Options"] = "nosniff";
        if (!h.ContainsKey("Referrer-Policy")) h["Referrer-Policy"] = "same-origin";
        if (!h.ContainsKey("X-Frame-Options")) h["X-Frame-Options"] = "DENY";
        return Task.CompletedTask;
    });
    await next();
});

app.UseGrpcWebGateway(isProxyMode);

app.UseWebClientStaticFiles();

app.MapHealthChecks("/health");
app.MapHealthEndpoints();

app.MapWebClientEndpoints(isShellMode, isProxyMode);
app.MapMediaRelay(isProxyMode, builder.Configuration["Web:Proxy:MediaHosts"]);

app.MapReverseProxy();

app.MapWebClientFallback();

app.Lifetime.ApplicationStopped.Register(Log.CloseAndFlush);
app.Run();
