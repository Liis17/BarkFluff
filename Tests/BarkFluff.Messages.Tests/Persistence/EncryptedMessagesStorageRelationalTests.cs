using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.Tests.Persistence;

public class EncryptedMessagesStorageRelationalTests
{
    [Fact]
    public async Task ListByChatAsync_UsesStableCompositeCursorForEqualTimestamps()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection).Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();

        var chatId = Guid.NewGuid();
        var sentAt = new DateTime(2026, 12, 3, 12, 0, 0, DateTimeKind.Utc);
        var messages = Enumerable.Range(1, 120)
            .Select(id => new EncryptedMessage
            {
                Id = id,
                ChatId = chatId,
                SenderId = 1,
                SenderDeviceId = Guid.NewGuid(),
                SentAt = sentAt,
                Ciphertext = [1],
                Nonce = [1],
                IsDeleted = id == 21,
                IsEdited = id == 31,
                EditedAt = id == 31 ? sentAt.AddMinutes(1) : null,
            })
            .ToList();
        context.EncryptedMessages.AddRange(messages);
        await context.SaveChangesAsync();
        var storage = new EncryptedMessagesStorage(context);

        var anchored = await storage.ListByChatAsync(chatId, 61, 100, 100);
        var latest = await storage.ListByChatAsync(chatId, null, 100, 0);

        anchored.Select(message => message.Id).Should()
            .Equal(Enumerable.Range(11, 101).Select(id => (long)id));
        anchored.Single(message => message.Id == 21).IsDeleted.Should().BeTrue();
        anchored.Single(message => message.Id == 31).IsEdited.Should().BeTrue();
        latest.Select(message => message.Id).Should()
            .Equal(Enumerable.Range(71, 50).Select(id => (long)id));
    }
}
