using BarkFluff.Proto.Users;
using BarkFluff.Users.Domain;
using BarkFluff.Users.Features.MatchChatPeers;
using BarkFluff.Users.Persistence.Contexts;
using BarkFluff.Users.Persistence.Services;
using FluentAssertions;
using Grpc.Core;
using Microsoft.EntityFrameworkCore;
using Npgsql;
using DomainAccountStatus = BarkFluff.Users.Domain.AccountStatus;
using DomainUserContact = BarkFluff.Users.Domain.UserContact;
using DomainUser = BarkFluff.Users.Domain.User;

namespace BarkFluff.Users.Tests.Features.Search;

public class MatchChatPeersPostgresTests
{
    [Fact]
    public async Task Handle_RejectsMoreThan200CombinedCandidates()
    {
        var context = new UsersContext(new DbContextOptionsBuilder<UsersContext>()
            .UseInMemoryDatabase(Guid.NewGuid().ToString()).Options);
        var handler = new MatchChatPeersQueryHandler(new UsersStorage(context));

        var act = () => handler.Handle(new MatchChatPeersQuery
        {
            Request = new MatchChatPeersRequest
            {
                Query = "peer",
                LocalUserIds = { Enumerable.Range(1, 201).Select(value => (long)value) },
            },
        }, CancellationToken.None);

        var error = await act.Should().ThrowAsync<RpcException>();
        error.Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
    }

    [SearchPostgresFact]
    public async Task Handle_MatchesLiteralUnicodeNamesAndExcludesMaskedProfiles()
    {
        await using var database = await SearchDatabase.Create();
        var context = database.Context;
        var active = AddUser(context, "active", "Über 100%_Name", "Alpha");
        var bot = AddUser(context, "bot", "Über 100%_Helper", "Bot", isBot: true);
        var blocked = AddUser(context, "blocked", "Über 100%_Name", "Restricted", DomainAccountStatus.Blocked);
        var draft = AddUser(context, "draft", "Über 100%_Name", "Draft", isDraft: true);
        var wildcardDecoy = AddUser(context, "decoy", "Über 100xxName", "Alpha");
        var activeRemote = Guid.NewGuid();
        var inactiveRemote = Guid.NewGuid();
        context.RemoteUsers.AddRange(
            new RemoteUser
            {
                Uuid = activeRemote, Username = "remote_user", FirstName = "Über 100%_Name",
                ServerName = "peer.test", LastSyncedAt = DateTime.UtcNow,
            },
            new RemoteUser
            {
                Uuid = inactiveRemote, Username = "old_remote", FirstName = "Über 100%_Name",
                ServerName = "peer.test", IsDeactivated = true, LastSyncedAt = DateTime.UtcNow,
            });
        await context.SaveChangesAsync();

        var handler = new MatchChatPeersQueryHandler(new UsersStorage(context));
        var result = await handler.Handle(new MatchChatPeersQuery
        {
            Request = new MatchChatPeersRequest
            {
                Query = "über 100%_",
                LocalUserIds = { active.Id, bot.Id, blocked.Id, draft.Id, wildcardDecoy.Id },
                PeerUuids = { activeRemote.ToString(), inactiveRemote.ToString() },
            },
        }, CancellationToken.None);

        result.LocalUserIds.Should().BeEquivalentTo([active.Id, bot.Id]);
        result.PeerUuids.Should().ContainSingle().Which.Should().Be(activeRemote.ToString());
    }

    [SearchPostgresFact]
    public async Task Handle_MatchesNameOrUsernameWithoutGlobalResultCutoff()
    {
        await using var database = await SearchDatabase.Create();
        var context = database.Context;
        var candidates = Enumerable.Range(0, 80)
            .Select(i => AddUser(context, $"peer_{i}", $"Peer {i}", $"needle_{i}"))
            .ToArray();
        await context.SaveChangesAsync();
        var handler = new MatchChatPeersQueryHandler(new UsersStorage(context));

        var result = await handler.Handle(new MatchChatPeersQuery
        {
            Request = new MatchChatPeersRequest
            {
                Query = "NEEDLE_",
                LocalUserIds = { candidates.Select(user => user.Id) },
            },
        }, CancellationToken.None);

        result.LocalUserIds.Should().HaveCount(80);
        result.LocalUserIds.Should().BeEquivalentTo(candidates.Select(user => user.Id));
    }

    private static DomainUser AddUser(
        UsersContext context,
        string username,
        string firstName,
        string lastName,
        DomainAccountStatus status = DomainAccountStatus.Active,
        bool isDraft = false,
        bool isBot = false)
    {
        var user = new DomainUser
        {
            Username = username,
            FirstName = firstName,
            LastName = lastName,
            RegistrationDate = DateTime.UtcNow,
            AccountStatus = status,
            IsDraft = isDraft,
            IsBot = isBot,
            Contact = new DomainUserContact { Email = $"{username}@test.com" },
        };
        context.Users.Add(user);
        return user;
    }

    private sealed class SearchDatabase : IAsyncDisposable
    {
        private readonly string _root;
        private readonly string _name;
        public UsersContext Context { get; }

        private SearchDatabase(string root, string name, UsersContext context)
        {
            _root = root;
            _name = name;
            Context = context;
        }

        public static async Task<SearchDatabase> Create()
        {
            var root = Environment.GetEnvironmentVariable("BARKFLUFF_PREKEY_POSTGRES")!;
            var name = "barkfluff_peer_search_" + Guid.NewGuid().ToString("N");
            await using var connection = new NpgsqlConnection(root);
            await connection.OpenAsync();
            await using (var command = new NpgsqlCommand($"CREATE DATABASE \"{name}\"", connection))
                await command.ExecuteNonQueryAsync();
            var builder = new NpgsqlConnectionStringBuilder(root) { Database = name, Pooling = false };
            var context = new UsersContext(new DbContextOptionsBuilder<UsersContext>()
                .UseNpgsql(builder.ConnectionString).Options);
            await context.Database.MigrateAsync();
            return new SearchDatabase(root, name, context);
        }

        public async ValueTask DisposeAsync()
        {
            await Context.DisposeAsync();
            await using var connection = new NpgsqlConnection(_root);
            await connection.OpenAsync();
            await using var command = new NpgsqlCommand($"DROP DATABASE \"{_name}\" WITH (FORCE)", connection);
            await command.ExecuteNonQueryAsync();
        }
    }
}
