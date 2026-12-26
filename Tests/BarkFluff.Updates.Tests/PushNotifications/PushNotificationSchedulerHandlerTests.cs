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
    public void LegacyPush_PrefersImageAndKeepsSizeInBytesAndVersion()
    {
        var sent = DateTime.UtcNow;
        var message = new Message
        {
            Id = 12, SenderId = 7, HistoryRevision = 9,
            SentAt = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(sent),
            EditedAt = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(sent.AddSeconds(1)),
            Content = new MessageContent
            {
                Attachments =
                {
                    new MessageAttachment { Type = MessageAttachmentType.Document, FileId = "doc" },
                    new MessageAttachment { Type = MessageAttachmentType.Image, FileId = "image",
                        PreviewFileId = "preview", OriginServer = "peer.test", AttachmentSize = 3456789123L }
                }
            }
        };

        var push = PushNotificationSchedulerHandler.CreatePush(new NewMessageNotification(message, [7, 9], Guid.NewGuid()), 9);
        push.Should().BeEquivalentTo(new
        {
            RecipientUserIds = new[] { 9L }, HistoryRevision = 9L, SentAt = sent, EditedAt = sent.AddSeconds(1),
            AttachmentCount = 2, FileId = "image", PreviewFileId = "preview", OriginServer = "peer.test",
            AttachmentSize = 3456789123L, ContentType = (int)MessageAttachmentType.Image
        });
    }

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
