using System.Globalization;

using Barkfluff.CloudMessaging.Services;
using BarkFluff.Proto.Shared;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;
using MassTransit;

namespace Barkfluff.CloudMessaging.Consumers;

public sealed class NotificationUpdateConsumer(
    UsersServerApi.UsersServerApiClient users,
    NotificationSnapshots snapshots,
    FirebaseService firebase) :
    IConsumer<MessageEditedEvent>, IConsumer<MessageDeletedEvent>, IConsumer<ChatHiddenEvent>
{
    public Task Consume(ConsumeContext<MessageEditedEvent> context)
    {
        var edit = context.Message;
        var message = Message.Parser.ParseFrom(edit.Message);
        return SendAsync(edit.ChatId, edit.ChatMembers.Where(id => id != message.SenderId),
            new Dictionary<string, string>
            {
                ["type"] = "message_edited",
                ["message_id"] = message.Id.ToString(CultureInfo.InvariantCulture)
            }, context.CancellationToken, edit.EventId, message.Id);
    }

    public Task Consume(ConsumeContext<MessageDeletedEvent> context)
    {
        var deletion = context.Message;
        return SendAsync(deletion.ChatId, deletion.ChatMembers, new Dictionary<string, string>
        {
            ["type"] = "message_deleted",
            ["message_id"] = deletion.MessageId.ToString(CultureInfo.InvariantCulture),
            ["history_revision"] = deletion.HistoryRevision.ToString(CultureInfo.InvariantCulture)
        }, context.CancellationToken, deletion.EventId);
    }

    public Task Consume(ConsumeContext<ChatHiddenEvent> context)
    {
        var hidden = context.Message;
        if (hidden.HiddenAt is not { } boundary)
            return Task.CompletedTask; // An old, unbounded hide could cancel newer notifications on replay.

        return SendAsync(hidden.ChatId, hidden.ChatMembers, new Dictionary<string, string>
        {
            ["type"] = "chat_hidden",
            ["hidden_at"] = ChatPushContent.UnixMillis(boundary),
            ["content_wiped"] = hidden.ContentWiped ? "true" : "false"
        }, context.CancellationToken);
    }

    private async Task SendAsync(Guid chatId, IEnumerable<long> members, Dictionary<string, string> data,
        CancellationToken cancellationToken, Guid eventId = default, long? editedMessageId = null)
    {
        data["chat_id"] = chatId.ToString("D");
        if (eventId != Guid.Empty)
            data["event_id"] = eventId.ToString("D");

        foreach (var audience in members.Where(id => id > 0).Distinct().Chunk(500))
        {
            // Mute suppresses content, but must not prevent cleanup of existing notifications.
            var response = await users.GetDevicesWithFirebaseTokensAsync(
                new GetDevicesWithFirebaseTokensRequest
                {
                    ChatId = editedMessageId.HasValue ? data["chat_id"] : "",
                    UserIds = { audience }
                }, deadline: DateTime.UtcNow.AddSeconds(10), cancellationToken: cancellationToken);
            var targets = PushDevices.Unambiguous(response.Tokens)
                .Where(t => audience.Contains(t.UserId) && t.PushPlatform == PushPlatform.Android &&
                    !string.IsNullOrWhiteSpace(t.RegistrationId))
                .DistinctBy(t => t.FirebaseToken);
            foreach (var batch in targets.Chunk(500))
            {
                var payload = new Dictionary<string, string>(data);
                var devices = batch;
                if (editedMessageId.HasValue)
                {
                    var snapshot = await snapshots.GetAsync(data["chat_id"], editedMessageId.Value,
                        batch.Select(t => t.UserId), cancellationToken);
                    if (snapshot?.Message is not { } current)
                        continue;
                    devices = batch.Where(t => snapshot.EligibleUserIds.Contains(t.UserId)).ToArray();
                    payload["sender_id"] = current.SenderId.ToString(CultureInfo.InvariantCulture);
                    ChatPushContent.From(current, snapshot.AttachmentCount).WriteTo(payload);
                }
                if (devices.Length > 0)
                    await firebase.SendAndroidDataBatchAsync(devices, payload, cancellationToken);
            }
        }
    }
}
