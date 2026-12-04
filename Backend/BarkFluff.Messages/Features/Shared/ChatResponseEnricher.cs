using BarkFluff.Messages.Mapping;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;

using Grpc.Core;

using DomainChat = BarkFluff.Messages.Domain.Chat;
using ProtoChat = BarkFluff.Proto.Messages.Chat;

namespace BarkFluff.Messages.Features.Shared;

internal static class ChatResponseEnricher
{
    public static async Task<List<ProtoChat>> ToGrpcAsync(
        IReadOnlyCollection<DomainChat> chats,
        long userId,
        ChatDraftsStorage draftsStorage,
        UsersServerApi.UsersServerApiClient usersClient,
        FilesServerApi.FilesServerApiClient filesClient,
        CancellationToken cancellationToken)
    {
        if (chats.Count == 0)
            return [];

        var draftChatIds = await draftsStorage.GetDraftChatIdsAsync(
            userId,
            chats.Where(chat => chat.Type == BarkFluff.Messages.Domain.ChatType.Regular).Select(chat => chat.Id).ToList(),
            cancellationToken);
        var draftChatIdSet = draftChatIds.ToHashSet();
        foreach (var chat in chats)
            chat.HasDraft = draftChatIdSet.Contains(chat.Id);

        var localPeerIds = chats
            .Where(chat => !chat.IsGroupChat && !chat.IsFederated)
            .Select(chat => GetLocalPeerId(chat, userId))
            .Where(id => id.HasValue)
            .Select(id => id!.Value)
            .Distinct()
            .ToArray();
        var usersById = new Dictionary<long, User>();
        if (localPeerIds.Length > 0)
        {
            var response = await usersClient.ListByIdsAsync(
                new ListByIdsRequest { Ids = { localPeerIds } },
                cancellationToken: cancellationToken);
            usersById = response.Users.ToDictionary(user => user.Id);
        }

        var remotePeers = chats
            .Where(chat => chat.IsFederated && !chat.IsGroupChat)
            .Select(GetRemotePeer)
            .Where(peer => peer is not null)
            .Select(peer => peer!)
            .GroupBy(peer => peer.UserUuid)
            .Select(group => group.First())
            .ToArray();
        var remoteUsersByUuid = new Dictionary<Guid, UserProfileByUuid>();
        if (remotePeers.Length > 0)
        {
            try
            {
                var response = await usersClient.GetUsersByUuidAsync(
                    new GetUsersByUuidRequest { Uuids = { remotePeers.Select(peer => peer.UserUuid.ToString()) } },
                    cancellationToken: cancellationToken);
                remoteUsersByUuid = response.Users
                    .Where(user => user.Found && Guid.TryParse(user.Uuid, out _))
                    .ToDictionary(user => Guid.Parse(user.Uuid));
            }
            catch (RpcException ex) when (ex.StatusCode is
                StatusCode.Unavailable or StatusCode.DeadlineExceeded or StatusCode.ResourceExhausted)
            {
                // The UUID and server remain a safe, stable label when Users is temporarily unavailable.
            }
        }

        foreach (var chat in chats.Where(chat => !chat.IsGroupChat))
        {
            if (chat.IsFederated)
            {
                var peer = GetRemotePeer(chat);
                if (peer is null)
                    continue;

                remoteUsersByUuid.TryGetValue(peer.UserUuid, out var user);
                if (user is null || user.IsDeactivated)
                {
                    chat.Title = FormatRemoteIdentifier(peer.UserUuid, peer.ServerName);
                    chat.Picture = string.Empty;
                    continue;
                }

                chat.Title = GetDisplayName(user.FirstName, user.LastName, user.Username)
                    ?? FormatRemoteIdentifier(peer.UserUuid, peer.ServerName);
                chat.Picture = string.Empty;
                continue;
            }

            var peerId = GetLocalPeerId(chat, userId);
            if (!peerId.HasValue)
                continue;

            if (!usersById.TryGetValue(peerId.Value, out var localUser))
            {
                chat.Title = "Пользователь недоступен";
                chat.Picture = string.Empty;
                continue;
            }

            var isActive = localUser.AccountStatus == AccountStatus.Active;
            chat.Title = isActive
                ? GetDisplayName(localUser.FirstName, localUser.LastName, localUser.Username) ?? "Пользователь недоступен"
                : "Пользователь недоступен";
            chat.Picture = isActive ? localUser.ProfilePicture : string.Empty;
        }

        var fileIds = chats
            .Where(chat => chat.LastMessage?.Content?.Attachments is not null)
            .SelectMany(chat => chat.LastMessage!.Content!.Attachments!)
            .Where(attachment => attachment.OriginServer is null && !string.IsNullOrEmpty(attachment.FileId))
            .Select(attachment => attachment.FileId!)
            .Distinct()
            .ToArray();
        var filesInfoMap = new Dictionary<string, UploadFileInfo>();
        if (fileIds.Length > 0)
        {
            var response = await filesClient.GetFilesDataAsync(
                new GetFilesDataRequest { FileIds = { fileIds } },
                cancellationToken: cancellationToken);
            filesInfoMap = response.FilesInfos.ToDictionary(file => file.Id);
        }

        var grpcChats = chats.Select(chat => chat.ToGrpc(filesInfoMap)).ToList();
        foreach (var groupChat in grpcChats.Where(chat => chat.IsGroupChat))
            groupChat.Members.Clear();

        try
        {
            var mutedResponse = await usersClient.GetMutedChatIdsAsync(
                new GetMutedChatIdsRequest
                {
                    UserId = userId,
                    ChatIds = { grpcChats.Select(chat => chat.Id) },
                },
                cancellationToken: cancellationToken);
            var mutedChatIds = mutedResponse.MutedChatIds.ToHashSet();
            foreach (var chat in grpcChats)
                chat.Muted = mutedChatIds.Contains(chat.Id);
        }
        catch (RpcException ex) when (ex.StatusCode is
            StatusCode.Unavailable or StatusCode.DeadlineExceeded or StatusCode.ResourceExhausted)
        {
            // Chat list behavior is to show muted=false if Users is temporarily unavailable.
        }

        return grpcChats;
    }

    private static long? GetLocalPeerId(DomainChat chat, long userId)
    {
        return chat.Members?.FirstOrDefault(member => member.UserId.HasValue && member.UserId != userId)?.UserId;
    }

    private static RemotePeer? GetRemotePeer(DomainChat chat)
    {
        var member = chat.Members?.FirstOrDefault(member =>
            member.UserId is null && member.UserUuid.HasValue);
        return member?.UserUuid is { } uuid
            ? new RemotePeer(uuid, member.ServerName ?? string.Empty)
            : null;
    }

    private static string? GetDisplayName(string firstName, string lastName, string username)
    {
        var fullName = $"{firstName} {lastName}".Trim();
        if (fullName.Length > 0)
            return fullName;
        return string.IsNullOrWhiteSpace(username) ? null : $"@{username}";
    }

    private static string FormatRemoteIdentifier(Guid uuid, string serverName) =>
        string.IsNullOrWhiteSpace(serverName) ? uuid.ToString() : $"{uuid}@{serverName}";

    private sealed record RemotePeer(Guid UserUuid, string ServerName);
}
