using BarkFluff.Shared.Exceptions.Identity;
using BarkFluff.Shared.Exceptions.Users;
using BarkFluff.Users.Domain;
using BarkFluff.Users.Features.RecentProfiles.AddRecentProfile;
using BarkFluff.Users.Features.RecentProfiles.ClearRecentProfiles;
using BarkFluff.Users.Features.RecentProfiles.GetRecentProfiles;
using BarkFluff.Users.Features.RecentProfiles.RemoveRecentProfile;

using FluentAssertions;

namespace BarkFluff.Users.Tests.Features.RecentProfiles;

public class RecentProfilesHandlerTests : IAsyncDisposable
{
    private readonly TestHelper _h = new();

    [Fact]
    public async Task AddRecentProfile_UpsertsAndMovesProfileToFront()
    {
        var owner = await _h.SeedUser();
        var first = await _h.SeedUser(username: "first", firstName: "First", profilePicture: "first-avatar");
        var second = await _h.SeedUser(username: "second", firstName: "Second");

        await Add(owner.Id, first.Id);
        await Add(owner.Id, second.Id);
        var previousOpenedAt = _h.DbContext.RecentProfiles.Single(profile => profile.TargetUserId == first.Id).OpenedAt;
        await Add(owner.Id, first.Id);

        var result = await Get(owner.Id);

        result.Profiles.Select(profile => profile.Id).Should().Equal(first.Id, second.Id);
        result.Profiles[0].FirstName.Should().Be("First");
        result.Profiles[0].ProfilePicture.Should().Be("first-avatar");
        result.Profiles[0].AccountStatus.Should().Be(BarkFluff.Proto.Users.AccountStatus.Active);
        _h.DbContext.RecentProfiles.Should().HaveCount(2);
        _h.DbContext.RecentProfiles.Single(profile => profile.TargetUserId == first.Id).OpenedAt
            .Should().BeAfter(previousOpenedAt);
    }

    [Fact]
    public async Task AddRecentProfile_KeepsNewestThirtyAndGetAppliesDefaultAndMaximumLimits()
    {
        var owner = await _h.SeedUser();
        var targets = new List<User>();
        for (var index = 0; index < 31; index++)
        {
            targets.Add(await _h.SeedUser(
                username: $"recent{index}",
                email: $"recent{index}@test.com"));
            await Add(owner.Id, targets[index].Id);
        }

        var allRecent = await Get(owner.Id, 100);
        allRecent.Profiles.Should().HaveCount(30);
        allRecent.Profiles.Select(profile => profile.Id).Should().Equal(
            targets.Skip(1).Reverse().Select(user => user.Id));
        _h.DbContext.RecentProfiles.Should().HaveCount(30)
            .And.NotContain(profile => profile.TargetUserId == targets[0].Id);

        var defaultPage = await Get(owner.Id);
        defaultPage.Profiles.Should().HaveCount(20);
        defaultPage.Profiles[0].Id.Should().Be(targets[^1].Id);
    }

    [Fact]
    public async Task AddRecentProfile_RejectsSelfAndMissingOrDeletedUsers()
    {
        var owner = await _h.SeedUser();
        var deleted = await _h.SeedUser(username: "deleted", email: "deleted@test.com");
        deleted.AccountStatus = AccountStatus.Deleted;
        await _h.DbContext.SaveChangesAsync();

        await Assert.ThrowsAsync<RecentProfileCannotBeSelfException>(() => Add(owner.Id, owner.Id));
        await Assert.ThrowsAsync<UserNotFoundException>(() => Add(owner.Id, long.MaxValue));
        await Assert.ThrowsAsync<UserNotFoundException>(() => Add(owner.Id, deleted.Id));
        _h.DbContext.RecentProfiles.Should().BeEmpty();
    }

    [Fact]
    public async Task RemoveAndClearRecentProfiles_OnlyChangeCurrentOwnersEntries()
    {
        var owner = await _h.SeedUser();
        var otherOwner = await _h.SeedUser();
        var first = await _h.SeedUser(username: "remove-me", email: "remove-me@test.com");
        var second = await _h.SeedUser(username: "keep-me", email: "keep-me@test.com");

        await Add(owner.Id, first.Id);
        await Add(owner.Id, second.Id);
        await Add(otherOwner.Id, first.Id);

        await Remove(owner.Id, first.Id);
        await Remove(owner.Id, first.Id);

        (await Get(owner.Id)).Profiles.Select(profile => profile.Id).Should().Equal(second.Id);
        (await Get(otherOwner.Id)).Profiles.Select(profile => profile.Id).Should().Equal(first.Id);

        await Clear(owner.Id);
        await Clear(owner.Id);

        (await Get(owner.Id)).Profiles.Should().BeEmpty();
        (await Get(otherOwner.Id)).Profiles.Select(profile => profile.Id).Should().Equal(first.Id);
    }

    [Fact]
    public async Task GetRecentProfiles_ReturnsCurrentStatusAndOmitsDeletedUsers()
    {
        var owner = await _h.SeedUser();
        var target = await _h.SeedUser(username: "became-deleted", email: "became-deleted@test.com");
        await Add(owner.Id, target.Id);

        target.AccountStatus = AccountStatus.Blocked;
        await _h.DbContext.SaveChangesAsync();

        var blocked = await Get(owner.Id);
        blocked.Profiles.Should().ContainSingle();
        blocked.Profiles[0].AccountStatus.Should().Be(BarkFluff.Proto.Users.AccountStatus.Blocked);
        blocked.Profiles[0].Username.Should().BeEmpty();

        target.AccountStatus = AccountStatus.Deleted;
        await _h.DbContext.SaveChangesAsync();
        (await Get(owner.Id)).Profiles.Should().BeEmpty();
    }

    private Task<BarkFluff.Proto.Users.AddRecentProfileResponse> Add(long ownerUserId, long userId)
    {
        var handler = new AddRecentProfileCommandHandler(
            _h.CreateUserContext(ownerUserId),
            _h.RecentProfileStorage);
        return handler.Handle(new AddRecentProfileCommand { UserId = userId }, CancellationToken.None);
    }

    private Task<BarkFluff.Proto.Users.GetRecentProfilesResponse> Get(long ownerUserId, int limit = 0)
    {
        var handler = new GetRecentProfilesQueryHandler(
            _h.CreateUserContext(ownerUserId),
            _h.RecentProfileStorage);
        return handler.Handle(new GetRecentProfilesQuery { Limit = limit }, CancellationToken.None);
    }

    private Task<BarkFluff.Proto.Users.RemoveRecentProfileResponse> Remove(long ownerUserId, long userId)
    {
        var handler = new RemoveRecentProfileCommandHandler(
            _h.CreateUserContext(ownerUserId),
            _h.RecentProfileStorage);
        return handler.Handle(new RemoveRecentProfileCommand { UserId = userId }, CancellationToken.None);
    }

    private Task<BarkFluff.Proto.Users.ClearRecentProfilesResponse> Clear(long ownerUserId)
    {
        var handler = new ClearRecentProfilesCommandHandler(
            _h.CreateUserContext(ownerUserId),
            _h.RecentProfileStorage);
        return handler.Handle(new ClearRecentProfilesCommand(), CancellationToken.None);
    }

    public ValueTask DisposeAsync() => _h.DbContext.DisposeAsync();
}
