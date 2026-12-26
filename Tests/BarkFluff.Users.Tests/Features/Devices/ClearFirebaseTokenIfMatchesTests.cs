using BarkFluff.Users.Persistence.Contexts;
using BarkFluff.Users.Persistence.Services;

using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Users.Tests.Features.Devices;

public sealed class ClearFirebaseTokenIfMatchesTests
{
    [Fact]
    public async Task ClearFirebaseTokenIfMatches_DoesNotClearRotatedToken()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        await using (var command = connection.CreateCommand())
        {
            command.CommandText = """
                CREATE TABLE "UserDevices" (
                    "Id" TEXT NOT NULL PRIMARY KEY,
                    "UserId" INTEGER NOT NULL,
                    "FirebaseDeviceToken" TEXT NULL,
                    "FirebaseRegistrationId" TEXT DEFAULT 'new-registration'
                );
                INSERT INTO "UserDevices" ("Id", "UserId", "FirebaseDeviceToken")
                VALUES ($deviceId, 42, 'rotated-token');
                """;
            command.Parameters.AddWithValue("$deviceId", Guid.Parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"));
            await command.ExecuteNonQueryAsync();
        }

        var options = new DbContextOptionsBuilder<UsersContext>()
            .UseSqlite(connection)
            .Options;
        await using var context = new UsersContext(options);
        var storage = new DevicesStorage(context);
        var deviceId = Guid.Parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        (await context.UserDevices.CountAsync(device =>
            device.Id == deviceId && device.UserId == 42 && device.FirebaseDeviceToken == "rotated-token"))
            .Should().Be(1);

        var cleared = await storage.ClearFirebaseTokenIfMatches(
            deviceId,
            42,
            "old-token");

        cleared.Should().BeFalse();
        (await context.UserDevices.Select(d => d.FirebaseRegistrationId).SingleAsync()).Should().Be("new-registration");
        await using var verify = connection.CreateCommand();
        verify.CommandText = "SELECT \"FirebaseDeviceToken\" FROM \"UserDevices\" WHERE \"UserId\" = 42";
        (await verify.ExecuteScalarAsync()).Should().Be("rotated-token");
    }

    [Fact]
    public async Task ClearFirebaseTokenIfMatches_ClearsMatchingToken()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        await using (var command = connection.CreateCommand())
        {
            command.CommandText = """
                CREATE TABLE "UserDevices" (
                    "Id" TEXT NOT NULL PRIMARY KEY,
                    "UserId" INTEGER NOT NULL,
                    "FirebaseDeviceToken" TEXT NULL,
                    "FirebaseRegistrationId" TEXT DEFAULT 'new-registration'
                );
                INSERT INTO "UserDevices" ("Id", "UserId", "FirebaseDeviceToken")
                VALUES ($deviceId, 42, 'old-token');
                """;
            command.Parameters.AddWithValue("$deviceId", Guid.Parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"));
            await command.ExecuteNonQueryAsync();
        }

        var options = new DbContextOptionsBuilder<UsersContext>()
            .UseSqlite(connection)
            .Options;
        await using var context = new UsersContext(options);
        var storage = new DevicesStorage(context);
        var deviceId = Guid.Parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        (await context.UserDevices.CountAsync(device =>
            device.Id == deviceId && device.UserId == 42 && device.FirebaseDeviceToken == "old-token"))
            .Should().Be(1);

        var cleared = await storage.ClearFirebaseTokenIfMatches(
            deviceId,
            42,
            "old-token");

        cleared.Should().BeTrue();
        (await context.UserDevices.Select(d => d.FirebaseRegistrationId).SingleAsync()).Should().BeNull();
        await using var verify = connection.CreateCommand();
        verify.CommandText = "SELECT \"FirebaseDeviceToken\" FROM \"UserDevices\" WHERE \"UserId\" = 42";
        (await verify.ExecuteScalarAsync()).Should().Be(DBNull.Value);
    }
}
