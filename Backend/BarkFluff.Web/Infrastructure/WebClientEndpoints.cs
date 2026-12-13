using System.Text;
using System.Text.Json;

namespace BarkFluff.Web.Infrastructure;

internal static class WebClientEndpoints
{
    internal static void UseWebClientStaticFiles(this WebApplication app)
    {
        app.UseStaticFiles(new StaticFileOptions
        {
            OnPrepareResponse = context =>
            {
                var path = context.Context.Request.Path.Value ?? string.Empty;
                if (path.StartsWith("/js/app/app-", StringComparison.Ordinal) && path.EndsWith(".js", StringComparison.Ordinal))
                {
                    context.Context.Response.Headers.CacheControl = "public, max-age=31536000, immutable";
                }
                else if (path == "/js/app/app-manifest.json")
                {
                    context.Context.Response.Headers.CacheControl = "no-store";
                }
                else
                {
                    // Остальная статика раздаётся под фиксированными именами (proto- и vendor-бандлы,
                    // css, словари i18n). Без заголовка браузер кэширует их по эвристике и может
                    // держать старую версию часами. no-cache оставляет файл в кэше, но обязывает
                    // проверять ETag — обновление приходит с ближайшим 200, а не с ручным бампом.
                    context.Context.Response.Headers.CacheControl = "no-cache";
                }
            }
        });

    }

    internal static void MapWebClientEndpoints(this WebApplication app, bool isShellMode, bool isProxyMode)
    {
        // Firebase web configuration and the VAPID key are public client identifiers.
        // Service-account credentials deliberately remain exclusive to CloudMessaging.
        // В Proxy-режиме эндпоинт не маппится локально: catch-all маршрут уводит его на
        // Web-шлюз ноды, и service worker прокси-домена получает конфигурацию origin-ноды.
        if (!isProxyMode)
        {
            app.MapGet("/pwa-config.js", (HttpContext ctx, IConfiguration configuration) =>
            {
                ctx.Response.Headers.CacheControl = "no-store";
                var firebase = configuration.GetSection("Web:Push:Firebase");
                var vapidKey = configuration["Web:Push:VapidKey"];
                var apiKey = firebase["ApiKey"];
                var authDomain = firebase["AuthDomain"];
                var projectId = firebase["ProjectId"];
                var messagingSenderId = firebase["MessagingSenderId"];
                var appId = firebase["AppId"];

                if (new[] { vapidKey, apiKey, authDomain, projectId, messagingSenderId, appId }
                    .Any(string.IsNullOrWhiteSpace))
                {
                    return Results.Text("self.BF_PWA_CONFIG = null;", "application/javascript", Encoding.UTF8);
                }

                var script = "self.BF_PWA_CONFIG = " + JsonSerializer.Serialize(new
                {
                    firebase = new
                    {
                        apiKey,
                        authDomain,
                        projectId,
                        storageBucket = firebase["StorageBucket"] ?? string.Empty,
                        messagingSenderId,
                        appId
                    },
                    vapidKey
                }) + ";";
                return Results.Text(script, "application/javascript", Encoding.UTF8);
            });
        }

        // Режим хоста для клиента: нода отдаёт себя как единственную (pinned),
        // глобальный шелл заставляет выбрать ноду и проксирует Navigator,
        // прокси-зеркало фиксирует ноду и помечается proxied (клиент оборачивает
        // файловые ссылки в /media/relay на этом же хосте).
        app.MapGet("/node-config.js", (HttpContext ctx) =>
        {
            ctx.Response.Headers.CacheControl = "no-store";
            var script = "self.BF_NODE_CONFIG = " + JsonSerializer.Serialize(new
            {
                pinned = !isShellMode,
                navigatorProxy = isShellMode,
                proxied = isProxyMode
            }) + ";";
            return Results.Text(script, "application/javascript", Encoding.UTF8);
        });

        app.MapGet("/messenger", (IWebHostEnvironment env) =>
            Results.File(Path.Combine(env.WebRootPath, "messenger.html"), "text/html"));

        // Ссылка на набор стикеров: мессенджер открывает окно набора по параметру ?stickers=.
        app.MapGet("/addstickers/{shortName}", (string shortName) =>
            Results.Redirect("/messenger?stickers=" + Uri.EscapeDataString(shortName)));

    }

    internal static void MapWebClientFallback(this WebApplication app)
    {
        // Fallback: SPA отдаётся для любого URL, КРОМЕ /api/*, /health и /ping —
        // чтобы неверный HTTP-метод на upload/health/ping не маскировался index.html.
        app.MapFallback(async (HttpContext ctx, IWebHostEnvironment env) =>
        {
            var path = ctx.Request.Path.Value ?? string.Empty;
            if (path.StartsWith("/api/", StringComparison.OrdinalIgnoreCase)
                || path.Equals("/health", StringComparison.OrdinalIgnoreCase)
                || path.Equals("/ping", StringComparison.OrdinalIgnoreCase)
                || path.StartsWith("/ping/", StringComparison.OrdinalIgnoreCase))
            {
                ctx.Response.StatusCode = StatusCodes.Status404NotFound;
                return;
            }
            await Results.File(Path.Combine(env.WebRootPath, "index.html"), "text/html").ExecuteAsync(ctx);
        });

    }
}
