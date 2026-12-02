using FirebaseAdmin;
using FirebaseAdmin.Messaging;

using Google.Apis.Auth.OAuth2;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Users;

using System.Text.Json;
using System.Net;
using System.Diagnostics;

namespace Barkfluff.CloudMessaging.Services;

/// <summary>
/// Сервис для отправки push-уведомлений через Firebase Cloud Messaging.
/// </summary>
public class FirebaseService
{
    private const int MaxDismissTokensPerRequest = 500;
    private const int MaxExactDismissIdsPerRequest = 100;

    private readonly ILogger<FirebaseService> _logger;
    private readonly FirebaseMessaging? _messaging;
    private readonly IDismissPushSender? _dismissPushSender;
    private readonly MetricsCollector? _metrics;
    private readonly Func<IReadOnlyList<FirebaseAdmin.Messaging.Message>, CancellationToken, Task<BatchResponse>>? _reliableSendAsync;

    public FirebaseService(ILogger<FirebaseService> logger, IConfiguration configuration)
        : this(logger, configuration, null, null)
    {
    }

    public FirebaseService(ILogger<FirebaseService> logger, IConfiguration configuration, MetricsCollector metrics)
        : this(logger, configuration, null, metrics)
    {
    }

    public FirebaseService(
        ILogger<FirebaseService> logger,
        IConfiguration configuration,
        IDismissPushSender? dismissPushSender,
        MetricsCollector? metrics = null,
        Func<IReadOnlyList<FirebaseAdmin.Messaging.Message>, CancellationToken, Task<BatchResponse>>? reliableSendAsync = null)
    {
        _logger = logger;
        _dismissPushSender = dismissPushSender;
        _metrics = metrics;
        _reliableSendAsync = reliableSendAsync;

        if (_dismissPushSender != null)
            return;

        try
        {
            var projectId = configuration["Firebase:ProjectId"];
            var privateKeyId = configuration["Firebase:PrivateKeyId"];
            var privateKey = configuration["Firebase:PrivateKey"];
            var clientEmail = configuration["Firebase:ClientEmail"];
            var clientId = configuration["Firebase:ClientId"];

            if (string.IsNullOrEmpty(projectId) || string.IsNullOrEmpty(privateKey) || string.IsNullOrEmpty(clientEmail))
            {
                _logger.LogWarning("Firebase credentials not configured (Firebase:ProjectId, Firebase:PrivateKey, Firebase:ClientEmail). Push notifications will not be sent.");
                return;
            }

            var serviceAccountJson = JsonSerializer.Serialize(new
            {
                type = "service_account",
                project_id = projectId,
                private_key_id = privateKeyId ?? "",
                private_key = privateKey,
                client_email = clientEmail,
                client_id = clientId ?? "",
                auth_uri = "https://accounts.google.com/o/oauth2/auth",
                token_uri = "https://oauth2.googleapis.com/token",
                auth_provider_x509_cert_url = "https://www.googleapis.com/oauth2/v1/certs",
                client_x509_cert_url = $"https://www.googleapis.com/robot/v1/metadata/x509/{Uri.EscapeDataString(clientEmail)}"
            });

            var credential = GoogleCredential.FromJson(serviceAccountJson);

            if (FirebaseApp.DefaultInstance == null)
            {
                FirebaseApp.Create(new AppOptions
                {
                    Credential = credential
                });
            }

            _messaging = FirebaseMessaging.DefaultInstance;
            _dismissPushSender = new FirebaseDismissPushSender(_messaging);
            _logger.LogInformation("Firebase Admin SDK initialized successfully");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to initialize Firebase Admin SDK");
        }
    }

    /// <summary>
    /// Отправляет push-уведомление батчем на список FCM-токенов одним запросом к FCM (до 500 токенов).
    /// </summary>
    public virtual async Task SendNotificationBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string senderName,
        string messagePreview,
        string chatId,
        long senderId,
        long messageId,
        string? avatarUrl,
        string? chatTitle,
        string? chatAvatarUrl,
        bool isGroupChat,
        int contentType,
        string? imagePreviewUrl,
        int attachmentCount,
        CancellationToken cancellationToken = default)
    {
        if (_messaging == null)
        {
            _logger.LogWarning("Firebase messaging not initialized, skipping notification");
            return;
        }

        if (fcmTokens.Count == 0)
            return;

        _metrics?.Increment("push_jobs_received");
        _metrics?.Add("push_target_devices", fcmTokens.Count);

        // Data-only сообщение: без блока Notification, чтобы onMessageReceived
        // всегда вызывался (и в foreground, и в background).
        var multicastMessage = new MulticastMessage
        {
            Tokens = [.. fcmTokens],
            Data = new Dictionary<string, string>
            {
                ["chat_id"] = chatId,
                ["sender_id"] = senderId.ToString(),
                ["type"] = "new_message",
                ["sender_name"] = senderName,
                ["avatar_url"] = avatarUrl ?? "",
                ["chat_title"] = chatTitle ?? "",
                ["chat_avatar_url"] = chatAvatarUrl ?? "",
                ["is_group_chat"] = isGroupChat.ToString().ToLowerInvariant(),
                ["content_type"] = contentType.ToString(),
                ["image_url"] = imagePreviewUrl ?? "",
                ["message_id"] = messageId.ToString(),
                ["message_text"] = TruncateMessage(messagePreview, 100),
                ["attachment_count"] = attachmentCount.ToString()
            },
            Android = new AndroidConfig
            {
                Priority = Priority.High
            }
        };

        try
        {
            var response = await _messaging.SendEachForMulticastAsync(multicastMessage, cancellationToken);
            _metrics?.Add("fcm_pushes_sent", response.SuccessCount);
            _metrics?.Add("fcm_pushes_failed", response.FailureCount);

            _logger.LogInformation(
                "Push-уведомления отправлены батчем. Success: {Success}, Failure: {Failure}, Total: {Total}",
                response.SuccessCount,
                response.FailureCount,
                fcmTokens.Count);

            if (response.FailureCount > 0)
            {
                var unregisteredTokens = new List<string>();
                for (var i = 0; i < response.Responses.Count; i++)
                {
                    var resp = response.Responses[i];
                    if (resp.IsSuccess)
                        continue;

                    var token = fcmTokens[i];
                    var ex = resp.Exception;

                    if (ex?.MessagingErrorCode == MessagingErrorCode.Unregistered)
                    {
                        unregisteredTokens.Add(token);
                    }
                    else
                    {
                        _logger.LogError(
                            ex,
                            "Ошибка отправки push-уведомления. Token: {TokenPrefix}...",
                            token[..Math.Min(10, token.Length)]);
                    }
                }

                if (unregisteredTokens.Count > 0)
                {
                    _logger.LogWarning(
                        "Невалидные FCM-токены ({Count}): требуется очистка в БД",
                        unregisteredTokens.Count);
                    // TODO: отправить событие на удаление токенов из БД
                }
            }
        }
        catch (Exception ex)
        {
            _metrics?.Add("fcm_pushes_failed", fcmTokens.Count);
            _logger.LogError(ex, "Неожиданная ошибка при батч-отправке push-уведомлений");
        }
    }

    public virtual Task SendPrivateMessageBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string privateChatId,
        long messageId,
        long senderUserId,
        CancellationToken cancellationToken = default) =>
        SendEncryptedDataBatchAsync(fcmTokens, new Dictionary<string, string>
        {
            ["type"] = "new_private_message",
            ["private_chat_id"] = privateChatId,
            ["event_id"] = messageId.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["sender_user_id"] = senderUserId.ToString(System.Globalization.CultureInfo.InvariantCulture)
        }, cancellationToken);

    public virtual Task SendSecretMessageBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string messageId,
        long senderUserId,
        string senderDeviceId,
        CancellationToken cancellationToken = default) =>
        SendEncryptedDataBatchAsync(fcmTokens, new Dictionary<string, string>
        {
            ["type"] = "new_secret_message",
            ["event_id"] = messageId,
            ["sender_user_id"] = senderUserId.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["sender_device_id"] = senderDeviceId
        }, cancellationToken);

    protected virtual async Task SendEncryptedDataBatchAsync(
        IReadOnlyList<string> fcmTokens,
        Dictionary<string, string> data,
        CancellationToken cancellationToken)
    {
        if (_messaging == null || fcmTokens.Count == 0)
            return;

        try
        {
            foreach (var tokens in fcmTokens.Chunk(500))
            {
                var response = await _messaging.SendEachForMulticastAsync(new MulticastMessage
                {
                    Tokens = tokens,
                    Data = data,
                    Android = new AndroidConfig { Priority = Priority.High }
                }, cancellationToken);
                _metrics?.Add("fcm_pushes_sent", response.SuccessCount);
                _metrics?.Add("fcm_pushes_failed", response.FailureCount);
                _logger.LogInformation("Encrypted push {Type}: Success={Success}, Failed={Failed}",
                    data["type"], response.SuccessCount, response.FailureCount);
            }
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Ошибка отправки encrypted push {Type}", data["type"]);
        }
    }

    /// <summary>
    /// Отправляет web-получателям payload без содержимого сообщения и вложений.
    /// </summary>
    public virtual Task SendWebNotificationBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string senderName,
        string chatId,
        long senderId,
        long messageId,
        string? avatarUrl,
        CancellationToken cancellationToken = default,
        long recipientUserId = 0)
    {
        var data = new Dictionary<string, string>
        {
            ["type"] = "new_message",
            ["chat_id"] = chatId,
            ["sender_id"] = senderId.ToString(),
            ["message_id"] = messageId.ToString(),
            ["sender_name"] = senderName,
            ["avatar_url"] = avatarUrl ?? ""
        };
        if (recipientUserId > 0)
            data["recipient_user_id"] = recipientUserId.ToString(System.Globalization.CultureInfo.InvariantCulture);
        return SendWebDataBatchAsync(fcmTokens, data, cancellationToken);
    }

    public virtual async Task<IReadOnlyList<ReliableChatPushSendResult>> SendReliableChatPushBatchAsync(
        IReadOnlyList<ReliableChatPushTarget> targets,
        ReliableChatPushPayload payload,
        CancellationToken cancellationToken)
    {
        if (targets.Count == 0)
            return [];
        if (targets.Count > 500)
            throw new ArgumentOutOfRangeException(nameof(targets), "FCM send batches are limited to 500 devices.");
        if (_messaging == null && _reliableSendAsync is null)
            return targets.Select(target => ReliableChatPushSendResult.Transient(target, 60, "firebase_unavailable")).ToArray();

        var stopwatch = Stopwatch.StartNew();
        var isWeb = targets[0].PushPlatform == PushPlatform.Web;
        if (targets.Any(target => (target.PushPlatform == PushPlatform.Web) != isWeb))
            throw new ArgumentException("A reliable push batch must have one platform.", nameof(targets));

        var data = new Dictionary<string, string>
        {
            ["type"] = "new_message",
            ["chat_id"] = payload.ChatId,
            ["sender_id"] = payload.SenderId.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["message_id"] = payload.MessageId.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["sender_name"] = payload.SenderName,
            ["avatar_url"] = payload.SenderAvatarUrl,
        };
        if (!isWeb)
        {
            data["chat_title"] = payload.ChatTitle;
            data["chat_avatar_url"] = payload.ChatAvatarUrl;
            data["is_group_chat"] = payload.IsGroupChat.ToString().ToLowerInvariant();
            data["content_type"] = payload.AttachmentType.ToString(System.Globalization.CultureInfo.InvariantCulture);
            data["image_url"] = payload.ImagePreviewUrl;
            data["message_text"] = TruncateMessage(payload.MessageText, 100);
            data["attachment_count"] = payload.AttachmentCount.ToString(System.Globalization.CultureInfo.InvariantCulture);
        }

        try
        {
            var messages = targets.Select(target => new FirebaseAdmin.Messaging.Message
            {
                Token = target.Token,
                Data = new Dictionary<string, string>(data)
                {
                    ["recipient_user_id"] = target.UserId.ToString(System.Globalization.CultureInfo.InvariantCulture),
                },
                Android = isWeb ? null : new AndroidConfig { Priority = Priority.High }
            }).ToArray();
            var response = _reliableSendAsync is null
                ? await _messaging!.SendEachAsync(messages, cancellationToken)
                : await _reliableSendAsync(messages, cancellationToken);
            _metrics?.Add("reliable_chat_push_fcm_accepted", response.SuccessCount);
            _metrics?.Add("reliable_chat_push_fcm_failed", response.FailureCount);
            if (response.SuccessCount > 0)
            {
                var originToAcceptedMs = Math.Max(0, (long)(DateTimeOffset.UtcNow - payload.LocalOriginAt).TotalMilliseconds);
                _metrics?.Add("reliable_chat_push_origin_to_fcm_accepted_count", response.SuccessCount);
                _metrics?.Add("reliable_chat_push_origin_to_fcm_accepted_ms_total", originToAcceptedMs * response.SuccessCount);
                for (var accepted = 0; accepted < response.SuccessCount; accepted++)
                    _metrics?.ObserveDurationMilliseconds("reliable_chat_push_origin_to_fcm_accepted_ms", originToAcceptedMs);
            }
            _logger.LogDebug(
                "Reliable chat push FCM response. EventId={EventId}, Success={SuccessCount}, Failure={FailureCount}",
                payload.EventId, response.SuccessCount, response.FailureCount);
            return response.Responses.Select((item, index) =>
            {
                var target = targets[index];
                if (item.IsSuccess)
                    return ReliableChatPushSendResult.Accepted(target);
                var error = item.Exception;
                var code = error?.MessagingErrorCode;
                if (code == MessagingErrorCode.Unregistered)
                    return ReliableChatPushSendResult.Permanent(target, "unregistered");
                if (code is MessagingErrorCode.InvalidArgument or MessagingErrorCode.SenderIdMismatch or MessagingErrorCode.ThirdPartyAuthError)
                    return ReliableChatPushSendResult.Permanent(target, code.Value.ToString());
                return ReliableChatPushSendResult.Transient(
                    target,
                    GetRetryDelaySeconds(error, target.Attempts),
                    code?.ToString() ?? "fcm_failure");
            }).ToArray();
        }
        catch (Exception exception) when (exception is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            _metrics?.Add("reliable_chat_push_fcm_failed", targets.Count);
            var permanent = IsPermanentBatchFailure(exception);
            _logger.LogWarning(
                "Reliable chat push FCM batch failed. Recipients={RecipientCount}, Platform={Platform}, Permanent={Permanent}, ErrorType={ErrorType}",
                targets.Select(target => target.UserId).Distinct().Count(), isWeb ? "web" : "android", permanent, exception.GetType().Name);
            return targets.Select(target => permanent
                ? ReliableChatPushSendResult.Permanent(target, GetErrorCode(exception))
                : ReliableChatPushSendResult.Transient(
                    target,
                    GetRetryDelaySeconds(exception as FirebaseException, target.Attempts),
                    GetErrorCode(exception))).ToArray();
        }
        finally
        {
            _metrics?.ObserveDurationMilliseconds("reliable_chat_push_fcm_call_ms", stopwatch.ElapsedMilliseconds);
        }
    }

    private static int GetRetryDelaySeconds(FirebaseException? exception, int attempts)
    {
        var retryAfter = exception?.HttpResponse?.Headers?.RetryAfter;
        var requestedSeconds = retryAfter?.Delta is { } delta
            ? (int)Math.Ceiling(delta.TotalSeconds)
            : retryAfter?.Date is { } date
                ? (int)Math.Ceiling((date - DateTimeOffset.UtcNow).TotalSeconds)
                : 0;
        var isQuota = exception is FirebaseMessagingException { MessagingErrorCode: MessagingErrorCode.QuotaExceeded };
        var baseSeconds = isQuota ? 60 : 30;
        var exponentialSeconds = Math.Min(600, baseSeconds * Math.Pow(2, Math.Clamp(attempts, 0, 5)));
        var jitteredSeconds = (int)Math.Ceiling(exponentialSeconds * (0.75 + Random.Shared.NextDouble() * 0.5));
        if (isQuota)
            jitteredSeconds = Math.Max(60, jitteredSeconds);
        return Math.Clamp(Math.Max(requestedSeconds, jitteredSeconds), 1, 900);
    }

    private static bool IsPermanentBatchFailure(Exception exception) =>
        exception is FirebaseMessagingException
        {
            MessagingErrorCode: MessagingErrorCode.InvalidArgument or
                MessagingErrorCode.SenderIdMismatch or
                MessagingErrorCode.ThirdPartyAuthError
        };

    private static string GetErrorCode(Exception exception) => exception is FirebaseException firebaseException
        ? firebaseException.ErrorCode.ToString()
        : exception.GetType().Name;

    /// <summary>
    /// Отправляет data-only команду на удаление нотификации чата на всех указанных FCM-токенах.
    /// Клиент по type="dismiss_chat_notifications" вызывает NotificationManager.cancel.
    /// </summary>
    public virtual async Task SendDismissBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string chatId,
        CancellationToken cancellationToken = default,
        long messageId = 0,
        IReadOnlyList<long>? exactMessageIds = null,
        long recipientUserId = 0)
    {
        if (_dismissPushSender == null)
        {
            _logger.LogWarning("Firebase messaging not initialized, skipping dismiss");
            return;
        }

        if (fcmTokens.Count == 0)
            return;

        var legacyMessageId = exactMessageIds is { Count: > 0 } ? exactMessageIds.Max() : messageId;
        var exactIdBatches = GetDismissIdBatches(exactMessageIds);
        var unregisteredCount = 0;
        var quotaExceededCount = 0;
        foreach (var exactIds in exactIdBatches)
        {
            foreach (var (tokens, offset) in fcmTokens.Chunk(MaxDismissTokensPerRequest)
                         .Select((tokens, index) => (tokens, index * MaxDismissTokensPerRequest)))
            {
                try
                {
                    var responses = await _dismissPushSender.SendAsync(
                        tokens,
                        chatId,
                        cancellationToken,
                        legacyMessageId,
                        exactIds,
                        recipientUserId);
                    var successCount = responses.Count(response => response.IsSuccess);
                    var failureCount = responses.Count - successCount;

                    _logger.LogInformation(
                        "Dismiss push отправлен. ChatId: {ChatId}, Tokens: {Total}, Success: {Success}, Failed: {Failed}",
                        chatId,
                        tokens.Length,
                        successCount,
                        failureCount);

                    for (var i = 0; i < responses.Count; i++)
                    {
                        var resp = responses[i];
                        if (resp.IsSuccess)
                            continue;

                        if (resp.ErrorCode == MessagingErrorCode.Unregistered)
                        {
                            unregisteredCount++;
                        }
                        else if (resp.ErrorCode == MessagingErrorCode.QuotaExceeded)
                        {
                            quotaExceededCount++;
                        }
                        else
                        {
                            _logger.LogError(
                                resp.Exception,
                                "Ошибка отправки dismiss push. Token index: {TokenIndex}",
                                offset + i);
                        }
                    }
                }
                catch (Exception ex)
                {
                    _logger.LogError(ex, "Неожиданная ошибка при батч-отправке dismiss push. ChatId: {ChatId}, Offset: {Offset}", chatId, offset);
                }
            }
        }

        if (unregisteredCount > 0)
        {
            _logger.LogWarning("Невалидные FCM-токены при dismiss ({Count}): требуется очистка в БД", unregisteredCount);
        }
        if (quotaExceededCount > 0)
        {
            _logger.LogWarning(
                "Превышена квота FCM для dismiss push. ChatId: {ChatId}, Tokens: {Count}. Немедленный retry не выполняется",
                chatId,
                quotaExceededCount);
        }
    }

    /// <summary>
    /// Отправляет data-only high-priority push входящего звонка (type=incoming_call).
    /// Клиент по этому payload показывает экран/нотификацию входящего звонка.
    /// </summary>
    public virtual async Task SendIncomingCallBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string callId,
        long callerUserId,
        string chatId,
        int mediaType,
        long startedAtUnix,
        string callerName,
        string? avatarUrl,
        string? chatTitle,
        CancellationToken cancellationToken = default)
    {
        if (_messaging == null)
        {
            _logger.LogWarning("Firebase messaging not initialized, skipping incoming_call");
            return;
        }

        if (fcmTokens.Count == 0)
            return;

        var multicastMessage = new MulticastMessage
        {
            Tokens = [.. fcmTokens],
            Data = new Dictionary<string, string>
            {
                ["type"] = "incoming_call",
                ["call_id"] = callId,
                ["caller_user_id"] = callerUserId.ToString(),
                ["chat_id"] = chatId,
                ["media_type"] = mediaType.ToString(),
                ["started_at"] = startedAtUnix.ToString(),
                ["caller_name"] = callerName,
                ["avatar_url"] = avatarUrl ?? "",
                ["chat_title"] = chatTitle ?? ""
            },
            Android = new AndroidConfig
            {
                Priority = Priority.High
            }
        };

        try
        {
            var response = await _messaging.SendEachForMulticastAsync(multicastMessage, cancellationToken);
            _logger.LogInformation(
                "incoming_call push отправлен. CallId: {CallId}, Tokens: {Total}, Success: {Success}, Failed: {Failed}",
                callId, fcmTokens.Count, response.SuccessCount, response.FailureCount);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Неожиданная ошибка при отправке incoming_call push. CallId: {CallId}", callId);
        }
    }

    public virtual Task SendWebIncomingCallBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string callId,
        long callerUserId,
        string chatId,
        string callerName,
        string? avatarUrl,
        CancellationToken cancellationToken = default) =>
        SendWebDataBatchAsync(fcmTokens, new Dictionary<string, string>
        {
            ["type"] = "incoming_call",
            ["call_id"] = callId,
            ["caller_user_id"] = callerUserId.ToString(),
            ["chat_id"] = chatId,
            ["caller_name"] = callerName,
            ["avatar_url"] = avatarUrl ?? ""
        }, cancellationToken);

    /// <summary>
    /// Отправляет data-only уведомление о запросе на приватный чат (type=private_chat_invite).
    /// Текст локализуется на клиенте, сервер строк не шлёт.
    /// </summary>
    public virtual async Task SendPrivateChatInviteBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string chatId,
        long inviterUserId,
        string inviterName,
        string? avatarUrl,
        CancellationToken cancellationToken = default)
    {
        if (_messaging == null)
        {
            _logger.LogWarning("Firebase messaging not initialized, skipping private_chat_invite");
            return;
        }

        if (fcmTokens.Count == 0)
            return;

        var multicastMessage = new MulticastMessage
        {
            Tokens = [.. fcmTokens],
            Data = new Dictionary<string, string>
            {
                ["type"] = "private_chat_invite",
                ["chat_id"] = chatId,
                ["inviter_user_id"] = inviterUserId.ToString(),
                ["inviter_name"] = inviterName,
                ["avatar_url"] = avatarUrl ?? ""
            },
            Android = new AndroidConfig
            {
                Priority = Priority.High
            }
        };

        try
        {
            var response = await _messaging.SendEachForMulticastAsync(multicastMessage, cancellationToken);
            _logger.LogInformation(
                "private_chat_invite push отправлен. ChatId: {ChatId}, Tokens: {Total}, Success: {Success}, Failed: {Failed}",
                chatId, fcmTokens.Count, response.SuccessCount, response.FailureCount);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Неожиданная ошибка при отправке private_chat_invite push. ChatId: {ChatId}", chatId);
        }
    }

    public virtual Task SendWebPrivateChatInviteBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string chatId,
        long inviterUserId,
        string inviterName,
        string? avatarUrl,
        CancellationToken cancellationToken = default) =>
        SendWebDataBatchAsync(fcmTokens, new Dictionary<string, string>
        {
            ["type"] = "private_chat_invite",
            ["chat_id"] = chatId,
            ["inviter_user_id"] = inviterUserId.ToString(),
            ["inviter_name"] = inviterName,
            ["avatar_url"] = avatarUrl ?? ""
        }, cancellationToken);

    /// <summary>
    /// Отправляет data-only команду погасить нотификацию входящего звонка (type=dismiss_call).
    /// </summary>
    public virtual async Task SendCallDismissBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string callId,
        string reason,
        CancellationToken cancellationToken = default)
    {
        if (_messaging == null)
        {
            _logger.LogWarning("Firebase messaging not initialized, skipping dismiss_call");
            return;
        }

        if (fcmTokens.Count == 0)
            return;

        var multicastMessage = new MulticastMessage
        {
            Tokens = [.. fcmTokens],
            Data = new Dictionary<string, string>
            {
                ["type"] = "dismiss_call",
                ["call_id"] = callId,
                ["reason"] = reason
            },
            Android = new AndroidConfig
            {
                Priority = Priority.High
            }
        };

        try
        {
            var response = await _messaging.SendEachForMulticastAsync(multicastMessage, cancellationToken);
            _logger.LogInformation(
                "dismiss_call push отправлен. CallId: {CallId}, Reason: {Reason}, Tokens: {Total}, Success: {Success}, Failed: {Failed}",
                callId, reason, fcmTokens.Count, response.SuccessCount, response.FailureCount);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Неожиданная ошибка при отправке dismiss_call push. CallId: {CallId}", callId);
        }
    }

    public virtual Task SendWebCallDismissBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string callId,
        CancellationToken cancellationToken = default) =>
        SendWebDataBatchAsync(fcmTokens, new Dictionary<string, string>
        {
            ["type"] = "dismiss_call",
            ["call_id"] = callId
        }, cancellationToken);

    public virtual async Task SendWebDismissBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string chatId,
        CancellationToken cancellationToken = default,
        long messageId = 0,
        IReadOnlyList<long>? exactMessageIds = null,
        long recipientUserId = 0)
    {
        var legacyMessageId = exactMessageIds is { Count: > 0 } ? exactMessageIds.Max() : messageId;
        var data = new Dictionary<string, string>
        {
            ["type"] = "dismiss_chat_notifications",
            ["chat_id"] = chatId,
            ["message_id"] = legacyMessageId.ToString(System.Globalization.CultureInfo.InvariantCulture)
        };
        if (recipientUserId > 0)
            data["recipient_user_id"] = recipientUserId.ToString(System.Globalization.CultureInfo.InvariantCulture);

        foreach (var exactIds in GetDismissIdBatches(exactMessageIds))
        {
            var batchData = new Dictionary<string, string>(data);
            if (exactIds is not null)
                batchData["message_ids"] = string.Join(",", exactIds);
            await SendWebDataBatchAsync(fcmTokens, batchData, cancellationToken);
        }
    }

    private static IReadOnlyList<IReadOnlyList<long>?> GetDismissIdBatches(IReadOnlyList<long>? exactMessageIds)
    {
        if (exactMessageIds is null)
            return [null];
        if (exactMessageIds.Count == 0)
            return [Array.Empty<long>()];
        return exactMessageIds.Chunk(MaxExactDismissIdsPerRequest)
            .Select(ids => (IReadOnlyList<long>?)ids)
            .ToArray();
    }

    /// <summary>
    /// Отправляет произвольное push-уведомление с native Notification-блоком
    /// (title/body/imageUrl) — Android-система отображает уведомление сама,
    /// без участия клиентского кода. Используется для админ-рассылок.
    /// FCM ограничивает SendEachForMulticast 500 токенами на запрос, поэтому
    /// рассылка чанкуется.
    /// </summary>
    public virtual async Task<(int Success, int Failure)> SendAdminBroadcastBatchAsync(
        IReadOnlyList<string> fcmTokens,
        string title,
        string body,
        string? imageUrl,
        CancellationToken cancellationToken = default)
    {
        if (_messaging == null)
        {
            _logger.LogWarning("Firebase messaging not initialized, skipping admin broadcast");
            return (0, 0);
        }

        if (fcmTokens.Count == 0)
            return (0, 0);

        var normalizedImageUrl = string.IsNullOrWhiteSpace(imageUrl) ? null : imageUrl;
        var totalSuccess = 0;
        var totalFailure = 0;

        foreach (var chunk in fcmTokens.Chunk(500))
        {
            var multicastMessage = new MulticastMessage
            {
                Tokens = chunk,
                Notification = new Notification
                {
                    Title = title,
                    Body = body,
                    ImageUrl = normalizedImageUrl
                },
                Android = new AndroidConfig
                {
                    Priority = Priority.High,
                    Notification = new AndroidNotification
                    {
                        ImageUrl = normalizedImageUrl
                    }
                },
                Data = new Dictionary<string, string>
                {
                    ["type"] = "admin_broadcast"
                }
            };

            try
            {
                var response = await _messaging.SendEachForMulticastAsync(multicastMessage, cancellationToken);
                totalSuccess += response.SuccessCount;
                totalFailure += response.FailureCount;

                if (response.FailureCount > 0)
                {
                    var unregisteredTokens = new List<string>();
                    for (var i = 0; i < response.Responses.Count; i++)
                    {
                        var resp = response.Responses[i];
                        if (resp.IsSuccess)
                            continue;

                        var token = chunk[i];
                        var ex = resp.Exception;

                        if (ex?.MessagingErrorCode == MessagingErrorCode.Unregistered)
                        {
                            unregisteredTokens.Add(token);
                        }
                        else
                        {
                            _logger.LogError(
                                ex,
                                "Ошибка отправки admin-broadcast push. Token: {TokenPrefix}...",
                                token[..Math.Min(10, token.Length)]);
                        }
                    }

                    if (unregisteredTokens.Count > 0)
                    {
                        _logger.LogWarning(
                            "Невалидные FCM-токены при admin-broadcast ({Count}): требуется очистка в БД",
                            unregisteredTokens.Count);
                    }
                }
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Неожиданная ошибка при батч-отправке admin-broadcast push");
                totalFailure += chunk.Length;
            }
        }

        _logger.LogInformation(
            "Admin broadcast отправлен. Title: {Title}, Total: {Total}, Success: {Success}, Failure: {Failure}",
            title,
            fcmTokens.Count,
            totalSuccess,
            totalFailure);

        return (totalSuccess, totalFailure);
    }

    public virtual Task SendWebAdminBroadcastBatchAsync(
        IReadOnlyList<string> fcmTokens,
        CancellationToken cancellationToken = default) =>
        SendWebDataBatchAsync(fcmTokens, new Dictionary<string, string>
        {
            ["type"] = "admin_broadcast"
        }, cancellationToken);

    private async Task SendWebDataBatchAsync(
        IReadOnlyList<string> fcmTokens,
        Dictionary<string, string> data,
        CancellationToken cancellationToken)
    {
        if (_messaging == null)
        {
            _logger.LogWarning("Firebase messaging not initialized, skipping web push");
            return;
        }

        if (fcmTokens.Count == 0)
            return;

        foreach (var (tokens, offset) in fcmTokens.Chunk(500).Select((tokens, index) => (tokens, index * 500)))
        {
            try
            {
                var response = await _messaging.SendEachForMulticastAsync(new MulticastMessage
                {
                    Tokens = tokens,
                    Data = data
                }, cancellationToken);

                _metrics?.Add("web_pushes_sent", response.SuccessCount);
                _metrics?.Add("web_pushes_failed", response.FailureCount);
                _logger.LogInformation(
                    "Web push {Type} отправлен. Tokens: {Total}, Success: {Success}, Failed: {Failed}",
                    data["type"], tokens.Length, response.SuccessCount, response.FailureCount);
            }
            catch (Exception ex)
            {
                _metrics?.Add("web_pushes_failed", tokens.Length);
                _logger.LogError(ex, "Ошибка при отправке web push {Type}. Token batch offset: {Offset}", data["type"], offset);
            }
        }
    }

    private static string TruncateMessage(string? text, int maxLength)
    {
        if (string.IsNullOrEmpty(text))
            return string.Empty;

        return text.Length <= maxLength ? text : text[..maxLength] + "...";
    }
}
