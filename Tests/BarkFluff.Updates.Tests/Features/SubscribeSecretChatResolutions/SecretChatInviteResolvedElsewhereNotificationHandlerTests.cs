using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.SubscribeSecretChatResolutions;
using BarkFluff.Updates.Features.SubscribeSecretChatResolutions.Handlers;

using Grpc.Core;

using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Updates.Tests.Features.SubscribeSecretChatResolutions;

public class SecretChatInviteResolvedElsewhereNotificationHandlerTests
{
    private const long RecipientUserId = 42;

    [Fact]
    public async Task Handle_DeliversOnlyToTargetDeviceWithResolvedElsewhereFlag()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var targetDeviceId = Guid.NewGuid();
        var winnerDeviceId = Guid.NewGuid();
        var targetStream = new Mock<IServerStreamWriter<SecretChatInviteResolutionEvent>>();
        SecretChatInviteResolutionEvent? delivered = null;
        targetStream
            .Setup(stream => stream.WriteAsync(It.IsAny<SecretChatInviteResolutionEvent>(), It.IsAny<CancellationToken>()))
            .Callback<SecretChatInviteResolutionEvent, CancellationToken>((evt, _) => delivered = evt)
            .Returns(Task.CompletedTask);
        var winnerStream = new Mock<IServerStreamWriter<SecretChatInviteResolutionEvent>>();
        var otherUserStream = new Mock<IServerStreamWriter<SecretChatInviteResolutionEvent>>();

        subscriptions.RegisterSubscription(RecipientUserId, targetDeviceId, targetStream.Object);
        subscriptions.RegisterSubscription(RecipientUserId, winnerDeviceId, winnerStream.Object);
        subscriptions.RegisterSubscription(7, targetDeviceId, otherUserStream.Object);
        var handler = new SecretChatInviteResolvedElsewhereNotificationHandler(
            subscriptions,
            NullLogger<SecretChatInviteResolvedElsewhereNotificationHandler>.Instance,
            new MetricsCollector());

        await handler.Handle(new SecretChatInviteResolvedElsewhereNotification(
            "group-1", "invite-target", RecipientUserId, targetDeviceId, winnerDeviceId, Accepted: false), CancellationToken.None);

        targetStream.Verify(stream => stream.WriteAsync(
            It.IsAny<SecretChatInviteResolutionEvent>(), It.IsAny<CancellationToken>()), Times.Once);
        winnerStream.Verify(stream => stream.WriteAsync(
            It.IsAny<SecretChatInviteResolutionEvent>(), It.IsAny<CancellationToken>()), Times.Never);
        otherUserStream.Verify(stream => stream.WriteAsync(
            It.IsAny<SecretChatInviteResolutionEvent>(), It.IsAny<CancellationToken>()), Times.Never);

        delivered!.ResolvedElsewhere.Should().BeTrue();
        delivered.InviteId.Should().Be("invite-target");
        delivered.InviteGroupId.Should().Be("group-1");
        delivered.RecipientDeviceId.Should().Be(winnerDeviceId.ToString());
        delivered.Accepted.Should().BeFalse();
    }

    [Fact]
    public async Task Handle_TargetDeviceOffline_DoesNotDeliverToWinnerDevice()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var targetDeviceId = Guid.NewGuid();
        var winnerDeviceId = Guid.NewGuid();
        var winnerStream = new Mock<IServerStreamWriter<SecretChatInviteResolutionEvent>>();
        subscriptions.RegisterSubscription(RecipientUserId, winnerDeviceId, winnerStream.Object);
        var handler = new SecretChatInviteResolvedElsewhereNotificationHandler(
            subscriptions,
            NullLogger<SecretChatInviteResolvedElsewhereNotificationHandler>.Instance,
            new MetricsCollector());

        await handler.Handle(new SecretChatInviteResolvedElsewhereNotification(
            "group-1", "invite-target", RecipientUserId, targetDeviceId, winnerDeviceId, Accepted: true), CancellationToken.None);

        winnerStream.Verify(stream => stream.WriteAsync(
            It.IsAny<SecretChatInviteResolutionEvent>(), It.IsAny<CancellationToken>()), Times.Never);
    }
}
