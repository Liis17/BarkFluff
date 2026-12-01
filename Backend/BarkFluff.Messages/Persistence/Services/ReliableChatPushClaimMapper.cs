using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Proto.Messages;

using Google.Protobuf.WellKnownTypes;

namespace BarkFluff.Messages.Persistence.Services;

public static class ReliableChatPushClaimMapper
{
    public static ClaimReliableChatPushResponse ToResponse(IEnumerable<ReliableChatPushClaimedJob> claims)
    {
        var response = new ClaimReliableChatPushResponse();
        response.Jobs.AddRange(claims.Select(ToProto));
        return response;
    }

    private static ReliableChatPushJob ToProto(ReliableChatPushClaimedJob claim)
    {
        var message = BarkFluff.Proto.Shared.Message.Parser.ParseFrom(claim.MessagePayload);
        return new ReliableChatPushJob
        {
            EventId = claim.EventId.ToString("D"),
            ChatId = claim.ChatId.ToString("D"),
            MessageId = claim.MessageId,
            LocalOriginAt = ToTimestamp(claim.LocalOriginAtUtc),
            DeliveryDeadline = ToTimestamp(claim.DeliveryDeadlineUtc),
            Message = message,
            AttachmentCount = claim.AttachmentCount,
            Recipients =
            {
                claim.Recipients.Select(recipient => new ReliableChatPushRecipient
                {
                    UserId = recipient.UserId,
                    LeaseToken = recipient.LeaseToken.ToString("D"),
                    LeaseUntil = ToTimestamp(recipient.LeaseUntilUtc),
                    DeviceStates =
                    {
                        recipient.DeviceStates.Select(device => new ReliableChatPushDeviceState
                        {
                            DeviceId = device.DeviceId.ToString("D"),
                            TokenFingerprint = device.TokenFingerprint,
                            Status = device.Status,
                            Attempts = device.Attempts,
                            NextAttemptAt = device.NextAttemptAtUtc is { } nextAttemptAt
                                ? ToTimestamp(nextAttemptAt)
                                : null,
                        })
                    }
                })
            }
        };
    }

    private static Timestamp ToTimestamp(DateTime value) => Timestamp.FromDateTime(
        DateTime.SpecifyKind(value, DateTimeKind.Utc));
}
