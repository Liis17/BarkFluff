using Barkfluff.CloudMessaging.Services;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;
using MassTransit;

namespace Barkfluff.CloudMessaging.Consumers;

public class NewSecretMessagePushConsumer(
    UsersServerApi.UsersServerApiClient usersClient,
    FirebaseService firebaseService,
    ILogger<NewSecretMessagePushConsumer> logger) : IConsumer<NewSecretMessageEvent>
{
    public async Task Consume(ConsumeContext<NewSecretMessageEvent> context)
    {
        var @event = context.Message;
        try
        {
            var response = await usersClient.GetDevicesWithFirebaseTokensByDeviceIdsAsync(
                new GetDevicesWithFirebaseTokensByDeviceIdsRequest
                {
                    DeviceIds = { @event.RecipientDeviceId.ToString() }
                }, cancellationToken: context.CancellationToken);
            var tokens = PushDevices.Unambiguous(response.Tokens)
                .Where(token => token.PushPlatform != PushPlatform.Web &&
                    token.UserId == @event.RecipientUserId &&
                    Guid.TryParse(token.DeviceId, out var deviceId) && deviceId == @event.RecipientDeviceId)
                .DistinctBy(token => token.FirebaseToken)
                .ToList();
            if (tokens.Count > 0)
                await firebaseService.SendSecretMessageBatchAsync(
                    tokens, @event.MessageId, @event.SenderUserId, @event.SenderDeviceId.ToString(),
                    context.CancellationToken);
        }
        catch (Exception ex)
        {
            logger.LogError("Ошибка secret message push. MessageId={MessageId}, ErrorType={ErrorType}", @event.MessageId, ex.GetType().Name);
        }
    }
}
