using Barkfluff.AdminPanel.Middleware;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Models.Dtos;
using Barkfluff.AdminPanel.Services;

using System.Net.WebSockets;
using System.Text;

namespace Barkfluff.AdminPanel.Endpoints;

public static class RemoteDockerEndpoints
{
    private static string DiscoveryParameters(string operation, SaveRemoteServerRequest request) =>
        $"discovery={operation};host={request.Host};port={request.Port};payloadHash={StepUpService.ComputeParamsHash(operation, System.Text.Json.JsonSerializer.Serialize(request))}";

    public static void MapRemoteDockerEndpoints(this WebApplication app)
    {
        var group = app.MapGroup("/api/remote")
            .WithTags("Remote SSH")
            .RequirePermission(AdminPermissions.RemoteServers);

        group.MapGet("/servers", (RemoteDockerService service) =>
        {
            return Results.Ok(service.GetServers());
        });

        group.MapPost("/servers/key", async (SaveRemoteServerRequest request, CancellationToken cancellationToken) =>
        {
            try { return Results.Ok(new { fingerprint = await RemoteDockerService.ReadHostKeyAsync(request, cancellationToken) }); }
            catch (ArgumentException) { return Results.BadRequest(new { message = "Проверьте адрес, порт и имя пользователя SSH" }); }
            catch (Exception) { return Results.BadRequest(new { message = "Сервер не ответил. Проверьте адрес и порт SSH." }); }
        }).RequireStepUpFromArguments(StepUpActions.RemoteServerSave, context =>
            DiscoveryParameters("key", context.Arguments.OfType<SaveRemoteServerRequest>().Single()));

        group.MapPost("/servers/projects", async (RemoteDockerService service, SaveRemoteServerRequest request,
            CancellationToken cancellationToken) =>
        {
            try { return Results.Ok(await service.DiscoverProjectsAsync(request, cancellationToken)); }
            catch (InvalidOperationException ex) { return Results.BadRequest(new { message = ex.Message }); }
            catch (Exception) { return Results.BadRequest(new { message = "Не удалось подключиться. Проверьте ключ сервера, логин и пароль." }); }
        }).RequireStepUpFromArguments(StepUpActions.RemoteServerSave, context =>
            DiscoveryParameters("projects", context.Arguments.OfType<SaveRemoteServerRequest>().Single()));

        group.MapPost("/servers", async (RemoteDockerService service, SaveRemoteServerRequest request,
            CancellationToken cancellationToken) =>
        {
            try
            {
                return Results.Created($"/api/remote/servers", await service.CreateServerAsync(request, cancellationToken));
            }
            catch (ArgumentException ex) { return Results.BadRequest(new { message = ex.Message }); }
            catch (InvalidOperationException ex) { return Results.Conflict(new { message = ex.Message }); }
            catch (Exception) { return Results.BadRequest(new { message = "Не удалось проверить SSH-подключение и настроенный Compose-проект" }); }
        })
        .RequireStepUpFromArguments(StepUpActions.RemoteServerSave, context =>
        {
            var request = context.Arguments.OfType<SaveRemoteServerRequest>().FirstOrDefault();
            return request is null
                ? string.Empty
                : $"name={request.Name};host={request.Host};port={request.Port};username={request.Username};payloadHash={StepUpService.ComputeParamsHash("remote.server", $"{request.Name}|{request.Host}|{request.Port}|{request.Username}|{request.HostKeyFingerprint}|{request.ProjectName}|{request.ProjectDirectory}|{string.Join(',', request.ComposeFiles ?? [])}|{request.Password}")}";
        });

        group.MapPut("/servers/{serverId:guid}", async (RemoteDockerService service, Guid serverId,
            SaveRemoteServerRequest request, CancellationToken cancellationToken) =>
        {
            try
            {
                var updated = await service.UpdateServerAsync(serverId, request, cancellationToken);
                return updated is null ? Results.NotFound() : Results.Ok(updated);
            }
            catch (ArgumentException ex) { return Results.BadRequest(new { message = ex.Message }); }
            catch (InvalidOperationException ex) { return Results.Conflict(new { message = ex.Message }); }
            catch (Exception) { return Results.BadRequest(new { message = "Не удалось проверить SSH-подключение и настроенный Compose-проект" }); }
        })
        .RequireStepUpFromArguments(StepUpActions.RemoteServerSave, context =>
        {
            var request = context.Arguments.OfType<SaveRemoteServerRequest>().FirstOrDefault();
            var serverId = context.HttpContext.Request.RouteValues["serverId"];
            return request is null
                ? $"serverId={serverId}"
                : $"serverId={serverId};name={request.Name};host={request.Host};port={request.Port};username={request.Username};payloadHash={StepUpService.ComputeParamsHash("remote.server", $"{request.Name}|{request.Host}|{request.Port}|{request.Username}|{request.HostKeyFingerprint}|{request.ProjectName}|{request.ProjectDirectory}|{string.Join(',', request.ComposeFiles ?? [])}|{request.Password}")}";
        });

        group.MapDelete("/servers/{serverId:guid}", (RemoteDockerService service, Guid serverId) =>
        {
            return service.DeleteServer(serverId) ? Results.NoContent() : Results.NotFound();
        })
        .RequireStepUp(StepUpActions.RemoteServerDelete, context => $"serverId={context.Request.RouteValues["serverId"]}");

        group.MapGet("/servers/{serverId:guid}/quick-actions", (RemoteDockerService service, Guid serverId) =>
        {
            try { return Results.Ok(service.GetQuickActions(serverId)); }
            catch (KeyNotFoundException) { return Results.NotFound(); }
        });

        group.MapPost("/servers/{serverId:guid}/quick-actions", (RemoteDockerService service, Guid serverId,
            SaveRemoteSshQuickActionRequest request) =>
        {
            try { return Results.Ok(service.CreateQuickAction(serverId, request)); }
            catch (KeyNotFoundException) { return Results.NotFound(); }
            catch (ArgumentException ex) { return Results.BadRequest(new { message = ex.Message }); }
        })
        .RequireStepUpFromArguments(StepUpActions.RemoteQuickActionSave, context =>
        {
            var request = context.Arguments.OfType<SaveRemoteSshQuickActionRequest>().FirstOrDefault();
            var serverId = context.HttpContext.Request.RouteValues["serverId"];
            return request is null
                ? $"serverId={serverId}"
                : $"serverId={serverId};payloadHash={StepUpService.ComputeParamsHash("remote.quick-action", $"{serverId}|{request.Name}|{request.Commands}")}";
        });

        group.MapPut("/servers/{serverId:guid}/quick-actions/{actionId:guid}", (
            RemoteDockerService service, Guid serverId, Guid actionId, SaveRemoteSshQuickActionRequest request) =>
        {
            try
            {
                var action = service.UpdateQuickAction(serverId, actionId, request);
                return action is null ? Results.NotFound() : Results.Ok(action);
            }
            catch (KeyNotFoundException) { return Results.NotFound(); }
            catch (ArgumentException ex) { return Results.BadRequest(new { message = ex.Message }); }
        })
        .RequireStepUpFromArguments(StepUpActions.RemoteQuickActionSave, context =>
        {
            var request = context.Arguments.OfType<SaveRemoteSshQuickActionRequest>().FirstOrDefault();
            var serverId = context.HttpContext.Request.RouteValues["serverId"];
            var actionId = context.HttpContext.Request.RouteValues["actionId"];
            return request is null
                ? $"serverId={serverId};actionId={actionId}"
                : $"serverId={serverId};actionId={actionId};payloadHash={StepUpService.ComputeParamsHash("remote.quick-action", $"{serverId}|{actionId}|{request.Name}|{request.Commands}")}";
        });

        group.MapDelete("/servers/{serverId:guid}/quick-actions/{actionId:guid}",
            (RemoteDockerService service, Guid serverId, Guid actionId) =>
            {
                try { return service.DeleteQuickAction(serverId, actionId) ? Results.NoContent() : Results.NotFound(); }
                catch (KeyNotFoundException) { return Results.NotFound(); }
            })
            .RequireStepUp(StepUpActions.RemoteQuickActionDelete, context =>
                $"serverId={context.Request.RouteValues["serverId"]};actionId={context.Request.RouteValues["actionId"]}");

        group.MapGet("/servers/{serverId:guid}/services", async (RemoteDockerService service, Guid serverId,
            CancellationToken cancellationToken) =>
        {
            try { return Results.Ok(await service.GetServicesAsync(serverId, cancellationToken)); }
            catch (KeyNotFoundException) { return Results.NotFound(); }
            catch (Exception) { return Results.Problem("Не удалось получить сервисы настроенного Compose-проекта через SSH", statusCode: 502); }
        });

        group.MapPost("/servers/{serverId:guid}/services/{serviceName}/{action}", async (
            RemoteDockerService service, Guid serverId, string serviceName, string action, CancellationToken cancellationToken) =>
        {
            try
            {
                var result = await service.ExecuteServiceActionAsync(serverId, serviceName, action, cancellationToken);
                return result.Success ? Results.Ok(result) : Results.BadRequest(result);
            }
            catch (KeyNotFoundException) { return Results.NotFound(); }
        })
        .RequireStepUpFromArguments(StepUpActions.RemoteComposeAction, context =>
        {
            var serverId = context.HttpContext.Request.RouteValues["serverId"];
            var serviceName = context.HttpContext.Request.RouteValues["serviceName"];
            var action = context.HttpContext.Request.RouteValues["action"];
            return $"serverId={serverId};service={serviceName};action={action}";
        });

        group.MapPost("/servers/{serverId:guid}/actions/{action}", async (
            RemoteDockerService service, Guid serverId, string action, CancellationToken cancellationToken) =>
            {
                try
                {
                    var result = await service.ExecuteProjectActionAsync(serverId, action, cancellationToken);
                    return result.Success ? Results.Ok(result) : Results.BadRequest(result);
                }
                catch (KeyNotFoundException) { return Results.NotFound(); }
            })
            .RequireStepUp(StepUpActions.RemoteComposeAction, context =>
                $"serverId={context.Request.RouteValues["serverId"]};action={context.Request.RouteValues["action"]}");

        group.MapGet("/servers/{serverId:guid}/console", async (RemoteDockerService service, HttpContext context,
            Guid serverId, ILogger<RemoteDockerService> logger, CancellationToken cancellationToken) =>
        {
            if (!context.WebSockets.IsWebSocketRequest)
            {
                context.Response.StatusCode = StatusCodes.Status400BadRequest;
                await context.Response.WriteAsJsonAsync(new { message = "Ожидался WebSocket-запрос" }, cancellationToken);
                return;
            }

            if (!IsSameOrigin(context))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                await context.Response.WriteAsJsonAsync(new { message = "Недопустимый источник WebSocket-соединения" }, cancellationToken);
                return;
            }

            await HandleConsoleAsync(
                context,
                serverId,
                token => service.OpenShellAsync(serverId, token),
                logger,
                cancellationToken);
        })
        .RequirePermission(AdminPermissions.RemoteConsole)
        .RequireStepUp(StepUpActions.RemoteConsole, context => $"serverId={context.Request.RouteValues["serverId"]}");

    }

    private static bool IsSameOrigin(HttpContext context)
    {
        var origin = context.Request.Headers.Origin.ToString();
        if (string.IsNullOrWhiteSpace(origin))
            return false;
        if (!Uri.TryCreate(origin, UriKind.Absolute, out var originUri))
            return false;
        if (!string.Equals(originUri.Scheme, context.Request.IsHttps ? "https" : "http", StringComparison.OrdinalIgnoreCase))
            return false;

        var requestHost = context.Request.Host;
        var requestPort = requestHost.Port ?? (context.Request.IsHttps ? 443 : 80);
        var originPort = originUri.IsDefaultPort
            ? (string.Equals(originUri.Scheme, "https", StringComparison.OrdinalIgnoreCase) ? 443 : 80)
            : originUri.Port;

        return string.Equals(originUri.Host, requestHost.Host, StringComparison.OrdinalIgnoreCase)
            && originPort == requestPort;
    }

    internal static async Task HandleConsoleAsync(HttpContext context,
        Guid serverId,
        Func<CancellationToken, Task<IRemoteSshShell>> openShell,
        ILogger<RemoteDockerService> logger,
        CancellationToken cancellationToken)
    {
        WebSocket? socket = null;
        IRemoteSshShell? shell = null;
        try
        {
            socket = await context.WebSockets.AcceptWebSocketAsync();
            shell = await openShell(cancellationToken);
            await SendConsoleControlAsync(socket, "\u0000barkfluff:console-ready\u0000", cancellationToken);
            await RunConsoleAsync(socket, shell, cancellationToken);
        }
        catch (KeyNotFoundException)
        {
            if (socket is null || !context.Response.HasStarted)
                context.Response.StatusCode = StatusCodes.Status404NotFound;
            else
                await CloseConsoleWithErrorAsync(socket, "Сервер не найден", WebSocketCloseStatus.EndpointUnavailable);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            // The browser or the request disconnected.
        }
        catch (Exception ex)
        {
            logger.LogError(ex, "Ошибка открытия SSH-консоли на удалённом сервере {ServerId}", serverId);
            if (socket is null || !context.Response.HasStarted)
            {
                context.Response.StatusCode = StatusCodes.Status502BadGateway;
                await context.Response.WriteAsJsonAsync(new { message = "Не удалось открыть SSH-консоль" });
            }
            else
                await CloseConsoleWithErrorAsync(socket, "Не удалось открыть SSH-консоль", WebSocketCloseStatus.InternalServerError);
        }
        finally
        {
            if (shell is not null)
                await shell.DisposeAsync();
            socket?.Dispose();
        }
    }

    private static async Task SendConsoleControlAsync(WebSocket socket, string message, CancellationToken cancellationToken)
    {
        var bytes = Encoding.UTF8.GetBytes(message);
        await socket.SendAsync(new ArraySegment<byte>(bytes), WebSocketMessageType.Text, true, cancellationToken);
    }

    private static async Task CloseConsoleWithErrorAsync(WebSocket socket, string message, WebSocketCloseStatus closeStatus)
    {
        try
        {
            if (socket.State == WebSocketState.Open)
            {
                await SendConsoleControlAsync(socket, $"\u0000barkfluff:console-error:{message}\u0000", CancellationToken.None);
                await socket.CloseAsync(closeStatus, message, CancellationToken.None);
            }
        }
        catch (Exception ex) when (ex is WebSocketException or InvalidOperationException)
        {
            // The browser may have already closed the connection.
        }
    }

    internal static async Task RunConsoleAsync(WebSocket socket, IRemoteSshShell shell, CancellationToken cancellationToken)
    {
        using var sessionCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var inputTask = ForwardWebSocketInputAsync(socket, shell, sessionCts.Token);
        var outputTask = ForwardShellOutputAsync(socket, shell, sessionCts.Token);

        await Task.WhenAny(inputTask, outputTask);
        sessionCts.Cancel();

        // Чтение SSH-потока не реагирует на отмену: без закрытия shell ожидание ниже висит,
        // пока сервер не пришлёт вывод, и SSH-соединение остаётся открытым после закрытия консоли
        await shell.DisposeAsync();

        try
        {
            await Task.WhenAll(inputTask, outputTask);
        }
        catch (Exception ex) when (ex is OperationCanceledException or ObjectDisposedException or IOException or WebSocketException)
        {
            // Closing either side ends the interactive session.
        }

        if (socket.State is WebSocketState.Open or WebSocketState.CloseReceived)
        {
            try
            {
                await socket.CloseAsync(WebSocketCloseStatus.NormalClosure, "Консоль закрыта", CancellationToken.None);
            }
            catch (WebSocketException)
            {
                // The client may have already closed the connection.
            }
        }
    }

    private static async Task ForwardWebSocketInputAsync(WebSocket socket, IRemoteSshShell shell, CancellationToken cancellationToken)
    {
        var buffer = new byte[16 * 1024];
        while (!cancellationToken.IsCancellationRequested && (socket.State is WebSocketState.Open or WebSocketState.CloseReceived))
        {
            var result = await socket.ReceiveAsync(buffer, cancellationToken);
            if (result.MessageType == WebSocketMessageType.Close)
                return;
            if (result.MessageType != WebSocketMessageType.Text)
                continue;

            if (result.Count > 0)
                await shell.WriteAsync(buffer, 0, result.Count, cancellationToken);
        }
    }

    internal static async Task ForwardShellOutputAsync(WebSocket socket, IRemoteSshShell shell, CancellationToken cancellationToken)
    {
        var buffer = new byte[16 * 1024];
        while (!cancellationToken.IsCancellationRequested && socket.State == WebSocketState.Open)
        {
            var count = await shell.ReadAsync(buffer, 0, buffer.Length, cancellationToken);
            if (count <= 0)
                return;

            // SSH output is an arbitrary byte stream. Sending each read as a complete
            // text message can split a UTF-8 code point and make the browser abort the socket.
            await socket.SendAsync(new ArraySegment<byte>(buffer, 0, count), WebSocketMessageType.Binary, true, cancellationToken);
        }
    }
}
