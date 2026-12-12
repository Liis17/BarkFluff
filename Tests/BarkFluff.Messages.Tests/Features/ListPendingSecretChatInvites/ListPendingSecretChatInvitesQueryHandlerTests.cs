using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.ListPendingSecretChatInvites;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Tests.Features.ListPendingSecretChatInvites;

public class ListPendingSecretChatInvitesQueryHandlerTests
{
    private static readonly Guid DeviceId = Guid.Parse("00000000-0000-0000-0000-000000000001");

    private readonly TestHelper _h = new();
    private readonly Mock<SecretMessageBuffer> _buffer;

    public ListPendingSecretChatInvitesQueryHandlerTests()
    {
        _buffer = new Mock<SecretMessageBuffer>(Mock.Of<StackExchange.Redis.IConnectionMultiplexer>(), TestHelper.CreateLogger<SecretMessageBuffer>());
    }

    private ListPendingSecretChatInvitesQueryHandler CreateHandler(string? deviceId = "00000000-0000-0000-0000-000000000001")
    {
        return new ListPendingSecretChatInvitesQueryHandler(_buffer.Object, _h.CreateUserContext(1, deviceId));
    }

    [Fact]
    public async Task Handle_ReturnsPendingInviteIdsOfCurrentDevice()
    {
        _buffer.Setup(b => b.ListPendingInvitesAsync(DeviceId)).ReturnsAsync(
        [
            new SecretInviteRecord { InviteId = "invite-a", RecipientUserId = 1, RecipientDeviceId = DeviceId },
            new SecretInviteRecord { InviteId = "invite-b", RecipientUserId = 1, RecipientDeviceId = DeviceId, InviteGroupId = "group-1" },
        ]);

        var result = await CreateHandler().Handle(new ListPendingSecretChatInvitesQuery(), CancellationToken.None);

        result.InviteIds.Should().BeEquivalentTo(["invite-a", "invite-b"]);
    }

    [Fact]
    public async Task Handle_NoDeviceId_ThrowsDeviceIdRequiredException()
    {
        var act = () => CreateHandler(deviceId: null).Handle(new ListPendingSecretChatInvitesQuery(), CancellationToken.None);

        await act.Should().ThrowAsync<DeviceIdRequiredException>();
    }
}
