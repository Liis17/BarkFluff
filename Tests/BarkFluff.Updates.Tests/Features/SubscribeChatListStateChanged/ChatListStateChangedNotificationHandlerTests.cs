using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.SubscribeChatListStateChanged;
using BarkFluff.Updates.Features.SubscribeChatListStateChanged.Handlers;

using Grpc.Core;

using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Updates.Tests.Features.SubscribeChatListStateChanged;

public class ChatListStateChangedNotificationHandlerTests
{
    private static readonly Guid ChatId = Guid.Parse("11111111-2222-3333-4444-555555555555");

    private readonly StreamSubscriptionsManager _subscriptions = new();

    private ChatListStateChangedNotificationHandler Handler() =>
        new(_subscriptions, NullLogger<ChatListStateChangedNotificationHandler>.Instance, new MetricsCollector());

    [Fact]
    public async Task Handle_DeliversStateToEveryDeviceOfUserIncludingCallerAndNotOthers()
    {
        var phone = new Mock<IServerStreamWriter<ChatListStateChangedEvent>>();
        var desktop = new Mock<IServerStreamWriter<ChatListStateChangedEvent>>();
        var otherUser = new Mock<IServerStreamWriter<ChatListStateChangedEvent>>();
        _subscriptions.RegisterSubscription(1, phone.Object);
        _subscriptions.RegisterSubscription(1, desktop.Object);
        _subscriptions.RegisterSubscription(2, otherUser.Object);

        await Handler().Handle(
            new ChatListStateChangedNotification(1, ChatId, Archived: true, Pinned: false, PinnedAt: null, MarkedUnread: true),
            CancellationToken.None);

        var expected = (ChatListStateChangedEvent e) =>
            e.ChatId == ChatId.ToString() && e.Archived && !e.Pinned && e.MarkedUnread && e.PinnedAt is null;
        phone.Verify(s => s.WriteAsync(It.Is<ChatListStateChangedEvent>(e => expected(e)), It.IsAny<CancellationToken>()), Times.Once);
        desktop.Verify(s => s.WriteAsync(It.Is<ChatListStateChangedEvent>(e => expected(e)), It.IsAny<CancellationToken>()), Times.Once);
        otherUser.Verify(s => s.WriteAsync(It.IsAny<ChatListStateChangedEvent>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task Handle_PinnedChat_CarriesPinnedAtAsUtcTimestamp()
    {
        var phone = new Mock<IServerStreamWriter<ChatListStateChangedEvent>>();
        _subscriptions.RegisterSubscription(1, phone.Object);
        var pinnedAt = new DateTime(2026, 12, 6, 10, 30, 0, DateTimeKind.Unspecified);

        await Handler().Handle(
            new ChatListStateChangedNotification(1, ChatId, Archived: false, Pinned: true, PinnedAt: pinnedAt, MarkedUnread: false),
            CancellationToken.None);

        phone.Verify(s => s.WriteAsync(
                It.Is<ChatListStateChangedEvent>(e => e.Pinned && e.PinnedAt.ToDateTime() == DateTime.SpecifyKind(pinnedAt, DateTimeKind.Utc)),
                It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Handle_BrokenStream_DoesNotBlockOtherDevices()
    {
        var broken = new Mock<IServerStreamWriter<ChatListStateChangedEvent>>();
        broken.Setup(s => s.WriteAsync(It.IsAny<ChatListStateChangedEvent>(), It.IsAny<CancellationToken>()))
            .ThrowsAsync(new RpcException(new Status(StatusCode.Unavailable, "gone")));
        var healthy = new Mock<IServerStreamWriter<ChatListStateChangedEvent>>();
        _subscriptions.RegisterSubscription(1, broken.Object);
        _subscriptions.RegisterSubscription(1, healthy.Object);

        await Handler().Handle(
            new ChatListStateChangedNotification(1, ChatId, Archived: false, Pinned: false, PinnedAt: null, MarkedUnread: false),
            CancellationToken.None);

        healthy.Verify(s => s.WriteAsync(It.IsAny<ChatListStateChangedEvent>(), It.IsAny<CancellationToken>()), Times.Once);
    }
}
