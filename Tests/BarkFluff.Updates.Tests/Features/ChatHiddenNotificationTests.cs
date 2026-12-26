using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.SubscribeChatHidden;
using BarkFluff.Updates.Features.SubscribeChatHidden.Handlers;
using Grpc.Core;
using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Updates.Tests.Features;

public class ChatHiddenNotificationTests
{
    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task Broadcast_OnlyToRecipients_PreservesOptionalTimestamp(bool legacy)
    {
        var subscriptions = new StreamSubscriptionsManager();
        var phone = new Mock<IServerStreamWriter<ChatHiddenEvent>>();
        var other = new Mock<IServerStreamWriter<ChatHiddenEvent>>();
        subscriptions.RegisterSubscription(1, phone.Object);
        subscriptions.RegisterSubscription(2, other.Object);
        var handler = new ChatHiddenNotificationHandler(subscriptions,
            NullLogger<ChatHiddenNotificationHandler>.Instance, new MetricsCollector());
        DateTime? hiddenAt = legacy ? null : DateTime.UtcNow;
        await handler.Handle(new ChatHiddenNotification(Guid.NewGuid(), [1], false, hiddenAt), CancellationToken.None);

        phone.Verify(s => s.WriteAsync(It.Is<ChatHiddenEvent>(e =>
            !e.ContentWiped && (e.HiddenAt == null ? (DateTime?)null : e.HiddenAt.ToDateTime()) == hiddenAt),
            It.IsAny<CancellationToken>()), Times.Once);
        other.Verify(s => s.WriteAsync(It.IsAny<ChatHiddenEvent>(), It.IsAny<CancellationToken>()), Times.Never);
    }
}
