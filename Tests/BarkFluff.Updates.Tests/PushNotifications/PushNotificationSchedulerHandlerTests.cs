using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Shared;
using BarkFluff.Updates.Features.PushNotifications;
using BarkFluff.Updates.Features.SubscribeNewMessages;

using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;

using Moq;

namespace BarkFluff.Updates.Tests.PushNotifications;

public class PushNotificationSchedulerHandlerTests
{
    [Fact]
    public async Task Handle_ReliablePushVersion_SuppressesLegacyPush()
    {
        var scopeFactory = new Mock<IServiceScopeFactory>();
        var metrics = new MetricsCollector();
        var handler = new PushNotificationSchedulerHandler(
            new PendingPushTracker(),
            scopeFactory.Object,
            NullLogger<PushNotificationSchedulerHandler>.Instance,
            metrics);
        var notification = new NewMessageNotification(
            new Message { Id = 12, SenderId = 7 },
            [7, 9],
            Guid.NewGuid(),
            PushDeliveryVersion: 1);

        await handler.Handle(notification, CancellationToken.None);

        scopeFactory.Verify(factory => factory.CreateScope(), Times.Never);
        metrics.SnapshotAndReset()
            .Should()
            .ContainKey("reliable_chat_push_legacy_push_suppressed")
            .WhoseValue.Should().Be(1);
    }
}
