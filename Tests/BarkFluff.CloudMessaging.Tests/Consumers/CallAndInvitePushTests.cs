using Barkfluff.CloudMessaging.Consumers;
using Barkfluff.CloudMessaging.Services;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;
using FirebaseAdmin.Messaging;
using MassTransit;

namespace BarkFluff.CloudMessaging.Tests.Consumers;

public class CallAndInvitePushTests
{
    private readonly Mock<UsersServerApi.UsersServerApiClient> _users = new();
    private readonly Mock<MessagesApi.MessagesApiClient> _messages = new();
    private readonly Guid _call = Guid.NewGuid();
    private readonly Guid _chat = Guid.NewGuid();
    private readonly List<Message> _sent = [];
    private readonly Mock<FirebaseService> _firebase;
    private readonly GetDevicesWithFirebaseTokensResponse _devices = new();

    public CallAndInvitePushTests()
    {
        Func<IReadOnlyList<Message>, CancellationToken, Task<BatchResponse>> capture = (messages, _) =>
        {
            _sent.AddRange(messages);
            return Task.FromException<BatchResponse>(new HttpRequestException("capture"));
        };
        _firebase = new Mock<FirebaseService>(Mock.Of<ILogger<FirebaseService>>(), Mock.Of<IConfiguration>(),
            null, null, capture) { CallBase = true };
        _users.Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse { User = new User { FirstName = "Caller" } }));
        _users.Setup(c => c.GetDevicesWithFirebaseTokensAsync(It.IsAny<GetDevicesWithFirebaseTokensRequest>(),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(() => TestHelper.CreateAsyncCall(_devices.Clone()));
        _messages.Setup(c => c.GetChatInfoAsync(It.IsAny<GetChatInfoRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetChatInfoResponse { Title = "Group" }));
    }

    [Theory]
    [InlineData("incoming_call")]
    [InlineData("dismiss_call")]
    [InlineData("private_chat_invite")]
    public async Task AccountSwitch_ReusedTokenOnlyTargetsCurrentOwner(string type)
    {
        _devices.Tokens.Add(Device(2, "phone", "old"));
        await Send(type, 2);
        _devices.Tokens.Clear();
        _devices.Tokens.Add(Device(3, "phone", "current"));
        await Send(type, 2); // delayed event for the signed-out account
        await Send(type, 3);

        _sent.Select(m => (m.Token, m.Data["recipient_user_id"], m.Data["registration_id"]))
            .Should().Equal(("phone", "2", "old"), ("phone", "3", "current"));
        foreach (var item in _sent)
        {
            item.Notification.Should().BeNull();
            item.Android.Priority.Should().Be(Priority.High);
            item.Android.TimeToLive.Should().BeNull();
            var data = item.Data;
            data["type"].Should().Be(type);
            if (type == "private_chat_invite")
            {
                data.Keys.Should().BeEquivalentTo("type", "chat_id", "inviter_user_id", "inviter_name",
                    "avatar_url", "recipient_user_id", "registration_id");
                data["chat_id"].Should().Be(_chat.ToString());
                data["inviter_user_id"].Should().Be("1");
            }
            else
            {
                data["call_id"].Should().Be(_call.ToString());
                if (type == "incoming_call")
                {
                    data["started_at"].Should().Be("123");
                    data["media_type"].Should().Be("2");
                    data["chat_title"].Should().Be("Group");
                    data["caller_user_id"].Should().Be("1");
                }
                else
                    data["reason"].Should().Be("timeout");
            }
        }
    }

    [Theory]
    [InlineData("incoming_call")]
    [InlineData("dismiss_call")]
    [InlineData("private_chat_invite")]
    public async Task Targets_KeepLegacyAndWebSeparateAndExcludeAmbiguousOwnership(string type)
    {
        _devices.Tokens.AddRange([
            Device(2, "legacy", ""), Device(2, "legacy", ""), Device(2, "web", "", PushPlatform.Web),
            Device(2, "ambiguous", "old"), Device(3, "ambiguous", "current"),
            Device(2, "rotated", "old"), Device(2, "rotated", "current"), Device(3, "other", "r3")
        ]);
        await Send(type, 2, 3);

        _sent.Count.Should().Be(type == "private_chat_invite" ? 1 : 2);
        var legacy = _sent.Single(m => m.Token == "legacy");
        legacy.Data["recipient_user_id"].Should().Be("2");
        legacy.Data.Should().NotContainKey("registration_id");
        if (type != "private_chat_invite")
        {
            var other = _sent.Single(m => m.Token == "other");
            other.Data["recipient_user_id"].Should().Be("3");
            other.Data["registration_id"].Should().Be("r3");
        }
        var web = _firebase.Invocations.Single(i => i.Method.Name.StartsWith("SendWeb", StringComparison.Ordinal));
        ((IReadOnlyList<string>)web.Arguments[0]).Should().Equal("web");
    }

    [Theory]
    [InlineData("incoming_call")]
    [InlineData("private_chat_invite")]
    public async Task OversizedAvatar_DoesNotDisplaceAddressOrEventIdentifiers(string type)
    {
        _users.Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse
            {
                User = new User { FirstName = "Caller", ProfilePicturePreview = new string('猫', 1500) }
            }));
        _devices.Tokens.Add(Device(2, "phone", "current"));

        await Send(type, 2);

        var data = _sent.Single().Data;
        data.Should().NotContainKey("avatar_url");
        data["registration_id"].Should().Be("current");
        data["recipient_user_id"].Should().Be("2");
        data["chat_id"].Should().Be(_chat.ToString());
        if (type == "incoming_call")
            data["call_id"].Should().Be(_call.ToString());
    }

    private Task Send(string type, params long[] recipients) => type switch
    {
        "incoming_call" => new IncomingCallPushConsumer(_users.Object, _messages.Object, _firebase.Object,
            TestHelper.CreateLogger<IncomingCallPushConsumer>()).Consume(Context(new IncomingCallPushEvent
            {
                CallerUserId = 1, RecipientUserIds = [.. recipients], CallId = _call, ChatId = _chat,
                StartedAt = DateTime.UnixEpoch.AddSeconds(123), MediaType = 2
            })),
        "dismiss_call" => new CallDismissPushConsumer(_users.Object, _firebase.Object,
            TestHelper.CreateLogger<CallDismissPushConsumer>()).Consume(Context(new CallDismissPushEvent
            {
                CallId = _call, RecipientUserIds = [.. recipients], Reason = "timeout"
            })),
        _ => new PrivateChatInvitePushConsumer(_users.Object, _firebase.Object,
            TestHelper.CreateLogger<PrivateChatInvitePushConsumer>()).Consume(Context(new PrivateChatInviteEvent
            {
                ChatId = _chat, InviterUserId = 1, InviteeUserId = recipients[0], KdfSalt = [1], PassphraseVerifier = [2]
            }))
    };

    private static DeviceFirebaseToken Device(long userId, string token, string registration, PushPlatform platform = PushPlatform.Android) =>
        new() { UserId = userId, FirebaseToken = token, RegistrationId = registration, PushPlatform = platform };

    private static ConsumeContext<T> Context<T>(T message) where T : class =>
        Mock.Of<ConsumeContext<T>>(c => c.Message == message);
}
