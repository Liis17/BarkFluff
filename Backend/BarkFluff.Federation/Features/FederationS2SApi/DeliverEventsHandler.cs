using BarkFluff.Federation.Domain.Entities;
using BarkFluff.Federation.Persistence.Contexts;
using BarkFluff.Federation.Services;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Federation;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Exceptions;
using BarkFluff.Shared.Exceptions.Federation;
using BarkFluff.Shared.Exceptions.Messages;

using Google.Protobuf;

using Grpc.Core;

using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Federation.Features.FederationS2SApi;

public sealed class DeliverEventsHandler(
    FederationContext context,
    MessagesServerApi.MessagesServerApiClient messagesClient,
    IChatCreatedQuotaLimiter chatCreatedQuotaLimiter,
    MetricsCollector metrics,
    ILogger<DeliverEventsHandler> logger)
{
    private readonly FederationContext _context = context;
    private readonly MessagesServerApi.MessagesServerApiClient _messagesClient = messagesClient;
    private readonly IChatCreatedQuotaLimiter _chatCreatedQuotaLimiter = chatCreatedQuotaLimiter;
    private readonly MetricsCollector _metrics = metrics;
    private readonly ILogger<DeliverEventsHandler> _logger = logger;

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
                            ReplyQuote = p.ReplyQuote,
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
            VoiceWaveform = r.VoiceWaveform,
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
