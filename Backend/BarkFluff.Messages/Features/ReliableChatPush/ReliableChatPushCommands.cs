using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Persistence.Services.Dtos;
using BarkFluff.Proto.Messages;

using MediatR;

namespace BarkFluff.Messages.Features.ReliableChatPush;

public sealed record EnqueueReliableChatPushCommand(
    Guid EventId,
    Guid ChatId,
    long MessageId,
    byte[] MessagePayload,
    int AttachmentCount,
    DateTimeOffset LocalOriginAt,
    IReadOnlyCollection<long> AudienceUserIds) : IRequest<Unit>;

public sealed record ClaimReliableChatPushQuery(int MaxRecipients) : IRequest<ClaimReliableChatPushResponse>;

public sealed record ValidateReliableChatPushRecipientsQuery(
    Guid EventId,
    Guid ChatId,
    long MessageId,
    IReadOnlyCollection<ReliableChatPushLeaseData> Leases) : IRequest<ValidateReliableChatPushRecipientsResponse>;

public sealed record RecordReliableChatPushDevicesCommand(
    Guid EventId,
    IReadOnlyCollection<ReliableChatPushDeviceAttemptResult> Results) : IRequest<Unit>;

public sealed record CompleteReliableChatPushCommand(
    Guid EventId,
    IReadOnlyCollection<ReliableChatPushRecipientCompletionResult> Results) : IRequest<Unit>;

public sealed class ReliableChatPushCommandsHandler(MessagesStorage messagesStorage)
    : IRequestHandler<EnqueueReliableChatPushCommand, Unit>,
        IRequestHandler<ClaimReliableChatPushQuery, ClaimReliableChatPushResponse>,
        IRequestHandler<ValidateReliableChatPushRecipientsQuery, ValidateReliableChatPushRecipientsResponse>,
        IRequestHandler<RecordReliableChatPushDevicesCommand, Unit>,
        IRequestHandler<CompleteReliableChatPushCommand, Unit>
{
    public async Task<Unit> Handle(EnqueueReliableChatPushCommand request, CancellationToken cancellationToken)
    {
        await messagesStorage.EnqueueReliableChatPushAsync(
            request.EventId,
            request.ChatId,
            request.MessageId,
            request.MessagePayload,
            request.LocalOriginAt,
            request.AudienceUserIds,
            request.AttachmentCount,
            cancellationToken);
        return Unit.Value;
    }

    public async Task<ClaimReliableChatPushResponse> Handle(ClaimReliableChatPushQuery request, CancellationToken cancellationToken)
    {
        var claims = await messagesStorage.ClaimReliableChatPushAsync(request.MaxRecipients, cancellationToken);
        return ReliableChatPushClaimMapper.ToResponse(claims);
    }

    public async Task<ValidateReliableChatPushRecipientsResponse> Handle(
        ValidateReliableChatPushRecipientsQuery request,
        CancellationToken cancellationToken)
    {
        var permits = await messagesStorage.ValidateReliableChatPushRecipientsAsync(
            request.EventId,
            request.ChatId,
            request.MessageId,
            request.Leases,
            cancellationToken);
        var response = new ValidateReliableChatPushRecipientsResponse();
        foreach (var permit in permits)
        {
            if (permit.Eligible)
                response.EligibleUserIds.Add(permit.UserId);
            response.Permits.Add(new ReliableChatPushPermit
            {
                UserId = permit.UserId,
                LeaseToken = permit.LeaseToken.ToString("D"),
                Eligible = permit.Eligible,
                LeaseUntil = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(
                    DateTime.SpecifyKind(permit.LeaseUntilUtc, DateTimeKind.Utc)),
                DeliveryDeadline = Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(
                    DateTime.SpecifyKind(permit.DeliveryDeadlineUtc, DateTimeKind.Utc)),
            });
        }
        return response;
    }

    public async Task<Unit> Handle(RecordReliableChatPushDevicesCommand request, CancellationToken cancellationToken)
    {
        await messagesStorage.RecordReliableChatPushDevicesAsync(request.EventId, request.Results, cancellationToken);
        return Unit.Value;
    }

    public async Task<Unit> Handle(CompleteReliableChatPushCommand request, CancellationToken cancellationToken)
    {
        await messagesStorage.CompleteReliableChatPushAsync(request.EventId, request.Results, cancellationToken);
        return Unit.Value;
    }
}
