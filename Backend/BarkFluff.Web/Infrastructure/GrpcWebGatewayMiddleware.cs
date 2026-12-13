using Microsoft.AspNetCore.Http.Features;
using System.Text;

namespace BarkFluff.Web.Infrastructure;

internal static class GrpcWebGatewayMiddleware
{
    internal static void UseGrpcWebGateway(this WebApplication app, bool isProxyMode)
    {
        // gRPC-Web ↔ gRPC конвертация для YARP.
        //
        // Браузер отправляет application/grpc-web-text (base64, HTTP/1.1).
        // YARP форвардит как application/grpc (бинарный, HTTP/2) в бэкенд-сервисы.
        //
        // Grpc.AspNetCore.Web не работает с YARP: middleware не декодирует тело запроса,
        // поэтому реализуем конвертацию вручную.
        //
        // Запрос: base64-декодируем тело, меняем Content-Type на application/grpc.
        // Ответ: каждый data-frame сразу кодируется и отправляется клиенту (поддержка
        //         server-streaming). Trailer-frame добавляется при завершении потока.
        // Защита от гигантских grpc-web-text тел: 4 МБ с запасом на base64-оверхед.
        const long MAX_GRPC_WEB_REQUEST_BYTES = 4L * 1024 * 1024;

        app.Use(async (ctx, next) =>
        {
            // Proxy-режим: grpc-web-text уходит на Web-шлюз ноды без изменений — base64
            // конвертацию делает удалённый шлюз, для Cloudflare это обычный HTTPS-запрос.
            if (isProxyMode)
            {
                await next();
                return;
            }

            var ct = ctx.Request.ContentType ?? "";
            var isGrpcWebText = ct.StartsWith("application/grpc-web-text", StringComparison.OrdinalIgnoreCase);
            var isGrpcWeb = isGrpcWebText || ct.StartsWith("application/grpc-web", StringComparison.OrdinalIgnoreCase);

            if (!isGrpcWeb)
            {
                await next();
                return;
            }

            if (ctx.Request.ContentLength.HasValue && ctx.Request.ContentLength.Value > MAX_GRPC_WEB_REQUEST_BYTES)
            {
                ctx.Response.StatusCode = StatusCodes.Status413PayloadTooLarge;
                return;
            }

            // --- ЗАПРОС: декодируем base64 тело ---
            if (isGrpcWebText)
            {
                using var reqMs = new MemoryStream();
                await ctx.Request.Body.CopyToAsync(reqMs);
                if (reqMs.Length > MAX_GRPC_WEB_REQUEST_BYTES)
                {
                    ctx.Response.StatusCode = StatusCodes.Status413PayloadTooLarge;
                    return;
                }
                var b64 = Encoding.ASCII.GetString(reqMs.ToArray()).TrimEnd();
                if (b64.Length % 4 != 0)
                    b64 += new string('=', 4 - b64.Length % 4);
                var decoded = Convert.FromBase64String(b64);
                ctx.Request.Body = new MemoryStream(decoded);
                ctx.Request.ContentLength = decoded.Length;
            }
            ctx.Request.ContentType = "application/grpc";

            // --- ОТВЕТ: потоковая конвертация gRPC → gRPC-Web ---
            var originalResponseBody = ctx.Response.Body;
            var originalTrailersFeature = ctx.Features.Get<IHttpResponseTrailersFeature>();
            var grpcWebTrailersFeature = new GrpcWebResponseTrailersFeature();
            // Входящий HTTP/1.1 может не поддерживать response trailers. Буферный feature
            // заставляет YARP скопировать сюда трейлеры backend gRPC/HTTP2 для trailer-frame.
            ctx.Features.Set<IHttpResponseTrailersFeature>(grpcWebTrailersFeature);

            // Перехватываем grpc-трейлеры, которые YARP продвигает в заголовки ответа
            var promotedTrailers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            ctx.Response.OnStarting(() =>
            {
                foreach (var key in new[] { "grpc-status", "grpc-message", "grpc-status-details-bin", "x-error-code" })
                {
                    if (ctx.Response.Headers.TryGetValue(key, out var val))
                    {
                        promotedTrailers[key] = val.ToString();
                        ctx.Response.Headers.Remove(key);
                    }
                }
                ctx.Response.Headers["Content-Type"] = isGrpcWebText
                    ? "application/grpc-web-text+proto"
                    : "application/grpc-web+proto";
                ctx.Response.Headers.Remove("Content-Length");
                // Запрещаем nginx буферизировать ответ — критично для server-streaming
                ctx.Response.Headers["X-Accel-Buffering"] = "no";
                // Нельзя позволять промежуточным прокси сжимать/преобразовывать
                // gRPC-Web server-stream: это может превратить live-ответ в буфер.
                ctx.Response.Headers["Cache-Control"] = "no-cache, no-transform";
                return Task.CompletedTask;
            });

            // Подменяем Response.Body на потоковый враппер, который каждый Write
            // сразу кодирует в base64 (для grpc-web-text) и пишет в оригинальный поток.
            // Это критично для server-streaming: данные приходят по частям.
            var grpcWebStream = new GrpcWebResponseStream(originalResponseBody, isGrpcWebText);
            ctx.Response.Body = grpcWebStream;

            // Отключаем буферизацию ответа для потокового режима
            var bufferingFeature = ctx.Features.Get<IHttpResponseBodyFeature>();
            bufferingFeature?.DisableBuffering();

            try
            {
                await next();
            }
            finally
            {
                ctx.Response.Body = originalResponseBody;
                ctx.Features.Set<IHttpResponseTrailersFeature>(originalTrailersFeature);
            }

            // Собираем трейлеры и отправляем trailer-frame
            var trailerHeaders = new Dictionary<string, string>(promotedTrailers, StringComparer.OrdinalIgnoreCase);
            foreach (var kvp in grpcWebTrailersFeature.Trailers)
            {
                trailerHeaders[kvp.Key] = kvp.Value.ToString();
            }

            var trailerFrame = GrpcWebTrailerFrame.CreateFrame(trailerHeaders, isGrpcWebText);
            await originalResponseBody.WriteAsync(trailerFrame);
            await originalResponseBody.FlushAsync();
        });

    }
}
