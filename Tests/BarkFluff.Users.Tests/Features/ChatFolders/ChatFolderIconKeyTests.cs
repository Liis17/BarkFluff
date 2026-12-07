using BarkFluff.Shared.Exceptions.Users;
using BarkFluff.Users.Features.ChatFolders;
using BarkFluff.Users.Features.ChatFolders.CreateChatFolder;
using BarkFluff.Users.Features.ChatFolders.UpdateChatFolder;

using FluentAssertions;

namespace BarkFluff.Users.Tests.Features.ChatFolders;

public class ChatFolderIconKeyTests : IAsyncDisposable
{
    private readonly TestHelper _h = new();

    public async ValueTask DisposeAsync() => await _h.DbContext.DisposeAsync();

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("   ")]
    public void Normalize_EmptyOrWhitespace_MeansUnset(string? raw)
    {
        ChatFolderIconKey.Normalize(raw).Should().BeNull();
    }

    [Fact]
    public void Normalize_TrimsSurroundingWhitespace()
    {
        ChatFolderIconKey.Normalize("  work-2 ").Should().Be("work-2");
    }

    [Fact]
    public void Normalize_SixtyFourCharacters_IsAccepted()
    {
        var key = new string('a', 64);

        ChatFolderIconKey.Normalize(key).Should().Be(key);
    }

    [Theory]
    [InlineData("Work")]
    [InlineData("work_icon")]
    [InlineData("work icon")]
    [InlineData("работа")]
    [InlineData("💼")]
    [InlineData("work/../x")]
    public void Normalize_InvalidCharacters_Throws(string raw)
    {
        var act = () => ChatFolderIconKey.Normalize(raw);

        act.Should().Throw<ChatFolderInvalidIconException>();
    }

    [Fact]
    public void Normalize_SixtyFiveCharacters_Throws()
    {
        var act = () => ChatFolderIconKey.Normalize(new string('a', 65));

        act.Should().Throw<ChatFolderInvalidIconException>();
    }

    [Fact]
    public async Task Create_StoresTrimmedIconKey()
    {
        var user = await _h.SeedUser();
        var handler = new CreateChatFolderCommandHandler(
            _h.CreateUserContext(user.Id), _h.ChatFolderStorage, TestHelper.CreateLogger<CreateChatFolderCommandHandler>());

        var result = await handler.Handle(
            new CreateChatFolderCommand { FolderName = "Work", FolderIconKey = " work " }, CancellationToken.None);

        result.Folder.FolderIconKey.Should().Be("work");
    }

    [Fact]
    public async Task Create_InvalidIconKey_ThrowsAndStoresNothing()
    {
        var user = await _h.SeedUser();
        var handler = new CreateChatFolderCommandHandler(
            _h.CreateUserContext(user.Id), _h.ChatFolderStorage, TestHelper.CreateLogger<CreateChatFolderCommandHandler>());

        var act = () => handler.Handle(
            new CreateChatFolderCommand { FolderName = "Work", FolderIconKey = "Not Valid" }, CancellationToken.None);

        await act.Should().ThrowAsync<ChatFolderInvalidIconException>();
        (await _h.ChatFolderStorage.GetByOwnerAsync(user.Id)).Should().BeEmpty();
    }

    [Fact]
    public async Task Update_WithIconKeyFlagAndEmptyValue_ClearsIconKey()
    {
        var user = await _h.SeedUser();
        var folder = await _h.ChatFolderStorage.CreateAsync(user.Id, "Work", null, "work");
        var handler = new UpdateChatFolderCommandHandler(
            _h.CreateUserContext(user.Id), _h.ChatFolderStorage, TestHelper.CreateLogger<UpdateChatFolderCommandHandler>());

        var result = await handler.Handle(new UpdateChatFolderCommand
        {
            FolderId = folder.FolderId.ToString(),
            UpdateIconKey = true,
            FolderIconKey = "",
        }, CancellationToken.None);

        result.Folder.FolderIconKey.Should().BeEmpty();
    }

    [Fact]
    public async Task Update_WithoutIconKeyFlag_KeepsExistingIconKey()
    {
        var user = await _h.SeedUser();
        var folder = await _h.ChatFolderStorage.CreateAsync(user.Id, "Work", null, "work");
        var handler = new UpdateChatFolderCommandHandler(
            _h.CreateUserContext(user.Id), _h.ChatFolderStorage, TestHelper.CreateLogger<UpdateChatFolderCommandHandler>());

        var result = await handler.Handle(new UpdateChatFolderCommand
        {
            FolderId = folder.FolderId.ToString(),
            FolderName = "Renamed",
        }, CancellationToken.None);

        result.Folder.FolderIconKey.Should().Be("work");
    }

    [Fact]
    public async Task Update_InvalidIconKey_ThrowsAndKeepsStoredFolderUnchanged()
    {
        var user = await _h.SeedUser();
        var folder = await _h.ChatFolderStorage.CreateAsync(user.Id, "Work", null, "work");
        var handler = new UpdateChatFolderCommandHandler(
            _h.CreateUserContext(user.Id), _h.ChatFolderStorage, TestHelper.CreateLogger<UpdateChatFolderCommandHandler>());

        var act = () => handler.Handle(new UpdateChatFolderCommand
        {
            FolderId = folder.FolderId.ToString(),
            FolderName = "Renamed",
            UpdateIconKey = true,
            FolderIconKey = "BAD",
        }, CancellationToken.None);

        await act.Should().ThrowAsync<ChatFolderInvalidIconException>();
        var stored = await _h.ChatFolderStorage.GetByFolderIdAsync(user.Id, folder.FolderId);
        stored!.FolderName.Should().Be("Work");
        stored.FolderIconKey.Should().Be("work");
    }
}
