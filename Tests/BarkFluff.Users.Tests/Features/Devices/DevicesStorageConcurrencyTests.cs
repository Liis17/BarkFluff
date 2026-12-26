using BarkFluff.Users.Domain;
using BarkFluff.Users.Persistence.Contexts;
using BarkFluff.Users.Persistence.Services;

using FluentAssertions;

using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Users.Tests.Features.Devices;

public class DevicesStorageConcurrencyTests
{
    [Fact]
    public async Task RegisterOrUpdateDevice_ConcurrentCalls_KeepSingleDevice()
    {
        var connectionString = $"Data Source=devices-{Guid.NewGuid():N};Mode=Memory;Cache=Shared;Default Timeout=30";
        await using var anchor = new SqliteConnection(connectionString);
        await anchor.OpenAsync();

        await using (var setupContext = CreateContext(anchor))
        {
            await setupContext.Database.EnsureCreatedAsync();
            setupContext.Users.Add(new User
            {
                Id = 42,
                Username = "concurrent_device_user",
                FirstName = "Concurrent",
                LastName = "User",
                RegistrationDate = DateTime.UtcNow,
                Contact = new UserContact { Email = "concurrent-device@test.com" }
            });
            await setupContext.SaveChangesAsync();
        }

        await using var firstConnection = new SqliteConnection(connectionString);
        await using var secondConnection = new SqliteConnection(connectionString);
        await firstConnection.OpenAsync();
        await secondConnection.OpenAsync();
        await using var firstContext = CreateContext(firstConnection);
        await using var secondContext = CreateContext(secondConnection);
        var deviceId = Guid.NewGuid();
        var start = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);

        var firstRegistration = RegisterAfterStart(new DevicesStorage(firstContext), "First");
        var secondRegistration = RegisterAfterStart(new DevicesStorage(secondContext), "Second");
        start.SetResult();

        await Task.WhenAll(firstRegistration, secondRegistration);

        await using var verificationContext = CreateContext(anchor);
        var devices = await verificationContext.UserDevices
            .AsNoTracking()
            .Where(device => device.Id == deviceId)
            .ToListAsync();
        devices.Should().ContainSingle();
        devices[0].UserId.Should().Be(42);

        async Task RegisterAfterStart(DevicesStorage storage, string originalName)
        {
            await start.Task;
            await storage.RegisterOrUpdateDevice(
                deviceId,
                42,
                originalName,
                "BarkFluff",
                "TestOS",
                null);
        }
    }

    [Fact]
    public async Task TransferringDevice_ClearsBothTokenAndRegistration()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        await using var context = CreateContext(connection);
        await context.Database.EnsureCreatedAsync();
        foreach (var userId in new[] { 42, 43 })
            context.Users.Add(new User
            {
                Id = userId, Username = $"user{userId}", FirstName = "Test", LastName = "User",
                RegistrationDate = DateTime.UtcNow, Contact = new UserContact { Email = $"{userId}@test.com" }
            });
        await context.SaveChangesAsync();
        var storage = new DevicesStorage(context);
        var id = Guid.NewGuid();
        await storage.RegisterOrUpdateDevice(id, 42, "Phone", null, null, null);
        await storage.SetFirebaseToken(id, 42, "token", DevicePushPlatform.Android, "registration");
        var same = await storage.RegisterOrUpdateDevice(id, 42, "Phone", null, null, null);
        same.FirebaseRegistrationId.Should().Be("registration");

        var transferred = await storage.RegisterOrUpdateDevice(id, 43, "Phone", null, null, null);
        transferred.FirebaseDeviceToken.Should().BeNull();
        transferred.FirebaseRegistrationId.Should().BeNull();
        await FluentActions.Invoking(() => storage.SetFirebaseToken(id, 42, "stale", DevicePushPlatform.Android, "old"))
            .Should().ThrowAsync<InvalidOperationException>();
    }

    private static UsersContext CreateContext(SqliteConnection connection)
    {
        connection.CreateFunction("gen_random_uuid", () => Guid.NewGuid().ToString());
        var options = new DbContextOptionsBuilder<UsersContext>()
            .UseSqlite(connection)
            .Options;
        return new UsersContext(options);
    }
}
