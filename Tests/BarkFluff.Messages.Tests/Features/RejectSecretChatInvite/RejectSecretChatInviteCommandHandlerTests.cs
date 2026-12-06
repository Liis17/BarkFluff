using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.RejectSecretChatInvite;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Tests.Features.RejectSecretChatInvite;

public class RejectSecretChatInviteCommandHandlerTests
{
    private readonly TestHelper _h = new();
    private readonly Mock<SecretMessageBuffer> _buffer;
    private readonly Mock<SecretMessageQueueSender> _queueSender;

    public RejectSecretChatInviteCommandHandlerTests()
    {
        _buffer = new Mock<SecretMessageBuffer>(Mock.Of<StackExchange.Redis.IConnectionMultiplexer>(), TestHelper.CreateLogger<SecretMessageBuffer>());
        _queueSender = new Mock<SecretMessageQueueSender>(_h.PublishEndpointMock.Object);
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

    private RejectSecretChatInviteCommandHandler CreateHandler(long userId, string? deviceId = "00000000-0000-0000-0000-000000000001")
    {
        return new RejectSecretChatInviteCommandHandler(
            _buffer.Object,
            _queueSender.Object,
            _h.CreateUserContext(userId, deviceId),
            _h.Metrics,
            TestHelper.CreateLogger<RejectSecretChatInviteCommandHandler>());
    }

    [Fact]
    public async Task Handle_ValidReject_ReturnsResponse()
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
        _buffer.Setup(b => b.ConsumeInviteAsync(deviceId, "invite-1")).ReturnsAsync(invite);
        var handler = CreateHandler(1);

        var result = await handler.Handle(new RejectSecretChatInviteCommand { InviteId = "invite-1" }, CancellationToken.None);

        result.Should().NotBeNull();
        _queueSender.Verify(q => q.SendInviteResolution("invite-1", 10, invite.SenderDeviceId, 1, deviceId, false, It.IsAny<byte[]>()), Times.Once);
    }

    [Fact]
    public async Task Handle_GroupInvite_RejectClosesGroupForAllOtherDevices()
    {
        var rejecting = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var other = Guid.Parse("00000000-0000-0000-0000-0000000000A1");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-r",
            InviteGroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            RecipientDeviceId = rejecting
        };
        _buffer.Setup(b => b.ConsumeInviteAsync(rejecting, "invite-r")).ReturnsAsync(invite);
        _buffer.Setup(b => b.GetInviteGroupAsync("group-1")).ReturnsAsync(CreateGroup((rejecting, "invite-r"), (other, "invite-o")));
        _buffer.Setup(b => b.TryClaimInviteGroupAsync("group-1")).ReturnsAsync(true);
        var handler = CreateHandler(1);

        await handler.Handle(new RejectSecretChatInviteCommand { InviteId = "invite-r" }, CancellationToken.None);

        _queueSender.Verify(q => q.SendInviteResolvedElsewhere("group-1", "invite-o", 1, other, rejecting, false), Times.Once);
        _queueSender.Verify(q => q.SendInviteResolution("invite-r", 10, SenderDeviceId, 1, rejecting, false, It.IsAny<byte[]>(), "group-1"), Times.Once);
    }

    [Fact]
    public async Task Handle_GroupInvite_NotifyingOtherDevicesFails_SenderStillGetsRejection()
    {
        var rejecting = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var other = Guid.Parse("00000000-0000-0000-0000-0000000000A1");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-r",
            InviteGroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            RecipientDeviceId = rejecting
        };
        _buffer.Setup(b => b.ConsumeInviteAsync(rejecting, "invite-r")).ReturnsAsync(invite);
        _buffer.Setup(b => b.GetInviteGroupAsync("group-1")).ReturnsAsync(CreateGroup((rejecting, "invite-r"), (other, "invite-o")));
        _buffer.Setup(b => b.TryClaimInviteGroupAsync("group-1")).ReturnsAsync(true);
        _queueSender.Setup(q => q.SendInviteResolvedElsewhere(It.IsAny<string>(), It.IsAny<string>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<Guid>(), It.IsAny<bool>()))
            .ThrowsAsync(new InvalidOperationException("broker unavailable"));
        var handler = CreateHandler(1);

        await handler.Handle(new RejectSecretChatInviteCommand { InviteId = "invite-r" }, CancellationToken.None);

        _queueSender.Verify(q => q.SendInviteResolution("invite-r", 10, SenderDeviceId, 1, rejecting, false, It.IsAny<byte[]>(), "group-1"), Times.Once);
    }

    [Fact]
    public async Task Handle_GroupInvite_AlreadyClaimedByAnotherDevice_ThrowsNotFound()
    {
        var device = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var invite = new SecretInviteRecord
        {
            InviteId = "invite-c",
            InviteGroupId = "group-1",
            SenderUserId = 10,
            SenderDeviceId = SenderDeviceId,
            RecipientUserId = 1,
            RecipientDeviceId = device
        };
        _buffer.Setup(b => b.ConsumeInviteAsync(device, "invite-c")).ReturnsAsync(invite);
        _buffer.Setup(b => b.GetInviteGroupAsync("group-1")).ReturnsAsync(CreateGroup((device, "invite-c")));
        _buffer.Setup(b => b.TryClaimInviteGroupAsync("group-1")).ReturnsAsync(false);
        var handler = CreateHandler(1);

        var act = () => handler.Handle(new RejectSecretChatInviteCommand { InviteId = "invite-c" }, CancellationToken.None);

        await act.Should().ThrowAsync<SecretInviteNotFoundException>();
        _queueSender.Verify(q => q.SendInviteResolution(It.IsAny<string>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<bool>(), It.IsAny<byte[]>(), It.IsAny<string>()), Times.Never);
    }

    [Fact]
    public async Task Handle_NoDeviceId_ThrowsDeviceIdRequiredException()
    {
        var handler = CreateHandler(1, deviceId: null);

        var act = async () => await handler.Handle(new RejectSecretChatInviteCommand { InviteId = "invite-1" }, CancellationToken.None);

        await act.Should().ThrowAsync<DeviceIdRequiredException>();
    }

    [Fact]
    public async Task Handle_EmptyInviteId_ThrowsSecretInviteNotFoundException()
    {
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new RejectSecretChatInviteCommand { InviteId = "" }, CancellationToken.None);

        await act.Should().ThrowAsync<SecretInviteNotFoundException>();
    }

    [Fact]
    public async Task Handle_InviteNotFound_ThrowsSecretInviteNotFoundException()
    {
        var deviceId = Guid.Parse("00000000-0000-0000-0000-000000000001");
        _buffer.Setup(b => b.ConsumeInviteAsync(deviceId, "invite-1")).ReturnsAsync((SecretInviteRecord?)null);
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new RejectSecretChatInviteCommand { InviteId = "invite-1" }, CancellationToken.None);

        await act.Should().ThrowAsync<SecretInviteNotFoundException>();
    }

    [Fact]
    public async Task Handle_WrongRecipient_ThrowsNoAccessToChatException()
    {
        var deviceId = Guid.Parse("00000000-0000-0000-0000-000000000001");
        var invite = new SecretInviteRecord { RecipientUserId = 99, RecipientDeviceId = deviceId };
        _buffer.Setup(b => b.ConsumeInviteAsync(deviceId, "invite-1")).ReturnsAsync(invite);
        var handler = CreateHandler(1);

        var act = async () => await handler.Handle(new RejectSecretChatInviteCommand { InviteId = "invite-1" }, CancellationToken.None);

        await act.Should().ThrowAsync<NoAccessToChatException>();
    }
}
