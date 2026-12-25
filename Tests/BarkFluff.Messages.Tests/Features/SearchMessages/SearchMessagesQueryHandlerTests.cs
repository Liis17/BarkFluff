using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.SearchMessages;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Proto.Users;

namespace BarkFluff.Messages.Tests.Features.SearchMessages;

public class SearchMessagesQueryHandlerTests
{
    [Fact]
    public async Task FilterOnlySearchReturnsMessagesFromVisibleRegularChats()
    {
        var helper = new TestHelper();
        var visible = await helper.SeedChat(isGroupChat: true, title: "Команда", memberUserIds: [1, 2]);
        var foreign = await helper.SeedChat(memberUserIds: [99, 100]);
        var privateChat = await helper.SeedChat(type: ChatType.Private, memberUserIds: [1, 2]);
        var hidden = await helper.SeedChat(memberUserIds: [1, 2]);
        hidden.Members!.Single(member => member.UserId == 1).HiddenAt = DateTime.UtcNow;
        var time = DateTime.UtcNow.AddMinutes(-1);
        var expected = await helper.SeedMessage(visible.Id, 2, "Проверяем фильтр", sentAt: time);
        await helper.SeedMessage(foreign.Id, 2, "Чужое сообщение", sentAt: time);
        await helper.SeedMessage(privateChat.Id, 2, "Не обычный чат", sentAt: time);
        await helper.SeedMessage(hidden.Id, 2, "Скрытый чат", sentAt: time);
        await helper.SeedMessage(visible.Id, 2, isDeleted: true, sentAt: time);
        await helper.SeedMessage(visible.Id, 2, type: MessageContentType.System, sentAt: time);
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        users.Setup(client => client.ListByIdsAsync(It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new ListByIdsResponse
            {
                Users = { new User { Id = 2, FirstName = "Анна", LastName = "Иванова" } },
            }));
        var handler = new SearchMessagesQueryHandler(helper.CreateUserContext(1), helper.MessagesStorage, users.Object);

        var result = await handler.Handle(new SearchMessagesQuery
        {
            Filter = new MessageSearchFilter { AuthorUserId = 2 },
        }, CancellationToken.None);

        result.Hits.Should().ContainSingle();
        result.Hits[0].MessageId.Should().Be(expected.Id);
        result.Hits[0].ChatTitle.Should().Be("Команда");
        result.Hits[0].Author.DisplayName.Should().Be("Анна Иванова");
        result.ChatId.Should().BeEmpty();
        result.HasTotalCount.Should().BeFalse();
    }

    [Fact]
    public async Task ChatSearchCountsMatchesOnlyOnFirstPage()
    {
        var helper = new TestHelper();
        var chat = await helper.SeedChat(isGroupChat: true, title: "Команда", memberUserIds: [1, 2]);
        var other = await helper.SeedChat(isGroupChat: true, title: "Другая", memberUserIds: [1, 2]);
        var time = DateTime.UtcNow.AddHours(-1);
        for (var index = 0; index < 3; index++)
        {
            await helper.SeedMessage(chat.Id, 2, "Совпадение", sentAt: time.AddMinutes(index));
            await helper.SeedMessage(other.Id, 2, "Чужое", sentAt: time.AddMinutes(index));
        }
        var handler = Handler(helper);
        var filter = new MessageSearchFilter { ChatId = chat.Id, AuthorUserId = 2, PageSize = 2 };

        var first = await handler.Handle(new SearchMessagesQuery { Filter = filter }, CancellationToken.None);
        var second = await handler.Handle(new SearchMessagesQuery
        {
            Filter = filter with
            {
                CursorSentAt = first.NextCursor.SentAt.ToDateTime(),
                CursorMessageId = first.NextCursor.MessageId,
            },
        }, CancellationToken.None);

        first.ChatId.Should().Be(chat.Id.ToString());
        first.TotalCount.Should().Be(3);
        first.Hits.Should().HaveCount(2).And.OnlyContain(hit => hit.ChatId == chat.Id.ToString());
        second.ChatId.Should().Be(chat.Id.ToString());
        second.HasTotalCount.Should().BeFalse();
        second.Hits.Should().ContainSingle().Which.ChatId.Should().Be(chat.Id.ToString());
        second.NextCursor.Should().BeNull();
    }

    [Fact]
    public async Task ChatSearchConfirmsFilterForInaccessibleChat()
    {
        var helper = new TestHelper();
        var foreign = await helper.SeedChat(memberUserIds: [98, 99]);
        await helper.SeedMessage(foreign.Id, 99, "Чужое", sentAt: DateTime.UtcNow.AddMinutes(-1));

        var result = await Handler(helper).Handle(new SearchMessagesQuery
        {
            Filter = new MessageSearchFilter { ChatId = foreign.Id, AuthorUserId = 99 },
        }, CancellationToken.None);

        result.Hits.Should().BeEmpty();
        result.ChatId.Should().Be(foreign.Id.ToString());
        result.HasTotalCount.Should().BeTrue();
        result.TotalCount.Should().Be(0);
    }

    private static SearchMessagesQueryHandler Handler(TestHelper helper)
    {
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        users.Setup(client => client.ListByIdsAsync(It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new ListByIdsResponse()));
        return new SearchMessagesQueryHandler(helper.CreateUserContext(1), helper.MessagesStorage, users.Object);
    }
}
