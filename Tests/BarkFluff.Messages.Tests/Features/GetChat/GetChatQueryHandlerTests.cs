using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.GetChat;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using Grpc.Core;
using ProtoChatType = BarkFluff.Proto.Shared.ChatType;
using ProtoInviteState = BarkFluff.Proto.Shared.PrivateChatInviteState;

namespace BarkFluff.Messages.Tests.Features.GetChat;

public class GetChatQueryHandlerTests
{
    [Fact]
    public async Task GetChat_ProjectsPendingPrivateInviteAndRegularDraftMetadata()
    {
        var helper = new TestHelper();
        var salt = Enumerable.Range(0, 32).Select(value => (byte)value).ToArray();
        var verifier = Enumerable.Range(32, 32).Select(value => (byte)value).ToArray();
        var privateChat = await helper.SeedChat(
            type: ChatType.Private, memberUserIds: [2], kdfSalt: salt, passphraseVerifier: verifier);
        privateChat.PrivateUserLowId = 1;
        privateChat.PrivateUserHighId = 2;
        privateChat.PrivateInviteState = PrivateChatInviteState.Pending;
        await helper.DbContext.SaveChangesAsync();
        var regular = await helper.SeedChat(memberUserIds: [1, 2]);
        var unread = await helper.SeedMessage(regular.Id, 2, readBy: []);
        await helper.ChatDraftsStorage.UpsertAsync(regular.Id, 1, "unsent", null);

        var users = CreateUsersClient(privateChat.Id.ToString());
        users.Setup(client => client.ListByIdsAsync(
                It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new ListByIdsResponse
            {
                Users = { new User { Id = 2, FirstName = "Peer", AccountStatus = AccountStatus.Active } },
            }));
        var handler = new GetChatQueryHandler(
            helper.CreateUserContext(1), helper.ChatsStorage, helper.ChatDraftsStorage,
            users.Object, new Mock<FilesServerApi.FilesServerApiClient>().Object, helper.ChatListState);

        var privateResponse = await handler.Handle(new GetChatQuery(privateChat.Id.ToString()), CancellationToken.None);
        var regularResponse = await handler.Handle(new GetChatQuery(regular.Id.ToString()), CancellationToken.None);

        privateResponse.ChatType.Should().Be(ProtoChatType.Private);
        privateResponse.KdfSalt.ToByteArray().Should().Equal(salt);
        privateResponse.PassphraseVerifier.ToByteArray().Should().Equal(verifier);
        privateResponse.PrivateInviteState.Should().Be(ProtoInviteState.Pending);
        privateResponse.PrivateInviterUserId.Should().Be(2);
        privateResponse.Muted.Should().BeTrue();
        regularResponse.HasDraft.Should().BeTrue();
        regularResponse.CountUnread.Should().Be(1);
        regularResponse.FirstUnreadMessageId.Should().Be(unread.Id);
        regularResponse.Muted.Should().BeFalse();
    }

    [Fact]
    public async Task GetChat_ReturnsOneGenericUnavailableStatusForInvalidHiddenSecretAndNonMemberTargets()
    {
        var helper = new TestHelper();
        var nonMember = await helper.SeedChat(memberUserIds: [99]);
        await helper.SeedMessage(nonMember.Id, 99);
        var hidden = await helper.SeedChat(memberUserIds: [1]);
        var hiddenMember = hidden.Members!.Single(member => member.UserId == 1);
        hiddenMember.HiddenAt = DateTime.UtcNow.AddHours(1);
        await helper.SeedMessage(hidden.Id, 1);
        var secret = await helper.SeedChat(type: ChatType.Secret, memberUserIds: [1]);
        await helper.SeedMessage(secret.Id, 1);
        await helper.DbContext.SaveChangesAsync();
        var handler = new GetChatQueryHandler(
            helper.CreateUserContext(1), helper.ChatsStorage, helper.ChatDraftsStorage,
            new Mock<UsersServerApi.UsersServerApiClient>().Object,
            new Mock<FilesServerApi.FilesServerApiClient>().Object, helper.ChatListState);

        foreach (var target in new[] { "bad-id", nonMember.Id.ToString(), hidden.Id.ToString(), secret.Id.ToString() })
        {
            var act = () => handler.Handle(new GetChatQuery(target), CancellationToken.None);
            var error = await act.Should().ThrowAsync<RpcException>();
            error.Which.StatusCode.Should().Be(StatusCode.NotFound);
            error.Which.Status.Detail.Should().Be("chat_unavailable");
        }
    }

    [Fact]
    public async Task GetChat_DoesNotExposeCachedNamesOrPicturesForRestrictedAndDeactivatedPeers()
    {
        var helper = new TestHelper();
        var restricted = await helper.SeedChat(memberUserIds: [1, 3]);
        restricted.Title = "old restricted name";
        restricted.Picture = "old-restricted-picture";
        await helper.SeedMessage(restricted.Id, 3);
        var remoteUuid = Guid.NewGuid();
        var remote = await helper.SeedFederatedChat(1, Guid.NewGuid(), remoteUuid, "peer.test");
        remote.Title = "old remote name";
        remote.Picture = "old-remote-picture";
        await helper.SeedMessage(remote.Id, 1);
        await helper.DbContext.SaveChangesAsync();
        var users = CreateUsersClient(string.Empty);
        users.Setup(client => client.ListByIdsAsync(
                It.IsAny<ListByIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new ListByIdsResponse
            {
                Users = { new User
                {
                    Id = 3,
                    FirstName = "stale restricted name",
                    ProfilePicture = "stale-restricted-picture",
                    AccountStatus = AccountStatus.Blocked,
                } },
            }));
        users.Setup(client => client.GetUsersByUuidAsync(
                It.IsAny<GetUsersByUuidRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetUsersByUuidResponse
            {
                Users = { new UserProfileByUuid
                {
                    Uuid = remoteUuid.ToString(),
                    Found = true,
                    IsDeactivated = true,
                    FirstName = "stale remote name",
                    Username = "stale_remote",
                } },
            }));
        var handler = new GetChatQueryHandler(
            helper.CreateUserContext(1), helper.ChatsStorage, helper.ChatDraftsStorage,
            users.Object, new Mock<FilesServerApi.FilesServerApiClient>().Object, helper.ChatListState);

        var restrictedResponse = await handler.Handle(new GetChatQuery(restricted.Id.ToString()), CancellationToken.None);
        var remoteResponse = await handler.Handle(new GetChatQuery(remote.Id.ToString()), CancellationToken.None);

        restrictedResponse.Title.Should().Be("Пользователь недоступен");
        restrictedResponse.Picture.Should().BeEmpty();
        remoteResponse.Title.Should().Be(remoteUuid + "@peer.test");
        remoteResponse.Picture.Should().BeEmpty();
        remoteResponse.Title.Should().NotContain("stale");
    }

    private static Mock<UsersServerApi.UsersServerApiClient> CreateUsersClient(string mutedChatId)
    {
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        users.Setup(client => client.GetMutedChatIdsAsync(
                It.IsAny<GetMutedChatIdsRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetMutedChatIdsResponse
            {
                MutedChatIds = { mutedChatId },
            }));
        return users;
    }
}
