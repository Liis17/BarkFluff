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
            new Mock<FilesServerApi.FilesServerApiClient>().Object,
            new ChatCache(cache.Object, TestHelper.CreateLogger<ChatCache>()),
            messagesStorage,
            new MessageQueueSender(publishEndpoint.Object),
            TestHelper.CreateConfiguration(),
            new MetricsCollector(),
            new ReplyPreviewResolver(messagesStorage, usersClient),
            new UserAccountStatusCache(),
            TestHelper.CreateLogger<SendMessageCommandHandler>());
    }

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
