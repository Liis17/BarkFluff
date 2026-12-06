using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.SendSecretChatUserInvite;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Tests.Features.SendSecretChatUserInvite;

public class SendSecretChatUserInviteCommandHandlerTests
{
    private static readonly Guid SenderDeviceId = Guid.Parse("00000000-0000-0000-0000-0000000000AA");

    private readonly TestHelper _h = new();
    private readonly Mock<SecretMessageBuffer> _buffer;
    private readonly Mock<SecretMessageQueueSender> _queueSender;
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient;

    public SendSecretChatUserInviteCommandHandlerTests()
    {
        _buffer = new Mock<SecretMessageBuffer>(Mock.Of<StackExchange.Redis.IConnectionMultiplexer>(), TestHelper.CreateLogger<SecretMessageBuffer>());
        _queueSender = new Mock<SecretMessageQueueSender>(_h.PublishEndpointMock.Object);
        _usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        _usersClient.Setup(c => c.GetAccountRestrictionAsync(It.IsAny<GetAccountRestrictionRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetAccountRestrictionResponse
            {
                Restriction = new AccountRestrictionInfo { Status = AccountStatus.Active }
            }));
        TestHelper.SetupUserPrivacy(_usersClient, _ => new PrivacySettings());
        SetupEnqueueGroup();
    }

    // Группа строится из входящих устройств: по одному инвайту на устройство.
    private void SetupEnqueueGroup()
    {
        _buffer.Setup(b => b.EnqueueInviteGroupAsync(
                It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<long>(),
                It.IsAny<IReadOnlyList<(Guid RecipientDeviceId, byte[] InitialEnvelope)>>()))
            .ReturnsAsync((long _, Guid senderDevice, long _, IReadOnlyList<(Guid RecipientDeviceId, byte[] InitialEnvelope)> devices) =>
            {
                var group = new SecretInviteGroupRecord
                {
                    GroupId = "group-1",
                    SenderDeviceId = senderDevice,
                    SentAt = DateTime.UtcNow,
                    Members = devices
                        .Select((d, i) => new SecretInviteGroupMember { RecipientDeviceId = d.RecipientDeviceId, InviteId = $"invite-{i}" })
                        .ToList()
                };
                return (group, group.SentAt.AddHours(24));
            });
    }

    private SendSecretChatUserInviteCommandHandler CreateHandler(string? deviceId = "00000000-0000-0000-0000-0000000000AA")
    {
        return new SendSecretChatUserInviteCommandHandler(
            _buffer.Object,
            _queueSender.Object,
            _usersClient.Object,
            new UserAccountStatusCache(),
            _h.CreateUserContext(1, deviceId),
            _h.Metrics,
            TestHelper.CreateLogger<SendSecretChatUserInviteCommandHandler>());
    }

    private static SendSecretChatUserInviteCommand CommandFor(long recipientUserId, params Guid[] devices)
    {
        return new SendSecretChatUserInviteCommand
        {
            RecipientUserId = recipientUserId,
            Envelopes = devices.Select(d => new SecretInviteDeviceEnvelope(d, new byte[100])).ToList()
        };
    }

    [Fact]
    public async Task Handle_TwoDevices_CreatesOneGroupAndPublishesInvitePerDeviceWithSinglePush()
    {
        var deviceA = Guid.NewGuid();
        var deviceB = Guid.NewGuid();

        var result = await CreateHandler().Handle(CommandFor(2, deviceA, deviceB), CancellationToken.None);

        result.InviteGroupId.Should().Be("group-1");
        result.Invites.Should().HaveCount(2);
        _queueSender.Verify(q => q.SendInvite(
            It.IsAny<string>(), 1, SenderDeviceId, 2, It.IsAny<Guid>(), It.IsAny<byte[]>(), It.IsAny<DateTime>(), "group-1"),
            Times.Exactly(2));
        _queueSender.Verify(q => q.SendSilentPush(2, It.IsAny<string>()), Times.Once);
    }

    [Fact]
    public async Task Handle_OwnCurrentDeviceAmongRecipients_ThrowsAndCreatesNothing()
    {
        var act = () => CreateHandler().Handle(CommandFor(2, Guid.NewGuid(), SenderDeviceId), CancellationToken.None);

        await act.Should().ThrowAsync<SourceForSendMessageNotSetException>();
        _buffer.Verify(b => b.EnqueueInviteGroupAsync(It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<long>(), It.IsAny<IReadOnlyList<(Guid RecipientDeviceId, byte[] InitialEnvelope)>>()), Times.Never);
    }

    [Fact]
    public async Task Handle_MoreThanTwentyDevices_ThrowsInvalidPayload()
    {
        var devices = Enumerable.Range(0, 21).Select(_ => Guid.NewGuid()).ToArray();

        var act = () => CreateHandler().Handle(CommandFor(2, devices), CancellationToken.None);

        await act.Should().ThrowAsync<InvalidEncryptedPayloadException>();
        _buffer.Verify(b => b.EnqueueInviteGroupAsync(It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<long>(), It.IsAny<IReadOnlyList<(Guid RecipientDeviceId, byte[] InitialEnvelope)>>()), Times.Never);
    }

    [Fact]
    public async Task Handle_RepeatedDevice_ThrowsInvalidPayload()
    {
        var device = Guid.NewGuid();

        var act = () => CreateHandler().Handle(CommandFor(2, device, device), CancellationToken.None);

        await act.Should().ThrowAsync<InvalidEncryptedPayloadException>();
    }

    [Fact]
    public async Task Handle_EnvelopeTooSmall_ThrowsInvalidPayload()
    {
        var command = new SendSecretChatUserInviteCommand
        {
            RecipientUserId = 2,
            Envelopes = [new SecretInviteDeviceEnvelope(Guid.NewGuid(), new byte[10])]
        };

        var act = () => CreateHandler().Handle(command, CancellationToken.None);

        await act.Should().ThrowAsync<InvalidEncryptedPayloadException>();
    }

    [Fact]
    public async Task Handle_NoDeviceId_ThrowsDeviceIdRequiredException()
    {
        var act = () => CreateHandler(deviceId: null).Handle(CommandFor(2, Guid.NewGuid()), CancellationToken.None);

        await act.Should().ThrowAsync<DeviceIdRequiredException>();
    }

    [Theory]
    [InlineData(ProfileFieldVisibility.None)]
    [InlineData(ProfileFieldVisibility.Friends)]
    public async Task Handle_RecipientRestrictsSecretChats_ThrowsAndCreatesNoGroup(ProfileFieldVisibility visibility)
    {
        TestHelper.SetupUserPrivacy(_usersClient, _ => new PrivacySettings { SecretChatPermission = visibility });

        var act = () => CreateHandler().Handle(CommandFor(2, Guid.NewGuid(), Guid.NewGuid()), CancellationToken.None);

        await act.Should().ThrowAsync<BarkFluff.Shared.Exceptions.Users.UserPrivacyRestrictedException>();
        _buffer.Verify(b => b.EnqueueInviteGroupAsync(It.IsAny<long>(), It.IsAny<Guid>(), It.IsAny<long>(), It.IsAny<IReadOnlyList<(Guid RecipientDeviceId, byte[] InitialEnvelope)>>()), Times.Never);
        _queueSender.Verify(q => q.SendSilentPush(It.IsAny<long>(), It.IsAny<string>()), Times.Never);
    }

    [Fact]
    public async Task Handle_SelfRecipientOnOtherDevice_SkipsPrivacyCheck()
    {
        // Сам себе приглашение не запрещается настройками: проверка получателя пропускается.
        TestHelper.SetupUserPrivacy(_usersClient, _ => new PrivacySettings { SecretChatPermission = ProfileFieldVisibility.None });
        var otherOwnDevice = Guid.NewGuid();
        var command = CommandFor(1, otherOwnDevice);

        await CreateHandler().Handle(command, CancellationToken.None);

        _usersClient.Verify(c => c.GetUserPrivacyAsync(It.IsAny<GetUserPrivacyRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Never);
        _buffer.Verify(b => b.EnqueueInviteGroupAsync(1, SenderDeviceId, 1, It.IsAny<IReadOnlyList<(Guid RecipientDeviceId, byte[] InitialEnvelope)>>()), Times.Once);
    }
}
