using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.SubscribeSecretMessages;
using BarkFluff.Updates.Features.SubscribeSecretMessages.Handlers;

using Grpc.Core;

using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Updates.Tests.Features.SubscribeSecretMessages;

public class NewSecretMessageNotificationHandlerTests
{
    [Fact]
    public async Task Handle_RoutesOnlyToTargetDeviceAndContinuesAfterAnotherStreamFails()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var recipientDeviceId = Guid.NewGuid();
        var otherDeviceId = Guid.NewGuid();
        var failedStream = new Mock<IServerStreamWriter<NewSecretMessageEvent>>();
        failedStream
            .Setup(stream => stream.WriteAsync(It.IsAny<NewSecretMessageEvent>(), It.IsAny<CancellationToken>()))
            .ThrowsAsync(new RpcException(new Status(StatusCode.Unavailable, "disconnected")));
        var healthyStream = new Mock<IServerStreamWriter<NewSecretMessageEvent>>();
        NewSecretMessageEvent? delivered = null;
        healthyStream
            .Setup(stream => stream.WriteAsync(It.IsAny<NewSecretMessageEvent>(), It.IsAny<CancellationToken>()))
            .Callback<NewSecretMessageEvent, CancellationToken>((message, _) => delivered = message)
            .Returns(Task.CompletedTask);
        var otherDeviceStream = new Mock<IServerStreamWriter<NewSecretMessageEvent>>();

        subscriptions.RegisterSubscription(42, recipientDeviceId, failedStream.Object);
        subscriptions.RegisterSubscription(42, recipientDeviceId, healthyStream.Object);
        subscriptions.RegisterSubscription(42, otherDeviceId, otherDeviceStream.Object);
        var handler = new NewSecretMessageNotificationHandler(
            subscriptions,
            NullLogger<NewSecretMessageNotificationHandler>.Instance,
            new MetricsCollector());

        await handler.Handle(new NewSecretMessageNotification(
            "message-17",
            7,
            Guid.NewGuid(),
            42,
            recipientDeviceId,
            [1, 2, 3],
            DateTime.UtcNow), CancellationToken.None);

        failedStream.Verify(stream => stream.WriteAsync(
            It.IsAny<NewSecretMessageEvent>(), It.IsAny<CancellationToken>()), Times.Once);
        healthyStream.Verify(stream => stream.WriteAsync(
            It.IsAny<NewSecretMessageEvent>(), It.IsAny<CancellationToken>()), Times.Once);
        otherDeviceStream.Verify(stream => stream.WriteAsync(
            It.IsAny<NewSecretMessageEvent>(), It.IsAny<CancellationToken>()), Times.Never);
        delivered!.Envelope.MessageId.Should().Be("message-17");
    }
}
