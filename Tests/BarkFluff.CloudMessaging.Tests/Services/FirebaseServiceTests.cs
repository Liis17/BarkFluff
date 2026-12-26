using Barkfluff.CloudMessaging.Services;
using FirebaseAdmin;
using FirebaseAdmin.Messaging;
using Microsoft.Extensions.Configuration;
using Moq;
using System.Net;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Users;

namespace BarkFluff.CloudMessaging.Tests.Services;

public class FirebaseServiceTests : IDisposable
{
    private readonly Mock<ILogger<FirebaseService>> _loggerMock = new();

    private FirebaseService CreateServiceWithConfig(Dictionary<string, string?> config)
    {
        var configuration = new ConfigurationBuilder()
            .AddInMemoryCollection(config!)
            .Build();
        return new FirebaseService(_loggerMock.Object, configuration);
    }

    private static Dictionary<string, string?> FullFirebaseConfig() => new()
    {
        ["Firebase:ProjectId"] = "test-project",
        ["Firebase:PrivateKeyId"] = "key123",
        ["Firebase:PrivateKey"] = "-----BEGIN PRIVATE KEY-----\nMIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQCtest\n-----END PRIVATE KEY-----",
        ["Firebase:ClientEmail"] = "test@test-project.iam.gserviceaccount.com",
        ["Firebase:ClientId"] = "123456789"
    };

    private Dictionary<string, string?> NoFirebaseConfig() => [];

    public void Dispose()
    {
        try
        {
            var app = FirebaseApp.DefaultInstance;
            if (app != null)
                app.Delete();
        }
        catch
        {
        }
        GC.SuppressFinalize(this);
    }

    public class Constructor : FirebaseServiceTests
    {
        [Fact]
        public void NoFirebaseConfig_DoesNotThrow()
        {
            var service = CreateServiceWithConfig(NoFirebaseConfig());

            service.Should().NotBeNull();
        }

        [Fact]
        public void NoFirebaseConfig_LogsWarning()
        {
            CreateServiceWithConfig(NoFirebaseConfig());

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Firebase credentials not configured")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void MissingProjectId_LogsWarning()
        {
            var config = FullFirebaseConfig();
            config["Firebase:ProjectId"] = null;

            CreateServiceWithConfig(config!);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Firebase credentials not configured")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void MissingPrivateKey_LogsWarning()
        {
            var config = FullFirebaseConfig();
            config["Firebase:PrivateKey"] = null;

            CreateServiceWithConfig(config!);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Firebase credentials not configured")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void MissingClientEmail_LogsWarning()
        {
            var config = FullFirebaseConfig();
            config["Firebase:ClientEmail"] = null;

            CreateServiceWithConfig(config!);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Firebase credentials not configured")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void EmptyProjectId_LogsWarning()
        {
            var config = FullFirebaseConfig();
            config["Firebase:ProjectId"] = "";

            CreateServiceWithConfig(config);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Firebase credentials not configured")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void EmptyPrivateKey_LogsWarning()
        {
            var config = FullFirebaseConfig();
            config["Firebase:PrivateKey"] = "";

            CreateServiceWithConfig(config);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Firebase credentials not configured")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void EmptyClientEmail_LogsWarning()
        {
            var config = FullFirebaseConfig();
            config["Firebase:ClientEmail"] = "";

            CreateServiceWithConfig(config);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Firebase credentials not configured")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void InvalidPrivateKey_LogsError()
        {
            var config = FullFirebaseConfig();
            config["Firebase:PrivateKey"] = "not-a-valid-key";

            CreateServiceWithConfig(config);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Error,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((v, _) => v.ToString()!.Contains("Failed to initialize Firebase Admin SDK")),
                    It.IsAny<Exception>(),
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }

        [Fact]
        public void DefaultInstanceAlreadyExists_DoesNotCreateSecond()
        {
            var config = FullFirebaseConfig();
            config["Firebase:PrivateKey"] = "not-a-valid-key-for-first";

            var service1 = CreateServiceWithConfig(config);

            _loggerMock.Verify(
                x => x.Log(
                    LogLevel.Error,
                    It.IsAny<EventId>(),
                    It.IsAny<It.IsAnyType>(),
                    It.IsAny<Exception>(),
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
        }
    }

    public class SendNotificationBatchAsync : FirebaseServiceTests
    {
        [Fact]
        public async Task NotInitialized_DoesNotThrow()
        {
            var service = CreateServiceWithConfig(NoFirebaseConfig());

            var act = async () => await service.SendNotificationBatchAsync(
                [new() { FirebaseToken = "token1" }], "Sender", new ChatPushContent("Hello"), "chat1", 1, 1, null, null, null, false);

            await act.Should().NotThrowAsync();
        }

        [Fact]
        public async Task EmptyTokens_DoesNotThrow()
        {
            var service = CreateServiceWithConfig(FullFirebaseConfig());

            var act = async () => await service.SendNotificationBatchAsync(
                [], "Sender", new ChatPushContent("Hello"), "chat1", 1, 1, null, null, null, false);

            await act.Should().NotThrowAsync();
        }
    }

    public class SendDismissBatchAsync : FirebaseServiceTests
    {
        [Fact]
        public async Task ReadBoundary_IsPassedToSender()
        {
            var sender = new Mock<IDismissPushSender>();
            sender.Setup(value => value.SendAsync(It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(), "chat1",
                It.IsAny<CancellationToken>(), 123)).ReturnsAsync([]);
            var service = new FirebaseService(_loggerMock.Object, Mock.Of<IConfiguration>(), sender.Object);

            await service.SendDismissBatchAsync([new() { FirebaseToken = "token" }], "chat1", messageId: 123);

            sender.VerifyAll();
        }

        [Fact]
        public async Task ExactDismiss_IsSplitIntoBoundedIdAndTokenBatches()
        {
            var calls = new List<(int TokenCount, long LegacyMessageId, IReadOnlyList<long>? ExactIds, long UserId)>();
            var sender = new Mock<IDismissPushSender>();
            sender.Setup(value => value.SendAsync(
                    It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                    "chat1",
                    It.IsAny<CancellationToken>(),
                    It.IsAny<long>(),
                    It.IsAny<IReadOnlyList<long>?>(),
                    It.IsAny<long>()))
                .Callback<IReadOnlyList<DeviceFirebaseToken>, string, CancellationToken, long, IReadOnlyList<long>?, long>(
                    (tokens, _, _, legacyMessageId, exactIds, userId) =>
                        calls.Add((tokens.Count, legacyMessageId, exactIds, userId)))
                .ReturnsAsync([]);
            var service = new FirebaseService(_loggerMock.Object, Mock.Of<IConfiguration>(), sender.Object);
            var exactIds = Enumerable.Range(1, 201).Select(value => (long)value).ToArray();
            var tokens = Enumerable.Range(0, 501).Select(value => new DeviceFirebaseToken { FirebaseToken = $"token-{value}" }).ToArray();

            await service.SendDismissBatchAsync(
                tokens,
                "chat1",
                messageId: 999,
                exactMessageIds: exactIds,
                recipientUserId: 42);

            calls.Should().HaveCount(6);
            calls.Should().OnlyContain(call => call.TokenCount > 0 && call.TokenCount <= 500 &&
                call.ExactIds != null && call.ExactIds.Count > 0 && call.ExactIds.Count <= 100 &&
                call.LegacyMessageId == 201 && call.UserId == 42);
            var exactBatches = calls.Chunk(2).ToArray();
            exactBatches.SelectMany(batch => batch[0].ExactIds!).Should().Equal(exactIds);
            exactBatches.Should().OnlyContain(batch => batch.Length == 2 &&
                batch[0].ExactIds!.SequenceEqual(batch[1].ExactIds!));
            calls.Select(call => call.TokenCount).Should().Equal(500, 1, 500, 1, 500, 1);
        }

        [Fact]
        public async Task EmptyExactDismiss_RemainsExactInsteadOfFallingBackToLegacyBoundary()
        {
            IReadOnlyList<long>? receivedIds = null;
            var sender = new Mock<IDismissPushSender>();
            sender.Setup(value => value.SendAsync(
                    It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                    "chat1",
                    It.IsAny<CancellationToken>(),
                    It.IsAny<long>(),
                    It.IsAny<IReadOnlyList<long>?>(),
                    It.IsAny<long>()))
                .Callback<IReadOnlyList<DeviceFirebaseToken>, string, CancellationToken, long, IReadOnlyList<long>?, long>(
                    (_, _, _, _, exactIds, _) => receivedIds = exactIds)
                .ReturnsAsync([]);
            var service = new FirebaseService(_loggerMock.Object, Mock.Of<IConfiguration>(), sender.Object);

            await service.SendDismissBatchAsync([new() { FirebaseToken = "token" }], "chat1", messageId: 123, exactMessageIds: []);

            receivedIds.Should().NotBeNull().And.BeEmpty();
        }

        [Fact]
        public async Task NotInitialized_DoesNotThrow()
        {
            var service = CreateServiceWithConfig(NoFirebaseConfig());

            var act = async () => await service.SendDismissBatchAsync([new() { FirebaseToken = "token1" }], "chat1");

            await act.Should().NotThrowAsync();
        }

        [Fact]
        public async Task EmptyTokens_DoesNotThrow()
        {
            var service = CreateServiceWithConfig(FullFirebaseConfig());

            var act = async () => await service.SendDismissBatchAsync([], "chat1");

            await act.Should().NotThrowAsync();
        }

        [Fact]
        public async Task QuotaExceeded_LogsSingleWarningWithoutError()
        {
            var sender = new Mock<IDismissPushSender>();
            sender
                .Setup(value => value.SendAsync(
                    It.IsAny<IReadOnlyList<DeviceFirebaseToken>>(),
                    "chat1",
                    It.IsAny<CancellationToken>(), It.IsAny<long>()))
                .ReturnsAsync([
                    new DismissPushSendResult(false, MessagingErrorCode.QuotaExceeded, new Exception("quota")),
                    new DismissPushSendResult(false, MessagingErrorCode.QuotaExceeded, new Exception("quota"))
                ]);
            var service = new FirebaseService(
                _loggerMock.Object,
                Mock.Of<IConfiguration>(),
                sender.Object);

            await service.SendDismissBatchAsync([new() { FirebaseToken = "token1" }, new() { FirebaseToken = "token2" }], "chat1");

            _loggerMock.Verify(
                logger => logger.Log(
                    LogLevel.Warning,
                    It.IsAny<EventId>(),
                    It.Is<It.IsAnyType>((value, _) => value.ToString()!.Contains("квота FCM")),
                    null,
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Once);
            _loggerMock.Verify(
                logger => logger.Log(
                    LogLevel.Error,
                    It.IsAny<EventId>(),
                    It.IsAny<It.IsAnyType>(),
                    It.IsAny<Exception?>(),
                    It.IsAny<Func<It.IsAnyType, Exception?, string>>()),
                Times.Never);
        }
    }

    public class SendAdminBroadcastBatchAsync : FirebaseServiceTests
    {
        [Fact]
        public async Task NotInitialized_ReturnsZeros()
        {
            var service = CreateServiceWithConfig(NoFirebaseConfig());

            var (success, failure) = await service.SendAdminBroadcastBatchAsync(
                ["token1"], "Title", "Body", null);

            success.Should().Be(0);
            failure.Should().Be(0);
        }

        [Fact]
        public async Task EmptyTokens_ReturnsZeros()
        {
            var service = CreateServiceWithConfig(FullFirebaseConfig());

            var (success, failure) = await service.SendAdminBroadcastBatchAsync(
                [], "Title", "Body", null);

            success.Should().Be(0);
            failure.Should().Be(0);
        }
    }

    public class SendReliableChatPushBatchAsync : FirebaseServiceTests
    {
        [Fact]
        public async Task FullCallFailure_ReturnsBoundedTransientResultWithoutLoggingToken()
        {
            const string rawToken = "raw-registration-token";
            var target = new ReliableChatPushTarget(42, Guid.NewGuid(), rawToken, "fingerprint", PushPlatform.Android);
            var logger = new Mock<ILogger<FirebaseService>>();
            var sender = Mock.Of<IDismissPushSender>();
            var service = new FirebaseService(
                logger.Object,
                Mock.Of<IConfiguration>(),
                sender,
                new MetricsCollector(),
                (_, _) => Task.FromException<BatchResponse>(new HttpRequestException("transport failed")));

            var results = await service.SendReliableChatPushBatchAsync(
                [target],
                new ReliableChatPushPayload(Guid.NewGuid(), DateTimeOffset.UtcNow, "chat", 9, 7, "Sender", "", "Chat", "", false, new ChatPushContent("")),
                CancellationToken.None);

            var result = results.Should().ContainSingle().Which;
            result.Status.Should().Be(ReliableChatPushSendStatus.Transient);
            result.RetryDelaySeconds.Should().BeInRange(1, 900);
            result.ErrorCode.Should().Be(nameof(HttpRequestException));
            logger.Invocations.Should().NotContain(invocation => invocation.ToString()!.Contains(rawToken, StringComparison.Ordinal));
        }

        [Fact]
        public async Task WebBatch_SendsAllRecipientsInOneCallWithPerTargetUserId()
        {
            var sent = new List<FirebaseAdmin.Messaging.Message>();
            var service = new FirebaseService(
                _loggerMock.Object,
                Mock.Of<IConfiguration>(),
                Mock.Of<IDismissPushSender>(),
                new MetricsCollector(),
                (messages, _) =>
                {
                    sent.AddRange(messages);
                    return Task.FromException<BatchResponse>(new HttpRequestException("capture only"));
                });
            var targets = new[]
            {
                new ReliableChatPushTarget(41, Guid.NewGuid(), "web-token-1", "fingerprint-1", PushPlatform.Web),
                new ReliableChatPushTarget(42, Guid.NewGuid(), "web-token-2", "fingerprint-2", PushPlatform.Web),
            };

            await service.SendReliableChatPushBatchAsync(
                targets,
                new ReliableChatPushPayload(Guid.NewGuid(), DateTimeOffset.UtcNow, "chat", 9, 7,
                    "Sender", "", "Chat", "", false, new ChatPushContent("")),
                CancellationToken.None);

            sent.Should().HaveCount(2);
            sent.Select(message => message.Data["recipient_user_id"]).Should().BeEquivalentTo(new[] { "41", "42" });
            sent.Select(message => message.Token).Should().BeEquivalentTo(new[] { "web-token-1", "web-token-2" });
        }

        [Fact]
        public async Task Android_MultibytePayloadDropsOptionalUrlsAndLabelsBeforeIdentifiers()
        {
            var sent = new List<Message>();
            var service = TestHelper.CaptureAndroid(sent);
            var name = new string('猫', 320);
            var url = "https://cdn.test/" + new string('x', 2000);
            var content = new ChatPushContent(new string('я', 100), 2, url, 1, 5000000000L,
                FileId: new string('f', 256), PreviewFileId: new string('p', 256), OriginServer: new string('n', 255),
                AttachmentSize: 9000000000L);
            var target = new DeviceFirebaseToken { UserId = 42, FirebaseToken = "token", RegistrationId = "registration" };
            await service.SendNotificationBatchAsync([target], name, content, "chat", 7, 9, url, name, url, true);
            await service.SendReliableChatPushBatchAsync(
                [new(42, Guid.NewGuid(), "token", "fingerprint", PushPlatform.Android, RegistrationId: "registration")],
                new ReliableChatPushPayload(Guid.NewGuid(), DateTimeOffset.UtcNow, "chat", 9, 7, name, url, name, url, true, content),
                default);

            sent.Should().HaveCount(2);
            foreach (var message in sent)
            {
                var data = message.Data;
                data.Sum(pair => System.Text.Encoding.UTF8.GetByteCount(pair.Key) +
                    System.Text.Encoding.UTF8.GetByteCount(pair.Value)).Should().BeLessThanOrEqualTo(4096);
                data["chat_id"].Should().Be("chat");
                data["message_id"].Should().Be("9");
                data["recipient_user_id"].Should().Be("42");
                data["registration_id"].Should().Be("registration");
                data["history_revision"].Should().Be("5000000000");
                data["message_text"].Should().Be(content.Text);
                data["file_id"].Should().Be(content.FileId);
                data["preview_file_id"].Should().Be(content.PreviewFileId);
                data["origin_server"].Should().Be(content.OriginServer);
            }
        }

        [Fact]
        public async Task Android_DismissAndReliableUseIndependentDeviceBindingsWithoutLoggingTokens()
        {
            var sent = new List<Message>();
            var service = TestHelper.CaptureAndroid(sent, _loggerMock.Object);
            var targets = new[]
            {
                new DeviceFirebaseToken { UserId = 42, FirebaseToken = "token-A", RegistrationId = "reg-A" },
                new DeviceFirebaseToken { UserId = 42, FirebaseToken = "token-B", RegistrationId = "reg-B" }
            };
            var exact = Enumerable.Range(1, 101).Select(i => i * 3L).ToArray();
            await service.SendDismissBatchAsync(targets, "chat", messageId: 303, exactMessageIds: exact, recipientUserId: 42);
            await service.SendDismissBatchAsync(targets, "chat", messageId: 302, recipientUserId: 42);
            await service.SendReliableChatPushBatchAsync(
                targets.Select(t => new ReliableChatPushTarget(t.UserId, Guid.NewGuid(), t.FirebaseToken,
                    "fingerprint", PushPlatform.Android, RegistrationId: t.RegistrationId)).ToArray(),
                new ReliableChatPushPayload(Guid.NewGuid(), DateTimeOffset.UtcNow, "chat", 9, 7, "Sender", "", "Chat", "",
                    false, new ChatPushContent("text", HistoryRevision: 5000000000)), default);

            sent.Should().HaveCount(8);
            foreach (var target in targets)
            {
                var deliveries = sent.Where(m => m.Token == target.FirebaseToken).ToArray();
                deliveries.Should().HaveCount(4);
                foreach (var item in deliveries)
                {
                    item.Data["registration_id"].Should().Be(target.RegistrationId);
                    item.Data["recipient_user_id"].Should().Be("42");
                    item.Notification.Should().BeNull();
                }
                deliveries.Take(2).Should().OnlyContain(m => m.Data["message_id"] == "303");
                deliveries.Take(2).SelectMany(m => m.Data["message_ids"].Split(',')).Should().Equal(exact.Select(i => i.ToString()));
                deliveries[2].Data.Should().NotContainKey("message_ids");
                deliveries[2].Data["message_id"].Should().Be("302");
                deliveries[3].Data["history_revision"].Should().Be("5000000000");
            }
            _loggerMock.Invocations.Should().NotContain(i => i.ToString()!.Contains("token-A") || i.ToString()!.Contains("reg-A"));
        }
    }
}
