using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.AcceptSecretChatInvite;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Tests.Features.AcceptSecretChatInvite;

public class AcceptSecretChatInviteCommandHandlerTests
{
    private readonly TestHelper _h = new();
    private readonly Mock<SecretMessageBuffer> _buffer;
    private readonly Mock<SecretMessageQueueSender> _queueSender;
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient;

    public AcceptSecretChatInviteCommandHandlerTests()
    {
        _buffer = new Mock<SecretMessageBuffer>(Mock.Of<StackExchange.Redis.IConnectionMultiplexer>(), TestHelper.CreateLogger<SecretMessageBuffer>());
        _queueSender = new Mock<SecretMessageQueueSender>(_h.PublishEndpointMock.Object);
        _usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        SetupUserStatus(AccountStatus.Active);
    }

    private static readonly Guid SenderDeviceId = Guid.Parse("00000000-0000-0000-0000-0000000000AA");

    private static SecretInviteGroupRecord CreateGroup(params (Guid DeviceId, string InviteId)[] members)
    {
        return new SecretInviteGroupRecord
        {
            GroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            SentAt = DateTime.UtcNow,
            Members = members.Select(m => new SecretInviteGroupMember { RecipientDeviceId = m.DeviceId, InviteId = m.InviteId }).ToList()
        };
    }

    private void SetupUserStatus(AccountStatus status)
    {
        _usersClient.Setup(c => c.GetByIdAsync(It.IsAny<GetByIdRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns((GetByIdRequest request, Grpc.Core.Metadata? _, DateTime? _, CancellationToken _) =>
                TestHelper.CreateAsyncCall(new GetByIdResponse { User = new User { Id = request.UserId, AccountStatus = status } }));
    }

    private void SetupInvite(Guid deviceId, string inviteId, SecretInviteRecord? invite)
    {
        _buffer.Setup(b => b.PeekInviteAsync(deviceId, inviteId)).ReturnsAsync(invite);
        _buffer.Setup(b => b.ConsumeInviteAsync(deviceId, inviteId)).ReturnsAsync(invite);
    }

    private AcceptSecretChatInviteCommandHandler CreateHandler(long userId, string? deviceId = "00000000-0000-0000-0000-000000000001")
    {
        return new AcceptSecretChatInviteCommandHandler(
            _buffer.Object,
            _queueSender.Object,
            _usersClient.Object,
            _h.CreateUserContext(userId, deviceId),
            _h.Metrics,
            TestHelper.CreateLogger<AcceptSecretChatInviteCommandHandler>());
    }

    [Fact]
    public async Task Handle_InviteCreatedBeforePeerRestriction_IsRejectedWhenAccepted()
    {
        var deviceId = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-1",
            SenderUserId = 10,
            SenderDeviceId = Guid.NewGuid(),
            RecipientUserId = 1,
            RecipientDeviceId = deviceId
        };
        SetupInvite(deviceId, "invite-1", invite);
        SetupUserStatus(AccountStatus.PendingDeletion);
        var handler = CreateHandler(1);

        var act = () => handler.Handle(new AcceptSecretChatInviteCommand
        {
            InviteId = "invite-1",
            ResponseEnvelope = new byte[100]
        }, CancellationToken.None);

        await act.Should().ThrowAsync<BarkFluff.Shared.Exceptions.Users.UserUnavailableException>();
        _queueSender.Verify(q => q.SendInviteResolution(It.IsAny<string>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<long>(), It.IsAny<Guid>(), true, It.IsAny<byte[]>(), It.IsAny<string>()), Times.Never);
        // The refusal happens before the irreversible consume, so the invite stays answerable.
        _buffer.Verify(b => b.ConsumeInviteAsync(It.IsAny<Guid>(), It.IsAny<string>()), Times.Never);
    }

    [Fact]
    public async Task Handle_ValidAccept_ReturnsResponse()
    {
        var deviceId = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-1",
            SenderUserId = 10,
            SenderDeviceId = Guid.NewGuid(),
            RecipientUserId = 1,
            RecipientDeviceId = deviceId
        };
        SetupInvite(deviceId, "invite-1", invite);
        var handler = CreateHandler(1);

        var result = await handler.Handle(new AcceptSecretChatInviteCommand
        {
            InviteId = "invite-1",
            ResponseEnvelope = new byte[100]
        }, CancellationToken.None);

        result.Should().NotBeNull();
        _queueSender.Verify(q => q.SendInviteResolution("invite-1", 10, invite.SenderDeviceId, 1, deviceId, true, It.IsAny<byte[]>()), Times.Once);
    }

    [Fact]
    public async Task Handle_GroupInvite_FirstAcceptClosesGroupForOtherDevices()
    {
        var winner = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var otherA = Guid.Parse("00000000-0000-0000-0000-0000000000A1");
        var otherB = Guid.Parse("00000000-0000-0000-0000-0000000000B1");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-w",
            InviteGroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            RecipientDeviceId = winner
        };
        SetupInvite(winner, "invite-w", invite);
        _buffer.Setup(b => b.GetInviteGroupAsync("group-1")).ReturnsAsync(CreateGroup((winner, "invite-w"), (otherA, "invite-a"), (otherB, "invite-b")));
        _buffer.Setup(b => b.TryClaimInviteGroupAsync("group-1")).ReturnsAsync(true);
        var handler = CreateHandler(1);

        await handler.Handle(new AcceptSecretChatInviteCommand { InviteId = "invite-w", ResponseEnvelope = new byte[100] }, CancellationToken.None);

        _buffer.Verify(b => b.RemoveInvitesAsync(It.Is<IReadOnlyList<SecretInviteGroupMember>>(
            m => m.Count == 2 && m.All(x => x.RecipientDeviceId != winner))), Times.Once);
        _queueSender.Verify(q => q.SendInviteResolvedElsewhere("group-1", "invite-a", 1, otherA, winner, true), Times.Once);
        _queueSender.Verify(q => q.SendInviteResolvedElsewhere("group-1", "invite-b", 1, otherB, winner, true), Times.Once);
        _queueSender.Verify(q => q.SendInviteResolution("invite-w", 10, SenderDeviceId, 1, winner, true, It.IsAny<byte[]>(), "group-1"), Times.Once);
    }

    [Fact]
    public async Task Handle_GroupInvite_NotifyingOtherDevicesFails_SenderStillGetsResolution()
    {
        var winner = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var other = Guid.Parse("00000000-0000-0000-0000-0000000000A1");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-w",
            InviteGroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            RecipientDeviceId = winner
        };
        SetupInvite(winner, "invite-w", invite);
        _buffer.Setup(b => b.GetInviteGroupAsync("group-1")).ReturnsAsync(CreateGroup((winner, "invite-w"), (other, "invite-a")));
        _buffer.Setup(b => b.TryClaimInviteGroupAsync("group-1")).ReturnsAsync(true);
        _buffer.Setup(b => b.RemoveInvitesAsync(It.IsAny<IReadOnlyList<SecretInviteGroupMember>>())).ThrowsAsync(new TimeoutException());
        _queueSender.Setup(q => q.SendInviteResolvedElsewhere(It.IsAny<string>(), It.IsAny<string>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<Guid>(), It.IsAny<bool>()))
            .ThrowsAsync(new InvalidOperationException("broker unavailable"));
        var handler = CreateHandler(1);

        await handler.Handle(new AcceptSecretChatInviteCommand { InviteId = "invite-w", ResponseEnvelope = new byte[100] }, CancellationToken.None);

        _queueSender.Verify(q => q.SendInviteResolution("invite-w", 10, SenderDeviceId, 1, winner, true, It.IsAny<byte[]>(), "group-1"), Times.Once);
    }

    [Fact]
    public async Task Handle_GroupInvite_LosingDeviceGetsNotFoundAndNothingIsSent()
    {
        var losing = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-l",
            InviteGroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            RecipientDeviceId = losing
        };
        SetupInvite(losing, "invite-l", invite);
        _buffer.Setup(b => b.GetInviteGroupAsync("group-1")).ReturnsAsync(CreateGroup((losing, "invite-l")));
        _buffer.Setup(b => b.TryClaimInviteGroupAsync("group-1")).ReturnsAsync(false);
        var handler = CreateHandler(1);

        var act = () => handler.Handle(new AcceptSecretChatInviteCommand { InviteId = "invite-l", ResponseEnvelope = new byte[100] }, CancellationToken.None);

        await act.Should().ThrowAsync<SecretInviteNotFoundException>();
        _queueSender.Verify(q => q.SendInviteResolution(It.IsAny<string>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<bool>(), It.IsAny<byte[]>(), It.IsAny<string>()), Times.Never);
        _queueSender.Verify(q => q.SendInviteResolvedElsewhere(It.IsAny<string>(), It.IsAny<string>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<Guid>(), It.IsAny<bool>()), Times.Never);
    }

    [Fact]
    public async Task Handle_GroupInvite_GoneAfterAnotherDeviceAnswered_ThrowsNotFound()
    {
        var device = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-g",
            InviteGroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            RecipientDeviceId = device
        };
        SetupInvite(device, "invite-g", invite);
        _buffer.Setup(b => b.GetInviteGroupAsync("group-1")).ReturnsAsync((SecretInviteGroupRecord?)null);
        var handler = CreateHandler(1);

        var act = () => handler.Handle(new AcceptSecretChatInviteCommand { InviteId = "invite-g", ResponseEnvelope = new byte[100] }, CancellationToken.None);

        await act.Should().ThrowAsync<SecretInviteNotFoundException>();
        _buffer.Verify(b => b.TryClaimInviteGroupAsync(It.IsAny<string>()), Times.Never);
    }

    [Fact]
    public async Task Handle_NoDeviceId_ThrowsDeviceIdRequiredException()
    {
        var handler = CreateHandler(1, deviceId: null);

        var act = async () => await handler.Handle(new AcceptSecretChatInviteCommand
        {
            InviteId = "invite-1",
            ResponseEnvelope = new byte[100]
        }, CancellationToken.None);

        await act.Should().ThrowAsync<DeviceIdRequiredException>();
    }

    [Fact]
    public async Task Handle_EmptyInviteId_ThrowsSecretInviteNotFoundException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new AcceptSecretChatInviteCommand
        {
            InviteId = "",
            ResponseEnvelope = new byte[100]
        }, CancellationToken.None);

        await act.Should().ThrowAsync<SecretInviteNotFoundException>();
    }

    [Fact]
    public async Task Handle_ResponseEnvelopeTooLarge_ThrowsInvalidEncryptedPayloadException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new AcceptSecretChatInviteCommand
        {
            InviteId = "invite-1",
            ResponseEnvelope = new byte[17 * 1024]
        }, CancellationToken.None);

        await act.Should().ThrowAsync<InvalidEncryptedPayloadException>();
    }

    [Fact]
    public async Task Handle_InviteNotFound_ThrowsSecretInviteNotFoundException()
    {
        var deviceId = Guid.Parse("00000000-0000-0000-0000-000000000001");
        SetupInvite(deviceId, "invite-1", (SecretInviteRecord?)null);
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new AcceptSecretChatInviteCommand
        {
            InviteId = "invite-1",
            ResponseEnvelope = new byte[100]
        }, CancellationToken.None);

        await act.Should().ThrowAsync<SecretInviteNotFoundException>();
    }

    [Fact]
    public async Task Handle_WrongRecipient_ThrowsNoAccessToChatException()
    {
        var deviceId = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var invite = new SecretInviteRecord
        {
            RecipientUserId = 99,
            RecipientDeviceId = deviceId
        };
        SetupInvite(deviceId, "invite-1", invite);
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new AcceptSecretChatInviteCommand
        {
            InviteId = "invite-1",
            ResponseEnvelope = new byte[100]
        }, CancellationToken.None);

        await act.Should().ThrowAsync<NoAccessToChatException>();
    }
}
