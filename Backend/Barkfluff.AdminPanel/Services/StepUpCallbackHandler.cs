using Barkfluff.AdminPanel.Models;

using System.Net;

using Telegram.Bot;
using Telegram.Bot.Types;
using Telegram.Bot.Types.Enums;

namespace Barkfluff.AdminPanel.Services;

internal sealed class StepUpCallbackHandler
{
    private readonly StepUpService _stepUpService;
    private readonly AuditService _auditService;
    private readonly AdminService _adminService;
    private readonly ILogger _logger;

    public StepUpCallbackHandler(
        StepUpService stepUpService,
        AuditService auditService,
        AdminService adminService,
        ILogger logger)
    {
        _stepUpService = stepUpService;
        _auditService = auditService;
        _adminService = adminService;
        _logger = logger;
    }

    public async Task HandleAsync(
        ITelegramBotClient botClient,
        CallbackQuery callbackQuery,
        long userId,
        string confirmationId,
        string action,
        CancellationToken cancellationToken)
    {
        var request = _stepUpService.GetRequest(confirmationId);
        if (request == null || request.Status != StepUpStatus.Pending)
        {
            await botClient.AnswerCallbackQuery(
                callbackQuery.Id,
                "Подтверждение устарело или уже обработано.",
                cancellationToken: cancellationToken);
            return;
        }

        if (request.TargetTelegramUserId != userId)
        {
            await botClient.AnswerCallbackQuery(
                callbackQuery.Id,
                "Это подтверждение адресовано другому администратору.",
                showAlert: true,
                cancellationToken: cancellationToken);
            return;
        }

        if (action is not ("approve" or "reject"))
        {
            await botClient.AnswerCallbackQuery(
                callbackQuery.Id,
                "Неизвестное действие.",
                showAlert: true,
                cancellationToken: cancellationToken);
            return;
        }

        var approved = action == "approve";
        var resolved = _stepUpService.Resolve(confirmationId, approved ? StepUpStatus.Approved : StepUpStatus.Rejected, userId);
        if (!resolved)
        {
            await botClient.AnswerCallbackQuery(
                callbackQuery.Id,
                "Подтверждение устарело или уже обработано.",
                cancellationToken: cancellationToken);
            return;
        }

        _auditService.Log(new AuditLogEntry
        {
            AdminUsername = _adminService.GetRecord(userId)?.Username ?? "Unknown",
            TelegramUserId = userId,
            Action = request.ActionKey,
            Details = StepUpActions.AuditDetails(request.ActionKey, request.Params),
            IpAddress = request.IpAddress,
            ConfirmationId = confirmationId,
            Outcome = approved ? "approved" : "rejected"
        });

        var title = WebUtility.HtmlEncode(StepUpActions.Title(request.ActionKey));
        var time = DateTime.UtcNow.ToString("yyyy-MM-dd HH:mm:ss");
        var resultMsg = approved
            ? $"✅ <b>Действие подтверждено</b>\n\n⚡ {title}\n🕐 {time} UTC"
            : $"❌ <b>Действие отклонено</b>\n\n⚡ {title}\n🕐 {time} UTC";

        try
        {
            await botClient.EditMessageText(
                callbackQuery.Message!.Chat.Id,
                callbackQuery.Message.MessageId,
                resultMsg,
                parseMode: ParseMode.Html,
                cancellationToken: cancellationToken);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Could not edit step-up message for admin {AdminId}", userId);
        }

        await botClient.AnswerCallbackQuery(
            callbackQuery.Id,
            approved ? "Подтверждено!" : "Отклонено.",
            cancellationToken: cancellationToken);
    }
}
