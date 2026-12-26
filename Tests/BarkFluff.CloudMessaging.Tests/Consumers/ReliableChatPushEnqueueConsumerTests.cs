using Barkfluff.CloudMessaging.Consumers;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Shared;
using BarkFluff.Shared.Queue.Messages;
using Grpc.Core;
using Google.Protobuf;
using MassTransit;

namespace BarkFluff.CloudMessaging.Tests.Consumers;

public class ReliableChatPushEnqueueConsumerTests
{
    [Fact]
    public async Task Consume_UnmarkedMessageKeepsLegacyRouteAndDoesNotPersistReliableWork()
    {
        var messagesClient = new Mock<MessagesServerApi.MessagesServerApiClient>();
        var consumer = new ReliableChatPushEnqueueConsumer(
            messagesClient.Object,
            new MetricsCollector(),
            TestHelper.CreateLogger<ReliableChatPushEnqueueConsumer>());
        var context = new Mock<ConsumeContext<NewMessageEvent>>();
        context.Setup(value => value.Message).Returns(new NewMessageEvent { PushDeliveryVersion = 0 });

        await consumer.Consume(context.Object);

        messagesClient.Verify(client => client.EnqueueReliableChatPushAsync(
            It.IsAny<EnqueueReliableChatPushRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task Consume_MarkedMessagePersistsOnlyDistinctPositiveAudience()
    {
        var messagesClient = new Mock<MessagesServerApi.MessagesServerApiClient>();
        EnqueueReliableChatPushRequest? persisted = null;
        messagesClient.Setup(client => client.EnqueueReliableChatPushAsync(
                It.IsAny<EnqueueReliableChatPushRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback<EnqueueReliableChatPushRequest, Metadata?, DateTime?, CancellationToken>((request, _, _, _) =>
                persisted = request.Clone())
            .Returns(TestHelper.CreateAsyncCall(new EnqueueReliableChatPushResponse()));
        var consumer = new ReliableChatPushEnqueueConsumer(
            messagesClient.Object,
            new MetricsCollector(),
            TestHelper.CreateLogger<ReliableChatPushEnqueueConsumer>());
        var eventId = Guid.NewGuid();
        var chatId = Guid.NewGuid();
        var createdAt = DateTimeOffset.UtcNow.AddSeconds(-1);
        var message = new Message
        {
            Id = 77,
            SenderId = 4,
            HistoryRevision = 5000000000L,
            SentAt = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTimeOffset(createdAt),
            EditedAt = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTimeOffset(createdAt.AddSeconds(1)),
            Content = new MessageContent
            {
                Text = new string('x', 10_000),
                Attachments =
                {
                    new MessageAttachment { Type = MessageAttachmentType.Document, PreviewUrl = "document-preview" },
                    new MessageAttachment
                    {
                        Type = MessageAttachmentType.Image, PreviewUrl = "https://cdn.test/image-preview",
                        FileId = "image", PreviewFileId = "small", OriginServer = "peer.test", AttachmentSize = 9000000000L
                    },
                },
            },
        };
        var queueEvent = new NewMessageEvent
        {
            EventId = eventId,
            ChatId = chatId,
            PushDeliveryVersion = 1,
            LocalOriginAt = createdAt,
            Message = message.ToByteArray(),
            ChatMembers = [2, 2, 0, -5, 3],
        };
        var context = new Mock<ConsumeContext<NewMessageEvent>>();
        context.Setup(value => value.Message).Returns(queueEvent);
        context.Setup(value => value.CancellationToken).Returns(CancellationToken.None);

        await consumer.Consume(context.Object);

        persisted.Should().NotBeNull();
        persisted!.EventId.Should().Be(eventId.ToString("D"));
        persisted.ChatId.Should().Be(chatId.ToString("D"));
        persisted.MessageId.Should().Be(77);
        persisted.AudienceUserIds.Should().Equal(2, 3);
        persisted.AttachmentCount.Should().Be(2);
        persisted.Message.Id.Should().Be(77);
        persisted.Message.SenderId.Should().Be(4);
        persisted.Message.Content.Text.Should().HaveLength(101);
        persisted.Message.HistoryRevision.Should().Be(message.HistoryRevision);
        persisted.Message.SentAt.Should().Be(message.SentAt);
        persisted.Message.EditedAt.Should().Be(message.EditedAt);
        persisted.Message.Content.Attachments.Should().ContainSingle().Which.Should().BeEquivalentTo(message.Content.Attachments[1]);
        persisted.Message.CalculateSize().Should().BeLessThan(4096);
        persisted.LocalOriginAt.ToDateTimeOffset().Should().Be(createdAt);
    }

    [Fact]
    public async Task Consume_RetriesTransientMessagesFailureWithinOriginDeadline()
    {
        var messagesClient = new Mock<MessagesServerApi.MessagesServerApiClient>();
        var deadlines = new List<DateTime?>();
        var attempts = 0;
        messagesClient.Setup(client => client.EnqueueReliableChatPushAsync(
                It.IsAny<EnqueueReliableChatPushRequest>(), null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback<EnqueueReliableChatPushRequest, Metadata?, DateTime?, CancellationToken>((_, _, deadline, _) =>
                deadlines.Add(deadline))
            .Returns((EnqueueReliableChatPushRequest _, Metadata? _, DateTime? _, CancellationToken _) =>
            {
                if (Interlocked.Increment(ref attempts) == 1)
                    throw new RpcException(new Status(StatusCode.Unavailable, "Messages is restarting"));
                return TestHelper.CreateAsyncCall(new EnqueueReliableChatPushResponse());
            });

        var consumer = new ReliableChatPushEnqueueConsumer(
            messagesClient.Object,
            new MetricsCollector(),
            TestHelper.CreateLogger<ReliableChatPushEnqueueConsumer>());
        var createdAt = DateTimeOffset.UtcNow.AddSeconds(-5);
        var context = CreateContext(createdAt);

        await consumer.Consume(context.Object);

        attempts.Should().Be(2);
        deadlines.Should().HaveCount(2);
        deadlines.Should().OnlyContain(deadline => deadline.HasValue && deadline.Value <= createdAt.AddMinutes(15).UtcDateTime);
    }

    [Fact]
    public async Task Consume_AcknowledgesExpiredMarkedMessageWithoutCallingMessages()
    {
        var messagesClient = new Mock<MessagesServerApi.MessagesServerApiClient>();
        var consumer = new ReliableChatPushEnqueueConsumer(
            messagesClient.Object,
            new MetricsCollector(),
            TestHelper.CreateLogger<ReliableChatPushEnqueueConsumer>());
        var context = CreateContext(DateTimeOffset.UtcNow.AddMinutes(-16));

        await consumer.Consume(context.Object);

        messagesClient.Verify(client => client.EnqueueReliableChatPushAsync(
            It.IsAny<EnqueueReliableChatPushRequest>(), It.IsAny<Metadata?>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    private static Mock<ConsumeContext<NewMessageEvent>> CreateContext(DateTimeOffset createdAt)
    {
        var context = new Mock<ConsumeContext<NewMessageEvent>>();
        context.Setup(value => value.Message).Returns(new NewMessageEvent
        {
            EventId = Guid.NewGuid(),
            ChatId = Guid.NewGuid(),
            PushDeliveryVersion = 1,
            LocalOriginAt = createdAt,
            Message = new Message { Id = 77, SenderId = 4, Content = new MessageContent { Text = "hello" } }.ToByteArray(),
            ChatMembers = [2],
        });
        context.Setup(value => value.CancellationToken).Returns(CancellationToken.None);
        return context;
    }
}
