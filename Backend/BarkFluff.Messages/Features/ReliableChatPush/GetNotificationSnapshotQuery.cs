using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Persistence;
using BarkFluff.Proto.Messages;
using Google.Protobuf.WellKnownTypes;
using MediatR;
using Microsoft.EntityFrameworkCore;
using Wire = BarkFluff.Proto.Shared;

namespace BarkFluff.Messages.Features.ReliableChatPush;

public sealed record GetNotificationSnapshotQuery(Guid ChatId, long MessageId, long[] UserIds)
    : IRequest<GetNotificationSnapshotResponse>;

public sealed class GetNotificationSnapshotHandler(MessagesContext db)
    : IRequestHandler<GetNotificationSnapshotQuery, GetNotificationSnapshotResponse>
{
    public async Task<GetNotificationSnapshotResponse> Handle(
        GetNotificationSnapshotQuery request, CancellationToken cancellationToken)
    {
        var response = new GetNotificationSnapshotResponse();
        var ids = request.UserIds;
        // Одна выборка без содержимого пересылок и без раскрытия ReadBy в RPC.
        var row = await db.Messages.AsNoTracking()
            .Where(m => m.Id == request.MessageId && m.ChatId == request.ChatId && !m.IsDeleted)
            .Select(m => new
            {
                m.Id, m.SenderId, m.SentAt, m.EditedAt, m.HistoryRevision, m.IsEdited, m.Type, m.ReadBy,
                Text = m.Content!.Text,
                Count = m.Content.Attachments!.Count,
                Attachment = m.Content.Attachments.OrderByDescending(a => a.Type == MessageAttachmentType.Image)
                    .ThenBy(a => a.Id)
                    .Select(a => new { a.Type, a.FileId, a.PreviewFileId, a.FileSize, a.OriginServer, a.PreviewUrl })
                    .FirstOrDefault(),
                Members = db.ChatMembers.Where(c => c.ChatId == m.ChatId && c.UserId.HasValue && ids.Contains(c.UserId.Value))
                    .Select(c => new { UserId = c.UserId!.Value, c.HiddenAt }).ToList()
            })
            .SingleOrDefaultAsync(cancellationToken);
        if (row is null) return response;

        var members = row.Members.ToLookup(m => m.UserId, m => m.HiddenAt);
        foreach (var userId in ids.Except(row.ReadBy))
        {
            if (userId == row.SenderId) continue;
            // Системные события адресованы также исключённому участнику (KickUser).
            if (!members.Contains(userId) && row.Type != MessageContentType.System) continue;
            if (members[userId].Any(hiddenAt => hiddenAt >= row.SentAt)) continue;
            response.EligibleUserIds.Add(userId);
        }
        if (response.EligibleUserIds.Count == 0) return response;

        var text = row.Text ?? string.Empty;
        if (text.Length > 256) text = text[..(char.IsHighSurrogate(text[255]) ? 255 : 256)];
        response.Message = new Wire.Message
        {
            Id = row.Id,
            SenderId = row.SenderId ?? 0,
            SentAt = Timestamp.FromDateTime(DateTime.SpecifyKind(row.SentAt, DateTimeKind.Utc)),
            EditedAt = row.EditedAt is { } edited ? Timestamp.FromDateTime(DateTime.SpecifyKind(edited, DateTimeKind.Utc)) : null,
            HistoryRevision = row.HistoryRevision,
            IsEdited = row.IsEdited,
            Type = (Wire.MessageContentType)row.Type,
            Content = new Wire.MessageContent { Text = text }
        };
        response.AttachmentCount = row.Count;
        if (row.Attachment is { } attachment)
        {
            // Невалидный origin нельзя превращать в ссылку на локальный файл.
            var validOrigin = attachment.OriginServer is not { Length: > 255 };
            response.Message.Content.Attachments.Add(new Wire.MessageAttachment
            {
                Type = (Wire.MessageAttachmentType)attachment.Type,
                FileId = validOrigin && attachment.FileId is { Length: <= 256 } id ? id : "",
                PreviewFileId = validOrigin && attachment.PreviewFileId is { Length: <= 256 } preview ? preview : "",
                PreviewUrl = validOrigin && attachment.PreviewUrl is { Length: <= 2048 } url ? url : "",
                OriginServer = attachment.OriginServer is { Length: <= 255 } server ? server : "",
                AttachmentSize = attachment.FileSize
            });
        }
        return response;
    }
}
