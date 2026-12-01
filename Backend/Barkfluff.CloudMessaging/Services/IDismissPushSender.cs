using FirebaseAdmin.Messaging;

namespace Barkfluff.CloudMessaging.Services;

public interface IDismissPushSender
{
    Task<IReadOnlyList<DismissPushSendResult>> SendAsync(
        IReadOnlyList<string> fcmTokens,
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

internal sealed class FirebaseDismissPushSender(FirebaseMessaging messaging) : IDismissPushSender
{
    public async Task<IReadOnlyList<DismissPushSendResult>> SendAsync(
        IReadOnlyList<string> fcmTokens,
        string chatId,
        CancellationToken cancellationToken,
        long messageId = 0,
        IReadOnlyList<long>? exactMessageIds = null,
        long recipientUserId = 0)
    {
        var legacyMessageId = exactMessageIds is { Count: > 0 }
            ? exactMessageIds.Max()
            : messageId;
        var data = new Dictionary<string, string>
        {
            ["type"] = "dismiss_chat_notifications",
            ["chat_id"] = chatId,
            ["message_id"] = legacyMessageId.ToString(System.Globalization.CultureInfo.InvariantCulture)
        };
        if (exactMessageIds is not null)
            data["message_ids"] = string.Join(',', exactMessageIds);
        if (recipientUserId > 0)
            data["recipient_user_id"] = recipientUserId.ToString(System.Globalization.CultureInfo.InvariantCulture);

        var response = await messaging.SendEachForMulticastAsync(new MulticastMessage
        {
            Tokens = [.. fcmTokens],
            Data = data,
            Android = new AndroidConfig
            {
                Priority = Priority.High
            }
        }, cancellationToken);

        return response.Responses
            .Select(item => new DismissPushSendResult(
                item.IsSuccess,
                item.Exception?.MessagingErrorCode,
                item.Exception))
            .ToList();
    }
}
