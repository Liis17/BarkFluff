using BarkFluff.Users.Features.Devices.DeleteUserDevice;
using BarkFluff.Users.Features.Devices.GetDevices;
using BarkFluff.Users.Features.Devices.GetCurrentDevice;
using BarkFluff.Users.Features.Devices.GetUserDevices;
using BarkFluff.Users.Features.Devices.RegisterDevice;
using BarkFluff.Users.Features.Devices.RenameDevice;
using BarkFluff.Users.Features.Devices.SetFirebaseToken;
using BarkFluff.Users.Features.Devices.SetNotificationsEnabled;
using BarkFluff.Users.Features.Devices.GetDevicesWithFirebaseTokens;
using BarkFluff.Users.Features.Devices.GetDevicesWithFirebaseTokensByDeviceIds;
using BarkFluff.Users.Features.Devices.GetAllDevicesWithFirebaseTokens;
using BarkFluff.Users.Domain;
using FluentAssertions;

namespace BarkFluff.Users.Tests.Features.Devices;

public class SetFirebaseTokenCommandHandlerTests : IAsyncDisposable
{
    private readonly TestHelper _h = new();

    [Fact]
    public async Task Handle_BindsRegistrationToCurrentAndroidTokenOnly()
    {
        var user = await _h.SeedUser();
        var id = Guid.NewGuid();
        await _h.SeedDevice(id, user.Id);
        var storage = _h.DevicesStorage;
        var handler = new SetFirebaseTokenCommandHandler(storage, _h.CreateUserContext(user.Id, id.ToString()),
            TestHelper.CreateLogger<SetFirebaseTokenCommandHandler>());

        await handler.Handle(new SetFirebaseTokenCommand { FirebaseToken = "token", RegistrationId = "a" }, default);
        var query = new GetDevicesWithFirebaseTokensQueryHandler(storage, TestHelper.CreateLogger<GetDevicesWithFirebaseTokensQueryHandler>());
        var result = await query.Handle(new GetDevicesWithFirebaseTokensQuery { UserIds = [user.Id] }, default);
        result.Tokens.Single().RegistrationId.Should().Be("a");
        await storage.SetFirebaseToken(id, user.Id, "token", DevicePushPlatform.Android, "b");
        (await storage.GetDevicesWithFirebaseTokensByDeviceIds([id])).Single().RegistrationId.Should().Be("b");
        await storage.SetFirebaseToken(id, user.Id, "legacy", DevicePushPlatform.Android);
        (await storage.GetAllDevicesWithFirebaseTokens()).Single().RegistrationId.Should().BeNull();
        await storage.SetFirebaseToken(id, user.Id, "token", DevicePushPlatform.Android, "c");
        await storage.ClearFirebaseToken(id, user.Id);
        (await storage.GetDeviceById(id, user.Id))!.FirebaseRegistrationId.Should().BeNull();
    }

    [Fact]
    public async Task Handle_WebToken_SetsTokenAndPlatform()
    {
        var user = await _h.SeedUser();
        var deviceId = Guid.NewGuid();
        await _h.SeedDevice(deviceId, user.Id);
        var ctx = _h.CreateUserContext(user.Id, deviceId.ToString());
        var handler = new SetFirebaseTokenCommandHandler(_h.DevicesStorage, ctx, TestHelper.CreateLogger<SetFirebaseTokenCommandHandler>());

        await handler.Handle(new SetFirebaseTokenCommand
        {
            FirebaseToken = "abc123",
            RegistrationId = "ignored",
            PushPlatform = DevicePushPlatform.Web
        }, CancellationToken.None);

        var device = await _h.DevicesStorage.GetDeviceById(deviceId, user.Id);
        device!.FirebaseDeviceToken.Should().Be("abc123");
        device.PushPlatform.Should().Be(DevicePushPlatform.Web);
        device.FirebaseRegistrationId.Should().BeNull();
    }

    [Fact]
    public async Task Handle_InvalidDeviceId_ReturnsWithoutError()
    {
        var user = await _h.SeedUser();
        var ctx = _h.CreateUserContext(user.Id, "not-a-guid");
        var handler = new SetFirebaseTokenCommandHandler(_h.DevicesStorage, ctx, TestHelper.CreateLogger<SetFirebaseTokenCommandHandler>());

        var act = () => handler.Handle(new SetFirebaseTokenCommand { FirebaseToken = "abc123" }, CancellationToken.None);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task Handle_EmptyToken_ReturnsWithoutError()
    {
        var user = await _h.SeedUser();
        var ctx = _h.CreateUserContext(user.Id, Guid.NewGuid().ToString());
        var handler = new SetFirebaseTokenCommandHandler(_h.DevicesStorage, ctx, TestHelper.CreateLogger<SetFirebaseTokenCommandHandler>());

        var act = () => handler.Handle(new SetFirebaseTokenCommand { FirebaseToken = "" }, CancellationToken.None);

        await act.Should().NotThrowAsync();
    }

    [Fact]
    public async Task Handle_TokenTooLong_ReturnsWithoutError()
    {
        var user = await _h.SeedUser();
        var ctx = _h.CreateUserContext(user.Id, Guid.NewGuid().ToString());
        var handler = new SetFirebaseTokenCommandHandler(_h.DevicesStorage, ctx, TestHelper.CreateLogger<SetFirebaseTokenCommandHandler>());

        var act = () => handler.Handle(new SetFirebaseTokenCommand { FirebaseToken = new string('x', 257) }, CancellationToken.None);

        await act.Should().NotThrowAsync();
    }

    public ValueTask DisposeAsync() => _h.DbContext.DisposeAsync();
}
