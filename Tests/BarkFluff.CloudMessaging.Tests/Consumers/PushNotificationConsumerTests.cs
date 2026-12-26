using Barkfluff.CloudMessaging.Consumers;
using Barkfluff.CloudMessaging.Services;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;
using Grpc.Core;
using MassTransit;

namespace BarkFluff.CloudMessaging.Tests.Consumers;

public class PushNotificationConsumerTests
{
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient = new();
    private readonly Mock<MessagesApi.MessagesApiClient> _messagesClient = new();
    private readonly Mock<MessagesServerApi.MessagesServerApiClient> _server = new();
    private readonly Mock<FirebaseService> _firebaseService;
    private readonly ILogger<PushNotificationConsumer> _logger = Tests.TestHelper.CreateLogger<PushNotificationConsumer>();

    public PushNotificationConsumerTests()
    {
        _server.Setup(c => c.GetNotificationSnapshotAsync(It.IsAny<GetNotificationSnapshotRequest>(),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Throws(new RpcException(new Status(StatusCode.Unimplemented, "old Messages")));
        _firebaseService = new Mock<FirebaseService>(
            Mock.Of<ILogger<FirebaseService>>(),
            Mock.Of<IConfiguration>());
    }

    private PushNotificationConsumer CreateConsumer()
    {
        return new PushNotificationConsumer(
            _usersClient.Object,
            _messagesClient.Object,
            new NotificationSnapshots(_server.Object, Mock.Of<IConfiguration>()),
            _firebaseService.Object,
            _logger);
    }

    private static Mock<ConsumeContext<PushNotificationEvent>> CreateContext(
        PushNotificationEvent? @event = null)
    {
        var context = new Mock<ConsumeContext<PushNotificationEvent>>();
        context.Setup(c => c.Message).Returns(@event ?? new PushNotificationEvent());
        context.Setup(c => c.CancellationToken).Returns(CancellationToken.None);
        return context;
    }

    private void SetupGetById(User? user)
    {
        _usersClient
            .Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(Tests.TestHelper.CreateAsyncCall(new GetByIdResponse { User = user }));
    }

    private void SetupGetChatInfo(GetChatInfoResponse response)
    {
        _messagesClient
            .Setup(c => c.GetChatInfoAsync(It.IsAny<GetChatInfoRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(Tests.TestHelper.CreateAsyncCall(response));
    }

    private void SetupGetDevicesWithTokens(params DeviceFirebaseToken[] tokens)
    {
        _usersClient
            .Setup(c => c.GetDevicesWithFirebaseTokensAsync(
                It.IsAny<GetDevicesWithFirebaseTokensRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(Tests.TestHelper.CreateAsyncCall(new GetDevicesWithFirebaseTokensResponse
            {
                Tokens = { tokens }
            }));
    }

    [Fact]
    public async Task FederatedMessage_UsesRemoteSenderFallbackForAllEligibleRecipients()
    {
        var sent = new List<FirebaseAdmin.Messaging.Message>();
        var consumer = new PushNotificationConsumer(_usersClient.Object, _messagesClient.Object,
            new NotificationSnapshots(_server.Object, Mock.Of<IConfiguration>()), TestHelper.CaptureAndroid(sent), _logger);
        var push = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(), SenderId = 0, MessageId = 99, RecipientUserIds = [2, 3, 4]
        };
        SetupGetChatInfo(new GetChatInfoResponse());
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "first", RegistrationId = "a" },
            new DeviceFirebaseToken { UserId = 3, FirebaseToken = "second", RegistrationId = "b" },
            new DeviceFirebaseToken { UserId = 4, FirebaseToken = "read", RegistrationId = "c" });
        _server.Setup(c => c.GetNotificationSnapshotAsync(It.IsAny<GetNotificationSnapshotRequest>(),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetNotificationSnapshotResponse
            {
                Message = new BarkFluff.Proto.Shared.Message
                {
                    Id = 99, SenderId = 0, Content = new BarkFluff.Proto.Shared.MessageContent { Text = "imported" }
                },
                EligibleUserIds = { 2, 3 }
            }));

        await consumer.Consume(CreateContext(push).Object);

        _usersClient.Verify(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null,
            It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
        sent.Select(m => (m.Token, m.Data["recipient_user_id"], m.Data["registration_id"]))
            .Should().Equal(("first", "2", "a"), ("second", "3", "b"));
        sent.Should().OnlyContain(m => m.Data["sender_id"] == "0" && m.Data["sender_name"] == "Unknown" &&
            m.Data["avatar_url"] == "" && m.Data["message_text"] == "imported");
    }

    [Fact]
    public async Task Consume_NoRecipients_DoesNotCallGrpcOrFirebase()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 100,
            RecipientUserIds = []
        };
        var context = CreateContext(@event);

        await consumer.Consume(context.Object);

        _usersClient.Verify(
            c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()),
            Times.Never);
        _messagesClient.Verify(
            c => c.GetChatInfoAsync(It.IsAny<GetChatInfoRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()),
            Times.Never);
        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(), It.IsAny<string>(), It.IsAny<ChatPushContent>(),
                It.IsAny<string>(), It.IsAny<long>(), It.IsAny<long>(),
                It.IsAny<string>(), It.IsAny<string>(), It.IsAny<string>(),
                It.IsAny<bool>(), It.IsAny<CancellationToken>()),
            Times.Never);
    }

    [Fact]
    public async Task Consume_WithRecipients_FetchesSenderAndChatInfoInParallel()
    {
        var consumer = CreateConsumer();
        var senderId = 42L;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = senderId,
            MessageId = 100,
            RecipientUserIds = [2, 3],
            MessageText = "Hello"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = senderId, FirstName = "Ivan", LastName = "Petrov", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false, Title = "DM Chat" });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" },
            new DeviceFirebaseToken { UserId = 3, FirebaseToken = "token-3" });

        await consumer.Consume(context.Object);

        _usersClient.Verify(
            c => c.GetByIdAsync(
                It.Is<GetByIdRequest>(r => r.UserId == senderId),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()),
            Times.Once);
        _messagesClient.Verify(
            c => c.GetChatInfoAsync(
                It.Is<GetChatInfoRequest>(r => r.ChatId == @event.ChatId.ToString()),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_SenderHasFirstAndLastName_UsesFullName()
    {
        var consumer = CreateConsumer();
        var senderId = 1L;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = senderId,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = senderId, FirstName = "Ivan", LastName = "Petrov", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.Is<IReadOnlyList<DeviceFirebaseToken>>(tokens => tokens.Select(d => d.FirebaseToken).SequenceEqual(new List<string> { "token-2" })),
                "Ivan Petrov",
                new ChatPushContent("Hi"),
                @event.ChatId.ToString(),
                senderId,
                1,
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                false,
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_WebToken_SendsOnlyTheWebNotificationContract()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 7,
            MessageId = 9,
            RecipientUserIds = [2],
            MessageText = "Это содержимое не должно попасть в web payload",
            ContentType = 3,
            ImagePreviewUrl = "https://example.test/preview.png"
        };

        SetupGetById(new User { Id = 7, FirstName = "Иван", LastName = "Петров" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = true, Title = "Секретная группа" });
        SetupGetDevicesWithTokens(new DeviceFirebaseToken
        {
            UserId = 2,
            FirebaseToken = "web-token",
            PushPlatform = PushPlatform.Web
        });

        await consumer.Consume(CreateContext(@event).Object);

        _firebaseService.Verify(f => f.SendWebNotificationBatchAsync(
            It.Is<IReadOnlyList<string>>(tokens => tokens.SequenceEqual(new[] { "web-token" })),
            "Иван Петров",
            @event.ChatId.ToString(),
            7,
            9,
            It.IsAny<string>(),
            It.IsAny<CancellationToken>(),
            2), Times.Once);
        _firebaseService.Verify(f => f.SendNotificationBatchAsync(
            It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(), It.IsAny<string>(), It.IsAny<ChatPushContent>(), It.IsAny<string>(),
            It.IsAny<long>(), It.IsAny<long>(), It.IsAny<string>(), It.IsAny<string>(), It.IsAny<string>(),
            It.IsAny<bool>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task Consume_SenderHasOnlyFirstName_UsesFirstName()
    {
        var consumer = CreateConsumer();
        var senderId = 1L;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = senderId,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = senderId, FirstName = "Ivan", LastName = "", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                "Ivan",
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_SenderHasNoName_UsesUsername()
    {
        var consumer = CreateConsumer();
        var senderId = 1L;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = senderId,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = senderId, FirstName = "", LastName = "", Username = "cooluser" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                "cooluser",
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_SenderNullUser_UsesUnknown()
    {
        var consumer = CreateConsumer();
        var senderId = 1L;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = senderId,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(null);
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                "Unknown",
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_SenderProfilePicturePreview_PassedAsAvatar()
    {
        var consumer = CreateConsumer();
        var senderId = 1L;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = senderId,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = senderId, FirstName = "Ivan", LastName = "P", Username = "ivan", ProfilePicturePreview = "https://avatar.url/pic.jpg" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                "https://avatar.url/pic.jpg",
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_GroupChat_PassesGroupChatInfo()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2, 3],
            MessageText = "Hello group"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = true, Title = "Dev Chat", Picture = "https://chat.avatar/pic.jpg" });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" },
            new DeviceFirebaseToken { UserId = 3, FirebaseToken = "token-3" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.Is<IReadOnlyList<DeviceFirebaseToken>>(t => t.Count == 2),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                "Dev Chat",
                "https://chat.avatar/pic.jpg",
                true,
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_NoDevicesWithTokens_DoesNotCallFirebase()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens();

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Never);
    }

    [Fact]
    public async Task Consume_DevicesWithEmptyTokens_FiltersOutEmptyTokens()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "valid-token" },
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "" },
            new DeviceFirebaseToken { UserId = 2, DeviceId = "dev2", FirebaseToken = "" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.Is<IReadOnlyList<DeviceFirebaseToken>>(t => t.Count == 1 && t[0].FirebaseToken == "valid-token"),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_AllTokensEmpty_DoesNotCallFirebase()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "" },
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.Is<IReadOnlyList<DeviceFirebaseToken>>(t => t.Count == 0),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Never);
    }

    [Fact]
    public async Task Consume_NullMessageText_PassesEmptyString()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = null
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                It.IsAny<string>(),
                new ChatPushContent(""),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_ContentTypeAndAttachments_PassedCorrectly()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Photo",
            ContentType = 2,
            ImagePreviewUrl = "https://img.preview/thumb.jpg",
            AttachmentCount = 3
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                It.IsAny<string>(),
                new ChatPushContent("Photo", 2, "https://img.preview/thumb.jpg", 3),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_GrpcError_DoesNotThrow()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        _usersClient
            .Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Throws(new Exception("gRPC connection failed"));

        var act = async () => await consumer.Consume(context.Object);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task Consume_FirebaseError_DoesNotThrow()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token" });

        _firebaseService
            .Setup(f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(), It.IsAny<string>(), It.IsAny<ChatPushContent>(),
                It.IsAny<string>(), It.IsAny<long>(), It.IsAny<long>(),
                It.IsAny<string>(), It.IsAny<string>(), It.IsAny<string>(),
                It.IsAny<bool>(), It.IsAny<CancellationToken>()))
            .ThrowsAsync(new Exception("FCM error"));

        var act = async () => await consumer.Consume(context.Object);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task Consume_ChatInfoEmptyTitle_PassesEmptyString()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false, Title = "" });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                "",
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_PassesCancellationTokenToFirebase()
    {
        var consumer = CreateConsumer();
        var cts = new CancellationTokenSource();
        var token = cts.Token;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = new Mock<ConsumeContext<PushNotificationEvent>>();
        context.Setup(c => c.Message).Returns(@event);
        context.Setup(c => c.CancellationToken).Returns(token);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                token),
            Times.Once);
    }

    [Fact]
    public async Task Consume_MultipleRecipients_SendsToAllTokens()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2, 3, 4],
            MessageText = "Hello all"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = true, Title = "Group" });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" },
            new DeviceFirebaseToken { UserId = 3, FirebaseToken = "token-3" },
            new DeviceFirebaseToken { UserId = 4, FirebaseToken = "token-4" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.Is<IReadOnlyList<DeviceFirebaseToken>>(t => t.Select(d => d.FirebaseToken).SequenceEqual(new List<string> { "token-2", "token-3", "token-4" })),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_GetDevicesError_DoesNotThrow()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });

        _usersClient
            .Setup(c => c.GetDevicesWithFirebaseTokensAsync(
                It.IsAny<GetDevicesWithFirebaseTokensRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Throws(new Exception("Devices service down"));

        var act = async () => await consumer.Consume(context.Object);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task Consume_GetChatInfoError_DoesNotThrow()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = 1, FirstName = "Ivan", LastName = "P", Username = "ivan" });

        _messagesClient
            .Setup(c => c.GetChatInfoAsync(It.IsAny<GetChatInfoRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Throws(new Exception("ChatInfo gRPC failed"));

        var act = async () => await consumer.Consume(context.Object);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task Consume_ParallelFetchError_DoesNotThrow()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        _usersClient
            .Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Throws(new Exception("Sender fetch failed"));
        _messagesClient
            .Setup(c => c.GetChatInfoAsync(It.IsAny<GetChatInfoRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Throws(new Exception("ChatInfo fetch failed"));

        var act = async () => await consumer.Consume(context.Object);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task Consume_SenderEmptyUsername_FallsBackToEmptyString()
    {
        var consumer = CreateConsumer();
        var senderId = 1L;
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = senderId,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(new User { Id = senderId, FirstName = "", LastName = "", Username = "" });
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token-2" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                "",
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Consume_SenderNullUser_NullAvatar_PassesEmptyString()
    {
        var consumer = CreateConsumer();
        var @event = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(),
            SenderId = 1,
            MessageId = 1,
            RecipientUserIds = [2],
            MessageText = "Hi"
        };
        var context = CreateContext(@event);

        SetupGetById(null);
        SetupGetChatInfo(new GetChatInfoResponse { IsGroupChat = false });
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "token" });

        await consumer.Consume(context.Object);

        _firebaseService.Verify(
            f => f.SendNotificationBatchAsync(
                It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                It.IsAny<string>(),
                It.IsAny<ChatPushContent>(),
                It.IsAny<string>(),
                It.IsAny<long>(),
                It.IsAny<long>(),
                "",
                It.IsAny<string>(),
                It.IsAny<string>(),
                It.IsAny<bool>(),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Theory]
    [InlineData(StatusCode.OK, false, "latest")]
    [InlineData(StatusCode.Unimplemented, true, "original")]
    [InlineData(StatusCode.PermissionDenied, false, "original")]
    [InlineData(StatusCode.PermissionDenied, true, null)]
    [InlineData(StatusCode.Unavailable, false, null)]
    [InlineData(StatusCode.NotFound, true, null)]
    public async Task Snapshot_OnlyUsesOriginalContentDuringRollout(StatusCode status, bool configured, string? expected)
    {
        var configuration = new Mock<IConfiguration>();
        if (configured)
            configuration.Setup(c => c["MessagesService:NotificationToken"]).Returns("configured");
        var sent = new List<FirebaseAdmin.Messaging.Message>();
        var consumer = new PushNotificationConsumer(_usersClient.Object, _messagesClient.Object,
            new NotificationSnapshots(_server.Object, configuration.Object), TestHelper.CaptureAndroid(sent), _logger);
        var push = new PushNotificationEvent
        {
            ChatId = Guid.NewGuid(), SenderId = 1, MessageId = 99, MessageText = "original",
            RecipientUserIds = [2, 3], HistoryRevision = 5000000000, FileId = "old", AttachmentSize = 123, AttachmentCount = 1
        };
        SetupGetById(new User { Id = 1 });
        SetupGetChatInfo(new GetChatInfoResponse());
        SetupGetDevicesWithTokens(
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "current", RegistrationId = "binding" },
            new DeviceFirebaseToken { UserId = 3, FirebaseToken = "other" },
            new DeviceFirebaseToken { UserId = 2, FirebaseToken = "conflict", RegistrationId = "a" },
            new DeviceFirebaseToken { UserId = 3, FirebaseToken = "conflict", RegistrationId = "b" });
        var call = _server.Setup(c => c.GetNotificationSnapshotAsync(
            It.Is<GetNotificationSnapshotRequest>(r => r.MessageId == 99 && r.ChatId == push.ChatId.ToString()),
            null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()));
        if (status == StatusCode.OK)
            call.Returns(TestHelper.CreateAsyncCall(new GetNotificationSnapshotResponse
            {
                Message = new BarkFluff.Proto.Shared.Message
                {
                    Id = 99, SenderId = 1, HistoryRevision = 5000000001,
                    Content = new BarkFluff.Proto.Shared.MessageContent { Text = "latest" }
                },
                EligibleUserIds = { 2 }
            }));
        else
            call.Throws(new RpcException(new Status(status, "")));

        await consumer.Consume(CreateContext(push).Object);

        if (expected == null)
        {
            sent.Should().BeEmpty();
            return;
        }
        sent.Should().HaveCount(status == StatusCode.OK ? 1 : 2);
        var data = sent.Single(m => m.Token == "current").Data;
        data["recipient_user_id"].Should().Be("2");
        data["registration_id"].Should().Be("binding");
        data["message_text"].Should().Be(expected);
        if (status == StatusCode.OK)
        {
            data["history_revision"].Should().Be("5000000001");
            data.Should().NotContainKey("file_id");
        }
        else
        {
            data["file_id"].Should().Be("old");
            data["history_revision"].Should().Be("5000000000");
            sent.Single(m => m.Token == "other").Data.Should().NotContainKey("registration_id");
        }
    }
}
