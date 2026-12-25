using BarkFluff.Messages.Features.DeleteChatDraft;
using BarkFluff.Messages.Features.GetChatDraft;
using BarkFluff.Messages.Features.GetPersonChatId;
using BarkFluff.Messages.Features.SendMessage;
using BarkFluff.Messages.Features.UpsertChatDraft;
using BarkFluff.Messages.Host;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Exceptions.Messages;

using MediatR;
using Grpc.Core;
using Google.Protobuf.WellKnownTypes;

namespace BarkFluff.Messages.Tests.Host;

public class MessagesApiServiceTests
{
    private readonly Mock<IMediator> _mediator = new();
    private readonly MessagesApiService _service;

    public MessagesApiServiceTests()
    {
        _service = new MessagesApiService(_mediator.Object);
        _mediator
            .Setup(m => m.Send(It.IsAny<GetPersonChatIdCommand>(), It.IsAny<CancellationToken>()))
            .ReturnsAsync(new GetPersonChatIdResponse { ChatId = Guid.NewGuid().ToString() });
    }

    [Fact]
    public async Task SearchMessages_RejectsEmptySearchAndReversedDates()
    {
        var empty = async () => await _service.SearchMessages(new SearchMessagesRequest(), new TestServerCallContext());
        (await empty.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
        var reversed = async () => await _service.SearchMessages(new SearchMessagesRequest
        {
            Query = "текст",
            SentFrom = Timestamp.FromDateTime(new DateTime(2026, 9, 2, 0, 0, 0, DateTimeKind.Utc)),
            SentBefore = Timestamp.FromDateTime(new DateTime(2026, 9, 1, 0, 0, 0, DateTimeKind.Utc)),
        }, new TestServerCallContext());
        (await reversed.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
    }

    [Theory]
    [InlineData("не-guid")]
    [InlineData("00000000-0000-0000-0000-000000000000")]
    public async Task SearchMessages_RejectsInvalidChatId(string chatId)
    {
        var search = async () => await _service.SearchMessages(
            new SearchMessagesRequest { Query = "текст", ChatId = chatId }, new TestServerCallContext());

        (await search.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
    }

    [Fact]
    public async Task SearchMessages_ChatIdAloneIsNotASearch()
    {
        var search = async () => await _service.SearchMessages(
            new SearchMessagesRequest { ChatId = Guid.NewGuid().ToString() }, new TestServerCallContext());

        (await search.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
    }

    [Fact]
    public async Task GetPersonChatId_UserIdZeroWithUuid_MapsToNullUserId()
    {
        // Баг #4: proto user_id по умолчанию 0 (не oneof/optional) — при заполненном только
        // user_uuid, UserId в команде обязан стать null, иначе federated-ветка недостижима.
        var targetUuid = Guid.NewGuid();
        var request = new GetPersonChatIdRequest { UserId = 0, UserUuid = targetUuid.ToString() };

        await _service.GetPersonChatId(request, new TestServerCallContext());

        _mediator.Verify(m => m.Send(
            It.Is<GetPersonChatIdCommand>(c => c.UserId == null && c.UserUuid == targetUuid),
            It.IsAny<CancellationToken>()), Times.Once);
    }

    [Fact]
    public async Task GetPersonChatId_UserIdNonZero_MapsUserId()
    {
        var request = new GetPersonChatIdRequest { UserId = 42 };

        await _service.GetPersonChatId(request, new TestServerCallContext());

        _mediator.Verify(m => m.Send(
            It.Is<GetPersonChatIdCommand>(c => c.UserId == 42),
            It.IsAny<CancellationToken>()), Times.Once);
    }

    [Fact]
    public async Task SendMessage_MapsClientOperationId()
    {
        var operationId = Guid.NewGuid();
        _mediator
            .Setup(m => m.Send(It.IsAny<SendMessageCommand>(), It.IsAny<CancellationToken>()))
            .ReturnsAsync(new SendMessageResponse { Message = new Proto.Shared.Message() });
        var request = new SendMessageRequest
        {
            ChatId = Guid.NewGuid().ToString(),
            ClientOperationId = operationId.ToString(),
            Message = new BarkFluff.Proto.Messages.OutgoingMessage { Text = "hello" },
        };

        await _service.SendMessage(request, new TestServerCallContext());

        _mediator.Verify(m => m.Send(
            It.Is<SendMessageCommand>(command => command.ClientOperationId == operationId),
            It.IsAny<CancellationToken>()), Times.Once);
    }

    [Fact]
    public async Task SendMessage_InvalidClientOperationId_IsRejected()
    {
        var request = new SendMessageRequest
        {
            ChatId = Guid.NewGuid().ToString(),
            ClientOperationId = "not-a-uuid",
            Message = new BarkFluff.Proto.Messages.OutgoingMessage { Text = "hello" },
        };

        var action = async () => await _service.SendMessage(request, new TestServerCallContext());

        await action.Should().ThrowAsync<ClientOperationIdNotValidException>();
        _mediator.Verify(
            m => m.Send(It.IsAny<SendMessageCommand>(), It.IsAny<CancellationToken>()),
            Times.Never);
    }

    [Fact]
    public async Task DraftCalls_ForwardGrpcCancellationToken()
    {
        using var cts = new CancellationTokenSource();
        var chatId = Guid.NewGuid().ToString();
        var revision = Guid.NewGuid().ToString();
        var context = new TestServerCallContext(cts.Token);
        _mediator
            .Setup(m => m.Send(It.IsAny<GetChatDraftQuery>(), cts.Token))
            .ReturnsAsync(new GetChatDraftResponse());
        _mediator
            .Setup(m => m.Send(It.IsAny<UpsertChatDraftCommand>(), cts.Token))
            .ReturnsAsync(new UpsertChatDraftResponse());
        _mediator
            .Setup(m => m.Send(It.IsAny<DeleteChatDraftCommand>(), cts.Token))
            .ReturnsAsync(true);

        await _service.GetChatDraft(new GetChatDraftRequest { ChatId = chatId }, context);
        await _service.UpsertChatDraft(new UpsertChatDraftRequest { ChatId = chatId, Text = "draft" }, context);
        await _service.DeleteChatDraft(
            new DeleteChatDraftRequest { ChatId = chatId, ExpectedRevision = revision },
            context);

        _mediator.Verify(m => m.Send(It.IsAny<GetChatDraftQuery>(), cts.Token), Times.Once);
        _mediator.Verify(m => m.Send(It.IsAny<UpsertChatDraftCommand>(), cts.Token), Times.Once);
        _mediator.Verify(m => m.Send(It.IsAny<DeleteChatDraftCommand>(), cts.Token), Times.Once);
    }
}
