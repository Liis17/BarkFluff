using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.UpsertChatDraft;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Tests.Features.UpsertChatDraft;

public class UpsertChatDraftCommandHandlerTests
{
    private readonly TestHelper _h = new();

    private UpsertChatDraftCommandHandler CreateHandler(long userId) => new(
        _h.ChatsStorage,
        _h.ChatDraftsStorage,
        _h.MessagesStorage,
        _h.CreateUserContext(userId));

    [Fact]
    public async Task Handle_SavesReplyOnlyDraftForChatMember()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var reply = await _h.SeedMessage(chat.Id, 2);

        var response = await CreateHandler(1).Handle(new UpsertChatDraftCommand
        {
            ChatId = chat.Id,
            ReplyToMessageId = reply.Id
        }, CancellationToken.None);

        response.Draft.Text.Should().BeEmpty();
        response.Draft.ReplyToMessageId.Should().Be(reply.Id);
        Guid.TryParse(response.Draft.Revision, out _).Should().BeTrue();
    }

    [Fact]
    public async Task Handle_RejectsReplyFromAnotherChat()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var otherChat = await _h.SeedChat(memberUserIds: [1, 3]);
        var reply = await _h.SeedMessage(otherChat.Id, 3);

        var act = () => CreateHandler(1).Handle(new UpsertChatDraftCommand
        {
            ChatId = chat.Id,
            Text = "Текст",
            ReplyToMessageId = reply.Id
        }, CancellationToken.None);

        await act.Should().ThrowAsync<MessageNotFoundException>();
    }

    [Fact]
    public async Task Handle_QuoteIsMatchedReplacedAndHiddenAfterOriginalIsDeleted()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);
        var original = await _h.SeedMessage(chat.Id, 2, "original text");
        var command = new UpsertChatDraftCommand
        {
            ChatId = chat.Id, Text = "Текст", ReplyToMessageId = original.Id, ReplyQuote = new ReplyQuote("text", 0)
        };
        var expected = new Proto.Shared.ReplyQuote { Text = "text", Offset = 9 };

        (await CreateHandler(1).Handle(command, CancellationToken.None)).Draft.ReplyQuote.Should().Be(expected);
        (await Get()).ReplyQuote.Should().Be(expected);

        command.ReplyQuote = new ReplyQuote("forged", 0);
        (await CreateHandler(1).Handle(command, CancellationToken.None)).Draft.ReplyQuote.Should().BeNull();
        (await Get()).ReplyQuote.Should().BeNull();

        command.ReplyQuote = new ReplyQuote("text", 9);
        await CreateHandler(1).Handle(command, CancellationToken.None);
        original.IsDeleted = true;
        original.ClearContent();
        await _h.DbContext.SaveChangesAsync();
        var draft = await Get();
        draft.ReplyQuote.Should().BeNull();
        draft.ReplyToMessageId.Should().Be(original.Id);

        async Task<Proto.Messages.ChatDraftInfo> Get() => (await new BarkFluff.Messages.Features.GetChatDraft.GetChatDraftQueryHandler(
            _h.ChatsStorage, _h.ChatDraftsStorage, _h.CreateUserContext(1)).Handle(
            new BarkFluff.Messages.Features.GetChatDraft.GetChatDraftQuery { ChatId = chat.Id }, CancellationToken.None)).Draft;
    }

    [Fact]
    public async Task Handle_RejectsQuoteWithoutReply()
    {
        var chat = await _h.SeedChat(memberUserIds: [1, 2]);

        var act = () => CreateHandler(1).Handle(new UpsertChatDraftCommand
        {
            ChatId = chat.Id, Text = "Текст", ReplyQuote = new ReplyQuote("text", 0)
        }, CancellationToken.None);

        await act.Should().ThrowAsync<ReplyQuoteNotValidException>();
    }

    [Fact]
    public async Task Handle_RejectsPrivateChat()
    {
        var chat = await _h.SeedChat(type: ChatType.Private, memberUserIds: [1, 2]);

        var act = () => CreateHandler(1).Handle(new UpsertChatDraftCommand
        {
            ChatId = chat.Id,
            Text = "Текст"
        }, CancellationToken.None);

        await act.Should().ThrowAsync<ChatNotRegularException>();
    }
}
