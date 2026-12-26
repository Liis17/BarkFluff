using System.Globalization;
using System.Text;

using BarkFluff.Proto.Shared;
using BarkFluff.Shared.Queue.Messages;

namespace Barkfluff.CloudMessaging.Services;

public sealed record ChatPushContent(
    string Text, int AttachmentType = 0, string ImagePreviewUrl = "", int AttachmentCount = 0,
    long HistoryRevision = 0, DateTime? EditedAt = null, DateTime? SentAt = null,
    string? FileId = null, string? PreviewFileId = null, string? OriginServer = null, long AttachmentSize = 0)
{
    // FCM counts UTF-8 keys and values. Reserve the largest address Users can issue
    // (Int64 recipient and up to 128 UTF-16 code units), so this is computed once per batch.
    private static readonly int ContentBudget = 4096 - ("recipient_user_id".Length + 20 + "registration_id".Length + 128 * 3);
    private static readonly string[] OptionalFields = ["image_url", "chat_avatar_url", "avatar_url", "chat_title", "sender_name"];

    public static ChatPushContent From(PushNotificationEvent push) =>
        new(push.MessageText ?? "", push.ContentType, push.ImagePreviewUrl ?? "", push.AttachmentCount,
            push.HistoryRevision, push.EditedAt, push.SentAt, push.FileId, push.PreviewFileId,
            push.OriginServer, push.AttachmentSize);

    public static ChatPushContent From(Message message, int attachmentCount)
    {
        var attachment = message.Content?.Attachments.FirstOrDefault();
        return new(message.Content?.Text ?? "", (int)(attachment?.Type ?? MessageAttachmentType.Unknown),
            attachment?.Type == MessageAttachmentType.Image ? attachment.PreviewUrl : "", attachmentCount,
            message.HistoryRevision, message.EditedAt?.ToDateTime(), message.SentAt?.ToDateTime(),
            attachment?.FileId, attachment?.PreviewFileId, attachment?.OriginServer, attachment?.AttachmentSize ?? 0);
    }

    internal void WriteTo(Dictionary<string, string> data)
    {
        data["content_type"] = AttachmentType.ToString(CultureInfo.InvariantCulture);
        data["image_url"] = ImagePreviewUrl;
        data["message_text"] = Text.Length <= 100 ? Text : Text[..(char.IsHighSurrogate(Text[99]) ? 99 : 100)] + "...";
        data["attachment_count"] = AttachmentCount.ToString(CultureInfo.InvariantCulture);
        data["history_revision"] = HistoryRevision.ToString(CultureInfo.InvariantCulture);
        if (SentAt.HasValue)
            data["sent_at"] = UnixMillis(SentAt.Value);
        if (EditedAt.HasValue)
            data["edited_at"] = UnixMillis(EditedAt.Value);
        if (FileId is { Length: > 0 and <= 256 } && OriginServer is not { Length: > 255 })
            data["file_id"] = FileId;
        if (PreviewFileId is { Length: > 0 and <= 256 } && OriginServer is not { Length: > 255 })
            data["preview_file_id"] = PreviewFileId;
        if (OriginServer is { Length: > 0 and <= 255 })
            data["origin_server"] = OriginServer;
        if (AttachmentCount > 0)
            data["attachment_size"] = AttachmentSize.ToString(CultureInfo.InvariantCulture);

        var bytes = data.Sum(pair => Encoding.UTF8.GetByteCount(pair.Key) + Encoding.UTF8.GetByteCount(pair.Value));
        foreach (var key in OptionalFields)
        {
            if (bytes <= ContentBudget)
                break;
            if (data.Remove(key, out var value))
                bytes -= Encoding.UTF8.GetByteCount(key) + Encoding.UTF8.GetByteCount(value);
        }
    }

    internal static string UnixMillis(DateTime utc) =>
        new DateTimeOffset(DateTime.SpecifyKind(utc, DateTimeKind.Utc)).ToUnixTimeMilliseconds()
            .ToString(CultureInfo.InvariantCulture);
}
