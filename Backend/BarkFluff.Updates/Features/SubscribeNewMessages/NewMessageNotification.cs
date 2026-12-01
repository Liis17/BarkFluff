namespace BarkFluff.Updates.Features.SubscribeNewMessages;

using BarkFluff.Proto.Shared;

using MediatR;

public record NewMessageNotification(
    Message Message,
    List<long> Members,
    Guid ChatId,
    int PushDeliveryVersion = 0,
    DateTimeOffset? LocalOriginAt = null) : INotification;
