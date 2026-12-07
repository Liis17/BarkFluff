using BarkFluff.Federation.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Federation;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Onliner;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions;
using BarkFluff.Shared.Exceptions.Federation;

using Google.Protobuf;
using Google.Protobuf.WellKnownTypes;

using Grpc.Core;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Federation.Features.FederationS2SApi;

public class FederationS2SApiHandler
{
    private readonly IConfiguration _configuration;
    private readonly SigningKeyService _signingKeyService;
    private readonly UsersServerApi.UsersServerApiClient _usersClient;
    private readonly MessagesServerApi.MessagesServerApiClient _messagesClient;
    private readonly OnlinerServerApi.OnlinerServerApiClient _onlinerClient;
    private readonly OriginBlocklist _originBlocklist;
    private readonly FederationSwitch _federationSwitch;
    private readonly IncomingPresenceRegistry _incomingPresence;
    private readonly PresenceOptions _presenceOptions;
    private readonly ITypingRateLimiter _typingRateLimiter;
    private readonly TypingValidationCache _typingValidationCache;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<FederationS2SApiHandler> _logger;

    public FederationS2SApiHandler(
        IConfiguration configuration,
        SigningKeyService signingKeyService,
        UsersServerApi.UsersServerApiClient usersClient,
        MessagesServerApi.MessagesServerApiClient messagesClient,
        OnlinerServerApi.OnlinerServerApiClient onlinerClient,
        OriginBlocklist originBlocklist,
        FederationSwitch federationSwitch,
        IncomingPresenceRegistry incomingPresence,
        PresenceOptions presenceOptions,
        ITypingRateLimiter typingRateLimiter,
        TypingValidationCache typingValidationCache,
        MetricsCollector metrics,
        ILogger<FederationS2SApiHandler> logger)
    {
        _configuration = configuration;
        _signingKeyService = signingKeyService;
        _usersClient = usersClient;
        _messagesClient = messagesClient;
        _onlinerClient = onlinerClient;
        _originBlocklist = originBlocklist;
        _federationSwitch = federationSwitch;
        _incomingPresence = incomingPresence;
        _presenceOptions = presenceOptions;
        _typingRateLimiter = typingRateLimiter;
        _typingValidationCache = typingValidationCache;
        _metrics = metrics;
        _logger = logger;
    }

    public Task<PingResponse> Ping(PingRequest request, ServerCallContext context)
    {
        var response = new PingResponse
        {
            ServerName = _configuration["Federation:ServerName"] ?? string.Empty,
            ServerTime = Timestamp.FromDateTimeOffset(DateTimeOffset.UtcNow),
        };
        response.ProtocolVersions.Add(1);

        // Capability объявляются только активной федерацией (этапы 4.3/4.4): партнёр по ним
        // решает, открывать ли presence-стрим и слать ли typing — вызовы к ноде, которая их
        // всё равно отбросит, дешевле не делать вовсе.
        if (_federationSwitch.IsActive)
        {
            response.Capabilities.Add("presence");
            response.Capabilities.Add("typing");
        }

        return Task.FromResult(response);
    }

    // Origin-сторона presence-моста (этап 4.3). XFed уже проверил подпись запроса.
    // Стрим живёт до отмены подписчиком; событий «keepalive» в контракте нет и выдумывать их
    // нельзя — живость соединения держит HTTP/2 keepalive транспортного уровня.
    public async Task SubscribePresence(
        SubscribePresenceRequest request,
        IServerStreamWriter<PresenceEvent> responseStream,
        ServerCallContext context)
    {
        if (!_federationSwitch.IsActive)
        {
            throw new FederationNotConfiguredException();
        }

        var origin = context.UserState.TryGetValue("xfed-origin", out var originObj) ? originObj as string : null;
        if (string.IsNullOrEmpty(origin))
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "origin не определён"));
        }

        if (await _originBlocklist.IsBlockedAsync(origin, context.CancellationToken))
        {
            _metrics.Increment("presence_subscribe_rejected.blocked");
            throw new RpcException(new Status(StatusCode.PermissionDenied, "нода заблокирована"));
        }

        if (request.UserUuids.Count > _presenceOptions.MaxSubscriptionSize)
        {
            // Не обрезаем молча: на этой стороне превышение — уже сигнал злоупотребления.
            _metrics.Increment("presence_subscribe_rejected.limit");
            throw new RpcException(new Status(
                StatusCode.ResourceExhausted,
                $"не более {_presenceOptions.MaxSubscriptionSize} uuid в подписке"));
        }

        var watched = await ResolveWatchedUsersAsync(request.UserUuids, origin, context.CancellationToken);

        // Пустой набор — стрим открывается и молчит. Не PermissionDenied: иначе подписчик узнал бы,
        // какие uuid у нас существуют.
        var subscription = _incomingPresence.Add(origin, watched);
        _metrics.Increment("presence_streams_opened");

        try
        {
            // Начальный снимок: без него подписчик не узнает состояние до первого изменения.
            subscription.MarkAllDirty();
            await PumpAsync(subscription, responseStream, context.CancellationToken);
        }
        catch (OperationCanceledException)
        {
            // Нормальное завершение: подписчик закрыл стрим.
        }
        finally
        {
            _incomingPresence.Remove(subscription.Id);
            _metrics.Increment("presence_streams_closed");
        }
    }

    // Приём typing от ноды-партнёра (этап 4.4). XFed уже проверил подпись запроса.
    // Порядок проверок неслучаен: сначала дешёвые (свитч, блоклист, rate limit),
    // только потом внутренние gRPC-вызовы — иначе спам оплачивался бы нашими Users/Messages.
    public async Task<DeliverTypingResponse> DeliverTyping(
        DeliverTypingRequest request,
        ServerCallContext context)
    {
        if (!_federationSwitch.IsActive)
        {
            throw new FederationNotConfiguredException();
        }

        var origin = context.UserState.TryGetValue("xfed-origin", out var originObj) ? originObj as string : null;
        if (string.IsNullOrEmpty(origin))
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "origin не определён"));
        }

        if (await _originBlocklist.IsBlockedAsync(origin, context.CancellationToken))
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "нода заблокирована"));
        }

        if (!await _typingRateLimiter.TryConsumeAsync(origin))
        {
            // Всплеск — не инцидент: typing дешёвый, алертов эта метрика не требует.
            _metrics.Increment("typing_rate_limited." + origin);
            throw new RpcException(new Status(StatusCode.ResourceExhausted, "лимит typing исчерпан"));
        }

        if (!Guid.TryParse(request.SenderUuid, out var senderUuid) || string.IsNullOrWhiteSpace(request.ChatId))
        {
            throw new RpcException(new Status(StatusCode.InvalidArgument, "chat_id и sender_uuid обязательны"));
        }

        var allowed = _typingValidationCache.TryGet(origin, senderUuid, request.ChatId);

        if (allowed is null)
        {
            allowed = await ValidateTypingAsync(origin, senderUuid, request.ChatId, context.CancellationToken);
            _typingValidationCache.Set(origin, senderUuid, request.ChatId, allowed.Value);
        }

        if (!allowed.Value)
        {
            throw new RpcException(new Status(StatusCode.PermissionDenied, "typing отклонён"));
        }

        await _onlinerClient.InjectRemoteTypingAsync(new InjectRemoteTypingRequest
        {
            ChatId = request.ChatId,
            UserUuid = request.SenderUuid,
            Action = (BarkFluff.Proto.Onliner.TypingAction)request.Action,
        }, cancellationToken: context.CancellationToken);

        _metrics.Increment("typing_in.ok");

        return new DeliverTypingResponse();
    }

    /// <summary>
    /// Две проверки, обе обязательные: автор принадлежит origin («нода говорит только за своих»)
    /// и состоит в этом чате (знание chat_id само по себе прав не даёт).
    /// </summary>
    private async Task<bool> ValidateTypingAsync(
        string origin,
        Guid senderUuid,
        string chatId,
        CancellationToken ct)
    {
        var usersRequest = new GetUsersByUuidRequest();
        usersRequest.Uuids.Add(senderUuid.ToString());

        var users = await _usersClient.GetUsersByUuidAsync(usersRequest, cancellationToken: ct);
        var sender = users.Users.FirstOrDefault();

        if (sender is null || !sender.Found
            || !string.Equals(sender.ServerName, origin, StringComparison.OrdinalIgnoreCase))
        {
            _metrics.Increment("typing_rejected.author_not_origin");
            return false;
        }

        var membershipRequest = new CheckChatMembershipRequest { UserUuid = senderUuid.ToString() };
        membershipRequest.ChatIds.Add(chatId);

        var membership = await _messagesClient.CheckChatMembershipAsync(membershipRequest, cancellationToken: ct);

        if (!membership.MemberChatIds.Contains(chatId))
        {
            _metrics.Increment("typing_rejected.not_member");
            return false;
        }

        return true;
    }

    /// <summary>
    /// Проверка отношений (риск №42) + резолв uuid → локальный userId. Наблюдать можно только
    /// тех наших пользователей, с кем у ноды-подписчика есть активный федеративный чат.
    /// </summary>
    private async Task<Dictionary<long, Guid>> ResolveWatchedUsersAsync(
        IEnumerable<string> requestedUuids,
        string origin,
        CancellationToken ct)
    {
        var accessRequest = new CheckFederatedPresenceAccessRequest { RequestingServer = origin };
        accessRequest.UserUuids.AddRange(requestedUuids);

        var access = await _messagesClient.CheckFederatedPresenceAccessAsync(
            accessRequest, cancellationToken: ct);

        var denied = accessRequest.UserUuids.Count - access.AllowedUserUuids.Count;
        if (denied > 0)
        {
            _metrics.Add("presence_access_denied_uuids", denied);
        }

        var watched = new Dictionary<long, Guid>();

        if (access.AllowedUserUuids.Count == 0)
        {
            return watched;
        }

        var usersRequest = new GetUsersByUuidRequest();
        usersRequest.Uuids.AddRange(access.AllowedUserUuids);

        var users = await _usersClient.GetUsersByUuidAsync(usersRequest, cancellationToken: ct);

        foreach (var user in users.Users)
        {
            // Только наши локальные пользователи: remote-профиль отдавать в федерацию нельзя.
            if (user is { Found: true, IsRemote: false, UserId: > 0 } && Guid.TryParse(user.Uuid, out var uuid))
            {
                watched[user.UserId] = uuid;
            }
        }

        return watched;
    }

    /// <summary>
    /// Цикл отправки. Тикает часто, но реально шлёт только тех, у кого истекло окно coalescing;
    /// раз в <c>PresenceResyncSeconds</c> помечает всех — дешёвая страховка от пропущенного
    /// fan-out-события.
    /// </summary>
    private async Task PumpAsync(
        IncomingPresenceSubscription subscription,
        IServerStreamWriter<PresenceEvent> responseStream,
        CancellationToken ct)
    {
        var tick = TimeSpan.FromMilliseconds(Math.Max(250, _presenceOptions.CoalesceWindow.TotalMilliseconds / 4));
        var nextResync = DateTime.UtcNow + _presenceOptions.ResyncInterval;

        using var timer = new PeriodicTimer(tick);

        while (await timer.WaitForNextTickAsync(ct))
        {
            var now = DateTime.UtcNow;

            if (now >= nextResync)
            {
                subscription.MarkAllDirty();
                nextResync = now + _presenceOptions.ResyncInterval;
            }

            var due = subscription.TakeDue(now, _presenceOptions.CoalesceWindow);
            if (due.Count == 0)
            {
                continue;
            }

            await SendStatusesAsync(subscription, due, responseStream, ct);
        }
    }

    private async Task SendStatusesAsync(
        IncomingPresenceSubscription subscription,
        List<long> userIds,
        IServerStreamWriter<PresenceEvent> responseStream,
        CancellationToken ct)
    {
        GetLocalPresenceResponse presence;

        try
        {
            var request = new GetLocalPresenceRequest();
            request.UserIds.AddRange(userIds);

            // Privacy применяет Onliner — владелец данных. Скрытый пользователь приходит сюда
            // уже как UNKNOWN, поэтому его реальный статус физически не может утечь в стрим.
            presence = await _onlinerClient.GetLocalPresenceAsync(request, cancellationToken: ct);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            // Presence эфемерен: пропущенный тик доберёт ресинк, ретраить незачем.
            _metrics.Increment("presence_stream_errors");
            _logger.LogDebug(ex, "Не удалось получить локальные статусы для стрима {Origin}", subscription.Origin);
            return;
        }

        foreach (var status in presence.Statuses)
        {
            if (!subscription.Watched.TryGetValue(status.UserId, out var uuid))
            {
                continue;
            }

            await responseStream.WriteAsync(new PresenceEvent
            {
                UserUuid = uuid.ToString(),
                Status = MapPresenceStatus(status.Status),
                LastSeen = status.LastSeen,
            }, ct);

            _metrics.Increment("presence_events_out");
        }
    }

    private static PresenceStatus MapPresenceStatus(BarkFluff.Proto.Onliner.StatusTypeId status) => status switch
    {
        BarkFluff.Proto.Onliner.StatusTypeId.StatusOnline => PresenceStatus.Online,
        BarkFluff.Proto.Onliner.StatusTypeId.StatusOffline => PresenceStatus.Offline,
        // UNKNOWN здесь несёт двойной смысл: «скрыт privacy» и «статуса нет». Различать их
        // снаружи нельзя — иначе privacy утекала бы по каналу метаданных.
        _ => PresenceStatus.Unknown,
    };

    public async Task<GetServerKeysResponse> GetServerKeys(GetServerKeysRequest request, ServerCallContext context)
    {
        var keys = await _signingKeyService.GetNonRevokedKeysAsync(context.CancellationToken);

        var response = new GetServerKeysResponse
        {
            ServerName = _configuration["Federation:ServerName"] ?? string.Empty,
        };

        response.Keys.AddRange(keys.Select(k => new SigningKey
        {
            KeyId = k.KeyId,
            PublicKey = Google.Protobuf.ByteString.CopyFrom(k.PublicKey),
            ExpiredAt = k.ExpiredAt.HasValue
                ? Timestamp.FromDateTime(DateTime.SpecifyKind(k.ExpiredAt.Value, DateTimeKind.Utc))
                : null,
        }));

        return response;
    }


}
