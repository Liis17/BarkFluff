using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;

using Google.Protobuf;
using Google.Protobuf.WellKnownTypes;

namespace BarkFluff.Messages.Mapping;

public static class ChatMapping
{
    public static Chat ToGrpc(this Domain.Chat chat)
    {
        return ToGrpc(chat, null);
    }

    public static Chat ToGrpc(this Domain.Chat chat, Dictionary<string, UploadFileInfo>? filesInfoMap)
    {
        var grpc = new Chat
        {
            Id = chat.Id.ToString(),
            CountUnread = chat.CountUnread,
            IsGroupChat = chat.IsGroupChat,
            LastMessage = chat.LastMessage?.ToGrpc(filesInfoMap ?? new Dictionary<string, UploadFileInfo>()),
            Picture = chat.Picture ?? string.Empty,
            Title = chat.Title ?? string.Empty,
            Members = { chat.Members?.Select(x => x.ToGrpc()) },
            FirstUnreadMessageId = chat.FirstUnreadMessageId ?? 0,
            ChatType = (BarkFluff.Proto.Shared.ChatType)chat.Type,
            KdfSalt = chat.KdfSalt is { Length: > 0 } salt ? ByteString.CopyFrom(salt) : ByteString.Empty,
            PassphraseVerifier = chat.PassphraseVerifier is { Length: > 0 } v ? ByteString.CopyFrom(v) : ByteString.Empty,
            LastActivityAt = chat.LastActivityAt == default
                ? Timestamp.FromDateTime(DateTime.SpecifyKind(chat.CreatedAt, DateTimeKind.Utc))
                : Timestamp.FromDateTime(DateTime.SpecifyKind(chat.LastActivityAt, DateTimeKind.Utc)),
            PrivateInviteState = (BarkFluff.Proto.Shared.PrivateChatInviteState)chat.PrivateInviteState,
            PrivateInviterUserId = chat.PrivateInviterUserId ?? 0,
            HasDraft = chat.HasDraft,
            Archived = chat.Archived,
            Pinned = chat.MemberPinnedAt is not null,
            MarkedUnread = chat.MemberMarkedUnread,
            IsFederated = chat.IsFederated,
            FederatedStatus = !chat.IsFederated
                ? (FederatedChatStatus)0
                : chat.FederatedStatus switch
                {
                    Domain.FederatedStatus.Active => (FederatedChatStatus)1,
                    Domain.FederatedStatus.Rejected => (FederatedChatStatus)2,
                    _ => (FederatedChatStatus)0,
                },
        };

        // PinnedAt у protobuf-сообщения не задаётся null: поле заполняется только для закреплённого чата.
        if (chat.MemberPinnedAt is { } pinnedAt)
            grpc.PinnedAt = Timestamp.FromDateTime(DateTime.SpecifyKind(pinnedAt, DateTimeKind.Utc));

        return grpc;
    }
}
