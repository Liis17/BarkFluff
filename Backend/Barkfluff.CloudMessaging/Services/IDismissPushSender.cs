using BarkFluff.Proto.Users;
using FirebaseAdmin.Messaging;

namespace Barkfluff.CloudMessaging.Services;

public interface IDismissPushSender
{
    Task<IReadOnlyList<DismissPushSendResult>> SendAsync(
        IReadOnlyList<DeviceFirebaseToken> fcmTokens,
        string chatId,
        CancellationToken cancellationToken,
        long messageId = 0,
        IReadOnlyList<long>? exactMessageIds = null,
        long recipientUserId = 0);
}

public sealed record DismissPushSendResult(
    bool IsSuccess,
    MessagingErrorCode? ErrorCode = null,
    Exception? Exception = null);

internal sealed class FirebaseDismissPushSender(
    Func<IReadOnlyList<Message>, CancellationToken, Task<BatchResponse>> sendEachAsync) : IDismissPushSender
{
    public async Task<IReadOnlyList<DismissPushSendResult>> SendAsync(
        IReadOnlyList<DeviceFirebaseToken> fcmTokens,
        string chatId,
        CancellationToken cancellationToken,
        long messageId = 0,
        IReadOnlyList<long>? exactMessageIds = null,
        long recipientUserId = 0)
    {
        var data = new Dictionary<string, string>
        {
            ["type"] = "dismiss_chat_notifications",
            ["chat_id"] = chatId,
            ["message_id"] = messageId.ToString(System.Globalization.CultureInfo.InvariantCulture)
        };
        if (exactMessageIds is not null)
            data["message_ids"] = string.Join(',', exactMessageIds);

        var messages = fcmTokens.Select(target => PushDevices.Address(
            target.FirebaseToken, recipientUserId, target.RegistrationId, data)).ToArray();
        var response = await sendEachAsync(messages, cancellationToken);

        return response.Responses
            .Select(item => new DismissPushSendResult(
                item.IsSuccess,
                item.Exception?.MessagingErrorCode,
                item.Exception))
            .ToList();
    }
}
