using Barkfluff.AdminPanel.Models;

using Microsoft.Extensions.Options;

using System.Net;
using System.Text;

using Telegram.Bot;
using Telegram.Bot.Polling;
using Telegram.Bot.Types;
using Telegram.Bot.Types.Enums;
using Telegram.Bot.Types.ReplyMarkups;

namespace Barkfluff.AdminPanel.Services;

public class TelegramBotService : IHostedService, IStepUpSender
{
    private readonly ITelegramBotClient _botClient;
    private readonly IOptions<TelegramSettings> _settings;
    private readonly PendingAuthService _pendingAuthService;
    private readonly TokenService _tokenService;
    private readonly AdminService _adminService;
    private readonly AdminInvitationService _adminInvitationService;
    private readonly StepUpService _stepUpService;
    private readonly AuditService _auditService;
    private readonly IOptions<AuthSettings> _authSettings;
    private readonly ILogger<TelegramBotService> _logger;
    private readonly CancellationTokenSource _cts = new();
    private readonly SemaphoreSlim _botInfoLock = new(1, 1);
    private string? _botUsername;

    public TelegramBotService(
        IOptions<TelegramSettings> settings,
        PendingAuthService pendingAuthService,
        TokenService tokenService,
        AdminService adminService,
        AdminInvitationService adminInvitationService,
        StepUpService stepUpService,
        AuditService auditService,
        IOptions<AuthSettings> authSettings,
        ILogger<TelegramBotService> logger,
        ITelegramBotClient? botClient = null)
    {
        _settings = settings;
        _pendingAuthService = pendingAuthService;
        _tokenService = tokenService;
        _adminService = adminService;
        _adminInvitationService = adminInvitationService;
        _stepUpService = stepUpService;
        _auditService = auditService;
        _authSettings = authSettings;
        _logger = logger;

        if (string.IsNullOrWhiteSpace(settings.Value.BotToken))
        {
            throw new InvalidOperationException(
                "Telegram bot token is not configured. Please set 'Telegram:BotToken' in appsettings.json or via environment variable 'Telegram__BotToken'.");
        }

        _botClient = botClient ?? CreateBotClient(settings.Value, logger);
    }

    private static ITelegramBotClient CreateBotClient(TelegramSettings settings, ILogger logger)
    {
        if (!TryGetProxyUri(settings.Proxy.Url, out var proxyUri))
        {
            return new TelegramBotClient(settings.BotToken);
        }

        var proxy = new WebProxy(proxyUri);
        if (!string.IsNullOrWhiteSpace(settings.Proxy.Username))
        {
            proxy.Credentials = new NetworkCredential(settings.Proxy.Username, settings.Proxy.Password);
        }

        var handler = new HttpClientHandler
        {
            UseProxy = true,
            Proxy = proxy
        };

        var httpClient = new HttpClient(handler, disposeHandler: true);

        logger.LogInformation("Telegram bot proxy enabled: {Scheme}://{Host}:{Port}", proxyUri.Scheme, proxyUri.Host, proxyUri.Port);

        return new TelegramBotClient(settings.BotToken, httpClient);
    }

    private static bool TryGetProxyUri(string? proxyUrl, out Uri proxyUri)
    {
        proxyUri = default!;

        if (string.IsNullOrWhiteSpace(proxyUrl))
        {
            return false;
        }

        var normalizedProxyUrl = proxyUrl.Trim();
        if (normalizedProxyUrl.StartsWith("socks://", StringComparison.OrdinalIgnoreCase))
        {
            normalizedProxyUrl = "socks5://" + normalizedProxyUrl[8..];
        }

        return Uri.TryCreate(normalizedProxyUrl, UriKind.Absolute, out proxyUri);
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        _logger.LogInformation("Starting Telegram Bot Service...");

        if (!string.IsNullOrWhiteSpace(_settings.Value.Proxy.Url) &&
            !TryGetProxyUri(_settings.Value.Proxy.Url, out _))
        {
            _logger.LogWarning("Telegram proxy URL is invalid. The bot will start without a proxy. Configure 'Telegram:Proxy:Url' or 'Telegram__Proxy__Url' as a valid absolute URI.");
        }

        // Validate the single configured owner identity.
        if (_settings.Value.ParsedAdmins.Count != 1)
        {
            throw new InvalidOperationException("Exactly one Telegram:Admins entry is required; it is the immutable owner identity.");
        }

        var updateHandler = new UpdateHandler(
            _botClient,
            _pendingAuthService,
            _tokenService,
            _adminService,
            _adminInvitationService,
            _stepUpService,
            _auditService,
            _authSettings,
            _logger);

        var receiverOptions = new ReceiverOptions
        {
            AllowedUpdates = Array.Empty<UpdateType>()
        };

        _ = _botClient.ReceiveAsync(
            updateHandler: updateHandler,
            receiverOptions: receiverOptions,
            cancellationToken: _cts.Token);

        try
        {
            var botUsername = await GetBotUsernameAsync(cancellationToken);
            _logger.LogInformation("Telegram bot connected: @{BotUsername}", botUsername);
            _logger.LogInformation("Configured admins: {AdminCount}", _settings.Value.ParsedAdmins.Count);
            foreach (var admin in _settings.Value.ParsedAdmins)
            {
                _logger.LogInformation("  - {Username} (ID: {TelegramUserId})", admin.Username, admin.TelegramUserId);
            }
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to connect to Telegram bot. Check your BotToken.");
        }
    }

    public async Task StopAsync(CancellationToken cancellationToken)
    {
        _logger.LogInformation("Stopping Telegram Bot Service...");
        _cts.Cancel();
        await Task.CompletedTask;
    }

    public async Task<string?> GetBotUsernameAsync(CancellationToken cancellationToken = default)
    {
        if (!string.IsNullOrWhiteSpace(_botUsername))
            return _botUsername;

        await _botInfoLock.WaitAsync(cancellationToken);
        try
        {
            if (!string.IsNullOrWhiteSpace(_botUsername))
                return _botUsername;

            var me = await _botClient.GetMe(cancellationToken);
            _botUsername = me.Username?.TrimStart('@');
            return _botUsername;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Could not resolve Telegram bot username");
            return null;
        }
        finally
        {
            _botInfoLock.Release();
        }
    }

    /// <summary>
    /// Result of checking if the bot can reach a user
    /// </summary>
    public class BotReachabilityResult
    {
        public bool CanSend { get; set; }
        public string? ErrorCode { get; set; }
        public string? ErrorMessage { get; set; }

        public static BotReachabilityResult Success() => new() { CanSend = true };

        public static BotReachabilityResult Blocked(string message) => new()
        {
            CanSend = false,
            ErrorCode = "bot_blocked",
            ErrorMessage = message
        };

        public static BotReachabilityResult NotFound(string message) => new()
        {
            CanSend = false,
            ErrorCode = "bot_not_started",
            ErrorMessage = message
        };

        public static BotReachabilityResult UnknownError(string message) => new()
        {
            CanSend = false,
            ErrorCode = "unknown_error",
            ErrorMessage = message
        };
    }

    /// <summary>
    /// Checks if the bot can send messages to a specific user
    /// </summary>
    public async Task<BotReachabilityResult> CheckBotReachabilityAsync(long userId)
    {
        try
        {
            // SendChatAction is a lightweight way to check if we can reach the user
            await _botClient.SendChatAction(userId, ChatAction.Typing);

            return BotReachabilityResult.Success();
        }
        catch (Telegram.Bot.Exceptions.ApiRequestException ex) when (ex.ErrorCode == 403)
        {
            // User blocked the bot
            return BotReachabilityResult.Blocked("Бот заблокирован пользователем");
        }
        catch (Telegram.Bot.Exceptions.ApiRequestException ex) when (ex.ErrorCode == 400)
        {
            // Chat not found - user hasn't started the bot
            return BotReachabilityResult.NotFound("Начните диалог с ботом");
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Error checking bot reachability for user {UserId}", userId);
            return BotReachabilityResult.UnknownError($"Ошибка проверки: {ex.Message}");
        }
    }

    public async Task<byte[]?> GetProfilePhotoAsync(long telegramUserId, CancellationToken cancellationToken)
    {
        try
        {
            var photos = await _botClient.GetUserProfilePhotos(telegramUserId, limit: 1, cancellationToken: cancellationToken);
            var photo = photos.Photos.FirstOrDefault()?.OrderByDescending(item => item.FileSize).FirstOrDefault();
            if (photo == null)
                return null;

            var file = await _botClient.GetFile(photo.FileId, cancellationToken);
            await using var stream = new MemoryStream();
            await _botClient.DownloadFile(file, stream, cancellationToken);
            return stream.ToArray();
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Could not get Telegram profile photo for admin {TelegramUserId}", telegramUserId);
            return null;
        }
    }

    public async Task SendSessionSecurityAlertAsync(
        AuthToken token,
        string currentIpAddress,
        string currentUserAgent,
        CancellationToken cancellationToken)
    {
        if (!token.ApprovedByTelegramUserId.HasValue)
            return;

        var message = $"⚠️ <b>Необычная активность сессии</b>\n\n" +
                      $"<b>Сессия:</b> {WebUtility.HtmlEncode(token.Name)}\n\n" +
                      $"<b>При входе</b>\n" +
                      $"IP: {WebUtility.HtmlEncode(token.IpAddress ?? "неизвестен")}\n" +
                      $"Браузер: {WebUtility.HtmlEncode(token.UserAgent ?? "неизвестен")}\n\n" +
                      $"<b>Сейчас</b>\n" +
                      $"IP: {WebUtility.HtmlEncode(currentIpAddress)}\n" +
                      $"Браузер: {WebUtility.HtmlEncode(currentUserAgent)}\n\n" +
                      "Если это не вы, завершите сессию через «Мои сессии».";

        try
        {
            await _botClient.SendMessage(
                token.ApprovedByTelegramUserId.Value,
                message,
                parseMode: ParseMode.Html,
                cancellationToken: cancellationToken);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Could not send session security alert to admin {TelegramUserId}", token.ApprovedByTelegramUserId.Value);
        }
    }

    public async Task SendAuthRequestAsync(PendingAuthRequest request)
    {
        if (request.TargetTelegramUserId.HasValue)
        {
            // Send only to the target admin
            await SendAuthRequestToAdmin(request, request.TargetTelegramUserId.Value);
        }
        else
        {
            // Legacy behavior: send to all admins
            foreach (var admin in _settings.Value.ParsedAdmins)
            {
                await SendAuthRequestToAdmin(request, admin.TelegramUserId);
            }
        }
    }

    private async Task SendAuthRequestToAdmin(PendingAuthRequest request, long targetUserId)
    {
        var targetAdmin = _adminService.GetRecord(targetUserId);
        var nickname = WebUtility.HtmlEncode(request.Nickname ?? "Unknown");
        var browser = WebUtility.HtmlEncode(request.Browser ?? "Unknown");
        var os = WebUtility.HtmlEncode(request.Os ?? "Unknown");
        var time = request.CreatedAt.ToString("yyyy-MM-dd HH:mm:ss");
        var ipAddress = WebUtility.HtmlEncode(request.IpAddress ?? "Unknown");

        // Using HTML format instead of Markdown to avoid parsing issues with emojis
        var message = $"🔐 <b>Запрос на вход в панель</b>\n" +
                      $"\n" +
                      $"👤 Администратор: {nickname}\n" +
                      $"🖥 Устройство: {browser} на {os}\n" +
                      $"🌐 IP: {ipAddress}\n" +
                      $"🕐 Время: {time} UTC\n" +
                      $"\n" +
                      $"Подтвердите или отклоните вход.";

        var keyboard = new InlineKeyboardMarkup(new[]
        {
            new[]
            {
                InlineKeyboardButton.WithCallbackData("✅ Разрешить", $"auth:{request.RequestId}:approve"),
                InlineKeyboardButton.WithCallbackData("❌ Отклонить", $"auth:{request.RequestId}:reject")
            }
        });

        try
        {
            var msg = await _botClient.SendMessage(
                targetUserId,
                message,
                parseMode: ParseMode.Html,
                replyMarkup: keyboard);

            _pendingAuthService.SetTelegramMessageId(request.RequestId, msg.MessageId);
            _logger.LogInformation("Auth request sent to Telegram admin {AdminId} ({Username})", targetUserId, targetAdmin?.Username ?? "Unknown");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to send auth request to admin {AdminId}", targetUserId);
        }
    }

    public async Task SendStepUpRequestAsync(PendingStepUp request)
    {
        var title = WebUtility.HtmlEncode(StepUpActions.Title(request.ActionKey));
        var session = WebUtility.HtmlEncode(request.SessionName ?? "сессия");
        var ipAddress = WebUtility.HtmlEncode(request.IpAddress ?? "неизвестен");
        var target = string.IsNullOrWhiteSpace(request.Params)
            ? string.Empty
            : $"🎯 Параметры: {WebUtility.HtmlEncode(request.Params)}\n";
        var time = request.CreatedAt.ToString("yyyy-MM-dd HH:mm:ss");

        var message = $"🔑 <b>Подтверждение действия</b>\n" +
                      $"\n" +
                      $"⚡ {title}\n" +
                      $"🖥 Сессия: {session}\n" +
                      $"🌐 IP: {ipAddress}\n" +
                      target +
                      $"🕐 Время: {time} UTC\n" +
                      $"\n" +
                      $"Подтверждение действует {StepUpService.ApprovalValidFor.TotalMinutes:0} минут после одобрения. " +
                      $"После выполнения действия эта сессия {StepUpService.SessionGraceWindow.TotalMinutes:0} минут с момента одобрения " +
                      $"выполняет защищённые действия без повторного подтверждения.";

        var keyboard = new InlineKeyboardMarkup(new[]
        {
            new[]
            {
                InlineKeyboardButton.WithCallbackData("✅ Подтвердить", $"stepup:{request.ConfirmationId}:approve"),
                InlineKeyboardButton.WithCallbackData("❌ Отклонить", $"stepup:{request.ConfirmationId}:reject")
            }
        });

        try
        {
            var msg = await _botClient.SendMessage(
                request.TargetTelegramUserId,
                message,
                parseMode: ParseMode.Html,
                replyMarkup: keyboard);

            _stepUpService.SetTelegramMessageId(request.ConfirmationId, msg.MessageId);
            _logger.LogInformation("Step-up request {ActionKey} sent to admin {AdminId}", request.ActionKey, request.TargetTelegramUserId);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to send step-up request to admin {AdminId}", request.TargetTelegramUserId);
        }
    }
}

/// <summary>
/// Narrow abstraction over the Telegram sender so step-up endpoints stay testable.
/// </summary>
public interface IStepUpSender
{
    Task SendStepUpRequestAsync(PendingStepUp request);
}

// Update Handler class
public class UpdateHandler : IUpdateHandler
{
    private readonly PendingAuthService _pendingAuthService;
    private readonly TokenService _tokenService;
    private readonly AdminService _adminService;
    private readonly AdminInvitationService _adminInvitationService;
    private readonly StepUpCallbackHandler _stepUpCallbackHandler;
    private readonly SessionCallbackHandler _sessionCallbackHandler;
    private readonly AuditService _auditService;
    private readonly ILogger _logger;

    public UpdateHandler(
        ITelegramBotClient botClient,
        PendingAuthService pendingAuthService,
        TokenService tokenService,
        AdminService adminService,
        AdminInvitationService adminInvitationService,
        StepUpService stepUpService,
        AuditService auditService,
        IOptions<AuthSettings> authSettings,
        ILogger logger)
    {
        _pendingAuthService = pendingAuthService;
        _tokenService = tokenService;
        _adminService = adminService;
        _adminInvitationService = adminInvitationService;
        _stepUpCallbackHandler = new StepUpCallbackHandler(stepUpService, auditService, adminService, logger);
        _sessionCallbackHandler = new SessionCallbackHandler(tokenService, authSettings);
        _auditService = auditService;
        _logger = logger;
    }

    public Task HandleUpdateAsync(ITelegramBotClient botClient, Update update, CancellationToken cancellationToken)
    {
        try
        {
            if (update.Type == UpdateType.CallbackQuery)
            {
                return HandleCallbackQueryAsync(botClient, update.CallbackQuery!, cancellationToken);
            }
            else if (update.Type == UpdateType.Message && update.Message!.Type == MessageType.Text)
            {
                return HandleMessageAsync(botClient, update.Message, cancellationToken);
            }
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error handling update");
        }

        return Task.CompletedTask;
    }

    private async Task HandleCallbackQueryAsync(ITelegramBotClient botClient, CallbackQuery callbackQuery, CancellationToken cancellationToken)
    {
        var userId = callbackQuery.From.Id;
        var data = callbackQuery.Data;
        if (string.IsNullOrEmpty(data))
            return;

        var parts = data.Split(':');
        if (parts.Length >= 3 && parts[0] == "admininvite")
        {
            await HandleAdminInvitationCallbackAsync(botClient, callbackQuery, userId, parts[1], parts[2], cancellationToken);
            return;
        }

        if (!_adminService.IsActiveAdmin(userId))
        {
            await botClient.AnswerCallbackQuery(
                callbackQuery.Id,
                "You are not authorized to perform this action.",
                showAlert: true,
                cancellationToken: cancellationToken);
            return;
        }

        if (parts.Length >= 3 && parts[0] == "auth")
        {
            var requestId = parts[1];
            var action = parts[2];

            var request = _pendingAuthService.GetRequest(requestId);
            if (request == null || request.Status != AuthRequestStatus.Pending)
            {
                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "This request has expired or already processed.",
                    cancellationToken: cancellationToken);
                return;
            }

            // Verify that this admin is the target admin (if targeted)
            if (request.TargetTelegramUserId.HasValue && request.TargetTelegramUserId.Value != userId)
            {
                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Этот запрос адресован другому администратору.",
                    showAlert: true,
                    cancellationToken: cancellationToken);
                return;
            }

            var nickname = request.Nickname ?? "Unknown";
            var browser = request.Browser ?? "Unknown";
            var os = request.Os ?? "Unknown";
            var time = DateTime.UtcNow.ToString("yyyy-MM-dd HH:mm:ss");
            var adminUsername = _adminService.GetRecord(userId)?.Username ?? "Unknown";

            if (action == "approve")
            {
                var tokenId = _tokenService.CreateToken(
                    request.IpAddress,
                    request.UserAgent,
                    request.TokenName ?? "Web Session",
                    adminUsername,
                    userId);

                _pendingAuthService.UpdateRequestStatus(
                    requestId,
                    AuthRequestStatus.Approved,
                    tokenId,
                    userId);

                _auditService.Log(new AuditLogEntry
                {
                    AdminUsername = adminUsername,
                    TelegramUserId = userId,
                    Action = "auth.login.approve",
                    Details = $"Вход подтверждён для {nickname}",
                    IpAddress = request.IpAddress,
                    Outcome = "ok"
                });

                // Update original message
                var approvedMsg = $"✅ <b>Вход выполнен</b>\n\n" +
                                  $"👤 {nickname} вошёл в панель управления\n" +
                                  $"🖥 {browser} на {os}\n" +
                                  $"🕐 {time} UTC";

                await botClient.EditMessageText(
                    callbackQuery.Message!.Chat.Id,
                    callbackQuery.Message.MessageId,
                    approvedMsg,
                    parseMode: ParseMode.Html,
                    cancellationToken: cancellationToken);

                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Вход разрешён!",
                    cancellationToken: cancellationToken);
            }
            else if (action == "reject")
            {
                _pendingAuthService.UpdateRequestStatus(
                    requestId,
                    AuthRequestStatus.Rejected,
                    approvedBy: userId);

                _auditService.Log(new AuditLogEntry
                {
                    AdminUsername = adminUsername,
                    TelegramUserId = userId,
                    Action = "auth.login.reject",
                    Details = $"Вход отклонён для {nickname}",
                    IpAddress = request.IpAddress,
                    Outcome = "ok"
                });

                var rejectedMsg = $"❌ <b>Вход отклонён</b>\n\n" +
                                  $"👤 {nickname} — запрос отклонён\n" +
                                  $"🕐 {time} UTC";

                await botClient.EditMessageText(
                    callbackQuery.Message!.Chat.Id,
                    callbackQuery.Message.MessageId,
                    rejectedMsg,
                    parseMode: ParseMode.Html,
                    cancellationToken: cancellationToken);

                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Вход отклонён.",
                    cancellationToken: cancellationToken);
            }

            return;
        }

        if (parts.Length >= 3 && parts[0] == "stepup")
        {
            await _stepUpCallbackHandler.HandleAsync(botClient, callbackQuery, userId, parts[1], parts[2], cancellationToken);
            return;
        }

        await _sessionCallbackHandler.HandleAsync(botClient, callbackQuery, userId, data, parts, cancellationToken);
    }

    private async Task HandleAdminInvitationStartAsync(
        ITelegramBotClient botClient,
        Message message,
        string token,
        CancellationToken cancellationToken)
    {
        var invitation = _adminInvitationService.GetByToken(token);
        if (invitation == null)
        {
            await botClient.SendMessage(
                message.Chat.Id,
                "Приглашение не найдено или уже недействительно.",
                cancellationToken: cancellationToken);
            return;
        }

        if (invitation.Status != AdminInvitationStatus.Pending)
        {
            var statusMessage = invitation.Status switch
            {
                AdminInvitationStatus.Accepted => "Это приглашение уже принято.",
                AdminInvitationStatus.Rejected => "Это приглашение уже отклонено.",
                AdminInvitationStatus.Expired => "Срок действия приглашения истёк.",
                _ => "Приглашение недействительно."
            };
            await botClient.SendMessage(message.Chat.Id, statusMessage, cancellationToken: cancellationToken);
            return;
        }

        var actualUsername = AdminService.NormalizeUsername(message.From?.Username ?? string.Empty);
        if (message.From?.Id != invitation.TelegramUserId ||
            !string.Equals(actualUsername, invitation.Username, StringComparison.OrdinalIgnoreCase))
        {
            await botClient.SendMessage(
                message.Chat.Id,
                "Эта ссылка предназначена для другого Telegram-пользователя. Запросите новую ссылку у администратора.",
                cancellationToken: cancellationToken);
            return;
        }

        var text = $"👋 <b>Вас приглашают в админ-панель BarkFluff</b>\n\n" +
                   $"Аккаунт: @{WebUtility.HtmlEncode(invitation.Username)}\n" +
                   "Подтвердите, что хотите стать администратором.";
        var keyboard = new InlineKeyboardMarkup(new[]
        {
            new[]
            {
                    InlineKeyboardButton.WithCallbackData("✅ Принять", $"admininvite:{invitation.Payload}:accept"),
                    InlineKeyboardButton.WithCallbackData("❌ Отказаться", $"admininvite:{invitation.Payload}:reject")
            }
        });

        await botClient.SendMessage(
            message.Chat.Id,
            text,
            parseMode: ParseMode.Html,
            replyMarkup: keyboard,
            cancellationToken: cancellationToken);
    }

    private async Task HandleAdminInvitationCallbackAsync(
        ITelegramBotClient botClient,
        CallbackQuery callbackQuery,
        long userId,
        string token,
        string action,
        CancellationToken cancellationToken)
    {
        if (action is not ("accept" or "reject"))
        {
            await botClient.AnswerCallbackQuery(
                callbackQuery.Id,
                "Неизвестное действие.",
                showAlert: true,
                cancellationToken: cancellationToken);
            return;
        }

        var username = callbackQuery.From.Username;
        var result = action == "accept"
            ? _adminInvitationService.Accept(token, userId, username)
            : _adminInvitationService.Reject(token, userId, username);

        switch (result.Status)
        {
            case AdminInvitationActionStatus.IdentityMismatch:
                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Это приглашение адресовано другому пользователю.",
                    showAlert: true,
                    cancellationToken: cancellationToken);
                return;

            case AdminInvitationActionStatus.NotFound:
                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Приглашение не найдено.",
                    showAlert: true,
                    cancellationToken: cancellationToken);
                return;

            case AdminInvitationActionStatus.Expired:
                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Срок действия приглашения истёк.",
                    showAlert: true,
                    cancellationToken: cancellationToken);
                return;

            case AdminInvitationActionStatus.Conflict:
                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Не удалось добавить администратора. Запросите новую ссылку.",
                    showAlert: true,
                    cancellationToken: cancellationToken);
                return;

            case AdminInvitationActionStatus.AlreadyResolved:
                await botClient.AnswerCallbackQuery(
                    callbackQuery.Id,
                    "Приглашение уже обработано.",
                    cancellationToken: cancellationToken);
                return;
        }

        var invitation = result.Invitation;
        var resolvedUsername = WebUtility.HtmlEncode(invitation?.Username ?? username ?? "пользователь");
        var resolvedAt = DateTime.UtcNow.ToString("yyyy-MM-dd HH:mm:ss");
        var accepted = result.Status == AdminInvitationActionStatus.Accepted;
        var message = accepted
            ? $"✅ <b>Приглашение принято</b>\n\n@{resolvedUsername} добавлен в админ-панель с ролью Viewer.\n🕐 {resolvedAt} UTC"
            : $"❌ <b>Приглашение отклонено</b>\n\n@{resolvedUsername} отказался от приглашения.\n🕐 {resolvedAt} UTC";

        if (callbackQuery.Message != null)
        {
            try
            {
                await botClient.EditMessageText(
                    callbackQuery.Message.Chat.Id,
                    callbackQuery.Message.MessageId,
                    message,
                    parseMode: ParseMode.Html,
                    cancellationToken: cancellationToken);
            }
            catch (Exception ex)
            {
                _logger.LogWarning(ex, "Could not edit admin invitation message for {TelegramUserId}", userId);
            }
        }

        _auditService.Log(new AuditLogEntry
        {
            AdminUsername = invitation?.Username ?? "Unknown",
            TelegramUserId = userId,
            Action = accepted ? "admins.invitation.accept" : "admins.invitation.reject",
            Details = accepted
                ? "Приглашение администратора принято"
                : "Приглашение администратора отклонено",
            Outcome = "ok"
        });

        await botClient.AnswerCallbackQuery(
            callbackQuery.Id,
            accepted ? "Вы стали администратором." : "Приглашение отклонено.",
            cancellationToken: cancellationToken);
    }

    private async Task HandleMessageAsync(ITelegramBotClient botClient, Message message, CancellationToken cancellationToken)
    {
        var userId = message.From!.Id;
        var text = message.Text!;
        var args = text.Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (args.Length == 0)
            return;

        var command = args[0].Split('@')[0];
        if (string.Equals(command, "/start", StringComparison.OrdinalIgnoreCase) && args.Length >= 2)
        {
            await HandleAdminInvitationStartAsync(botClient, message, args[1], cancellationToken);
            return;
        }

        if (!_adminService.IsActiveAdmin(userId))
        {
            await botClient.SendMessage(
                message.Chat.Id,
                "You are not authorized to use this bot.",
                cancellationToken: cancellationToken);
            return;
        }

        switch (command)
        {
            case "/start":
                await _sessionCallbackHandler.SendMainMenuAsync(botClient, message.Chat.Id, cancellationToken);
                break;

            case "/tokens":
            case "/sessions":
                await _sessionCallbackHandler.SendSessionsAsync(botClient, message.Chat.Id, userId, 0, cancellationToken);
                break;

            case "/kill":
                if (args.Length < 2)
                {
                    await botClient.SendMessage(
                        message.Chat.Id,
                        "Usage: /kill `<guid>`",
                        parseMode: ParseMode.Markdown,
                        cancellationToken: cancellationToken);
                }
                else if (Guid.TryParse(args[1], out var tokenId))
                {
                    if (_tokenService.DeleteTokenByAdmin(tokenId, userId))
                    {
                        await botClient.SendMessage(
                            message.Chat.Id,
                            $"\u2705 Token `{tokenId}` revoked.",
                            parseMode: ParseMode.Markdown,
                            cancellationToken: cancellationToken);
                    }
                    else
                    {
                        await botClient.SendMessage(
                            message.Chat.Id,
                            $"\u274c Token `{tokenId}` not found or doesn't belong to you.",
                            parseMode: ParseMode.Markdown,
                            cancellationToken: cancellationToken);
                    }
                }
                else
                {
                    await botClient.SendMessage(
                        message.Chat.Id,
                        "Invalid GUID format.",
                        cancellationToken: cancellationToken);
                }
                break;

            case "/rename":
                if (args.Length < 3)
                {
                    await botClient.SendMessage(
                        message.Chat.Id,
                        "Usage: /rename `<guid>` `<new name>`",
                        parseMode: ParseMode.Markdown,
                        cancellationToken: cancellationToken);
                }
                else if (Guid.TryParse(args[1], out var renameTokenId))
                {
                    var newName = string.Join(" ", args.Skip(2));
                    if (_tokenService.RenameTokenByAdmin(renameTokenId, newName, userId))
                    {
                        await botClient.SendMessage(
                            message.Chat.Id,
                            $"\u2705 Token renamed to: {newName}",
                            cancellationToken: cancellationToken);
                    }
                    else
                    {
                        await botClient.SendMessage(
                            message.Chat.Id,
                            $"\u274c Token not found or doesn't belong to you.",
                            cancellationToken: cancellationToken);
                    }
                }
                else
                {
                    await botClient.SendMessage(
                        message.Chat.Id,
                        "Invalid GUID format.",
                        cancellationToken: cancellationToken);
                }
                break;

            case "/pending":
                var pending = _pendingAuthService.GetPendingByAdmin(userId);
                var psb = new StringBuilder();
                psb.AppendLine("*Your Pending Auth Requests:*\n");

                if (pending.Count == 0)
                {
                    psb.AppendLine("No pending requests.");
                }
                else
                {
                    foreach (var req in pending)
                    {
                        var age = (DateTime.UtcNow - req.CreatedAt).TotalMinutes;
                        psb.AppendLine($"`{req.RequestId}`");
                        psb.AppendLine($"  Nickname: {req.Nickname ?? "Unknown"}");
                        psb.AppendLine($"  Browser: {req.Browser ?? "Unknown"}");
                        psb.AppendLine($"  Age: {age:F1} minutes");
                        psb.AppendLine();
                    }
                }

                await botClient.SendMessage(
                    message.Chat.Id,
                    psb.ToString(),
                    parseMode: ParseMode.Markdown,
                    cancellationToken: cancellationToken);
                break;

            default:
                await botClient.SendMessage(
                    message.Chat.Id,
                    "Unknown command. Use /start to see available commands.",
                    cancellationToken: cancellationToken);
                break;
        }
    }

    public Task HandlePollingErrorAsync(ITelegramBotClient botClient, Exception exception, CancellationToken cancellationToken)
    {
        _logger.LogError(exception, "Telegram polling error");
        return Task.CompletedTask;
    }

    public Task HandleErrorAsync(ITelegramBotClient botClient, Exception exception, HandleErrorSource source, CancellationToken cancellationToken)
    {
        _logger.LogError(exception, "Telegram error from {Source}", source);
        return Task.CompletedTask;
    }
}
