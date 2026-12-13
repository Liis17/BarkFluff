using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;

using Google.Protobuf.WellKnownTypes;

using MediatR;

namespace BarkFluff.Messages.Features.SendSecretChatUserInvite;

public class SendSecretChatUserInviteCommandHandler : IRequestHandler<SendSecretChatUserInviteCommand, SendSecretChatUserInviteResponse>
{
    private const int MinEnvelopeLength = 32;
    private const int MaxEnvelopeLength = 16 * 1024;
    private const int MaxDevices = 20;

    private readonly SecretMessageBuffer _buffer;
    private readonly SecretMessageQueueSender _queueSender;
    private readonly UserContext _userContext;
    private readonly MetricsCollector _metrics;
    private readonly UsersServerApi.UsersServerApiClient _usersClient;
    private readonly UserAccountStatusCache _userAccountStatusCache;
    private readonly ILogger<SendSecretChatUserInviteCommandHandler> _logger;

    public SendSecretChatUserInviteCommandHandler(
        SecretMessageBuffer buffer,
        SecretMessageQueueSender queueSender,
        UsersServerApi.UsersServerApiClient usersClient,
        UserAccountStatusCache userAccountStatusCache,
        UserContext userContext,
        MetricsCollector metrics,
        ILogger<SendSecretChatUserInviteCommandHandler> logger)
    {
        _buffer = buffer;
        _queueSender = queueSender;
        _usersClient = usersClient;
        _userAccountStatusCache = userAccountStatusCache;
        _userContext = userContext;
        _metrics = metrics;
        _logger = logger;
    }

    public async Task<SendSecretChatUserInviteResponse> Handle(SendSecretChatUserInviteCommand request, CancellationToken cancellationToken)
    {
        if (string.IsNullOrEmpty(_userContext.DeviceId) || !Guid.TryParse(_userContext.DeviceId, out var senderDeviceId))
        {
            throw new DeviceIdRequiredException();
        }

        var envelopes = request.Envelopes;
        if (envelopes.Count is < 1 or > MaxDevices)
        {
            throw new InvalidEncryptedPayloadException();
        }

        if (envelopes.Select(e => e.RecipientDeviceId).Distinct().Count() != envelopes.Count)
        {
            throw new InvalidEncryptedPayloadException();
        }

        if (envelopes.Any(e => e.InitialEnvelope.Length is < MinEnvelopeLength or > MaxEnvelopeLength))
        {
            throw new InvalidEncryptedPayloadException();
        }

        if (envelopes.Any(e => e.RecipientDeviceId == senderDeviceId))
        {
            throw new SourceForSendMessageNotSetException();
        }

        UserAccountStatusGuard.EnsureActive(await _userAccountStatusCache.GetStatusAsync(
            request.RecipientUserId, _usersClient, cancellationToken));

        await PrivacyPermissionGuard.EnsureAllowedAsync(
            _usersClient, _userContext.UserId, request.RecipientUserId, settings => settings.SecretChatPermission, cancellationToken);

        var (group, expiresAt) = await _buffer.EnqueueInviteGroupAsync(
            _userContext.UserId,
            senderDeviceId,
            request.RecipientUserId,
            envelopes.Select(e => (e.RecipientDeviceId, e.InitialEnvelope)).ToList());

        var envelopeByDevice = envelopes.ToDictionary(e => e.RecipientDeviceId, e => e.InitialEnvelope);

        foreach (var member in group.Members)
        {
            await _queueSender.SendInvite(
                member.InviteId,
                _userContext.UserId,
                senderDeviceId,
                request.RecipientUserId,
                member.RecipientDeviceId,
                envelopeByDevice[member.RecipientDeviceId],
                group.SentAt,
                group.GroupId);
        }

        // Один push на группу, а не на каждое устройство.
        await _queueSender.SendSilentPush(request.RecipientUserId, "Новый секретный чат");

        _metrics.Increment("secret_chat_user_invites_sent");

        _logger.LogInformation(
            "Группа инвайтов {InviteGroupId} секретного чата от {UserId}/{SenderDeviceId} к пользователю {RecipientUserId}, устройств: {DeviceCount}",
            group.GroupId, _userContext.UserId, senderDeviceId, request.RecipientUserId, group.Members.Count);

        var response = new SendSecretChatUserInviteResponse
        {
            InviteGroupId = group.GroupId,
            InviteExpiresAt = Timestamp.FromDateTime(DateTime.SpecifyKind(expiresAt, DateTimeKind.Utc))
        };
        response.Invites.AddRange(group.Members.Select(member => new SecretChatDeviceInvite
        {
            RecipientDeviceId = member.RecipientDeviceId.ToString(),
            InviteId = member.InviteId
        }));

        return response;
    }
}
