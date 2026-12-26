using Barkfluff.CloudMessaging.Consumers;
using Barkfluff.CloudMessaging.Services;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Shared;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;
using Google.Protobuf;
using Timestamp = Google.Protobuf.WellKnownTypes.Timestamp;
using Grpc.Core;
using MassTransit;
using Fcm = FirebaseAdmin.Messaging;

namespace BarkFluff.CloudMessaging.Tests.Consumers;

public class NotificationUpdateConsumerTests
{
    private readonly Guid _chatId = Guid.NewGuid();
    private readonly Mock<UsersServerApi.UsersServerApiClient> _users = new();
    private readonly Mock<MessagesServerApi.MessagesServerApiClient> _messages = new();
    private readonly List<Fcm.Message> _sent = [];
    private readonly NotificationUpdateConsumer _consumer;

    public NotificationUpdateConsumerTests()
    {
        _users.Setup(c => c.GetDevicesWithFirebaseTokensAsync(It.IsAny<GetDevicesWithFirebaseTokensRequest>(),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetDevicesWithFirebaseTokensResponse
            {
                Tokens =
                {
                    Android(2, "a"), Android(2, "a"), Android(2, "b"), Android(3, "read"), Android(4, "excluded"),
                    new DeviceFirebaseToken { UserId = 2, FirebaseToken = "legacy", PushPlatform = PushPlatform.Android },
                    new DeviceFirebaseToken { UserId = 2, FirebaseToken = "web", PushPlatform = PushPlatform.Web, RegistrationId = "ignored" }
                }
            }));
        _consumer = new NotificationUpdateConsumer(_users.Object,
            new NotificationSnapshots(_messages.Object, Mock.Of<IConfiguration>()), TestHelper.CaptureAndroid(_sent));
    }

    [Fact]
    public async Task Edit_ReplayRefreshesOnlyEligibleDevicesWithCurrentSnapshot()
    {
        var edit = Edit();
        _messages.Setup(c => c.GetNotificationSnapshotAsync(It.Is<GetNotificationSnapshotRequest>(r =>
                r.ChatId == _chatId.ToString() && r.MessageId == 5 && r.UserIds.SequenceEqual(new long[] { 2, 3 })),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetNotificationSnapshotResponse
            {
                Message = new Message
                {
                    Id = 5, SenderId = 1, HistoryRevision = 5000000000,
                    SentAt = Timestamp.FromDateTime(DateTime.UnixEpoch.AddSeconds(2)),
                    EditedAt = Timestamp.FromDateTime(DateTime.UnixEpoch.AddSeconds(3)),
                    Content = new MessageContent
                    {
                        Text = "latest",
                        Attachments = { new MessageAttachment
                        {
                            FileId = "file", PreviewFileId = "small", OriginServer = "peer", AttachmentSize = 9000000000,
                            FileName = "sensitive", Type = MessageAttachmentType.Image
                        } }
                    }
                },
                AttachmentCount = 3, EligibleUserIds = { 2 }
            }));

        await _consumer.Consume(edit);
        await _consumer.Consume(edit);

        _users.Verify(c => c.GetDevicesWithFirebaseTokensAsync(It.Is<GetDevicesWithFirebaseTokensRequest>(r =>
            r.ChatId == _chatId.ToString() && r.UserIds.SequenceEqual(new long[] { 2, 3 })),
            null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Exactly(2));
        _sent.Select(m => m.Token).Should().Equal("a", "b", "a", "b");
        foreach (var item in _sent)
        {
            item.Notification.Should().BeNull();
            var data = item.Data;
            data["type"].Should().Be("message_edited");
            data["event_id"].Should().Be(edit.Message.EventId.ToString());
            data["sender_id"].Should().Be("1");
            data["recipient_user_id"].Should().Be("2");
            data["registration_id"].Should().Be("registration-" + item.Token);
            data["message_text"].Should().Be("latest");
            data["history_revision"].Should().Be("5000000000");
            data["sent_at"].Should().Be("2000");
            data["edited_at"].Should().Be("3000");
            data["file_id"].Should().Be("file");
            data["preview_file_id"].Should().Be("small");
            data["origin_server"].Should().Be("peer");
            data["attachment_size"].Should().Be("9000000000");
            data["attachment_count"].Should().Be("3");
            data.Values.Should().NotContain("sensitive");
        }
    }

    [Theory]
    [InlineData(StatusCode.Unimplemented)]
    [InlineData(StatusCode.PermissionDenied)]
    [InlineData(StatusCode.Unavailable)]
    public async Task Edit_NoSnapshotNeverSendsQueuedText(StatusCode status)
    {
        _messages.Setup(c => c.GetNotificationSnapshotAsync(It.IsAny<GetNotificationSnapshotRequest>(),
                null, It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Throws(new RpcException(new Status(status, "")));
        if (status == StatusCode.Unavailable)
            await Assert.ThrowsAsync<RpcException>(() => _consumer.Consume(Edit()));
        else
            await _consumer.Consume(Edit());
        _sent.Should().BeEmpty();
    }

    [Fact]
    public async Task DeleteAndHide_OnlyAddressRegisteredMembersAndSendNoContent()
    {
        var deletion = Context(new MessageDeletedEvent
        {
            ChatId = _chatId, MessageId = 5, ChatMembers = [2], HistoryRevision = 5000000001, EventId = Guid.NewGuid()
        });
        await _consumer.Consume(deletion);
        var hide = Context(new ChatHiddenEvent
        {
            ChatId = _chatId, ChatMembers = [2], HiddenAt = DateTime.UnixEpoch.AddMilliseconds(1234), ContentWiped = true
        });
        await _consumer.Consume(hide);
        await _consumer.Consume(hide);
        await _consumer.Consume(Context(new ChatHiddenEvent { ChatId = _chatId, ChatMembers = [2] }));

        _sent.Select(m => m.Token).Should().Equal("a", "b", "a", "b", "a", "b");
        foreach (var item in _sent)
        {
            item.Notification.Should().BeNull();
            var expected = new Dictionary<string, string>
            {
                ["chat_id"] = _chatId.ToString(), ["recipient_user_id"] = "2", ["registration_id"] = "registration-" + item.Token
            };
            if (item.Data["type"] == "message_deleted")
            {
                expected["type"] = "message_deleted";
                expected["message_id"] = "5";
                expected["history_revision"] = "5000000001";
                expected["event_id"] = deletion.Message.EventId.ToString();
            }
            else
            {
                expected["type"] = "chat_hidden";
                expected["hidden_at"] = "1234";
                expected["content_wiped"] = "true";
            }
            item.Data.Should().BeEquivalentTo(expected);
        }
        _messages.VerifyNoOtherCalls();
    }

    private ConsumeContext<MessageEditedEvent> Edit() => Context(new MessageEditedEvent
    {
        ChatId = _chatId, ChatMembers = [1, 2, 2, 3], EventId = Guid.NewGuid(),
        Message = new Message { Id = 5, SenderId = 1, Content = new MessageContent { Text = "stale" } }.ToByteArray()
    });

    private static DeviceFirebaseToken Android(long id, string token) => new()
    {
        UserId = id, FirebaseToken = token, RegistrationId = "registration-" + token, PushPlatform = PushPlatform.Android
    };

    private static ConsumeContext<T> Context<T>(T message) where T : class =>
        Mock.Of<ConsumeContext<T>>(c => c.Message == message);
}
