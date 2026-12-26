using System.Globalization;
using BarkFluff.Proto.Users;
using FirebaseAdmin.Messaging;

namespace Barkfluff.CloudMessaging.Services;

internal static class PushDevices
{
    // A duplicated token must never pick up a different account's registration.
    internal static IEnumerable<DeviceFirebaseToken> Unambiguous(IEnumerable<DeviceFirebaseToken> tokens) =>
        tokens.Where(t => !string.IsNullOrWhiteSpace(t.FirebaseToken))
            .GroupBy(t => t.FirebaseToken, StringComparer.Ordinal)
            .Where(group => group.Select(t => (t.UserId, t.RegistrationId, t.PushPlatform)).Distinct().Count() == 1)
            .SelectMany(group => group);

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
