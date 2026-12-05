using System.Runtime.CompilerServices;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Messages;
using MediatR;
using Grpc.Core;

namespace BarkFluff.Messages.Features.MessageHistory;

public record SyncMessageHistoryQuery(SyncMessageHistoryRequest Request) : IStreamRequest<MessageHistoryFrame>;
public record ValidateMessageChunkQuery(ValidateMessageChunkRequest Request) : IRequest<List<MessageHistoryFrame>>;
public record GetMessageReadStatesQuery(GetMessageReadStatesRequest Request) : IRequest<GetMessageReadStatesResponse>;

public class SyncMessageHistoryQueryHandler(MessageHistoryStorage storage, UserContext userContext, TokenRevocationCache? revocationCache = null) : IStreamRequestHandler<SyncMessageHistoryQuery, MessageHistoryFrame>
{
    public async IAsyncEnumerable<MessageHistoryFrame> Handle(SyncMessageHistoryQuery query, [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        var request = query.Request;
        MessageHistoryStorage.Validate(request);
        var observed = new Dictionary<(Guid, BarkFluff.Proto.Shared.ChatType), MessageHistoryFrame>();
        foreach (var cursor in request.Chats)
        {
            EnsureActive();
            var page = await storage.ReadPageAsync(userContext.UserId, cursor, request.MaxChunksPerChat == 0 ? 2 : request.MaxChunksPerChat, cancellationToken);
            observed[(Guid.Parse(cursor.ChatId), cursor.ChatType)] = page[^1];
            foreach (var frame in page) { EnsureActive(); cancellationToken.ThrowIfCancellationRequested(); yield return frame; }
        }
        yield return new MessageHistoryFrame { AllComplete = true };
        if (!request.Follow) yield break;
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(1));
        var ticks = 0;
        while (await timer.WaitForNextTickAsync(cancellationToken))
        {
            EnsureActive();
            foreach (var current in await storage.GetRevisionsAsync(userContext.UserId, request.Chats, cancellationToken))
            {
                var key = (Guid.Parse(current.ChatId), current.ChatType);
                var previous = observed[key];
                if (current.ScopeId == previous.ScopeId && current.Revision == previous.Revision &&
                    (current.Result == MessageHistoryResult.Unavailable) == (previous.Result == MessageHistoryResult.Unavailable)) continue;
                observed[key] = current;
                var notification = current.Clone();
                notification.Invalidated = true;
                notification.Complete = false;
                yield return notification;
            }
            if (++ticks % 15 == 0) yield return new MessageHistoryFrame { Heartbeat = true };
        }

        void EnsureActive()
        {
            if (userContext.DeviceId is { } device && revocationCache?.IsRevoked(userContext.UserId, device) == true)
                throw new RpcException(new Status(StatusCode.Unauthenticated, "Session revoked"));
        }
    }
}

public class ValidateMessageChunkQueryHandler(MessageHistoryStorage storage, UserContext userContext) : IRequestHandler<ValidateMessageChunkQuery, List<MessageHistoryFrame>>
{
    public Task<List<MessageHistoryFrame>> Handle(ValidateMessageChunkQuery query, CancellationToken cancellationToken) =>
        storage.ValidateChunkAsync(userContext.UserId, query.Request, cancellationToken);
}

public class GetMessageReadStatesQueryHandler(MessageHistoryStorage storage, UserContext userContext) : IRequestHandler<GetMessageReadStatesQuery, GetMessageReadStatesResponse>
{
    public Task<GetMessageReadStatesResponse> Handle(GetMessageReadStatesQuery query, CancellationToken cancellationToken) =>
        storage.GetReadStatesAsync(userContext.UserId, query.Request, cancellationToken);
}
