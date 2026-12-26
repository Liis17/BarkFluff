using FirebaseAdmin.Messaging;

namespace BarkFluff.CloudMessaging.Tests.Services;

public class EncryptedMessagePushPayloadTests
{
    [Fact]
    public async Task PrivatePayload_OnlyContainsMetadata_AndCannotEnterLegacyMessageParser()
    {
        var sent = new List<Message>();
        var service = TestHelper.CaptureAndroid(sent);
        await service.SendPrivateMessageBatchAsync([new() { UserId = 42, FirebaseToken = "token", RegistrationId = "current" }], "private-chat", 42, 7);
        sent.Single().Data.Should().BeEquivalentTo(new Dictionary<string, string>
        {
            ["recipient_user_id"] = "42", ["registration_id"] = "current",
            ["type"] = "new_private_message", ["private_chat_id"] = "private-chat",
            ["event_id"] = "42", ["sender_user_id"] = "7"
        });
        sent.Single().Data.Should().NotContainKey("chat_id");
    }

    [Fact]
    public async Task LegacyMarkersKeepOriginalMetadataWithoutEmptyRegistration()
    {
        var sent = new List<Message>();
        var service = TestHelper.CaptureAndroid(sent);
        await service.SendPrivateMessageBatchAsync([new() { UserId = 42, FirebaseToken = "token" }], "private-chat", 42, 7);
        await service.SendSecretMessageBatchAsync([new() { UserId = 42, FirebaseToken = "token" }], "event", 7, "peer-device");
        sent.Should().HaveCount(2);
        foreach (var marker in sent)
            marker.Data.Keys.Should().NotContain(["registration_id", "recipient_user_id"]);
    }

    [Fact]
    public async Task SecretPayload_OnlyContainsMetadata_AndCannotEnterLegacyMessageParser()
    {
        var sent = new List<Message>();
        var service = TestHelper.CaptureAndroid(sent);
        await service.SendSecretMessageBatchAsync([new() { UserId = 42, FirebaseToken = "token", RegistrationId = "current" }], "event", 7, "peer-device");
        sent.Single().Data.Should().BeEquivalentTo(new Dictionary<string, string>
        {
            ["recipient_user_id"] = "42", ["registration_id"] = "current",
            ["type"] = "new_secret_message", ["event_id"] = "event",
            ["sender_user_id"] = "7", ["sender_device_id"] = "peer-device"
        });
        sent.Single().Data.Should().NotContainKey("chat_id");
    }
}
