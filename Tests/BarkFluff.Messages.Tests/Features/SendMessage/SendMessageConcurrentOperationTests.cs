using System.Text.Json;

using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.SendMessage;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Mapping;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;

using Grpc.Core;

using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;

using OutgoingMsg = BarkFluff.Messages.Features.SendMessage.OutgoingMessage;

namespace BarkFluff.Messages.Tests.Features.SendMessage;

public class SendMessageConcurrentOperationTests
{
    [Fact]
    public async Task ConcurrentFederatedFirstMessages_OnlyCommittedChatCreatorMarksFirstEvent()
    {
        var connectionString = new SqliteConnectionStringBuilder
        {
            DataSource = $"send-message-federated-race-{Guid.NewGuid():N}",
            Mode = SqliteOpenMode.Memory,
            Cache = SqliteCacheMode.Shared,
            DefaultTimeout = 30,
        }.ToString();
        await using var anchor = new SqliteConnection(connectionString);
        await anchor.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connectionString).Options;
        await using (var setup = new MessagesContext(options))
            await setup.Database.EnsureCreatedAsync();

        const long senderId = 1;
        var senderUuid = Guid.NewGuid();
        var remoteUuid = Guid.NewGuid();
        var bothNeedSenderProfile = new TaskCompletionSource<GetByIdResponse>(
            TaskCreationOptions.RunContinuationsAsynchronously);
        var senderProfileCalls = 0;
        var usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        usersClient
            .Setup(client => client.GetByIdAsync(
                It.Is<GetByIdRequest>(request => request.UserId == senderId), null, null, It.IsAny<CancellationToken>()))
            .Returns(() =>
            {
                if (Interlocked.Increment(ref senderProfileCalls) == 2)
                {
                    bothNeedSenderProfile.TrySetResult(new GetByIdResponse
                    {
                        User = new User
                        {
                            Id = senderId,
                            Username = "alice",
                            Uuid = senderUuid.ToString(),
                        },
                    });
                }

                return new AsyncUnaryCall<GetByIdResponse>(
                    bothNeedSenderProfile.Task,
                    Task.FromResult(new Metadata()),
                    () => Status.DefaultSuccess,
                    () => new Metadata(),
                    () => { });
            });
        usersClient
            .Setup(client => client.GetUsersByUuidAsync(
                It.IsAny<GetUsersByUuidRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetUsersByUuidResponse
            {
                Users = { new UserProfileByUuid
                {
                    Uuid = remoteUuid.ToString(),
                    Found = true,
                    IsRemote = true,
                    ServerName = "remote.test",
                } },
            }));

        var helper = new TestHelper();
        await using var firstContext = new MessagesContext(options);
        await using var secondContext = new MessagesContext(options);
        var firstHandler = CreateHandler(firstContext, usersClient.Object, helper);
        var secondHandler = CreateHandler(secondContext, usersClient.Object, helper);

        async Task<SendMessageResponse> SendAsync(SendMessageCommandHandler handler, string text) =>
            await handler.Handle(new SendMessageCommand
            {
                UserUuid = remoteUuid,
                ClientOperationId = Guid.NewGuid(),
                Message = new OutgoingMsg { Text = text },
            }, CancellationToken.None);

        var responses = await Task.WhenAll(
            SendAsync(firstHandler, "parallel first"),
            SendAsync(secondHandler, "parallel second"));

        responses.Select(response => response.ChatId).Distinct().Should().ContainSingle();
        await using var verification = new MessagesContext(options);
        var outboxRows = await verification.MessageOutbox.OrderBy(row => row.Id).ToListAsync();
        outboxRows.Should().HaveCount(2);
        var events = outboxRows.Select(row => JsonSerializer.Deserialize<NewMessageEvent>(row.Payload)!).ToList();
        events.Select(message => message.ChatId).Distinct().Should().ContainSingle();
        events.Count(message => message.IsFirstMessageInChat).Should().Be(1);
        events.Single(message => message.IsFirstMessageInChat).InitiatorUuid.Should().Be(senderUuid);
        events.Single(message => message.IsFirstMessageInChat).InviteeUuid.Should().Be(remoteUuid);
        (await verification.Chats.CountAsync(chat => chat.IsFederated)).Should().Be(1);
        (await verification.Messages.CountAsync()).Should().Be(2);

        await helper.DbContext.DisposeAsync();
    }

    [Fact]
    public async Task FailedFederatedFirstMessage_DoesNotLeaveChatWithoutFirstMessageOutbox()
    {
        var connectionString = new SqliteConnectionStringBuilder
        {
            DataSource = $"send-message-federated-rollback-{Guid.NewGuid():N}",
            Mode = SqliteOpenMode.Memory,
            Cache = SqliteCacheMode.Shared,
            DefaultTimeout = 30,
        }.ToString();
        await using var anchor = new SqliteConnection(connectionString);
        await anchor.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connectionString).Options;
        await using var context = new MessagesContext(options);
        await context.Database.EnsureCreatedAsync();

        const long senderId = 1;
        var senderUuid = Guid.NewGuid();
        var remoteUuid = Guid.NewGuid();
        var fileId = Guid.NewGuid();
        var usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        usersClient
            .Setup(client => client.GetByIdAsync(
                It.Is<GetByIdRequest>(request => request.UserId == senderId), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetByIdResponse
            {
                User = new User { Id = senderId, Username = "alice", Uuid = senderUuid.ToString() },
            }));
        usersClient
            .Setup(client => client.GetUsersByUuidAsync(
                It.IsAny<GetUsersByUuidRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetUsersByUuidResponse
            {
                Users = { new UserProfileByUuid
                {
                    Uuid = remoteUuid.ToString(),
                    Found = true,
                    IsRemote = true,
                    ServerName = "remote.test",
                } },
            }));

        var filesClient = new Mock<FilesServerApi.FilesServerApiClient>();
        filesClient
            .Setup(client => client.GetFilesDataAsync(
                It.IsAny<GetFilesDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelper.CreateAsyncCall(new GetFilesDataResponse
            {
                FilesInfos = { new UploadFileInfo { Id = fileId.ToString(), Type = (UploadFileType)999 } },
            }));

        var helper = new TestHelper();
        var handler = CreateHandler(context, usersClient.Object, filesClient.Object, helper);
        var act = () => handler.Handle(new SendMessageCommand
        {
            UserUuid = remoteUuid,
            Message = new OutgoingMsg { Text = "first", FileIds = [fileId] },
        }, CancellationToken.None);

        await act.Should().ThrowAsync<BarkFluff.Shared.Exceptions.Messages.FileNotSupportedException>();

        context.ChangeTracker.Clear();
        (await context.Chats.CountAsync(chat => chat.IsFederated)).Should().Be(0);
        (await context.Messages.CountAsync()).Should().Be(0);
        (await context.MessageOutbox.CountAsync()).Should().Be(0);
        await helper.DbContext.DisposeAsync();
    }

    [Fact]
    public async Task ConcurrentSameOperationWithDifferentChatsReturnsConflictForLoser()
    {
        var connectionString = new SqliteConnectionStringBuilder
        {
            DataSource = $"send-message-race-{Guid.NewGuid():N}",
            Mode = SqliteOpenMode.Memory,
            Cache = SqliteCacheMode.Shared,
            DefaultTimeout = 30,
        }.ToString();
        await using var anchor = new SqliteConnection(connectionString);
        await anchor.OpenAsync();
        var options = new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connectionString).Options;

        Guid originalChatId;
        Guid otherChatId;
        await using (var setup = new MessagesContext(options))
        {
            await setup.Database.EnsureCreatedAsync();
            originalChatId = await SeedChatAsync(setup, 2);
            otherChatId = await SeedChatAsync(setup, 3);
        }

        var bothPastInitialLookup = new TaskCompletionSource<GetAccountRestrictionResponse>(
            TaskCreationOptions.RunContinuationsAsynchronously);
        var statusCalls = 0;
        var usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        usersClient
            .Setup(client => client.GetAccountRestrictionAsync(
                It.IsAny<GetAccountRestrictionRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(() =>
            {
                if (Interlocked.Increment(ref statusCalls) == 2)
                {
                    bothPastInitialLookup.TrySetResult(new GetAccountRestrictionResponse
                    {
                        Restriction = new AccountRestrictionInfo { Status = AccountStatus.Active },
                    });
                }

                return new AsyncUnaryCall<GetAccountRestrictionResponse>(
                    bothPastInitialLookup.Task,
                    Task.FromResult(new Metadata()),
                    () => Status.DefaultSuccess,
                    () => new Metadata(),
                    () => { });
            });

        var operationId = Guid.NewGuid();
        var helper = new TestHelper();
        await using var firstContext = new MessagesContext(options);
        await using var secondContext = new MessagesContext(options);
        var firstHandler = CreateHandler(firstContext, usersClient.Object, helper);
        var secondHandler = CreateHandler(secondContext, usersClient.Object, helper);
        var first = CaptureAsync(firstHandler, originalChatId, operationId, "first target");
        var second = CaptureAsync(secondHandler, otherChatId, operationId, "other target");

        var outcomes = await Task.WhenAll(first, second);

        outcomes.Count(outcome => outcome.Response is not null).Should().Be(1);
        outcomes.Count(outcome => outcome.Error?.StatusCode == StatusCode.AlreadyExists).Should().Be(1);
        await using var verification = new MessagesContext(options);
        (await verification.Messages.CountAsync()).Should().Be(1);
        (await verification.MessageOutbox.CountAsync()).Should().Be(1);
    }

    private static SendMessageCommandHandler CreateHandler(
        MessagesContext context,
        UsersServerApi.UsersServerApiClient usersClient,
        FilesServerApi.FilesServerApiClient filesClient,
        TestHelper helper)
    {
        var chatsStorage = new ChatsStorage(context);
        var messagesStorage = new MessagesStorage(context, chatsStorage);
        var publishEndpoint = new Mock<IPublishEndpoint>();
        var cache = new Mock<Microsoft.Extensions.Caching.Distributed.IDistributedCache>();
        return new SendMessageCommandHandler(
            chatsStorage,
            usersClient,
            helper.CreateUserContext(1),
            filesClient,
            new ChatCache(cache.Object, TestHelper.CreateLogger<ChatCache>()),
            messagesStorage,
            new MessageQueueSender(publishEndpoint.Object),
            TestHelper.CreateConfiguration(),
            new MetricsCollector(),
            new ReplyPreviewResolver(messagesStorage, usersClient),
            new UserAccountStatusCache(),
            TestHelper.CreateLogger<SendMessageCommandHandler>());
    }

    private static SendMessageCommandHandler CreateHandler(
        MessagesContext context,
        UsersServerApi.UsersServerApiClient usersClient,
        TestHelper helper) => CreateHandler(
        context,
        usersClient,
        new Mock<FilesServerApi.FilesServerApiClient>().Object,
        helper);

    private static async Task<Guid> SeedChatAsync(MessagesContext context, long peerId)
    {
        var chat = new BarkFluff.Messages.Domain.Chat
        {
            Type = ChatType.Regular,
            Members =
            [
                new BarkFluff.Messages.Domain.ChatMember { UserId = 1, JoinedAt = DateTime.UtcNow },
                new BarkFluff.Messages.Domain.ChatMember { UserId = peerId, JoinedAt = DateTime.UtcNow },
            ],
        };
        context.Chats.Add(chat);
        await context.SaveChangesAsync();
        return chat.Id;
    }

    private static async Task<(SendMessageResponse? Response, RpcException? Error)> CaptureAsync(
        SendMessageCommandHandler handler,
        Guid chatId,
        Guid operationId,
        string text)
    {
        try
        {
            var response = await handler.Handle(new SendMessageCommand
            {
                ChatId = chatId,
                ClientOperationId = operationId,
                Message = new OutgoingMsg { Text = text },
            }, CancellationToken.None);
            return (response, null);
        }
        catch (RpcException error)
        {
            return (null, error);
        }
    }
}
