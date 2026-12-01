using System.Text.Json;

using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.SendMessage;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;
using BarkFluff.Shared.Queue.Messages;

using Grpc.Core;

using OutgoingMsg = BarkFluff.Messages.Features.SendMessage.OutgoingMessage;

namespace BarkFluff.Messages.Tests.Features.SendMessage;

public class SendMessageCommandHandlerTests
{
    private readonly TestHelper _h = new();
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

    private SendMessageCommandHandler CreateHandler(long userId)
    {
        return new SendMessageCommandHandler(
            _h.ChatsStorage,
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

        second.Message.Id.Should().Be(first.Message.Id);
        second.Message.ClientOperationId.Should().Be(operationId.ToString());
        first.ChatId.Should().Be(chat.Id.ToString());
        second.ChatId.Should().Be(chat.Id.ToString());
        _h.DbContext.Messages.Should().ContainSingle();
        _h.DbContext.MessageOutbox.Should().ContainSingle();
    }

    [Fact]
    public async Task Handle_SameClientOperationIdWithDifferentChat_ConflictsWithoutReturningExistingMessage()
    {
        var userId = 1L;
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
            Message = new OutgoingMsg { Text = "second destination" }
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
        _usersClient.Setup(c => c.GetUsersByUuidAsync(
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
