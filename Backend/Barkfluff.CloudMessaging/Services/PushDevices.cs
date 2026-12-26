using System.Globalization;
using System.Text;
using BarkFluff.Proto.Users;
using FirebaseAdmin.Messaging;

namespace Barkfluff.CloudMessaging.Services;

internal static class PushDevices
{
    // FCM counts UTF-8 keys and values. Reserve the largest address Users can issue
    // (Int64 recipient and up to 128 UTF-16 code units), so this is computed once per batch.
    private static readonly int ContentBudget = 4096 - ("recipient_user_id".Length + 20 + "registration_id".Length + 128 * 3);
    private static readonly string[] OptionalFields = ["image_url", "chat_avatar_url", "avatar_url", "chat_title", "sender_name", "caller_name", "inviter_name"];

    internal static void ReserveAddressSpace(Dictionary<string, string> data)
    {
        var bytes = data.Sum(pair => Encoding.UTF8.GetByteCount(pair.Key) + Encoding.UTF8.GetByteCount(pair.Value));
        foreach (var key in OptionalFields)
        {
            if (bytes <= ContentBudget)
                break;
            if (data.Remove(key, out var value))
                bytes -= Encoding.UTF8.GetByteCount(key) + Encoding.UTF8.GetByteCount(value);
        }
    }

    // A duplicated token must never pick up a different account's registration.
    internal static IEnumerable<DeviceFirebaseToken> Unambiguous(IEnumerable<DeviceFirebaseToken> tokens) =>
        tokens.Where(t => !string.IsNullOrWhiteSpace(t.FirebaseToken))
            .GroupBy(t => t.FirebaseToken, StringComparer.Ordinal)
            .Where(group => group.Select(t => (t.UserId, t.RegistrationId, t.PushPlatform)).Distinct().Count() == 1)
            .SelectMany(group => group);

    internal static (List<DeviceFirebaseToken> Android, List<string> Web) ForRecipients(
        IEnumerable<DeviceFirebaseToken> tokens, IEnumerable<long> recipientIds)
    {
        var audience = recipientIds.Where(id => id > 0).ToHashSet();
        var android = new List<DeviceFirebaseToken>();
        var web = new List<string>();
        foreach (var device in Unambiguous(tokens).Where(t => audience.Contains(t.UserId)).DistinctBy(t => t.FirebaseToken))
        {
            if (device.PushPlatform == PushPlatform.Web)
                web.Add(device.FirebaseToken);
            else
                android.Add(device);
        }
        return (android, web);
    }

    internal static Message Address(string token, long userId, string registrationId,
        Dictionary<string, string> data, bool isWeb = false)
    {
        var addressed = new Dictionary<string, string>(data);
        var registered = !isWeb && !string.IsNullOrWhiteSpace(registrationId);
        if (registered || data["type"] is not ("new_private_message" or "new_secret_message"))
            addressed["recipient_user_id"] = userId.ToString(CultureInfo.InvariantCulture);
        if (registered)
            addressed["registration_id"] = registrationId;
        return new Message
        {
            Token = token,
            Data = addressed,
            Android = isWeb ? null : new AndroidConfig { Priority = Priority.High }
        };
    }
}
