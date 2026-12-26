using System.Security.Cryptography;
using System.Text;

using Barkfluff.CloudMessaging.BackgroundServices;
using Barkfluff.CloudMessaging.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Shared;
using BarkFluff.Proto.Users;
using Google.Protobuf.WellKnownTypes;
using Grpc.Core;

namespace BarkFluff.CloudMessaging.Tests.BackgroundServices;

public class ReliableChatPushDispatcherTests
{
    [Theory]
    [InlineData(7)]
    [InlineData(0)]
    public async Task DispatchJob_Batches501DevicesPersistsMixedResultsAndSendsAfterTokenRotation(long senderId)
    {
        var messages = new Mock<MessagesServerApi.MessagesServerApiClient>();
        var userClient = new Mock<UsersServerApi.UsersServerApiClient>();
        var messagesApi = new Mock<MessagesApi.MessagesApiClient>();
        var firebase = new Mock<FirebaseService>(Mock.Of<ILogger<FirebaseService>>(), Mock.Of<IConfiguration>());
        var dispatcherLogger = new Mock<ILogger<ReliableChatPushDispatcher>>();
        var errors = new System.Collections.Concurrent.ConcurrentQueue<Exception>();
        dispatcherLogger.Setup(logger => logger.Log(
                It.IsAny<LogLevel>(),
                It.IsAny<EventId>(),
                It.Is<It.IsAnyType>((_, _) => true),
                It.IsAny<Exception?>(),
                It.IsAny<Func<It.IsAnyType, Exception?, string>>()))
            .Callback(new InvocationAction(invocation =>
            {
                if (invocation.Arguments[3] is Exception exception)
                    errors.Enqueue(exception);
            }));
        var completionSignal = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var batches = new List<IReadOnlyList<ReliableChatPushTarget>>();
        var recorded = new List<RecordReliableChatPushDevicesRequest>();
        var sideEffectOrder = new List<string>();
        CompleteReliableChatPushRequest? completion = null;

        var eventId = Guid.NewGuid();
        var userId = 42L;
        var deviceIds = Enumerable.Range(0, 501).Select(_ => Guid.NewGuid()).ToArray();
        var job = new ReliableChatPushJob
        {
            EventId = eventId.ToString("D"),
            ChatId = Guid.NewGuid().ToString("D"),
            MessageId = 99,
            LocalOriginAt = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddSeconds(-8)),
            DeliveryDeadline = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddMinutes(15)),
            Message = new Message
            {
                Id = 99,
                SenderId = senderId,
                Content = new MessageContent { Text = "hello" },
            },
        };
        var leaseToken = Guid.NewGuid().ToString("D");
        job.Recipients.Add(new ReliableChatPushRecipient { UserId = userId, LeaseToken = leaseToken });
        job.Recipients[0].DeviceStates.Add(new ReliableChatPushDeviceState
        {
            DeviceId = deviceIds[0].ToString("D"),
            TokenFingerprint = Fingerprint("old-token"),
            Status = (int)ReliableChatPushDeviceOutcome.Accepted,
        });

        var tokenResponse = new GetDevicesWithFirebaseTokensResponse();
        for (var index = 0; index < deviceIds.Length; index++)
            tokenResponse.Tokens.Add(new DeviceFirebaseToken
            {
                UserId = userId,
                DeviceId = deviceIds[index].ToString("D"),
                FirebaseToken = $"token-{index}",
                PushPlatform = PushPlatform.Android,
            });
        var revisions = new List<long>();
        var snapshotRevision = 5000000000L;
        messages.Setup(c => c.GetNotificationSnapshotAsync(It.IsAny<GetNotificationSnapshotRequest>(),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(() => TestHelper.CreateAsyncCall(new GetNotificationSnapshotResponse
            {
                Message = new Message { Id = job.MessageId, SenderId = senderId, HistoryRevision = ++snapshotRevision, Content = new MessageContent { Text = "edited" } },
                EligibleUserIds = { userId }
            }));
        var deviceLookupCount = 0;
        var deviceRequests = new List<GetDevicesWithFirebaseTokensRequest>();

        var claimCalls = 0;
        messages.Setup(client => client.ClaimReliableChatPushAsync(
                It.IsAny<ClaimReliableChatPushRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(() => TestHelper.CreateAsyncCall(claimCalls++ == 0
                ? new ClaimReliableChatPushResponse { Jobs = { job } }
                : new ClaimReliableChatPushResponse()));
        messages.Setup(client => client.ValidateReliableChatPushRecipientsAsync(
                It.IsAny<ValidateReliableChatPushRecipientsRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((ValidateReliableChatPushRecipientsRequest request, Metadata? _, DateTime? _, CancellationToken _) =>
                TestHelper.CreateAsyncCall(new ValidateReliableChatPushRecipientsResponse
                {
                    EligibleUserIds = { request.Leases.Select(lease => lease.UserId) },
                    Permits =
                    {
                        request.Leases.Select(lease => new ReliableChatPushPermit
                        {
                            UserId = lease.UserId,
                            LeaseToken = lease.LeaseToken,
                            Eligible = true,
                            LeaseUntil = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddMinutes(2)),
                            DeliveryDeadline = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddMinutes(15)),
                        })
                    },
                }));
        messages.Setup(client => client.RecordReliableChatPushDevicesAsync(
                It.IsAny<RecordReliableChatPushDevicesRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback<RecordReliableChatPushDevicesRequest, Metadata?, DateTime?, CancellationToken>((request, _, _, _) =>
            {
                recorded.Add(request.Clone());
                sideEffectOrder.Add("record");
            })
            .Returns(TestHelper.CreateAsyncCall(new RecordReliableChatPushDevicesResponse()));
        messages.Setup(client => client.CompleteReliableChatPushAsync(
                It.IsAny<CompleteReliableChatPushRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback<CompleteReliableChatPushRequest, Metadata?, DateTime?, CancellationToken>((request, _, _, _) =>
            {
                completion = request.Clone();
                completionSignal.TrySetResult();
            })
            .Returns(TestHelper.CreateAsyncCall(new CompleteReliableChatPushResponse()));
        messagesApi.Setup(client => client.GetChatInfoAsync(
                It.IsAny<GetChatInfoRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetChatInfoResponse { Title = "Chat" }));
        userClient.Setup(client => client.GetByIdAsync(
                It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse { User = new User { FirstName = "Sender" } }));
        userClient.Setup(client => client.GetDevicesWithFirebaseTokensAsync(
                It.IsAny<GetDevicesWithFirebaseTokensRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetDevicesWithFirebaseTokensRequest request, Metadata? _, DateTime? _, CancellationToken _) =>
            {
                deviceRequests.Add(request.Clone());
                var current = tokenResponse.Clone();
                if (deviceLookupCount++ > 0)
                {
                    current.Tokens[0].FirebaseToken = "rotated-token-0";
                    current.Tokens[0].RegistrationId = "rotated-registration";
                }
                return TestHelper.CreateAsyncCall(current);
            });
        userClient.Setup(client => client.ClearFirebaseTokenIfMatchesAsync(
                It.IsAny<ClearFirebaseTokenIfMatchesRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback<ClearFirebaseTokenIfMatchesRequest, Metadata?, DateTime?, CancellationToken>((_, _, _, _) =>
                sideEffectOrder.Add("clear"))
            .Returns(TestHelper.CreateAsyncCall(new ClearFirebaseTokenIfMatchesResponse { Cleared = true }));
        firebase.Setup(service => service.SendReliableChatPushBatchAsync(
                It.IsAny<IReadOnlyList<ReliableChatPushTarget>>(),
                It.IsAny<ReliableChatPushPayload>(),
                It.IsAny<CancellationToken>()))
            .Callback<IReadOnlyList<ReliableChatPushTarget>, ReliableChatPushPayload, CancellationToken>(
                (targets, payload, _) =>
                {
                    batches.Add(targets.ToArray());
                    revisions.Add(payload.Content.HistoryRevision);
                })
            .Returns((IReadOnlyList<ReliableChatPushTarget> targets, ReliableChatPushPayload _, CancellationToken _) =>
                Task.FromResult<IReadOnlyList<ReliableChatPushSendResult>>(targets.Select(target =>
                {
                    var tokenSuffix = target.Token.StartsWith("rotated-token-", StringComparison.Ordinal)
                        ? target.Token.AsSpan("rotated-token-".Length)
                        : target.Token.AsSpan("token-".Length);
                    var index = int.Parse(tokenSuffix, System.Globalization.CultureInfo.InvariantCulture);
                    return index switch
                    {
                        498 => ReliableChatPushSendResult.Permanent(target, "InvalidArgument"),
                        499 => ReliableChatPushSendResult.Permanent(target, "unregistered"),
                        500 => ReliableChatPushSendResult.Transient(target, 120, "quota"),
                        _ => ReliableChatPushSendResult.Accepted(target),
                    };
                }).ToArray()));

        var dispatcher = new ReliableChatPushDispatcher(
            messages.Object,
            messagesApi.Object,
            userClient.Object,
            firebase.Object,
            new NotificationSnapshots(messages.Object, Mock.Of<IConfiguration>()),
            new MetricsCollector(),
            dispatcherLogger.Object);

        await dispatcher.StartAsync(CancellationToken.None);
        if (await Task.WhenAny(completionSignal.Task, Task.Delay(TimeSpan.FromSeconds(5))) != completionSignal.Task)
            errors.Select(exception => exception.ToString()).Should().BeEmpty();
        await completionSignal.Task.WaitAsync(TimeSpan.FromSeconds(5));
        await dispatcher.StopAsync(CancellationToken.None);

        if (senderId == 0)
        {
            userClient.Verify(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null,
                It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
            firebase.Verify(c => c.SendReliableChatPushBatchAsync(It.IsAny<IReadOnlyList<ReliableChatPushTarget>>(),
                It.Is<ReliableChatPushPayload>(p => p.SenderId == 0 && p.SenderName == "Unknown" && p.SenderAvatarUrl == ""),
                It.IsAny<CancellationToken>()), Times.Exactly(2));
        }
        batches.Select(batch => batch.Count).Should().Equal(500, 1);
        revisions.Should().Equal(5000000001L, 5000000002L);
        batches.First().First().RegistrationId.Should().Be("rotated-registration");
        batches.SelectMany(batch => batch).Should().Contain(target => target.DeviceId == deviceIds[0]);
        batches.SelectMany(batch => batch).Single(target => target.DeviceId == deviceIds[0]).Token.Should().Be("rotated-token-0");
        deviceRequests.Should().OnlyContain(request => request.ChatId == job.ChatId && request.UserIds.SequenceEqual(new[] { userId }));
        recorded.Should().HaveCount(2);
        var recordedResults = recorded.SelectMany(request => request.Results).ToArray();
        recordedResults.Should().HaveCount(501);
        recordedResults.Count(result => result.Outcome == ReliableChatPushDeviceOutcome.Accepted).Should().Be(498);
        recordedResults.Count(result => result.Outcome == ReliableChatPushDeviceOutcome.Permanent).Should().Be(2);
        recordedResults.Count(result => result.Outcome == ReliableChatPushDeviceOutcome.Transient).Should().Be(1);
        sideEffectOrder.Should().Equal("record", "clear", "record");
        userClient.Verify(client => client.ClearFirebaseTokenIfMatchesAsync(
            It.Is<ClearFirebaseTokenIfMatchesRequest>(r => r.ExpectedToken == "token-499"),
            null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Once);
        completion.Should().NotBeNull();
        completion!.Recipients.Should().ContainSingle().Which.Should().BeEquivalentTo(new
        {
            UserId = userId,
            LeaseToken = leaseToken,
            Suppressed = false,
            RetryDelaySeconds = 120,
            ErrorCode = "quota",
        }, options => options.ExcludingMissingMembers());
        completion.Recipients.Single().CurrentDeviceIds.Should().HaveCount(501);
    }

    [Theory]
    [InlineData(StatusCode.Unimplemented)]
    [InlineData(StatusCode.OK)]
    [InlineData(StatusCode.Unavailable)]
    public async Task DispatchJob_OnlySendsDueDeviceWhenSnapshotAllowsOrMessagesIsLegacy(StatusCode status)
    {
        var messages = new Mock<MessagesServerApi.MessagesServerApiClient>();
        var snapshot = messages.Setup(c => c.GetNotificationSnapshotAsync(It.IsAny<GetNotificationSnapshotRequest>(),
            null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()));
        if (status == StatusCode.OK)
            snapshot.Returns(TestHelper.CreateAsyncCall(new GetNotificationSnapshotResponse()));
        else
            snapshot.Throws(new RpcException(new Status(status, "")));
        var userClient = new Mock<UsersServerApi.UsersServerApiClient>();
        var messagesApi = new Mock<MessagesApi.MessagesApiClient>();
        var firebase = new Mock<FirebaseService>(Mock.Of<ILogger<FirebaseService>>(), Mock.Of<IConfiguration>());
        var completionSignal = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var batches = new List<IReadOnlyList<ReliableChatPushTarget>>();
        RecordReliableChatPushDevicesRequest? recorded = null;
        CompleteReliableChatPushRequest? completion = null;
        var eventId = Guid.NewGuid();
        var chatId = Guid.NewGuid().ToString("D");
        var userId = 42L;
        var leaseToken = Guid.NewGuid().ToString("D");
        var dueDeviceId = Guid.NewGuid();
        var laterDeviceId = Guid.NewGuid();
        var laterAt = DateTimeOffset.UtcNow.AddMinutes(3);
        var job = new ReliableChatPushJob
        {
            EventId = eventId.ToString("D"),
            ChatId = chatId,
            MessageId = 99,
            LocalOriginAt = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddSeconds(-8)),
            DeliveryDeadline = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddMinutes(15)),
            Message = new Message { Id = 99, SenderId = 7, Content = new MessageContent { Text = "hello" } },
        };
        job.Recipients.Add(new ReliableChatPushRecipient { UserId = userId, LeaseToken = leaseToken });
        job.Recipients[0].DeviceStates.AddRange(
        [
            new ReliableChatPushDeviceState
            {
                DeviceId = dueDeviceId.ToString("D"),
                TokenFingerprint = Fingerprint("due-token"),
                Status = 0,
                Attempts = 2,
                NextAttemptAt = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddSeconds(-1)),
            },
            new ReliableChatPushDeviceState
            {
                DeviceId = laterDeviceId.ToString("D"),
                TokenFingerprint = Fingerprint("later-token"),
                Status = 0,
                Attempts = 4,
                NextAttemptAt = Timestamp.FromDateTimeOffset(laterAt),
            },
        ]);
        var deviceResponse = new GetDevicesWithFirebaseTokensResponse
        {
            Tokens =
            {
                new DeviceFirebaseToken
                {
                    UserId = userId,
                    DeviceId = dueDeviceId.ToString("D"),
                    FirebaseToken = "due-token",
                    PushPlatform = PushPlatform.Android,
                },
                new DeviceFirebaseToken
                {
                    UserId = userId,
                    DeviceId = laterDeviceId.ToString("D"),
                    FirebaseToken = "later-token",
                    PushPlatform = PushPlatform.Android,
                },
            },
        };

        var claimCalls = 0;
        messages.Setup(client => client.ClaimReliableChatPushAsync(
                It.IsAny<ClaimReliableChatPushRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(() =>
            {
                if (claimCalls++ == 0)
                    return TestHelper.CreateAsyncCall(new ClaimReliableChatPushResponse { Jobs = { job } });
                if (status == StatusCode.Unavailable)
                    completionSignal.TrySetResult();
                return TestHelper.CreateAsyncCall(new ClaimReliableChatPushResponse());
            });
        messages.Setup(client => client.ValidateReliableChatPushRecipientsAsync(
                It.IsAny<ValidateReliableChatPushRecipientsRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((ValidateReliableChatPushRecipientsRequest request, Metadata? _, DateTime? _, CancellationToken _) =>
                TestHelper.CreateAsyncCall(new ValidateReliableChatPushRecipientsResponse
                {
                    Permits =
                    {
                        request.Leases.Select(lease => new ReliableChatPushPermit
                        {
                            UserId = lease.UserId,
                            LeaseToken = lease.LeaseToken,
                            Eligible = true,
                            LeaseUntil = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddMinutes(2)),
                            DeliveryDeadline = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow.AddMinutes(15)),
                        })
                    },
                }));
        messages.Setup(client => client.RecordReliableChatPushDevicesAsync(
                It.IsAny<RecordReliableChatPushDevicesRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback<RecordReliableChatPushDevicesRequest, Metadata?, DateTime?, CancellationToken>((request, _, _, _) =>
                recorded = request.Clone())
            .Returns(TestHelper.CreateAsyncCall(new RecordReliableChatPushDevicesResponse()));
        messages.Setup(client => client.CompleteReliableChatPushAsync(
                It.IsAny<CompleteReliableChatPushRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback<CompleteReliableChatPushRequest, Metadata?, DateTime?, CancellationToken>((request, _, _, _) =>
            {
                completion = request.Clone();
                completionSignal.TrySetResult();
            })
            .Returns(TestHelper.CreateAsyncCall(new CompleteReliableChatPushResponse()));
        messagesApi.Setup(client => client.GetChatInfoAsync(
                It.IsAny<GetChatInfoRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetChatInfoResponse { Title = "Chat" }));
        userClient.Setup(client => client.GetByIdAsync(
                It.IsAny<GetByIdRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse { User = new User { FirstName = "Sender" } }));
        userClient.Setup(client => client.GetDevicesWithFirebaseTokensAsync(
                It.IsAny<GetDevicesWithFirebaseTokensRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(deviceResponse));
        firebase.Setup(service => service.SendReliableChatPushBatchAsync(
                It.IsAny<IReadOnlyList<ReliableChatPushTarget>>(),
                It.IsAny<ReliableChatPushPayload>(),
                It.IsAny<CancellationToken>()))
            .Callback<IReadOnlyList<ReliableChatPushTarget>, ReliableChatPushPayload, CancellationToken>(
                (targets, _, _) => batches.Add(targets.ToArray()))
            .Returns((IReadOnlyList<ReliableChatPushTarget> targets, ReliableChatPushPayload _, CancellationToken _) =>
                Task.FromResult<IReadOnlyList<ReliableChatPushSendResult>>(
                    targets.Select(ReliableChatPushSendResult.Accepted).ToArray()));

        var dispatcher = new ReliableChatPushDispatcher(
            messages.Object,
            messagesApi.Object,
            userClient.Object,
            firebase.Object,
            new NotificationSnapshots(messages.Object, Mock.Of<IConfiguration>()),
            new MetricsCollector(),
            TestHelper.CreateLogger<ReliableChatPushDispatcher>());

        await dispatcher.StartAsync(CancellationToken.None);
        await completionSignal.Task.WaitAsync(TimeSpan.FromSeconds(5));
        await dispatcher.StopAsync(CancellationToken.None);

        if (status != StatusCode.Unimplemented)
        {
            batches.Should().BeEmpty();
            recorded.Should().BeNull();
            if (status == StatusCode.OK)
                completion!.Recipients.Single().Suppressed.Should().BeTrue();
            else
                completion.Should().BeNull(); // Lease remains retryable.
            return;
        }

        batches.Should().ContainSingle().Which.Should().ContainSingle().Which.Should().BeEquivalentTo(new
        {
            UserId = userId,
            DeviceId = dueDeviceId,
            Attempts = 2,
        }, options => options.ExcludingMissingMembers());
        recorded.Should().NotBeNull();
        recorded!.Results.Should().ContainSingle().Which.DeviceId.Should().Be(dueDeviceId.ToString("D"));
        completion.Should().NotBeNull();
        completion!.Recipients.Single().CurrentDeviceIds.Should().BeEquivalentTo(
            new[] { dueDeviceId.ToString("D"), laterDeviceId.ToString("D") });
    }

    private static string Fingerprint(string token) =>
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(token))).ToLowerInvariant();
}
