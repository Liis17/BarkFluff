using BarkFluff.Proto.Messages;
using Grpc.Core;

namespace Barkfluff.CloudMessaging.Services;

public sealed class NotificationSnapshots(
    MessagesServerApi.MessagesServerApiClient messages,
    IConfiguration configuration)
{
    // null means mixed-version rollout. An empty RPC response instead suppresses delivery.
    public async Task<GetNotificationSnapshotResponse?> GetAsync(
        string chatId, long messageId, IEnumerable<long> userIds, CancellationToken cancellationToken)
    {
        try
        {
            var result = await messages.GetNotificationSnapshotAsync(new GetNotificationSnapshotRequest
            {
                ChatId = chatId,
                MessageId = messageId,
                UserIds = { userIds.Distinct() }
            }, deadline: DateTime.UtcNow.AddSeconds(10), cancellationToken: cancellationToken);
            if (result.Message is not { IsDeleted: false } message || message.Id != messageId)
                return new GetNotificationSnapshotResponse();
            return result;
        }
        catch (RpcException ex) when (ex.StatusCode == StatusCode.Unimplemented ||
            (ex.StatusCode == StatusCode.PermissionDenied &&
             string.IsNullOrWhiteSpace(configuration["MessagesService:NotificationToken"])))
        {
            return null;
        }
    }
}
