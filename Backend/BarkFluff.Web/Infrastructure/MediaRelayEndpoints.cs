
namespace BarkFluff.Web.Infrastructure;

internal static class MediaRelayEndpoints
{
    // Именованный HttpClient для media-relay (Proxy-режим).
    const string MediaRelayClient = "media-relay";


    internal static void AddMediaRelay(this IServiceCollection services, bool isProxyMode)
    {
        // Media-relay (только Proxy-режим): файловые хосты ноды (files.barkfluff.com и т.п.)
        // недоступны из РФ напрямую, поэтому /media/{host}/... релеит их через себя.
        // Timeout бесконечный: время жизни ответа = время жизни соединения клиента
        // (большие видео на медленном канале); разрыв фиксирует отмена RequestAborted.
        if (isProxyMode)
        {
            services.AddHttpClient(MediaRelayClient, client => client.Timeout = Timeout.InfiniteTimeSpan)
                .ConfigurePrimaryHttpMessageHandler(() => new HttpClientHandler
                {
                    // Presigned-ссылки Minio могут отдавать редиректы — проксируем их как есть.
                    AllowAutoRedirect = false
                });
        }

    }

    internal static void MapMediaRelay(this WebApplication app, bool isProxyMode, string? allowedHosts)
    {
        var mediaHosts = ParseMediaHosts(allowedHosts);
        // Media-relay (только Proxy-режим): браузер не может грузить файлы ноды напрямую
        // (файловые хосты за Cloudflare) — /media/{host}/{path}?{presigned-подпись} релеится
        // через этот же Web. Range/If-Range пробрасываются, ответ стримится без буферизации.
        if (isProxyMode)
        {
            app.MapMethods("/media/{host}/{**path}", new[] { "GET", "HEAD" },
                async (string host, string path, HttpContext ctx, IHttpClientFactory httpClientFactory) =>
            {
                if (!mediaHosts.TryGetValue(host, out var scheme))
                {
                    ctx.Response.StatusCode = StatusCodes.Status403Forbidden;
                    return;
                }

                // path приходит из маршрута декодированным; кодируем каждый сегмент заново,
                // чтобы корректно пройти раундпроцент: '100%25.png' → '100%.png' → '100%25.png'.
                var encodedPath = string.Join("/", path.TrimStart('/').Split('/').Select(Uri.EscapeDataString));
                var upstreamUri = $"{scheme}://{host}/{encodedPath}{ctx.Request.QueryString}";
                using var upstreamRequest = new HttpRequestMessage(
                    HttpMethods.IsHead(ctx.Request.Method) ? HttpMethod.Head : HttpMethod.Get, upstreamUri);
                foreach (var header in new[] { "Range", "If-Range", "If-None-Match", "If-Modified-Since" })
                {
                    if (ctx.Request.Headers.ContainsKey(header))
                        upstreamRequest.Headers.TryAddWithoutValidation(header, ctx.Request.Headers[header].ToArray());
                }

                var client = httpClientFactory.CreateClient(MediaRelayClient);
                try
                {
                    using var upstream = await client.SendAsync(upstreamRequest, HttpCompletionOption.ResponseHeadersRead, ctx.RequestAborted);

                    ctx.Response.StatusCode = (int)upstream.StatusCode;
                    foreach (var header in new[] { "Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified", "Cache-Control", "Expires" })
                    {
                        var values = upstream.Headers.TryGetValues(header, out var responseValues)
                            ? responseValues
                            : upstream.Content.Headers.TryGetValues(header, out var contentValues) ? contentValues : null;
                        if (values is not null)
                            ctx.Response.Headers[header] = string.Join(", ", values);
                    }
                    // nginx спереди не должен буферизировать стриминг больших файлов
                    ctx.Response.Headers["X-Accel-Buffering"] = "no";

                    if (HttpMethods.IsHead(ctx.Request.Method))
                        return;

                    await upstream.Content.CopyToAsync(ctx.Response.Body, ctx.RequestAborted);
                }
                catch (Exception) when (ctx.RequestAborted.IsCancellationRequested)
                {
                    // Клиент оборвал загрузку — Kestrel прервёт ответ сам.
                }
                catch (HttpRequestException)
                {
                    if (!ctx.Response.HasStarted)
                        ctx.Response.StatusCode = StatusCodes.Status502BadGateway;
                }
            });
        }

    }

    /// <summary>
    /// Разбирает Web:Proxy:MediaHosts в host → scheme. Запись — хост (https по
    /// умолчанию) или явный 'http://host' / 'https://host' для стендов без TLS.
    /// </summary>
    static Dictionary<string, string> ParseMediaHosts(string? raw)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var entry in (raw ?? string.Empty).Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            if (entry.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
                result[entry["https://".Length..]] = "https";
            else if (entry.StartsWith("http://", StringComparison.OrdinalIgnoreCase))
                result[entry["http://".Length..]] = "http";
            else
                result[entry] = "https";
        }
        return result;
    }

}
