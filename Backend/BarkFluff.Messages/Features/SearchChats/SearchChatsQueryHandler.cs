using System.Text;
using System.Text.Json;

using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;

using Grpc.Core;

using MediatR;

namespace BarkFluff.Messages.Features.SearchChats;

public sealed class SearchChatsQueryHandler(
    UserContext userContext,
    ChatsStorage chatsStorage,
    ChatDraftsStorage draftsStorage,
    UsersServerApi.UsersServerApiClient usersClient,
    FilesServerApi.FilesServerApiClient filesClient,
    ChatListStateService chatListState)
    : IRequestHandler<SearchChatsQuery, SearchChatsResponse>
{
    private const int MaxPageSize = 50;
    private const int PeerBatchSize = 200;

    public async Task<SearchChatsResponse> Handle(SearchChatsQuery request, CancellationToken cancellationToken)
    {
        var query = request.Query.Trim();
        if (query.Length > 200)
            throw new RpcException(new Status(StatusCode.InvalidArgument, "chat_search_query_too_long"));

        if (query.Length == 0)
            return new SearchChatsResponse();

        var pageSize = request.PageSize <= 0 ? 20 : Math.Min(request.PageSize, MaxPageSize);
        var cursor = DecodeCursor(request.Cursor, userContext.UserId, query, request.IncludeSavedMessages);

        var peerIdentities = await chatsStorage.GetVisibleChatPeerIdentities(userContext.UserId, cancellationToken);
        var localPeerIds = peerIdentities.Where(peer => peer.LocalUserId.HasValue)
            .Select(peer => peer.LocalUserId!.Value).Distinct().ToArray();
        var peerUuids = peerIdentities.Where(peer => peer.PeerUuid.HasValue)
            .Select(peer => peer.PeerUuid!.Value).Distinct().ToArray();

        var matchedLocalIds = new HashSet<long>();
        var matchedPeerUuids = new HashSet<Guid>();
        var localOffset = 0;
        var remoteOffset = 0;
        while (localOffset < localPeerIds.Length || remoteOffset < peerUuids.Length)
        {
            var batch = new MatchChatPeersRequest { Query = query };
            while (batch.LocalUserIds.Count + batch.PeerUuids.Count < PeerBatchSize
                && localOffset < localPeerIds.Length)
                batch.LocalUserIds.Add(localPeerIds[localOffset++]);
            while (batch.LocalUserIds.Count + batch.PeerUuids.Count < PeerBatchSize
                && remoteOffset < peerUuids.Length)
                batch.PeerUuids.Add(peerUuids[remoteOffset++].ToString());

            MatchChatPeersResponse matches;
            try
            {
                matches = await usersClient.MatchChatPeersAsync(batch, cancellationToken: cancellationToken);
            }
            catch (RpcException ex) when (ex.StatusCode == StatusCode.Unimplemented)
            {
                throw new RpcException(new Status(
                    StatusCode.FailedPrecondition,
                    "users_match_chat_peers_required"));
            }

            matchedLocalIds.UnionWith(matches.LocalUserIds);
            foreach (var rawUuid in matches.PeerUuids)
                if (Guid.TryParse(rawUuid, out var uuid)) matchedPeerUuids.Add(uuid);
        }

        var ids = await chatsStorage.SearchVisibleUserChatIds(
            userContext.UserId,
            query,
            matchedLocalIds,
            matchedPeerUuids,
            request.IncludeSavedMessages,
            cursor?.LastChatId,
            pageSize + 1,
            cancellationToken);
        var hasMore = ids.Count > pageSize;
        if (hasMore)
            ids.RemoveAt(ids.Count - 1);

        var chats = await chatsStorage.GetVisibleUserChatsByIds(userContext.UserId, ids, cancellationToken);
        var responseChats = await ChatResponseEnricher.ToGrpcAsync(
            chats, userContext.UserId, draftsStorage, usersClient, filesClient, chatListState, cancellationToken);
        var response = new SearchChatsResponse { Chats = { responseChats } };
        if (hasMore && ids.Count > 0)
            response.NextCursor = EncodeCursor(userContext.UserId, query, request.IncludeSavedMessages, ids[^1]);
        return response;
    }

    private static string EncodeCursor(long userId, string query, bool includeSavedMessages, Guid lastChatId)
    {
        var cursor = new SearchChatCursor(1, userId, query.ToUpperInvariant(), includeSavedMessages, lastChatId);
        var encoded = Convert.ToBase64String(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(cursor)));
        return encoded.TrimEnd('=').Replace('+', '-').Replace('/', '_');
    }

    private static SearchChatCursor? DecodeCursor(string raw, long userId, string query, bool includeSavedMessages)
    {
        if (string.IsNullOrWhiteSpace(raw))
            return null;

        try
        {
            var base64 = raw.Replace('-', '+').Replace('_', '/');
            base64 = base64.PadRight(base64.Length + ((4 - base64.Length % 4) % 4), '=');
            var cursor = JsonSerializer.Deserialize<SearchChatCursor>(Convert.FromBase64String(base64));
            if (cursor is null || cursor.Version != 1 || cursor.UserId != userId
                || cursor.Query != query.ToUpperInvariant()
                || cursor.IncludeSavedMessages != includeSavedMessages)
                throw new FormatException();
            return cursor;
        }
        catch (Exception ex) when (ex is FormatException or JsonException)
        {
            throw new RpcException(new Status(StatusCode.InvalidArgument, "invalid_chat_search_cursor"));
        }
    }

    private sealed record SearchChatCursor(
        int Version,
        long UserId,
        string Query,
        bool IncludeSavedMessages,
        Guid LastChatId);
}
