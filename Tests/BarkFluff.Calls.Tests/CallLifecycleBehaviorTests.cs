using BarkFluff.Calls.Domain;
using BarkFluff.Calls.Persistence;
using BarkFluff.Calls.Services;
using BarkFluff.Proto.Calls;
using BarkFluff.Proto.Messages;

using Grpc.Core;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Calls.Tests;

public class CallLifecycleBehaviorTests
{
    [Fact]
    public async Task AcceptTwice_ActivatesSameCallAndDismissesOtherDevices()
    {
        var options = new DbContextOptionsBuilder<CallsContext>()
            .UseInMemoryDatabase(Guid.NewGuid().ToString()).Options;
        using var db = new CallsContext(options);
        var call = TestHelper.AddDirectCall(db, 1, 2, CallStatus.Ringing);
        var subscriptions = new CallEventSubscriptionsManager();
        var answeringDevice = Guid.NewGuid();
        var answeringStream = new CapturingStreamWriter();
        var otherDeviceStream = new CapturingStreamWriter();
        var callerStream = new CapturingStreamWriter();
        subscriptions.RegisterSubscription(2, answeringDevice, answeringStream);
        subscriptions.RegisterSubscription(2, Guid.NewGuid(), otherDeviceStream);
        subscriptions.RegisterSubscription(1, Guid.NewGuid(), callerStream);
        var api = TestHelper.CreateService(db, 2, subscriptions, new CallQualityStore(), answeringDevice.ToString());
        var request = new AcceptCallRequest { CallId = call.Id.ToString() };

        var first = await api.AcceptCall(request, TestHelper.CreateCallContext());
        var answeredAt = call.AnsweredAt;
        using var repeatedDb = new CallsContext(options);
        var repeatedApi = TestHelper.CreateService(repeatedDb, 2, subscriptions, new CallQualityStore(), answeringDevice.ToString());
        await repeatedApi.AcceptCall(request, TestHelper.CreateCallContext());
        using var verificationDb = new CallsContext(options);
        var persisted = await verificationDb.CallSessions.SingleAsync();

        persisted.Status.Should().Be(CallStatus.Active);
        persisted.AnsweredAt.Should().Be(answeredAt).And.NotBeNull();
        first.LivekitUrl.Should().Be(TestHelper.LiveKitPublicUrl);
        first.AccessToken.Should().NotBeNullOrEmpty();
        answeringStream.Events.Should().BeEmpty();
        otherDeviceStream.Events.Should().HaveCount(2).And.OnlyContain(e => e.Accepted.AcceptedByUserId == 2);
        callerStream.Events.Should().HaveCount(2).And.OnlyContain(e => e.Accepted.CallId == call.Id.ToString());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task EndOrRejectTwice_PostsOnlyOneSystemMessage(bool reject)
    {
        var options = new DbContextOptionsBuilder<CallsContext>()
            .UseInMemoryDatabase(Guid.NewGuid().ToString()).Options;
        using var db = new CallsContext(options);
        var call = TestHelper.AddDirectCall(db, 1, 2, reject ? CallStatus.Ringing : CallStatus.Active);
        var messages = new Mock<MessagesServerApi.MessagesServerApiClient>();
        messages.Setup(c => c.PostCallSystemMessageAsync(
                It.IsAny<PostCallSystemMessageRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(new AsyncUnaryCall<PostCallSystemMessageResponse>(
                Task.FromResult(new PostCallSystemMessageResponse()), Task.FromResult(new Metadata()),
                () => Status.DefaultSuccess, () => new Metadata(), () => { }));
        var subscriptions = new CallEventSubscriptionsManager();
        var stream = new CapturingStreamWriter();
        subscriptions.RegisterSubscription(1, Guid.NewGuid(), stream);
        for (var i = 0; i < 2; i++)
        {
            using var requestDb = new CallsContext(options);
            var api = TestHelper.CreateService(requestDb, 2, subscriptions, new CallQualityStore(), messagesClient: messages.Object);
            if (reject)
                await api.RejectCall(new RejectCallRequest { CallId = call.Id.ToString() }, TestHelper.CreateCallContext());
            else
                await api.EndCall(new EndCallRequest { CallId = call.Id.ToString() }, TestHelper.CreateCallContext());
        }

        using var verificationDb = new CallsContext(options);
        var persisted = await verificationDb.CallSessions.SingleAsync();
        persisted.Status.Should().Be(CallStatus.Ended);
        persisted.EndReason.Should().Be(reject ? CallEndReasonKind.Rejected : CallEndReasonKind.Hangup);
        persisted.EndedByUserId.Should().Be(2);
        messages.Verify(c => c.PostCallSystemMessageAsync(
            It.Is<PostCallSystemMessageRequest>(r => r.Person.CallerUserId == 1 && r.Person.CalleeUserId == 2),
            null, null, It.IsAny<CancellationToken>()), Times.Once);
        if (!reject)
            stream.Events.Should().ContainSingle().Which.Ended.CallId.Should().Be(call.Id.ToString());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task EndOrReject_NonParticipantCannotChangeCall(bool reject)
    {
        using var db = TestHelper.CreateContext();
        var call = TestHelper.AddDirectCall(db, 1, 2, CallStatus.Ringing);
        var api = TestHelper.CreateService(db, 99, new CallEventSubscriptionsManager(), new CallQualityStore());
        Func<Task> act = async () =>
        {
            if (reject)
                await api.RejectCall(new RejectCallRequest { CallId = call.Id.ToString() }, TestHelper.CreateCallContext());
            else
                await api.EndCall(new EndCallRequest { CallId = call.Id.ToString() }, TestHelper.CreateCallContext());
        };

        (await act.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.PermissionDenied);
        call.Status.Should().Be(CallStatus.Ringing);
    }

    [Fact]
    public async Task EndedCall_IsReturnedInParticipantHistory()
    {
        using var db = TestHelper.CreateContext();
        var call = TestHelper.AddDirectCall(db, 1, 2, CallStatus.Active);
        TestHelper.AddDirectCall(db, 3, 4, CallStatus.Ended);
        var api = TestHelper.CreateService(db, 2, new CallEventSubscriptionsManager(), new CallQualityStore());
        await api.EndCall(new EndCallRequest { CallId = call.Id.ToString() }, TestHelper.CreateCallContext());

        var history = await api.ListCallHistory(new ListCallHistoryRequest(), TestHelper.CreateCallContext());

        var item = history.Items.Should().ContainSingle().Which;
        item.CallId.Should().Be(call.Id.ToString());
        item.PeerUserId.Should().Be(1);
        item.Direction.Should().Be(CallDirection.Incoming);
        item.EndReason.Should().Be(CallEndReason.CallEndHangup);
    }
}
