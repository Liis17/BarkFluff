using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.SendMessage;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;

using Grpc.Core;

using Microsoft.EntityFrameworkCore;

using OutgoingMsg = BarkFluff.Messages.Features.SendMessage.OutgoingMessage;

namespace BarkFluff.Messages.Tests.Features.SendMessage;

/// <summary>
/// Разделение reply и forward. До него оба действия шли одним полем
/// <c>forwarded_message_id</c> и хранились одинаково — снапшотом оригинала.
/// </summary>
public class SendMessageReplyForwardTests
{
    private readonly TestHelper _h = new();
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient = new();
    private readonly Mock<FilesServerApi.FilesServerApiClient> _filesClient = new();
    private readonly ChatCache _chatCache;
    private readonly MessageQueueSender _queueSender;

    public SendMessageReplyForwardTests()
    {
        var cacheMock = new Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache>();
        _chatCache = new ChatCache(cacheMock.Object, TestHelper.CreateLogger<ChatCache>());
        _queueSender = new MessageQueueSender(_h.PublishEndpointMock.Object);

        _usersClient.Setup(c => c.ListByIdsAsync(It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new ListByIdsResponse
            {
                Users = { new User { Id = 2, FirstName = "Original", LastName = "Author" } }
            }));
        _usersClient.Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns((GetByIdRequest request, Metadata? _, DateTime? _, CancellationToken _) =>
                TestHelper.CreateAsyncCall(new GetByIdResponse
                {
                    User = new User { Id = request.UserId, AccountStatus = AccountStatus.Active }
                }));
        _usersClient.Setup(c => c.GetAccountRestrictionAsync(It.IsAny<GetAccountRestrictionRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetAccountRestrictionResponse
            {
                Restriction = new AccountRestrictionInfo { Status = AccountStatus.Active }
            }));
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
            _h.CreateReplyPreviewResolver(_usersClient.Object),
            new UserAccountStatusCache(),
            TestHelper.CreateLogger<SendMessageCommandHandler>());
    }

    // ---------- Reply ----------

    [Fact]
    public async Task Reply_StoresReferenceInsteadOfSnapshot()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, senderId: 2, text: "original text");

        var result = await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "answer", ReplyToMessageId = original.Id }
        }, CancellationToken.None);

        // Ссылка, а не копия: вложения-снапшота у ответа нет вовсе.
        result.Message.ReplyTo.Should().NotBeNull();
        result.Message.ReplyTo.MessageId.Should().Be(original.Id);
        result.Message.ReplyTo.TextPreview.Should().Be("original text");
        result.Message.Content.Attachments.Should().BeEmpty();
    }

    [Fact]
    public async Task Reply_ToMessageFromAnotherChat_ThrowsMessageNotFound()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var otherChat = await _h.SeedChat(memberUserIds: [1, 3]);
        var foreign = await _h.SeedMessage(otherChat.Id, senderId: 3);

        var act = async () => await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "answer", ReplyToMessageId = foreign.Id }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<MessageNotFoundException>();
    }

    [Fact]
    public async Task Reply_ToDeletedMessage_ThrowsMessageNotFound()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var deleted = await _h.SeedMessage(chat.Id, senderId: 2, isDeleted: true);

        var act = async () => await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = "answer", ReplyToMessageId = deleted.Id }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<MessageNotFoundException>();
    }

    [Fact]
    public async Task Reply_WithoutTextOrFiles_ThrowsMessageNotContainContext()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, senderId: 2);

        // Ответ содержимым не является — в отличие от пересылки.
        var act = async () => await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { ReplyToMessageId = original.Id }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<MessageNotContainContextException>();
    }

    // ---------- Quote ----------

    [Fact]
    public async Task ReplyQuote_IsMatchedToOriginalAndReachesResponseAndOutbox()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, senderId: 2, text: "one **two** one");

        var result = await CreateHandler(1).Handle(Quoted(chat.Id, original.Id, "one", 11), CancellationToken.None);

        var expected = new Proto.Shared.ReplyQuote { Text = "one", Offset = 12 };
        result.Message.ReplyQuote.Should().Be(expected);
        var row = await _h.DbContext.MessageOutbox.SingleAsync();
        var queueEvent = System.Text.Json.JsonSerializer.Deserialize<BarkFluff.Shared.Queue.Messages.NewMessageEvent>(row.Payload)!;
        Proto.Shared.Message.Parser.ParseFrom(queueEvent.Message).ReplyQuote.Should().Be(expected);
    }

    [Fact]
    public async Task ReplyQuote_AbsentInOriginal_SendsOrdinaryReply()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, senderId: 2, text: "original text");

        var result = await CreateHandler(1).Handle(Quoted(chat.Id, original.Id, "forged text", 0), CancellationToken.None);

        result.Message.ReplyQuote.Should().BeNull();
        result.Message.ReplyToMessageId.Should().Be(original.Id);
        result.Message.ReplyTo.TextPreview.Should().Be("original text");
    }

    [Fact]
    public async Task ReplyQuote_InvalidOrWithoutReply_IsRejectedWithoutSaving()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, senderId: 2, text: new string('a', 2000));

        foreach (var command in new[]
        {
            Quoted(chat.Id, null, "a", 0),
            Quoted(chat.Id, original.Id, "", 0),
            Quoted(chat.Id, original.Id, new string('a', 1025), 0),
        })
        {
            var act = () => CreateHandler(1).Handle(command, CancellationToken.None);
            (await act.Should().ThrowAsync<ReplyQuoteNotValidException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        }

        (await _h.DbContext.Messages.CountAsync()).Should().Be(1);
    }

    [Fact]
    public async Task ReplyQuote_RepeatedOperation_ReturnsStoredMessageEvenAfterOriginalIsDeleted()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, senderId: 2, text: "original text");
        var command = Quoted(chat.Id, original.Id, "text", 0);
        command.ClientOperationId = Guid.NewGuid();
        var handler = CreateHandler(1);

        var first = await handler.Handle(command, CancellationToken.None);
        var repeated = await handler.Handle(command, CancellationToken.None);
        repeated.Message.Id.Should().Be(first.Message.Id);
        repeated.Message.ReplyQuote.Should().Be(new Proto.Shared.ReplyQuote { Text = "text", Offset = 9 });

        original.IsDeleted = true;
        original.ClearContent();
        await _h.DbContext.SaveChangesAsync();
        var afterDelete = await handler.Handle(command, CancellationToken.None);

        afterDelete.Message.Id.Should().Be(first.Message.Id);
        afterDelete.Message.ReplyQuote.Should().BeNull();
        (await _h.DbContext.Messages.CountAsync()).Should().Be(2);
    }

    private static SendMessageCommand Quoted(Guid chatId, long? originalId, string text, int offset) => new()
    {
        ChatId = chatId,
        Message = new OutgoingMsg { Text = "answer", ReplyToMessageId = originalId, ReplyQuote = new ReplyQuote(text, offset) }
    };

    // ---------- Forward ----------

    [Fact]
    public async Task Forward_SeveralMessages_KeepsClientOrderAndRecordsOrigin()
    {
        var source = await _h.SeedChat(memberUserIds: [1, 2]);
        var target = await _h.SeedChat(memberUserIds: [1, 3]);
        var first = await _h.SeedMessage(source.Id, senderId: 2, text: "first");
        var second = await _h.SeedMessage(source.Id, senderId: 2, text: "second");
        var remoteAuthorId = Guid.NewGuid();
        var localFileId = Guid.NewGuid().ToString();
        var remoteFileId = Guid.NewGuid().ToString();
        second.SenderId = null;
        second.SenderUuid = remoteAuthorId;
        first.Content!.Attachments!.Add(new MessageAttachment
        {
            Type = MessageAttachmentType.Document,
            FileId = localFileId
        });
        second.Content!.Attachments!.Add(new MessageAttachment
        {
            Type = MessageAttachmentType.Voice,
            VoiceWaveform = new byte[63],
            FileId = remoteFileId,
            OriginServer = "remote.test"
        });
        await _h.DbContext.SaveChangesAsync();

        _usersClient.Setup(client => client.GetUsersByUuidAsync(
                It.Is<GetUsersByUuidRequest>(request => request.Uuids.Count == 1 &&
                    request.Uuids[0] == remoteAuthorId.ToString()), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetUsersByUuidResponse
            {
                Users = { new UserProfileByUuid
                {
                    Uuid = remoteAuthorId.ToString(),
                    Found = true,
                    FirstName = "Remote",
                    LastName = "Author"
                } }
            }));
        _filesClient.Setup(client => client.GetFilesDataAsync(
                It.Is<GetFilesDataRequest>(request => request.FileIds.Count == 2 &&
                    request.FileIds.Contains(localFileId) && request.FileIds.Contains(remoteFileId)),
                null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetFilesDataResponse()));

        // Порядок задаёт клиент, а не выдача БД — просим обратный.
        var result = await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = target.Id,
            Message = new OutgoingMsg { Text = string.Empty, ForwardedMessageIds = [second.Id, first.Id] }
        }, CancellationToken.None);

        var forwards = result.Message.Content.Attachments
            .Where(a => a.Type == Proto.Shared.MessageAttachmentType.ForwardedMessage)
            .ToList();

        forwards.Should().HaveCount(2);
        var remote = forwards[0].ForwardedMessage;
        remote.Text.Should().Be("second");
        remote.Order.Should().Be(0);
        remote.AuthorName.Should().Be("Remote Author");
        remote.OriginalMessageId.Should().Be(second.Id);
        remote.OriginalChatId.Should().Be(source.Id.ToString());
        remote.OriginalSenderId.Should().Be(0);
        remote.OriginalSentAt.Should().NotBeNull();
        var remoteFile = remote.Attachments.Should().ContainSingle().Subject;
        remoteFile.FileId.Should().Be(remoteFileId);
        remoteFile.VoiceWaveform.ToByteArray().Should().Equal(new byte[63]);
        remoteFile.OriginServer.Should().Be("remote.test");

        var local = forwards[1].ForwardedMessage;
        local.Text.Should().Be("first");
        local.Order.Should().Be(1);
        local.AuthorName.Should().Be("Original Author");
        local.OriginalMessageId.Should().Be(first.Id);
        local.OriginalChatId.Should().Be(source.Id.ToString());
        local.OriginalSenderId.Should().Be(2);
        local.OriginalSentAt.Should().NotBeNull();
        var localFile = local.Attachments.Should().ContainSingle().Subject;
        localFile.FileId.Should().Be(localFileId);
        localFile.OriginServer.Should().BeEmpty();
    }

    [Fact]
    public async Task Forward_OverLimit_ThrowsTooManyForwardedMessages()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var ids = new List<long>();
        for (var i = 0; i < 21; i++)
            ids.Add((await _h.SeedMessage(chat.Id, senderId: 2)).Id);

        var act = async () => await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { ForwardedMessageIds = ids }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<TooManyForwardedMessagesException>();
    }

    [Fact]
    public async Task Forward_FromChatUserIsNotMemberOf_ThrowsNoAccessToChat()
    {
        var target = await _h.SeedChat(memberUserIds: [1, 2]);
        var foreignChat = await _h.SeedChat(memberUserIds: [8, 9]);
        var foreign = await _h.SeedMessage(foreignChat.Id, senderId: 8);

        var act = async () => await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = target.Id,
            Message = new OutgoingMsg { ForwardedMessageIds = [foreign.Id] }
        }, CancellationToken.None);

        await act.Should().ThrowAsync<NoAccessToChatException>();
    }

    [Fact]
    public async Task Forward_WithoutTextIsStillContent()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, senderId: 2, text: "shared");

        var result = await CreateHandler(1).Handle(new SendMessageCommand
        {
            ChatId = chat.Id,
            Message = new OutgoingMsg { Text = string.Empty, ForwardedMessageIds = [original.Id] }
        }, CancellationToken.None);

        result.Message.Content.Attachments.Should().ContainSingle();
    }
}
