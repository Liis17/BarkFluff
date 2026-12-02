using BarkFluff.Federation.Domain.Entities;
using BarkFluff.Federation.Persistence.Contexts;
using BarkFluff.Federation.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Federation;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Onliner;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions;
using BarkFluff.Shared.Exceptions.Federation;
using BarkFluff.Shared.Exceptions.Messages;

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
    private readonly FederationContext _context;
    private readonly FederationSwitch _federationSwitch;
    private readonly IncomingPresenceRegistry _incomingPresence;
    private readonly PresenceOptions _presenceOptions;
    private readonly IFetchFileRateLimiter _fetchFileRateLimiter;
    private readonly FilesServerApi.FilesServerApiClient _filesClient;
    private readonly ITypingRateLimiter _typingRateLimiter;
    private readonly TypingValidationCache _typingValidationCache;
    private readonly MetricsCollector _metrics;
    private readonly IChatCreatedQuotaLimiter _chatCreatedQuotaLimiter;
    private readonly ILogger<FederationS2SApiHandler> _logger;

    public FederationS2SApiHandler(
        IConfiguration configuration,
        SigningKeyService signingKeyService,
        UsersServerApi.UsersServerApiClient usersClient,
        MessagesServerApi.MessagesServerApiClient messagesClient,
        OnlinerServerApi.OnlinerServerApiClient onlinerClient,
        FederationContext context,
        FederationSwitch federationSwitch,
        IncomingPresenceRegistry incomingPresence,
        PresenceOptions presenceOptions,
        IFetchFileRateLimiter fetchFileRateLimiter,
        FilesServerApi.FilesServerApiClient filesClient,
        ITypingRateLimiter typingRateLimiter,
        TypingValidationCache typingValidationCache,
        MetricsCollector metrics,
        IChatCreatedQuotaLimiter chatCreatedQuotaLimiter,
        ILogger<FederationS2SApiHandler> logger)
    {
        _configuration = configuration;
        _signingKeyService = signingKeyService;
        _usersClient = usersClient;
        _messagesClient = messagesClient;
        _onlinerClient = onlinerClient;
        _context = context;
        _federationSwitch = federationSwitch;
        _incomingPresence = incomingPresence;
        _presenceOptions = presenceOptions;
        _fetchFileRateLimiter = fetchFileRateLimiter;
        _filesClient = filesClient;
        _typingRateLimiter = typingRateLimiter;
        _typingValidationCache = typingValidationCache;
        _metrics = metrics;
        _chatCreatedQuotaLimiter = chatCreatedQuotaLimiter;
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

        if (await IsBlockedAsync(origin, context.CancellationToken))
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

    // Origin-сторона скачивания файла (этап 3.2). XFed уже проверил подпись запроса.
    // Порядок проверок — от дешёвых к дорогим: блоклист и rate limit отсекают флуд до того,
    // как он оплачивается нашими Messages и S3.
    public async Task FetchFile(
        FetchFileRequest request,
        IServerStreamWriter<FetchFileChunk> responseStream,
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

        if (await IsBlockedAsync(origin, context.CancellationToken))
        {
            _metrics.Increment("fetchfile_requests.denied");
            throw new RpcException(new Status(StatusCode.PermissionDenied, "нода заблокирована"));
        }

        if (!await _fetchFileRateLimiter.TryConsumeAsync(origin))
        {
            // Каждый запрос — чтение из S3 и исходящий трафик: флуд здесь дороже всего (№20/21).
            _metrics.Increment("fetchfile_requests.rate_limited");
            throw new RpcException(new Status(StatusCode.ResourceExhausted, "лимит запросов файлов исчерпан"));
        }

        // Авторизация на уровне НОДЫ (этап 3.2/3.4): знание file_id прав не даёт.
        // Проверяем ДО начала стрима — отказ должен быть статусом, а не оборванным потоком.
        if (!await IsFileAllowedAsync(request.FileId, origin, context.CancellationToken))
        {
            _metrics.Increment("fetchfile_requests.denied");
            throw new RpcException(new Status(StatusCode.PermissionDenied, "файл недоступен"));
        }

        using var call = _filesClient.FetchFileStream(
            new FetchFileStreamRequest
            {
                FileId = request.FileId,
                RangeFrom = request.RangeFrom,
                RangeTo = request.RangeTo,
            },
            cancellationToken: context.CancellationToken);

        long bytesOut = 0;

        await foreach (var chunk in call.ResponseStream.ReadAllAsync(context.CancellationToken))
        {
            await responseStream.WriteAsync(new FetchFileChunk
            {
                Data = chunk.Data,
                TotalSize = chunk.TotalSize,
                ContentType = chunk.ContentType,
            }, context.CancellationToken);

            bytesOut += chunk.Data.Length;
        }

        _metrics.Increment("fetchfile_requests.ok");
        _metrics.Add("fetchfile_bytes_out", bytesOut);
    }

    /// <summary>
    /// Две разные ветки доступа к файлу: у аватара она по приватности владельца (этап 3.4),
    /// у вложения — по общему федеративному чату (этап 3.2). Аватар вообще не является
    /// вложением сообщения, поэтому chat-проверка к нему неприменима.
    /// </summary>
    private async Task<bool> IsFileAllowedAsync(string fileId, string origin, CancellationToken ct)
    {
        // Один вызов на старт стрима — кеш намеренно не вводим: приватность должна
        // действовать немедленно, а не через TTL.
        try
        {
            var fileData = await _filesClient.GetFileDataAsync(
                new GetFileDataRequest { FileId = fileId }, cancellationToken: ct);

            if (fileData.FileInfo?.Type == UploadFileType.UserAvatar)
            {
                var avatarAccess = await _filesClient.CheckFedAvatarAccessAsync(
                    new CheckFedAvatarAccessRequest { FileId = fileId }, cancellationToken: ct);

                return avatarAccess.Allowed;
            }
        }
        catch (RpcException)
        {
            // Файла нет либо Files недоступен — дальше решает обычная ветка (она откажет).
        }

        var access = await _messagesClient.CheckFileFederationAccessAsync(
            new CheckFileFederationAccessRequest { FileId = fileId, RequestingServer = origin },
            cancellationToken: ct);

        return access.Allowed;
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

        if (await IsBlockedAsync(origin, context.CancellationToken))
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

    private async Task<bool> IsBlockedAsync(string origin, CancellationToken ct)
    {
        var server = await _context.KnownServers
            .AsNoTracking()
            .FirstOrDefaultAsync(s => s.ServerName == origin, ct);

        return server is { Status: Domain.Enums.KnownServerStatus.Blocked };
    }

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

    // S2S профиль пользователя этой ноды (этап 2.1). XFed уже проверил подпись в per-service интерсепторе —
    // здесь только privacy-фильтрованная отдача через Users.GetFederatedProfile.
    public async Task<GetUserProfileResponse> GetUserProfile(GetUserProfileRequest request, ServerCallContext context)
    {
        var usersRequest = new GetFederatedProfileRequest();
        switch (request.UserCase)
        {
            case GetUserProfileRequest.UserOneofCase.Username:
                usersRequest.Username = request.Username;
                break;
            case GetUserProfileRequest.UserOneofCase.Uuid:
                usersRequest.Uuid = request.Uuid;
                break;
            default:
                return new GetUserProfileResponse { Found = false };
        }

        var profile = await _usersClient.GetFederatedProfileAsync(usersRequest, cancellationToken: context.CancellationToken);

        if (!profile.Found)
            return new GetUserProfileResponse { Found = false };

        var response = new GetUserProfileResponse
        {
            Found = true,
            Uuid = profile.Uuid,
            Username = profile.Username,
            FirstName = profile.FirstName,
            LastName = profile.LastName,
            Bio = profile.Bio,
        };

        if (!string.IsNullOrEmpty(profile.AvatarFileId))
        {
            response.Avatar = new FederatedFileRef
            {
                OriginServer = _configuration["Federation:ServerName"] ?? string.Empty,
                FileId = profile.AvatarFileId,
            };
        }

        return response;
    }

    // Основной канал доставки федеративных событий (этап 2.2). Для каждого события:
    // 1. origin_server события == x-bf-origin (XFed проверил подпись запроса).
    // 2. ProcessedEvents содержит event_id → ALREADY_PROCESSED.
    // 3. Проверка origin_signature ключами origin → REJECTED при невалидной.
    // 4. uuid/server_name автора внутри payload принадлежит origin.
    // 5. Маршрутизация → внутренний вызов. В этом этапе обработчики чатовых возвращают
    //    RETRY:NotImplementedYet (импорт-RPC Messages — этап 2.3).
    // 6. Успех → запись ProcessedEvents + OK.
    public async Task<DeliverEventsResponse> DeliverEvents(DeliverEventsRequest request, ServerCallContext context)
    {
        var origin = context.UserState.TryGetValue("xfed-origin", out var originObj) ? originObj as string : null;
        if (string.IsNullOrEmpty(origin))
        {
            // Защита: интерсептор уже должен был провести — но на всякий случай отвечаем REJECTED для всех.
            return AllRejected(request, "missing_origin");
        }

        var response = new DeliverEventsResponse();
        foreach (var evt in request.Events)
        {
            EventResult result;
            try
            {
                result = await ProcessEventAsync(evt, origin, context.CancellationToken);
            }
            catch (Exception ex)
            {
                // Один "плохой" евент не должен ронять весь батч DeliverEvents — RETRY, остальные события
                // в батче обрабатываются как обычно.
                _logger.LogError(ex, "Необработанная ошибка обработки события {EventId} от {Origin}", evt.EventId, origin);
                _metrics.Increment("events_unhandled_error");
                result = new EventResult { EventId = evt.EventId, Status = EventStatus.Retry };
            }

            response.Results.Add(result);
        }

        return response;
    }

    private async Task<EventResult> ProcessEventAsync(FederationEvent evt, string origin, CancellationToken ct)
    {
        if (!Guid.TryParse(evt.EventId, out var eventId))
            return Rejected(evt, "invalid_event_id");

        if (!string.Equals(evt.OriginServer, origin, StringComparison.OrdinalIgnoreCase))
        {
            _metrics.Increment("events_rejected.origin_mismatch");
            return Rejected(evt, "origin_mismatch");
        }

        // Дедуп.
        var alreadyProcessed = await _context.ProcessedEvents.AnyAsync(e => e.EventId == eventId, ct);
        if (alreadyProcessed)
        {
            _metrics.Increment("events_duplicate");
            return new EventResult
            {
                EventId = evt.EventId,
                Status = EventStatus.AlreadyProcessed,
            };
        }

        // Проверка подписи события.
        var key = await _context.KnownServerKeys.FirstOrDefaultAsync(k => k.ServerName == origin && k.KeyId == evt.OriginKeyId, ct);
        if (key is null || key.RevokedAt is not null
            || (key.ExpiredAt is not null && key.ExpiredAt.Value < DateTime.UtcNow))
        {
            _metrics.Increment("events_rejected.unknown_key");
            return Rejected(evt, "unknown_key");
        }

        if (!EventSigner.Verify(evt, key.PublicKey))
        {
            _metrics.Increment("events_rejected.invalid_signature");
            return Rejected(evt, "invalid_signature");
        }

        // "Нода говорит только за своих" — server_name автора в payload обязан быть origin.
        if (!PayloadAuthorBelongsToOrigin(evt, origin))
        {
            _metrics.Increment("events_rejected.author_not_origin");
            return Rejected(evt, "author_not_origin");
        }

        // Маршрутизация. В этапе 2.2 — все чатовые возвращали NotImplementedYet; в 2.3 ChatCreated/NewMessage
        // идут в MessagesServerApi (ImportFederatedChat/ImportFederatedMessage).
        var (routeStatus, routeErrorCode) = await RouteToInternalAsync(evt, origin, ct);
        if (routeStatus == EventStatus.Ok)
        {
            // Записываем идемпотентность только после успеха (RETRY не должен индексироваться).
            _context.ProcessedEvents.Add(new ProcessedEvent
            {
                EventId = eventId,
                OriginServer = origin,
                ReceivedAt = DateTime.UtcNow,
            });
            await _context.SaveChangesAsync(ct);
            _metrics.Increment("events_received." + evt.PayloadCase.ToString().ToLowerInvariant());
        }

        return new EventResult { EventId = evt.EventId, Status = routeStatus, ErrorCode = routeErrorCode ?? string.Empty };
    }

    // Маршрутизация события в прикладной сервис своей ноды: ChatCreated/NewMessage → MessagesServerApi (2.3),
    // MessageEdited/MessageDeleted/MessagesRead → Apply-RPC (2.4). Профильные payload'ы — 2.9, пока RETRY.
    private async Task<(EventStatus Status, string? ErrorCode)> RouteToInternalAsync(FederationEvent evt, string origin, CancellationToken ct)
    {
        try
        {
            switch (evt.PayloadCase)
            {
                case FederationEvent.PayloadOneofCase.ChatCreated:
                    {
                        // Квота per-origin (этап 2.5): защита от спам-волны создания чатов. Троттлинг —
                        // временное состояние (RETRY), не порча события; событие уедет на следующем окне.
                        // evt.EventId уже провалидирован как parseable в ProcessEventAsync — повторный
                        // parse здесь безопасен.
                        if (!await _chatCreatedQuotaLimiter.TryConsumeAsync(origin, Guid.Parse(evt.EventId)))
                        {
                            _metrics.Increment("chatcreated_quota_exceeded." + origin);
                            _logger.LogWarning("ChatCreated quota exceeded для origin={Origin}", origin);
                            return (EventStatus.Retry, null);
                        }

                        var p = evt.ChatCreated;
                        await _messagesClient.ImportFederatedChatAsync(new ImportFederatedChatRequest
                        {
                            ChatId = p.ChatId,
                            InitiatorUuid = p.Initiator.Uuid,
                            InitiatorUsername = p.Initiator.Username,
                            InitiatorServerName = p.Initiator.ServerName,
                            InviteeUuid = p.Invitee.Uuid,
                            OriginTsMs = evt.OriginTsMs,
                        }, cancellationToken: ct);
                        return (EventStatus.Ok, null);
                    }
                case FederationEvent.PayloadOneofCase.NewMessage:
                    {
                        var p = evt.NewMessage;
                        var sentAtMs = p.SentAt is null
                            ? evt.OriginTsMs
                            : ((DateTimeOffset)p.SentAt.ToDateTimeOffset()).ToUnixTimeMilliseconds();
                        await _messagesClient.ImportFederatedMessageAsync(new ImportFederatedMessageRequest
                        {
                            ChatId = p.ChatId,
                            FederatedMessageId = p.FederatedMessageId,
                            SenderUuid = p.Sender.Uuid,
                            SenderUsername = p.Sender.Username,
                            SenderServerName = p.Sender.ServerName,
                            Text = p.Text,
                            OriginTsMs = sentAtMs,
                            EventId = evt.EventId,
                            RawEvent = Google.Protobuf.ByteString.CopyFrom(evt.ToByteArray()),
                            // Снапшот вложений (этап 3.1) — Messages сохранит его в MessageAttachments.
                            Attachments = { ToFlat(p.Attachments) },
                            ReplyToFederatedMessageId = p.ReplyToFederatedMessageId,
                            Forwards = { ToFlat(p.Forwards) },
                        }, cancellationToken: ct);
                        return (EventStatus.Ok, null);
                    }
                case FederationEvent.PayloadOneofCase.MessageEdited:
                    {
                        var p = evt.MessageEdited;
                        await _messagesClient.ApplyFederatedEditAsync(new ApplyFederatedEditRequest
                        {
                            ChatId = p.ChatId,
                            FederatedMessageId = p.FederatedMessageId,
                            NewText = p.NewText,
                            OriginTsMs = evt.OriginTsMs,
                            OriginServer = origin,
                            EventId = evt.EventId,
                            RawEvent = Google.Protobuf.ByteString.CopyFrom(evt.ToByteArray()),
                            // Список вложений при правке пересоздаётся целиком (docs/rearch/05).
                            Attachments = { ToFlat(p.Attachments) },
                        }, cancellationToken: ct);
                        return (EventStatus.Ok, null);
                    }
                case FederationEvent.PayloadOneofCase.MessageDeleted:
                    {
                        var p = evt.MessageDeleted;
                        await _messagesClient.ApplyFederatedDeleteAsync(new ApplyFederatedDeleteRequest
                        {
                            ChatId = p.ChatId,
                            FederatedMessageId = p.FederatedMessageId,
                            OriginTsMs = evt.OriginTsMs,
                            OriginServer = origin,
                            EventId = evt.EventId,
                            RawEvent = Google.Protobuf.ByteString.CopyFrom(evt.ToByteArray()),
                        }, cancellationToken: ct);
                        return (EventStatus.Ok, null);
                    }
                case FederationEvent.PayloadOneofCase.MessagesRead:
                    {
                        var p = evt.MessagesRead;
                        await _messagesClient.ApplyFederatedReadAsync(new ApplyFederatedReadRequest
                        {
                            ChatId = p.ChatId,
                            ReaderUuid = p.ReaderUuid,
                            UpToFederatedMessageId = p.UpToFederatedMessageId,
                            OriginTsMs = evt.OriginTsMs,
                            OriginServer = origin,
                        }, cancellationToken: ct);
                        return (EventStatus.Ok, null);
                    }
                case FederationEvent.PayloadOneofCase.ProfileChanged:
                case FederationEvent.PayloadOneofCase.UserDeactivated:
                    return (EventStatus.Retry, null);
                default:
                    return (EventStatus.Rejected, null);
            }
        }
        catch (BaseGrpcException ex) when (ex.StatusCode == StatusCode.NotFound)
        {
            // Messages' client interceptor restores ChatUnknownException from the real x-error-code
            // trailer. Keep that wire code on RETRY so the origin can distinguish this race from
            // unrelated transient failures after ChatCreated arrives.
            _metrics.Increment("events_retry." + ex.StatusCode);
            return (EventStatus.Retry, ex.ErrorCode);
        }
        catch (BaseGrpcException ex) when (IsPermanent(ex.StatusCode))
        {
            // The Messages client interceptor may rehydrate a typed business exception instead
            // of an RpcException. Preserve its canonical code so origin can publish the rejection.
            _metrics.Increment("events_rejected." + ex.ErrorCode);
            return (EventStatus.Rejected, ex.ErrorCode);
        }
        catch (RpcException ex) when (IsPermanent(ex))
        {
            var code = MapPermanentErrorCode(ex);
            _metrics.Increment("events_rejected." + code);
            return (EventStatus.Rejected, code);
        }
        catch (RpcException ex) when (IsTransient(ex))
        {
            // ChatUnknown / MessageUnknown / недоступность Messages → RETRY (catch-up 2.6 дотянет).
            _metrics.Increment("events_retry." + ex.StatusCode);
            return (EventStatus.Retry, null);
        }
        catch (RpcException ex)
        {
            // Неклассифицированный StatusCode (например Unknown из общего ServerExceptionInterceptor) —
            // безопасный дефолт RETRY вместо падения наружу и обрыва всего батча DeliverEvents.
            _logger.LogWarning(ex, "Неклассифицированный StatusCode {StatusCode} при маршрутизации события, RETRY", ex.StatusCode);
            _metrics.Increment("events_retry.unclassified." + ex.StatusCode);
            return (EventStatus.Retry, null);
        }
    }

    // Permanent-валидации: FailedPrecondition — бизнес-валидации (TimestampInFuture, UnknownInvitee,
    // DuplicateFederatedDm, ...). NotFound — это ChatUnknown/MssageUnknown (RETRY, не permanent).
    private static bool IsPermanent(RpcException ex)
        => IsPermanent(ex.StatusCode);

    private static bool IsPermanent(StatusCode statusCode)
        => statusCode is StatusCode.FailedPrecondition or StatusCode.InvalidArgument
           or StatusCode.PermissionDenied or StatusCode.AlreadyExists;

    private static bool IsTransient(RpcException ex)
        => ex.StatusCode is StatusCode.NotFound or StatusCode.Unavailable or StatusCode.DeadlineExceeded
           or StatusCode.Aborted or StatusCode.Cancelled;

    private static string MapPermanentErrorCode(RpcException ex)
    {
        var code = ex.Trailers.GetValue("x-error-code");
        return code ?? ex.StatusCode.ToString();
    }

    // FederatedFileRef (S2S-контракт) → FederatedFileRefFlat (внутренний контракт Messages).
    // Поля один в один; отдельный тип нужен, чтобы Messages не зависел от federation_api.proto.
    private static IEnumerable<FederatedFileRefFlat> ToFlat(IEnumerable<FederatedFileRef> refs)
        => refs.Select(r => new FederatedFileRefFlat
        {
            OriginServer = r.OriginServer,
            FileId = r.FileId,
            Filename = r.Filename,
            SizeBytes = r.SizeBytes,
            AttachmentType = r.AttachmentType,
            PreviewFileId = r.PreviewFileId,
            ImageWidth = r.ImageWidth,
            ImageHeight = r.ImageHeight,
        });

    // FederatedForward (S2S-контракт) → FederatedForwardFlat (внутренний контракт Messages),
    // по той же причине, что и ToFlat для вложений.
    private static IEnumerable<FederatedForwardFlat> ToFlat(IEnumerable<FederatedForward> forwards)
        => forwards.Select(f => new FederatedForwardFlat
        {
            AuthorName = f.AuthorName,
            Text = f.Text,
            Attachments = { ToFlat(f.Attachments) },
            OriginalSentAtMs = f.OriginalSentAt?.ToDateTimeOffset().ToUnixTimeMilliseconds() ?? 0,
            Order = f.Order,
        });

    private static bool PayloadAuthorBelongsToOrigin(FederationEvent evt, string origin)
    {
        FederatedUser? author = evt.PayloadCase switch
        {
            FederationEvent.PayloadOneofCase.ChatCreated => evt.ChatCreated.Initiator,
            FederationEvent.PayloadOneofCase.NewMessage => evt.NewMessage.Sender,
            FederationEvent.PayloadOneofCase.MessageEdited => null,
            FederationEvent.PayloadOneofCase.MessageDeleted => null,
            FederationEvent.PayloadOneofCase.MessagesRead => null,
            FederationEvent.PayloadOneofCase.ProfileChanged => evt.ProfileChanged.User,
            FederationEvent.PayloadOneofCase.UserDeactivated => null,
            _ => null,
        };

        // Если payload не содержит автора — проверка не применяется (REJECTED будет по другому коду).
        if (author is null)
            return true;

        return string.Equals(author.ServerName, origin, StringComparison.OrdinalIgnoreCase);
    }

    private static EventResult Rejected(FederationEvent evt, string code)
        => new() { EventId = evt.EventId, Status = EventStatus.Rejected, ErrorCode = code };

    private static DeliverEventsResponse AllRejected(DeliverEventsRequest request, string code)
    {
        var response = new DeliverEventsResponse();
        foreach (var evt in request.Events)
            response.Results.Add(Rejected(evt, code));
        return response;
    }
}
