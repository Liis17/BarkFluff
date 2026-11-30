using Barkfluff.AdminPanel.Models;

using Microsoft.Extensions.Options;

using System.Net;

using Telegram.Bot;
using Telegram.Bot.Types;
using Telegram.Bot.Types.Enums;
using Telegram.Bot.Types.ReplyMarkups;

namespace Barkfluff.AdminPanel.Services;

internal sealed class SessionCallbackHandler
{
    private readonly TokenService _tokenService;
    private readonly IOptions<AuthSettings> _authSettings;

    public SessionCallbackHandler(TokenService tokenService, IOptions<AuthSettings> authSettings)
    {
        _tokenService = tokenService;
        _authSettings = authSettings;
    }

    public async Task HandleAsync(
        ITelegramBotClient botClient,
        CallbackQuery callbackQuery,
        long userId,
        string data,
        CancellationToken cancellationToken)
    {
        var parts = data.Split(':');
        if (parts.Length == 3 && parts[0] == "session")
        {
            await HandleSessionCallbackAsync(botClient, callbackQuery, userId, parts[1], parts[2], cancellationToken);
            return;
        }

        if (data == "menu:sessions")
        {
            await SendSessionsAsync(botClient, callbackQuery.Message!.Chat.Id, userId, 0, cancellationToken, callbackQuery.Message.MessageId);
            await botClient.AnswerCallbackQuery(callbackQuery.Id, cancellationToken: cancellationToken);
            return;
        }

        if (data == "menu:home")
        {
            await SendMainMenuAsync(botClient, callbackQuery.Message!.Chat.Id, cancellationToken, callbackQuery.Message.MessageId);
            await botClient.AnswerCallbackQuery(callbackQuery.Id, cancellationToken: cancellationToken);
            return;
        }
    }

    private async Task HandleSessionCallbackAsync(
        ITelegramBotClient botClient,
        CallbackQuery callbackQuery,
        long userId,
        string action,
        string value,
        CancellationToken cancellationToken)
    {
        var chatId = callbackQuery.Message!.Chat.Id;

        if (action == "list" && int.TryParse(value, out var page))
        {
            await SendSessionsAsync(botClient, chatId, userId, Math.Max(page, 0), cancellationToken, callbackQuery.Message.MessageId);
            await botClient.AnswerCallbackQuery(callbackQuery.Id, cancellationToken: cancellationToken);
            return;
        }

        if (!Guid.TryParse(value, out var tokenId))
        {
            await botClient.AnswerCallbackQuery(callbackQuery.Id, "Некорректная сессия.", showAlert: true, cancellationToken: cancellationToken);
            return;
        }

        var token = _tokenService.GetToken(tokenId);
        if (token?.ApprovedByTelegramUserId != userId)
        {
            await botClient.AnswerCallbackQuery(callbackQuery.Id, "Сессия не найдена или вам не принадлежит.", showAlert: true, cancellationToken: cancellationToken);
            return;
        }

        if (action == "view")
        {
            await ShowSessionAsync(botClient, chatId, token, cancellationToken, callbackQuery.Message.MessageId);
            await botClient.AnswerCallbackQuery(callbackQuery.Id, cancellationToken: cancellationToken);
            return;
        }

        if (action == "confirm")
        {
            var text = $"⚠️ <b>Завершить сессию?</b>\n\n" +
                       $"🖥 {WebUtility.HtmlEncode(token.Name)}\n" +
                       $"🌐 {WebUtility.HtmlEncode(token.IpAddress ?? "IP неизвестен")}\n\n" +
                       "Браузер с этой сессией сразу потеряет доступ к панели.";
            var keyboard = new InlineKeyboardMarkup(new[]
            {
                new[]
                {
                    InlineKeyboardButton.WithCallbackData("🛑 Да, завершить", $"session:revoke:{token.Id}"),
                    InlineKeyboardButton.WithCallbackData("Назад", $"session:view:{token.Id}")
                }
            });
            await botClient.EditMessageText(chatId, callbackQuery.Message.MessageId, text, parseMode: ParseMode.Html, replyMarkup: keyboard, cancellationToken: cancellationToken);
            await botClient.AnswerCallbackQuery(callbackQuery.Id, cancellationToken: cancellationToken);
            return;
        }

        if (action == "revoke")
        {
            _tokenService.DeleteTokenByAdmin(tokenId, userId);
            var text = $"✅ <b>Сессия завершена</b>\n\n" +
                       $"🖥 {WebUtility.HtmlEncode(token.Name)}\n" +
                       "Доступ из этого браузера отозван.";
            var keyboard = new InlineKeyboardMarkup(
                InlineKeyboardButton.WithCallbackData("← К списку сессий", "session:list:0"));
            await botClient.EditMessageText(chatId, callbackQuery.Message.MessageId, text, parseMode: ParseMode.Html, replyMarkup: keyboard, cancellationToken: cancellationToken);
            await botClient.AnswerCallbackQuery(callbackQuery.Id, "Сессия завершена.", cancellationToken: cancellationToken);
        }
    }

    public async Task SendMainMenuAsync(ITelegramBotClient botClient, ChatId chatId, CancellationToken cancellationToken, int? messageId = null)
    {
        const string text = "🛡 <b>BarkFluff Admin Panel</b>\n\n" +
                            "Через бота можно подтверждать вход и управлять своими активными сессиями.";
        var keyboard = new InlineKeyboardMarkup(
            InlineKeyboardButton.WithCallbackData("🖥 Мои сессии", "menu:sessions"));

        if (messageId.HasValue)
        {
            await botClient.EditMessageText(chatId, messageId.Value, text, parseMode: ParseMode.Html, replyMarkup: keyboard, cancellationToken: cancellationToken);
        }
        else
        {
            await botClient.SendMessage(chatId, text, parseMode: ParseMode.Html, replyMarkup: keyboard, cancellationToken: cancellationToken);
        }
    }

    public async Task SendSessionsAsync(ITelegramBotClient botClient, ChatId chatId, long userId, int page, CancellationToken cancellationToken, int? messageId = null)
    {
        const int pageSize = 8;
        var tokens = _tokenService.GetActiveTokensByAdmin(userId);
        var pageCount = Math.Max(1, (int)Math.Ceiling(tokens.Count / (double)pageSize));
        page = Math.Min(page, pageCount - 1);
        var pageTokens = tokens.Skip(page * pageSize).Take(pageSize).ToList();

        var rows = pageTokens
            .Select(token => new[]
            {
                InlineKeyboardButton.WithCallbackData(
                    $"🖥 {Truncate(token.Name, 28)} · {FormatDate(token.LastActivity)}",
                    $"session:view:{token.Id}")
            })
            .ToList();

        var navigation = new List<InlineKeyboardButton>();
        if (page > 0)
            navigation.Add(InlineKeyboardButton.WithCallbackData("←", $"session:list:{page - 1}"));
        navigation.Add(InlineKeyboardButton.WithCallbackData("🔄 Обновить", $"session:list:{page}"));
        if (page < pageCount - 1)
            navigation.Add(InlineKeyboardButton.WithCallbackData("→", $"session:list:{page + 1}"));
        rows.Add(navigation.ToArray());
        rows.Add(new[] { InlineKeyboardButton.WithCallbackData("🏠 Меню", "menu:home") });

        var text = tokens.Count == 0
            ? "🖥 <b>Мои сессии</b>\n\nАктивных сессий нет."
            : $"🖥 <b>Мои сессии</b>\n\nАктивно: {tokens.Count}. Выберите сессию, чтобы посмотреть детали или завершить её.\nСтраница {page + 1} из {pageCount}.";
        var keyboard = new InlineKeyboardMarkup(rows);

        if (messageId.HasValue)
        {
            await botClient.EditMessageText(chatId, messageId.Value, text, parseMode: ParseMode.Html, replyMarkup: keyboard, cancellationToken: cancellationToken);
        }
        else
        {
            await botClient.SendMessage(chatId, text, parseMode: ParseMode.Html, replyMarkup: keyboard, cancellationToken: cancellationToken);
        }
    }

    private async Task ShowSessionAsync(ITelegramBotClient botClient, ChatId chatId, AuthToken token, CancellationToken cancellationToken, int messageId)
    {
        var expiresAt = token.LastActivity.AddDays(_authSettings.Value.TokenExpirationDays);
        var text = $"🖥 <b>Сессия</b>\n\n" +
                   $"<b>Название:</b> {WebUtility.HtmlEncode(token.Name)}\n" +
                   $"<b>IP:</b> {WebUtility.HtmlEncode(token.IpAddress ?? "Неизвестен")}\n" +
                   $"<b>Создана:</b> {FormatDate(token.CreatedAt)} UTC\n" +
                   $"<b>Активность:</b> {FormatDate(token.LastActivity)} UTC\n" +
                   $"<b>Истечёт:</b> {FormatDate(expiresAt)} UTC";
        var keyboard = new InlineKeyboardMarkup(new[]
        {
            new[] { InlineKeyboardButton.WithCallbackData("🛑 Завершить сессию", $"session:confirm:{token.Id}") },
            new[] { InlineKeyboardButton.WithCallbackData("← К списку", "session:list:0") }
        });
        await botClient.EditMessageText(chatId, messageId, text, parseMode: ParseMode.Html, replyMarkup: keyboard, cancellationToken: cancellationToken);
    }

    private static string FormatDate(DateTime value) => value.ToString("dd.MM.yyyy HH:mm");

    private static string Truncate(string value, int maxLength) =>
        value.Length <= maxLength ? value : value[..(maxLength - 1)] + "…";
}
