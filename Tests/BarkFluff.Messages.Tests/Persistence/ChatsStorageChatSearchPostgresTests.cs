using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.SearchChats;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Users;
using Grpc.Core;
using MassTransit;
using Microsoft.EntityFrameworkCore;
using Moq;
using Npgsql;

namespace BarkFluff.Messages.Tests.Persistence;

public class ChatsStorageChatSearchPostgresTests
{
    [SearchPostgresFact]
    public async Task SearchVisibleUserChatIds_UsesLiteralTitleAndStableUuidPagesBeyond50()
    {
        await using var database = await SearchDatabase.Create();
        var context = database.Context;
        var expected = Enumerable.Range(1, 67)
            .Select(value => AddChat(context, new Guid("00000000-0000-0000-0000-" + value.ToString("D12")),
                userId: 1, group: true, title: "Needle 100%_ title"))
            .ToArray();
        var wildcardDecoy = AddChat(context, new Guid("00000000-0000-0000-0000-000000000100"),
            userId: 1, group: true, title: "Needle 100XX title");
        var hidden = AddChat(context, new Guid("00000000-0000-0000-0000-000000000101"),
            userId: 1, group: true, title: "Needle 100%_ hidden", hiddenAt: DateTime.UtcNow.AddHours(1));
        var foreign = AddChat(context, new Guid("00000000-0000-0000-0000-000000000102"),
            userId: 99, group: true, title: "Needle 100%_ foreign");
        var secret = AddChat(context, new Guid("00000000-0000-0000-0000-000000000103"),
            userId: 1, group: true, title: "Needle 100%_ secret", type: ChatType.Secret);
        var empty = AddChat(context, new Guid("00000000-0000-0000-0000-000000000104"),
            userId: 1, group: true, title: "Needle 100%_ empty", withMessage: false);
        await context.SaveChangesAsync();
        var storage = new ChatsStorage(context);

        var pageWithLookahead = await storage.SearchVisibleUserChatIds(
            1, "NEEDLE 100%_", [], [], includeSavedMessages: false, afterChatId: null, take: 51);
        var pageTwo = await storage.SearchVisibleUserChatIds(
            1, "needle 100%_", [], [], includeSavedMessages: false, afterChatId: pageWithLookahead[49], take: 51);

        var pageOne = pageWithLookahead.Take(50).ToArray();
        pageOne.Should().Equal(expected.Select(chat => chat.Id).OrderBy(id => id).Take(50));
        pageTwo.Should().Equal(expected.Select(chat => chat.Id).OrderBy(id => id).Skip(50));
        pageOne.Concat(pageTwo).Should().OnlyHaveUniqueItems();
        pageOne.Should().NotContain(wildcardDecoy.Id);
        pageOne.Should().NotContain(hidden.Id);
        pageOne.Should().NotContain(foreign.Id);
        pageOne.Should().NotContain(secret.Id);
        pageOne.Should().NotContain(empty.Id);

        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        users.Setup(client => client.GetMutedChatIdsAsync(
                It.IsAny<GetMutedChatIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetMutedChatIdsResponse()));
        var handler = new SearchChatsQueryHandler(
            new TestHelper().CreateUserContext(1), storage, new ChatDraftsStorage(context),
            users.Object, new Mock<FilesServerApi.FilesServerApiClient>().Object,
            new ChatListStateService(storage, new MessageQueueSender(Mock.Of<IPublishEndpoint>())));
        var firstPage = await handler.Handle(new SearchChatsQuery
        {
            Query = "NEEDLE 100%_", PageSize = 50,
        }, CancellationToken.None);
        var secondPage = await handler.Handle(new SearchChatsQuery
        {
            Query = "needle 100%_", PageSize = 50, Cursor = firstPage.NextCursor,
        }, CancellationToken.None);
        firstPage.Chats.Select(chat => Guid.Parse(chat.Id)).Should()
            .Equal(expected.Select(chat => chat.Id).OrderBy(id => id).Take(50));
        secondPage.Chats.Select(chat => Guid.Parse(chat.Id)).Should()
            .Equal(expected.Select(chat => chat.Id).OrderBy(id => id).Skip(50));
        firstPage.NextCursor.Should().NotBeEmpty();
        secondPage.NextCursor.Should().BeEmpty();
    }

    [SearchPostgresFact]
    public async Task SearchVisibleUserChatIds_MatchesLocalRemotePendingPrivateAndSavedPeers()
    {
        await using var database = await SearchDatabase.Create();
        var context = database.Context;
        var localPrivate = AddChat(context, Guid.NewGuid(), userId: 1, group: false, title: null,
            type: ChatType.Private, members: [1, 77], inviteState: PrivateChatInviteState.Accepted,
            privateLow: 1, privateHigh: 77);
        var pendingPrivate = AddChat(context, Guid.NewGuid(), userId: 88, group: false, title: null,
            type: ChatType.Private, members: [88], inviteState: PrivateChatInviteState.Pending,
            privateLow: 1, privateHigh: 88);
        var remoteUuid = Guid.NewGuid();
        var remoteChat = new Chat
        {
            Id = Guid.NewGuid(),
            IsFederated = true,
            IsGroupChat = false,
            Members = [
                new ChatMember { UserId = 1, JoinedAt = DateTime.UtcNow },
                new ChatMember { UserUuid = remoteUuid, ServerName = "peer.test", JoinedAt = DateTime.UtcNow },
            ],
        };
        var selfChat = AddChat(context, Guid.NewGuid(), userId: 1, group: false, title: null, members: [1, 1]);
        context.Chats.Add(remoteChat);
        await context.Messages.AddRangeAsync(
            Message(localPrivate.Id, 77),
            Message(pendingPrivate.Id, 77),
            Message(remoteChat.Id, 1),
            Message(selfChat.Id, 1));
        await context.SaveChangesAsync();
        var storage = new ChatsStorage(context);

        var matches = await storage.SearchVisibleUserChatIds(
            1, "peer", [77, 88], [remoteUuid], includeSavedMessages: false, afterChatId: null, take: 50);
        var withoutSavedAlias = await storage.SearchVisibleUserChatIds(
            1, "saved messages", [], [], includeSavedMessages: false, afterChatId: null, take: 50);
        var withSavedAlias = await storage.SearchVisibleUserChatIds(
            1, "saved messages", [], [], includeSavedMessages: true, afterChatId: null, take: 50);
        var identities = await storage.GetVisibleChatPeerIdentities(1);

        matches.Should().BeEquivalentTo([localPrivate.Id, pendingPrivate.Id, remoteChat.Id]);
        withoutSavedAlias.Should().BeEmpty();
        withSavedAlias.Should().ContainSingle().Which.Should().Be(selfChat.Id);
        identities.Should().Contain(identity => identity.LocalUserId == 77);
        identities.Should().Contain(identity => identity.LocalUserId == 88);
        identities.Should().Contain(identity => identity.PeerUuid == remoteUuid);
    }

    [SearchPostgresFact]
    public async Task GetVisibleUserChatsByIds_PreservesPrivateProjectionAndHidesInaccessibleChats()
    {
        await using var database = await SearchDatabase.Create();
        var context = database.Context;
        var salt = Enumerable.Range(0, 32).Select(value => (byte)value).ToArray();
        var verifier = Enumerable.Range(32, 32).Select(value => (byte)value).ToArray();
        var pending = AddChat(context, Guid.NewGuid(), userId: 2, group: false, title: null,
            type: ChatType.Private, members: [2], inviteState: PrivateChatInviteState.Pending,
            privateLow: 1, privateHigh: 2, salt: salt, verifier: verifier);
        var hidden = AddChat(context, Guid.NewGuid(), userId: 1, group: false, title: "Hidden",
            hiddenAt: DateTime.UtcNow.AddHours(1));
        var secret = AddChat(context, Guid.NewGuid(), userId: 1, group: false, title: "Secret", type: ChatType.Secret);
        var foreign = AddChat(context, Guid.NewGuid(), userId: 99, group: false, title: "Foreign");
        await context.SaveChangesAsync();
        var storage = new ChatsStorage(context);

        var found = await storage.GetVisibleUserChatsByIds(1, [pending.Id, hidden.Id, secret.Id, foreign.Id]);
        var projected = found.Should().ContainSingle().Which;

        projected.Id.Should().Be(pending.Id);
        projected.KdfSalt.Should().Equal(salt);
        projected.PassphraseVerifier.Should().Equal(verifier);
        projected.PrivateInviteState.Should().Be(PrivateChatInviteState.Pending);
        projected.PrivateInviterUserId.Should().Be(2);
        projected.Members.Should().Contain(member => member.UserId == 2);
    }

    [SearchPostgresFact]
    public async Task SearchChatsQueryHandler_BatchesPeerCandidatesAt200()
    {
        await using var database = await SearchDatabase.Create();
        var context = database.Context;
        for (var index = 0; index < 201; index++)
        {
            var userId = 1000 + index;
            var chat = AddChat(context, Guid.NewGuid(), userId: 1, group: false, title: null,
                members: [1, userId], withMessage: false);
            context.Messages.Add(Message(chat.Id, 1));
        }
        await context.SaveChangesAsync();
        var requestedSizes = new List<int>();
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        users.Setup(client => client.MatchChatPeersAsync(
                It.IsAny<MatchChatPeersRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Callback<MatchChatPeersRequest, Metadata?, DateTime?, CancellationToken>(
                (request, _, _, _) => requestedSizes.Add(request.LocalUserIds.Count + request.PeerUuids.Count))
            .Returns(TestHelper.CreateAsyncCall(new MatchChatPeersResponse()));
        var handler = new SearchChatsQueryHandler(
            new TestHelper().CreateUserContext(1), new ChatsStorage(context), new ChatDraftsStorage(context),
            users.Object, new Mock<FilesServerApi.FilesServerApiClient>().Object,
            new ChatListStateService(new ChatsStorage(context), new MessageQueueSender(Mock.Of<IPublishEndpoint>())));

        var response = await handler.Handle(new SearchChatsQuery { Query = "needle", PageSize = 50 }, CancellationToken.None);

        response.Chats.Should().BeEmpty();
        requestedSizes.Should().Equal(200, 1);
        requestedSizes.Should().OnlyContain(size => size <= 200);
    }

    private static Chat AddChat(
        MessagesContext context,
        Guid id,
        long userId,
        bool group,
        string? title,
        ChatType type = ChatType.Regular,
        IReadOnlyCollection<long>? members = null,
        PrivateChatInviteState inviteState = PrivateChatInviteState.Pending,
        long? privateLow = null,
        long? privateHigh = null,
        DateTime? hiddenAt = null,
        byte[]? salt = null,
        byte[]? verifier = null,
        bool withMessage = true)
    {
        var chat = new Chat
        {
            Id = id,
            IsGroupChat = group,
            Title = title,
            Type = type,
            PrivateInviteState = inviteState,
            PrivateUserLowId = privateLow,
            PrivateUserHighId = privateHigh,
            KdfSalt = salt,
            PassphraseVerifier = verifier,
            Members = (members ?? [userId]).Select(memberId => new ChatMember
            {
                UserId = memberId,
                JoinedAt = DateTime.UtcNow,
                HiddenAt = memberId == userId ? hiddenAt : null,
            }).ToList(),
        };
        context.Chats.Add(chat);
        if (withMessage && type != ChatType.Private)
            context.Messages.Add(Message(id, userId));
        return chat;
    }

    private static Message Message(Guid chatId, long senderId) => new()
    {
        ChatId = chatId,
        SenderId = senderId,
        SentAt = DateTime.UtcNow.AddMinutes(-10),
        LastChangeAt = DateTime.UtcNow,
        ReadBy = [],
        Content = new MessageContent { Text = "message", Attachments = [] },
    };

    private sealed class SearchDatabase : IAsyncDisposable
    {
        private readonly string _root;
        private readonly string _name;
        public MessagesContext Context { get; }

        private SearchDatabase(string root, string name, MessagesContext context)
        {
            _root = root;
            _name = name;
            Context = context;
        }

        public static async Task<SearchDatabase> Create()
        {
            var root = Environment.GetEnvironmentVariable("BARKFLUFF_SEARCH_POSTGRES")!;
            var name = "barkfluff_chat_search_" + Guid.NewGuid().ToString("N");
            await using var connection = new NpgsqlConnection(root);
            await connection.OpenAsync();
            await using (var command = new NpgsqlCommand($"CREATE DATABASE \"{name}\"", connection))
                await command.ExecuteNonQueryAsync();
            var builder = new NpgsqlConnectionStringBuilder(root) { Database = name, Pooling = false };
            var context = new MessagesContext(new DbContextOptionsBuilder<MessagesContext>()
                .UseNpgsql(builder.ConnectionString).Options);
            await context.Database.EnsureCreatedAsync();
            return new SearchDatabase(root, name, context);
        }

        public async ValueTask DisposeAsync()
        {
            await Context.DisposeAsync();
            await using var connection = new NpgsqlConnection(_root);
            await connection.OpenAsync();
            await using var command = new NpgsqlCommand($"DROP DATABASE \"{_name}\" WITH (FORCE)", connection);
            await command.ExecuteNonQueryAsync();
        }
    }
}
