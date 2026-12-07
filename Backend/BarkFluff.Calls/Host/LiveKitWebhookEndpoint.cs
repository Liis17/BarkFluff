using BarkFluff.Calls.Features.CallLifecycle;

using Livekit.Server.Sdk.Dotnet;

namespace BarkFluff.Calls.Host;

public static class LiveKitWebhookEndpoint
{
    public static void MapLiveKitWebhook(this IEndpointRouteBuilder endpoints)
    {
        // LiveKit webhooks (HTTP/1.1 на RunSettings:Http1Port) — финализация CDR и participant-события.
        endpoints.MapPost("/livekit/webhook", async (
            HttpRequest request,
            WebhookReceiver receiver,
            CallTerminationHandler calls,
            ILogger<Program> logger) =>
        {
            using var reader = new StreamReader(request.Body);
            var body = await reader.ReadToEndAsync();
            var authHeader = request.Headers["Authorization"].FirstOrDefault();

            WebhookEvent webhookEvent;
            try
            {
                webhookEvent = receiver.Receive(body, authHeader);
            }
            catch (Exception ex)
            {
                logger.LogWarning(ex, "LiveKit webhook: верификация подписи не прошла");
                return Results.Unauthorized();
            }

            switch (webhookEvent.Event)
            {
                case "room_finished":
                    await calls.HandleRoomFinishedAsync(webhookEvent.Room?.Name ?? string.Empty);
                    break;
                case "participant_joined":
                    await calls.HandleParticipantAsync(
                        webhookEvent.Room?.Name ?? string.Empty,
                        webhookEvent.Participant?.Identity ?? string.Empty, joined: true);
                    break;
                case "participant_left":
                    await calls.HandleParticipantAsync(
                        webhookEvent.Room?.Name ?? string.Empty,
                        webhookEvent.Participant?.Identity ?? string.Empty, joined: false);
                    break;
            }

            return Results.Ok();
        }).AllowAnonymous();

    }
}
