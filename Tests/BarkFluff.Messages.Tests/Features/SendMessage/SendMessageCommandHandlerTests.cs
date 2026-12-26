using System.Text.Json;

using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.ListChatAttachments;
using BarkFluff.Messages.Features.SendMessage;
using BarkFluff.Messages.Mapping;
using BarkFluff.Messages.Features.SessionActivity;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;
using BarkFluff.Shared.Queue.Messages;

using Google.Protobuf;
using Grpc.Core;

using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;

using OutgoingMsg = BarkFluff.Messages.Features.SendMessage.OutgoingMessage;
using Message = BarkFluff.Messages.Domain.Message;
using MessageContent = BarkFluff.Messages.Domain.MessageContent;
using MessageContentType = BarkFluff.Messages.Domain.MessageContentType;

namespace BarkFluff.Messages.Tests.Features.SendMessage;

public class SendMessageCommandHandlerTests
{
    private readonly TestHelper _h = new();
    private readonly Mock<ISessionActivity> _activity = new();
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient;
    private readonly Mock<FilesServerApi.FilesServerApiClient> _filesClient;
    private readonly ChatCache _chatCache;
    private readonly MessageQueueSender _queueSender;

    public SendMessageCommandHandlerTests()
    {
        _usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        _filesClient = new Mock<FilesServerApi.FilesServerApiClient>();
        var cacheMock = new Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache>();
        _chatCache = new ChatCache(cacheMock.Object, TestHelper.CreateLogger<ChatCache>());
        _queueSender = new MessageQueueSender(_h.PublishEndpointMock.Object);
        SetupUsersClient(2);
    }

    private SendMessageCommandHandler CreateHandler(long userId, TestHelper? testHelper = null)
    {
        var helper = testHelper ?? _h;
        return new SendMessageCommandHandler(
            helper.ChatsStorage,
            _usersClient.Object,
            helper.CreateUserContext(userId, "phone"),
            _filesClient.Object,
            _chatCache,
            helper.MessagesStorage,
            new MessageQueueSender(helper.PublishEndpointMock.Object),
            TestHelper.CreateConfiguration(),
            helper.Metrics,
            helper.CreateReplyPreviewResolver(),
            new UserAccountStatusCache(),
            TestHelper.CreateLogger<SendMessageCommandHandler>(), _activity.Object);
    }

    private NewMessageEvent GetQueuedEvent()
    {
        var row = _h.DbContext.MessageOutbox.Should().ContainSingle().Subject;
        return JsonSerializer.Deserialize<NewMessageEvent>(row.Payload)
            ?? throw new InvalidOperationException("Outbox payload is empty");
    }

    private void SetupUsersClient(long userId, string firstName = "Test", string lastName = "User", string username = "testuser", AccountStatus accountStatus = AccountStatus.Active)
    {
        var response = new GetByIdResponse
        {
            User = new User { Id = userId, FirstName = firstName, LastName = lastName, Username = username, AccountStatus = accountStatus }
        };
        _usersClient.Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(new AsyncUnaryCall<GetByIdResponse>(
                Task.FromResult(response),
                Task.FromResult(new Metadata()),
                () => Status.DefaultSuccess,
                () => new Metadata(),
                () => { }));
        _usersClient.Setup(c => c.GetAccountRestrictionAsync(It.IsAny<GetAccountRestrictionRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetAccountRestrictionResponse
            {
                Restriction = new AccountRestrictionInfo { Status = accountStatus }
            }));
    }

    [Fact]
    public async Task Handle_BotSend_DoesNotSignalUserActivity()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = chat.Id, SenderId = 1, Message = new OutgoingMsg { Text = "bot" }
        }, default);
        _activity.VerifyNoOtherCalls();
    }

    [Fact]
    public async Task Handle_OnlyRequestedVoiceKeepsWaveformInResponseOutboxAndProfile()
    {
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), Guid.NewGuid(), "remote.test");
        SetupUsersClient(1, username: "alice");
        var voice = Guid.NewGuid().ToString();
        var audio = Guid.NewGuid().ToString();
        var invalid = Guid.NewGuid().ToString();
        var other = Guid.NewGuid().ToString();
        var bytes = new byte[63];
        bytes[0] = 255;
        bytes[62] = 15;
        var wave = ByteString.CopyFrom(bytes);
        bytes[62] = 16;
        var outgoing = new Proto.Messages.OutgoingMessage
        {
            FilesIds = { voice, audio, invalid },
            VoiceWaveforms =
            {
                [voice.ToUpperInvariant()] = wave, [audio] = wave, [invalid] = ByteString.CopyFrom(bytes),
                [other] = wave, ["bad-key"] = wave
            }
        };
        var command = Proto.Messages.OutgoingMessage.Parser.ParseFrom(outgoing.ToByteArray()).ToCommandMessage();
        command.VoiceWaveforms!.Keys.Should().BeEquivalentTo(new[] { Guid.Parse(voice), Guid.Parse(audio) });
        _filesClient.Setup(c => c.GetFilesDataAsync(It.IsAny<GetFilesDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetFilesDataResponse
            {
                FilesInfos =
                {
                    new UploadFileInfo { Id = voice, Type = UploadFileType.MessageAttachmentVoice },
                    new UploadFileInfo { Id = audio, Type = UploadFileType.MessageAttachmentAudio },
                    new UploadFileInfo { Id = invalid, Type = UploadFileType.MessageAttachmentVoice }
                }
            }));

        var result = await CreateHandler(1).Handle(new SendMessageCommand { ChatId = chat.Id, Message = command }, default);
        var queued = GetQueuedEvent();
        foreach (var message in new[] { result.Message, Proto.Shared.Message.Parser.ParseFrom(queued.Message) })
        {
            message.Content.Attachments.Should().HaveCount(3);
            var file = message.Content.Attachments.Single(a => !a.VoiceWaveform.IsEmpty);
            file.FileId.Should().Be(voice);
            file.VoiceWaveform.ToByteArray().Should().Equal(wave.ToByteArray());
        }
        queued.FederatedAttachments!.Single(a => a.VoiceWaveform != null).VoiceWaveform.Should().Equal(wave.ToByteArray());

        _h.DbContext.ChangeTracker.Clear();
        var profile = new ListChatAttachmentsCommandHandler(_h.CreateUserContext(1), _h.ChatsStorage, _h.MessagesStorage,
            _filesClient.Object, TestHelper.CreateLogger<ListChatAttachmentsCommandHandler>());
        var page = await profile.Handle(new ListChatAttachmentsCommand
        {
            ChatId = chat.Id, AttachmentType = MessageAttachmentType.Voice, Size = 10
        }, default);
        page.Attachments.Single(a => a.Attachment.FileId == voice).Attachment.VoiceWaveform.ToByteArray()
            .Should().Equal(wave.ToByteArray());
    }

    [Fact]
    public async Task Handle_ValidTextMessage_SendsAndReturnsResponse()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "Hello" }
        }, CancellationToken.None);

        result.Should().NotBeNull();
        result.Message.Content.Text.Should().Be("Hello");
        GetQueuedEvent().Message.Should().NotBeEmpty();
        _h.PublishEndpointMock.VerifyNoOtherCalls();
    }

    [Fact]
    public async Task Handle_RestrictedDirectChatPeer_RejectsClientMessage()
    {
        const long userId = 1;
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        SetupUsersClient(2, accountStatus: AccountStatus.Blocked);
        var handler = CreateHandler(userId);

        var act = () => handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "not delivered" }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<BarkFluff.Shared.Exceptions.Users.UserUnavailableException>();
        _h.DbContext.Messages.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_RestrictedDirectChatPeer_RejectsServerBotMessage()
    {
        SetupUsersClient(2, accountStatus: AccountStatus.PendingDeletion);
        var handler = CreateHandler(1);

        var act = () => handler.Handle(new SendMessageCommand
        {
            SenderId = 99,
            UserId = 2,
            Message = new OutgoingMsg { Text = "not delivered" }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<BarkFluff.Shared.Exceptions.Users.UserUnavailableException>();
        _h.DbContext.Messages.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_SameClientOperationId_ReturnsTheSameMessageAndSingleOutboxEntry()
    {
        var userId = 1L;
        var operationId = Guid.NewGuid();
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var handler = CreateHandler(userId);
        var command = new SendMessageCommand
        {
            ChatId = chat.Id,
            ClientOperationId = operationId,
            Message = new OutgoingMsg { Text = "Hello once" }
        };

        var first = await handler.Handle(command, CancellationToken.None);
        var second = await handler.Handle(command, CancellationToken.None);

        _activity.Verify(a => a.Record(It.Is<UserContext>(user => user.UserId == userId && user.DeviceId == "phone")), Times.Once);
        second.Message.Id.Should().Be(first.Message.Id);
        second.Message.ClientOperationId.Should().Be(operationId.ToString());
        first.ChatId.Should().Be(chat.Id.ToString());
        second.ChatId.Should().Be(chat.Id.ToString());
        _h.DbContext.Messages.Should().ContainSingle();
        _h.DbContext.MessageOutbox.Should().ContainSingle();
    }

    [Fact]
    public async Task Handle_ExistingClientOperationIdReturnsBeforeValidationAndMetrics()
    {
        var userId = 1L;
        var operationId = Guid.NewGuid();
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var handler = CreateHandler(userId);

        var first = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            ClientOperationId = operationId,
            Message = new OutgoingMsg { Text = "sent once" }
        }, CancellationToken.None);
        var firstMetrics = _h.Metrics.SnapshotAndResetDetailed(out var hadCounterActivity);

        hadCounterActivity.Should().BeTrue();
        firstMetrics.Counters.Should().ContainKey("messages_sent");

        var duplicate = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            ClientOperationId = operationId,
            Message = null
        }, CancellationToken.None);
        var duplicateMetrics = _h.Metrics.SnapshotAndResetDetailed(out hadCounterActivity);

        duplicate.Message.Id.Should().Be(first.Message.Id);
        duplicate.ChatId.Should().Be(chat.Id.ToString());
        hadCounterActivity.Should().BeFalse();
        duplicateMetrics.Counters.Should().BeEmpty();
        duplicateMetrics.Gauges.Should().BeEquivalentTo(firstMetrics.Gauges);
        _h.DbContext.Messages.Should().ContainSingle();
        _h.DbContext.MessageOutbox.Should().ContainSingle();
    }

    [Fact]
    public async Task Handle_SameClientOperationIdWithDifferentChat_ConflictsWithoutReturningExistingMessage()
    {
        const long userId = 1;
        var operationId = Guid.NewGuid();
        var originalChat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var otherChat = await _h.SeedChat(memberUserIds: [userId, 3]);
        var handler = CreateHandler(userId);
        await handler.Handle(new SendMessageCommand
        {
            ChatId = originalChat.Id,
            ClientOperationId = operationId,
            Message = new OutgoingMsg { Text = "first destination" }
        }, CancellationToken.None);

        var act = () => handler.Handle(new SendMessageCommand
        {
            ChatId = otherChat.Id,
            ClientOperationId = operationId,
            Message = null
        }, CancellationToken.None);

        var error = await act.Should().ThrowAsync<RpcException>();
        error.Which.StatusCode.Should().Be(StatusCode.AlreadyExists);
        _h.DbContext.Messages.Should().ContainSingle();
        _h.DbContext.Messages.Single().ChatId.Should().Be(originalChat.Id);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Handle_RetryToSelfCannotReturnAnExistingMessageToAnotherUser(bool useUuid)
    {
        const long senderId = 1;
        const long recipientId = 2;
        var operationId = Guid.NewGuid();
        var senderUuid = Guid.NewGuid();
        var chat = await _h.SeedChat(memberUserIds: [senderId, recipientId]);
        var handler = CreateHandler(senderId);
        _usersClient.Setup(client => client.GetUsersByUuidAsync(
                It.IsAny<GetUsersByUuidRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetUsersByUuidResponse
            {
                Users = { new UserProfileByUuid { Found = true, UserId = senderId, Uuid = senderUuid.ToString() } }
            }));
        var first = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            ClientOperationId = operationId,
            Message = new OutgoingMsg { Text = "to another user" }
        }, CancellationToken.None);

        var sameRecipient = await handler.Handle(new SendMessageCommand
        {
            UserId = recipientId,
            ClientOperationId = operationId,
            Message = new OutgoingMsg { Text = "to another user" }
        }, CancellationToken.None);
        sameRecipient.Message.Id.Should().Be(first.Message.Id);
        sameRecipient.ChatId.Should().Be(chat.Id.ToString());

        var act = () => handler.Handle(new SendMessageCommand
        {
            UserId = useUuid ? null : senderId,
            UserUuid = useUuid ? senderUuid : null,
            ClientOperationId = operationId,
            Message = new OutgoingMsg { Text = "to self" }
        }, CancellationToken.None);

        var error = await act.Should().ThrowAsync<RpcException>();
        error.Which.StatusCode.Should().Be(StatusCode.AlreadyExists);
        _h.DbContext.Messages.Should().ContainSingle();
    }

    [Fact]
    public async Task Handle_SaveRaceWinnerReturnsBeforeReplyPreviewAndMessageMetrics()
    {
        const long senderId = 1;
        const long peerId = 2;
        var operationId = Guid.NewGuid();
        var chat = await _h.SeedChat(memberUserIds: [senderId, peerId]);
        var replyTarget = await _h.SeedMessage(chat.Id, senderId: peerId, text: "original");
        var fileId = Guid.NewGuid();
        var filesResponse = new GetFilesDataResponse
        {
            FilesInfos =
            {
                new UploadFileInfo
                {
                    Id = fileId.ToString(),
                    Type = UploadFileType.MessageAttachmentImage,
                    FileSize = 10
                }
            }
        };
        var winner = new Message
        {
            ChatId = chat.Id,
            ClientOperationId = operationId,
            Content = new MessageContent { Text = "winner" },
            ReadBy = [senderId],
            SenderId = senderId,
            SentAt = DateTime.UtcNow,
            Type = MessageContentType.Generic,
            ReplyToMessageId = replyTarget.Id
        };
        var winnerSaved = false;

        _filesClient.Setup(c => c.GetFilesDataAsync(
                It.IsAny<GetFilesDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns((GetFilesDataRequest request, Metadata? headers, DateTime? deadline, CancellationToken token) =>
            {
                if (!winnerSaved)
                {
                    winnerSaved = true;
                    _h.MessagesStorage.AddMessageWithOutboxAsync(
                        winner,
                        savedMessage => _queueSender.CreateMessageEvent(
                            savedMessage,
                            chat.Id,
                            [senderId, peerId],
                            new Dictionary<string, UploadFileInfo>()),
                        CancellationToken.None).GetAwaiter().GetResult();
                }

                return TestHelper.CreateAsyncCall(filesResponse);
            });
        _usersClient.Setup(c => c.ListByIdsAsync(
                It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new ListByIdsResponse()));

        var handler = new SendMessageCommandHandler(
            _h.ChatsStorage,
            _usersClient.Object,
            _h.CreateUserContext(senderId),
            _filesClient.Object,
            _chatCache,
            _h.MessagesStorage,
            _queueSender,
            TestHelper.CreateConfiguration(),
            _h.Metrics,
            _h.CreateReplyPreviewResolver(_usersClient.Object),
            new UserAccountStatusCache(),
            TestHelper.CreateLogger<SendMessageCommandHandler>());

        var result = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            ClientOperationId = operationId,
            Message = new OutgoingMsg
            {
                Text = "loser",
                FileIds = [fileId],
                ReplyToMessageId = replyTarget.Id
            }
        }, CancellationToken.None);
        var metrics = _h.Metrics.SnapshotAndResetDetailed(out var hadCounterActivity);

        result.Message.Id.Should().Be(winner.Id);
        result.ChatId.Should().Be(chat.Id.ToString());
        hadCounterActivity.Should().BeFalse();
        metrics.Counters.Should().BeEmpty();
        _usersClient.Verify(c => c.ListByIdsAsync(
            It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Never);
        _h.DbContext.Messages.Should().HaveCount(2);
        _h.DbContext.MessageOutbox.Should().ContainSingle();
    }

    [Fact]
    public async Task Handle_SaveRaceWithDifferentUserRecipient_Conflicts()
    {
        const long senderId = 1;
        const long requestedRecipientId = 2;
        const long winnerRecipientId = 3;
        var operationId = Guid.NewGuid();
        var winnerChat = await _h.SeedChat(memberUserIds: [senderId, winnerRecipientId]);
        await _h.SeedChat(memberUserIds: [senderId, requestedRecipientId]);
        var winner = new Message
        {
            ChatId = winnerChat.Id,
            ClientOperationId = operationId,
            Content = new MessageContent { Text = "winner" },
            ReadBy = [senderId],
            SenderId = senderId,
            SentAt = DateTime.UtcNow,
            Type = MessageContentType.Generic
        };
        var winnerSaved = false;
        var fileId = Guid.NewGuid();
        var filesResponse = new GetFilesDataResponse
        {
            FilesInfos =
            {
                new UploadFileInfo
                {
                    Id = fileId.ToString(),
                    Type = UploadFileType.MessageAttachmentImage,
                    FileSize = 10
                }
            }
        };

        _filesClient.Setup(client => client.GetFilesDataAsync(
                It.IsAny<GetFilesDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns((GetFilesDataRequest request, Metadata? headers, DateTime? deadline, CancellationToken token) =>
            {
                if (!winnerSaved)
                {
                    winnerSaved = true;
                    _h.MessagesStorage.AddMessageWithOutboxAsync(
                        winner,
                        savedMessage => _queueSender.CreateMessageEvent(
                            savedMessage,
                            winnerChat.Id,
                            [senderId, winnerRecipientId],
                            new Dictionary<string, UploadFileInfo>()),
                        CancellationToken.None).GetAwaiter().GetResult();
                }

                return TestHelper.CreateAsyncCall(filesResponse);
            });

        var handler = CreateHandler(senderId);
        var act = () => handler.Handle(new SendMessageCommand
        {
            UserId = requestedRecipientId,
            ClientOperationId = operationId,
            Message = new OutgoingMsg { Text = "loser", FileIds = [fileId] }
        }, CancellationToken.None);

        var error = await act.Should().ThrowAsync<RpcException>();
        error.Which.StatusCode.Should().Be(StatusCode.AlreadyExists);
        winnerSaved.Should().BeTrue();
        _h.DbContext.Messages.Should().ContainSingle();
        _h.DbContext.Messages.Single().ChatId.Should().Be(winnerChat.Id);
        _h.DbContext.MessageOutbox.Should().ContainSingle();
    }

    [Fact]
    public async Task Handle_WithoutClientOperationId_PreservesLegacyNonIdempotentContract()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var handler = CreateHandler(userId);

        var first = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "legacy" }
        }, CancellationToken.None);
        var second = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "legacy" }
        }, CancellationToken.None);

        second.Message.Id.Should().NotBe(first.Message.Id);
        _h.DbContext.Messages.Should().HaveCount(2);
        _h.DbContext.MessageOutbox.Should().HaveCount(2);
    }

    [Fact]
    public async Task Handle_NullMessage_ThrowsMessageNotContainContextException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new SendMessageCommand { ChatId = Guid.NewGuid(), Message = null }, CancellationToken.None);

        await act.Should().ThrowAsync<MessageNotContainContextException>();
    }

    [Fact]
    public async Task Handle_EmptyMessage_ThrowsMessageNotContainContextException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = Guid.NewGuid(),
            Message = new OutgoingMsg()
        }, CancellationToken.None);

        await act.Should().ThrowAsync<MessageNotContainContextException>();
    }

    [Fact]
    public async Task Handle_TextTooLong_ThrowsMessageTextTooLongException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = Guid.NewGuid(),
            Message = new OutgoingMsg { Text = new string('a', 4097) }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<MessageTextTooLongException>();
    }

    [Fact]
    public async Task Handle_TextExactlyMax_DoesNotThrow()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var handler = CreateHandler(userId);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = new string('a', 4096) }
        }, CancellationToken.None);

        await act.Should().NotThrowAsync<MessageTextTooLongException>();
    }

    [Fact]
    public async Task Handle_TooManyAttachments_ThrowsTooManyAttachmentsException()
    {
        var handler = CreateHandler(1);
        var fileIds = Enumerable.Range(0, 11).Select(_ => Guid.NewGuid()).ToList();

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = Guid.NewGuid(),
            Message = new OutgoingMsg { FileIds = fileIds }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<TooManyAttachmentsException>();
    }

    [Fact]
    public async Task Handle_NoChatIdNoUserId_ThrowsSourceForSendMessageNotSetException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            Message = new OutgoingMsg { Text = "hello" }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<SourceForSendMessageNotSetException>();
    }

    [Fact]
    public async Task Handle_NoAccessToChat_ThrowsNoAccessToChatException()
    {
        var chat = await _h.SeedChat(memberUserIds: [99, 100]);
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "hello" }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<NoAccessToChatException>();
    }

    [Fact]
    public async Task Handle_UserIdCreatesNewChat_CreatesPersonChat()
    {
        SetupUsersClient(2);
        SetupUsersClient(1);
        var handler = CreateHandler(1);

        var result = await handler.Handle(new SendMessageCommand
        {
            UserId = 2,
            Message = new OutgoingMsg { Text = "hello" }
        }, CancellationToken.None);

        result.Should().NotBeNull();
        result.Message.Content.Text.Should().Be("hello");
    }

    [Fact]
    public async Task Handle_FileValidationFailureKeepsNewPersonChat()
    {
        _usersClient.Setup(c => c.GetByIdAsync(
                It.Is<GetByIdRequest>(request => request.UserId == 2), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse
            {
                User = new User { Id = 2, FirstName = "Peer", AccountStatus = AccountStatus.Active }
            }));
        _usersClient.Setup(c => c.GetByIdAsync(
                It.Is<GetByIdRequest>(request => request.UserId == 1), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse
            {
                User = new User { Id = 1, FirstName = "Sender", AccountStatus = AccountStatus.Active }
            }));
        _filesClient.Setup(c => c.GetFilesDataAsync(
                It.IsAny<GetFilesDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetFilesDataResponse
            {
                FilesInfos =
                {
                    new UploadFileInfo
                    {
                        Id = Guid.NewGuid().ToString(),
                        Type = (UploadFileType)999
                    }
                }
            }));
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            UserId = 2,
            Message = new OutgoingMsg { FileIds = [Guid.NewGuid()] }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<FileNotSupportedException>();
        _h.DbContext.Chats.Should().ContainSingle();
        _h.DbContext.ChatMembers.Should().HaveCount(2);
        _h.DbContext.Messages.Should().BeEmpty();
        _h.DbContext.MessageOutbox.Should().BeEmpty();
    }

    [Fact]
    public async Task Handle_OutboxWriteFailureKeepsNewChatAndRollsBackMessage()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection).Options;
        var helper = new TestHelper(options);
        await using var context = helper.DbContext;
        await context.Database.EnsureCreatedAsync();
        await context.Database.ExecuteSqlRawAsync("""
            CREATE TRIGGER reject_outbox_insert BEFORE INSERT ON "MessageOutbox"
            BEGIN
                SELECT RAISE(ABORT, 'Outbox insert rejected');
            END;
            """);

        var send = () => CreateHandler(1, helper).Handle(new SendMessageCommand
        {
            UserId = 2,
            Message = new OutgoingMsg { Text = "not committed" }
        }, CancellationToken.None);

        var failure = await send.Should().ThrowAsync<DbUpdateException>();
        failure.Which.InnerException.Should().BeOfType<SqliteException>()
            .Which.Message.Should().Contain("Outbox insert rejected");

        await using var verification = new MessagesContext(options);
        var chat = await verification.Chats.Include(chat => chat.Members).SingleAsync();
        chat.Members!.Select(member => member.UserId).Should().BeEquivalentTo(new long?[] { 1, 2 });
        (await verification.Messages.ToListAsync()).Should().BeEmpty();
        (await verification.MessageOutbox.ToListAsync()).Should().BeEmpty();
        helper.PublishEndpointMock.VerifyNoOtherCalls();
    }

    [Fact]
    public async Task Handle_MaxAttachmentsAllowed_DoesNotThrow()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var fileIds = Enumerable.Range(0, 10).Select(_ => Guid.NewGuid()).ToList();

        var filesInfoResponse = new GetFilesDataResponse();
        foreach (var fid in fileIds)
        {
            filesInfoResponse.FilesInfos.Add(new UploadFileInfo
            {
                Id = fid.ToString(),
                Type = UploadFileType.MessageAttachmentImage,
                FileSize = 100
            });
        }

        _filesClient.Setup(c => c.GetFilesDataAsync(It.IsAny<GetFilesDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(new AsyncUnaryCall<GetFilesDataResponse>(
                Task.FromResult(filesInfoResponse),
                Task.FromResult(new Metadata()),
                () => Status.DefaultSuccess,
                () => new Metadata(),
                () => { }));

        var handler = CreateHandler(userId);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { FileIds = fileIds }
        }, CancellationToken.None);

        await act.Should().NotThrowAsync<TooManyAttachmentsException>();
    }

    [Fact]
    public async Task Handle_ExistingFederatedChatViaChatId_MarksMessageFederated()
    {
        // Отправка последующих сообщений в уже существующий fed-DM через chat_id (docs/rearch/05,
        // «Отправка последующих сообщений») — не только через явный user_uuid первого сообщения.
        var userId = 1L;
        var localUuid = Guid.NewGuid();
        var remoteUuid = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(userId, localUuid, remoteUuid, "remote.test");
        SetupUsersClient(userId, username: "alice");
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "second message" }
        }, CancellationToken.None);

        result.Message.FederatedId.Should().NotBeNullOrEmpty();
        result.Message.SenderUuid.Should().Be(localUuid.ToString());

        var queuedEvent = GetQueuedEvent();
        queuedEvent.IsFederated.Should().BeTrue();
        queuedEvent.RemoteParticipants.Should().ContainSingle();
        queuedEvent.RemoteParticipants[0].Uuid.Should().Be(remoteUuid);
        queuedEvent.SenderUuid.Should().Be(localUuid);
        queuedEvent.SenderFid.Should().Be("@alice:remote.test");
        queuedEvent.LastChangeAt.Should().HaveValue();
    }

    [Fact]
    public async Task Handle_NewFederatedChatByUuidMarksFirstMessageAndInvitees()
    {
        var userId = 1L;
        var localUuid = Guid.NewGuid();
        var remoteUuid = Guid.NewGuid();
        _usersClient.Setup(c => c.GetByIdAsync(
                It.Is<GetByIdRequest>(request => request.UserId == userId), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse
            {
                User = new User
                {
                    Id = userId,
                    Username = "alice",
                    Uuid = localUuid.ToString(),
                    AccountStatus = AccountStatus.Active
                }
            }));
        _usersClient.Setup(c => c.GetUsersByUuidAsync(
                It.IsAny<GetUsersByUuidRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetUsersByUuidResponse
            {
                Users =
                {
                    new UserProfileByUuid
                    {
                        Uuid = remoteUuid.ToString(),
                        Found = true,
                        IsRemote = true,
                        ServerName = "remote.test"
                    }
                }
            }));
        var handler = CreateHandler(userId);

        var result = await handler.Handle(new SendMessageCommand
        {
            UserUuid = remoteUuid,
            Message = new OutgoingMsg { Text = "first message" }
        }, CancellationToken.None);

        var queuedEvent = GetQueuedEvent();
        var createdChat = _h.DbContext.Chats.Single(chat => chat.IsFederated);
        result.Message.Content.Text.Should().Be("first message");
        queuedEvent.ChatId.Should().Be(createdChat.Id);
        queuedEvent.IsFederated.Should().BeTrue();
        queuedEvent.IsFirstMessageInChat.Should().BeTrue();
        queuedEvent.InitiatorUuid.Should().Be(localUuid);
        queuedEvent.InviteeUuid.Should().Be(remoteUuid);
        queuedEvent.RemoteParticipants.Should().ContainSingle()
            .Which.Uuid.Should().Be(remoteUuid);
        queuedEvent.RemoteParticipants[0].ServerName.Should().Be("remote.test");
        queuedEvent.SenderUuid.Should().Be(localUuid);
        queuedEvent.SenderFid.Should().Be("@alice:remote.test");
        _h.DbContext.Chats.Should().ContainSingle(chat => chat.IsFederated);
        _h.DbContext.Messages.Should().ContainSingle(message => message.ChatId == createdChat.Id);
    }

    [Fact]
    public async Task Handle_RejectedFederatedChat_ThrowsFederatedDmRejectedException()
    {
        // Этап 2.5: чат отклонён (invitee запретил fed-DM) — понятная ошибка вместо тихой отправки
        // в чат, который вторая сторона никогда не увидит.
        var userId = 1L;
        var chat = await _h.SeedFederatedChat(
            userId, Guid.NewGuid(), Guid.NewGuid(), "remote.test", Domain.FederatedStatus.Rejected);
        var handler = CreateHandler(userId);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "hello" }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<FederatedDmRejectedException>();
    }

    [Fact]
    public async Task Handle_ConcurrentFederatedChatCreation_AdoptsWinnerChat()
    {
        // Баг #9a: два параллельных SendMessage(user_uuid=X) для нового fed-DM — CreateFederatedChatAsync
        // под конфликтом уникального индекса пары внутренне возвращает чат ПОБЕДИТЕЛЯ гонки (другой Id).
        // Обработчик обязан принять его, а не продолжать со своим локально сгенерированным chatId
        // (иначе сообщение осиротеет — Message.ChatId без реального Chat/ChatMember).
        var userId = 1L;
        var localUuid = Guid.NewGuid();
        var targetUuid = Guid.NewGuid();

        _usersClient.Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(new AsyncUnaryCall<GetByIdResponse>(
                Task.FromResult(new GetByIdResponse { User = new User { Id = userId, Username = "alice", Uuid = localUuid.ToString() } }),
                Task.FromResult(new Metadata()), () => Status.DefaultSuccess, () => new Metadata(), () => { }));
        _usersClient.Setup(c => c.GetUsersByUuidAsync(It.IsAny<GetUsersByUuidRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(new AsyncUnaryCall<GetUsersByUuidResponse>(
                Task.FromResult(new GetUsersByUuidResponse
                {
                    Users = { new UserProfileByUuid { Uuid = targetUuid.ToString(), Found = true, IsRemote = true, ServerName = "remote.test" } },
                }),
                Task.FromResult(new Metadata()), () => Status.DefaultSuccess, () => new Metadata(), () => { }));

        // "Победитель" гонки — реальный persisted чат с ДРУГОЙ uuid-парой (чтобы pre-check
        // FindActiveFederatedChatByUuidPairAsync для настоящей пары localUuid/targetUuid его не находил
        // и код действительно дошёл до CreateFederatedChatAsync), но с валидным членством отправителя.
        var winnerChat = await _h.SeedFederatedChat(userId, localUuid, Guid.NewGuid(), "other.test");

        var chatsStorageMock = new Mock<ChatsStorage>(_h.DbContext) { CallBase = true };
        chatsStorageMock
            .Setup(s => s.CreateFederatedChatAsync(
                It.IsAny<Guid>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<Guid>(), It.IsAny<string>(), It.IsAny<Guid>(), It.IsAny<Guid>(),
                It.IsAny<CancellationToken>()))
            .ReturnsAsync(winnerChat);

        var handler = new SendMessageCommandHandler(
            chatsStorageMock.Object,
            _usersClient.Object,
            _h.CreateUserContext(userId),
            _filesClient.Object,
            _chatCache,
            _h.MessagesStorage,
            _queueSender,
            TestHelper.CreateConfiguration(),
            _h.Metrics,
            _h.CreateReplyPreviewResolver(),
            new UserAccountStatusCache(),
            TestHelper.CreateLogger<SendMessageCommandHandler>());

        await handler.Handle(new SendMessageCommand
        {
            UserUuid = targetUuid,
            Message = new OutgoingMsg { Text = "race" }
        }, CancellationToken.None);

        _h.DbContext.Messages.Should().ContainSingle(m => m.ChatId == winnerChat.Id);
        var queuedEvent = GetQueuedEvent();
        queuedEvent.ChatId.Should().Be(winnerChat.Id);
        queuedEvent.IsFirstMessageInChat.Should().BeFalse();
        queuedEvent.InitiatorUuid.Should().BeNull();
        queuedEvent.InviteeUuid.Should().BeNull();
    }

    [Fact]
    public async Task Handle_UnsupportedFileType_ThrowsFileNotSupportedException()
    {
        var userId = 1L;
        var chat = await _h.SeedChat(memberUserIds: [userId, 2]);
        var fileId = Guid.NewGuid();

        var filesInfoResponse = new GetFilesDataResponse
        {
            FilesInfos = { new UploadFileInfo { Id = fileId.ToString(), Type = (UploadFileType)999 } }
        };

        _filesClient.Setup(c => c.GetFilesDataAsync(It.IsAny<GetFilesDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(new AsyncUnaryCall<GetFilesDataResponse>(
                Task.FromResult(filesInfoResponse),
                Task.FromResult(new Metadata()),
                () => Status.DefaultSuccess,
                () => new Metadata(),
                () => { }));

        var handler = CreateHandler(userId);

        var act = async () => await handler.Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { FileIds = [fileId] }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<FileNotSupportedException>();
    }
}
