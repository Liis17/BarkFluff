using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Users;

using Grpc.Core;

using DomainChat = BarkFluff.Messages.Domain.Chat;

namespace BarkFluff.Messages.Features.Shared;

/// <summary>
/// Состояние чата в списке пользователя: архив с авто-возвратом и снятие отметки «непрочитанный».
/// Единая точка правил для ListChats, GetChat, поиска и хендлеров чтения.
/// </summary>
public class ChatListStateService
{
    /// <summary>Максимум закреплённых чатов на пользователя.</summary>
    public const int MaxPinnedChats = 10;

    private readonly ChatsStorage _chatsStorage;
    private readonly MessageQueueSender _queueSender;

    public ChatListStateService(ChatsStorage chatsStorage, MessageQueueSender queueSender)
    {
        _chatsStorage = chatsStorage;
        _queueSender = queueSender;
    }

    /// <summary>
    /// Заглушённые чаты из Users. Если Users недоступен, возвращается пустой набор и Known=false:
    /// чат тогда считается не заглушённым, а ArchivedAt в БД не сбрасывается.
    /// </summary>
    public static async Task<MutedChats> GetMutedChatsAsync(
        UsersServerApi.UsersServerApiClient usersClient,
        long userId,
        IReadOnlyCollection<Guid> chatIds,
        CancellationToken cancellationToken)
    {
        if (chatIds.Count == 0)
            return new MutedChats(new HashSet<Guid>(), Known: true);

        try
        {
            var response = await usersClient.GetMutedChatIdsAsync(
                new GetMutedChatIdsRequest
                {
                    UserId = userId,
                    ChatIds = { chatIds.Select(id => id.ToString()) },
                },
                cancellationToken: cancellationToken);

            var muted = response.MutedChatIds
                .Where(id => Guid.TryParse(id, out _))
                .Select(Guid.Parse)
                .ToHashSet();
            return new MutedChats(muted, Known: true);
        }
        catch (RpcException ex) when (ex.StatusCode is
            StatusCode.Unavailable or StatusCode.DeadlineExceeded or StatusCode.ResourceExhausted)
        {
            // Список чатов остаётся доступен: без mute-статусов все чаты считаются не заглушёнными.
            return new MutedChats(new HashSet<Guid>(), Known: false);
        }
    }

    /// <summary>
    /// Чат в архиве, если ArchivedAt задан и он не возвращён: возврат происходит при видимом сообщении
    /// новее ArchivedAt и только для чата без mute.
    /// </summary>
    public static bool IsArchived(DomainChat chat, IReadOnlySet<Guid> mutedChatIds) =>
        chat.MemberArchivedAt is not null
        && !(chat.HasMessageAfterArchive && !mutedChatIds.Contains(chat.Id));

    public static void ApplyArchived(IEnumerable<DomainChat> chats, IReadOnlySet<Guid> mutedChatIds)
    {
        foreach (var chat in chats)
            chat.Archived = IsArchived(chat, mutedChatIds);
    }

    /// <summary>
    /// Сбрасывает ArchivedAt у чатов, вернувшихся из архива, одним пакетным обновлением и рассылает
    /// новое состояние. Вызывать только когда mute-статусы получены (Known=true).
    /// </summary>
    public async Task ReturnFromArchiveAsync(
        IEnumerable<DomainChat> chats,
        long userId,
        IReadOnlySet<Guid> mutedChatIds,
        CancellationToken cancellationToken)
    {
        var returned = chats
            .Where(chat => chat.MemberArchivedAt is not null
                && chat.HasMessageAfterArchive
                && !mutedChatIds.Contains(chat.Id))
            .ToList();
        if (returned.Count == 0)
            return;

        await _chatsStorage.ResetArchivedAtAsync(userId, returned.Select(chat => chat.Id).ToList(), cancellationToken);

        foreach (var chat in returned)
        {
            await _queueSender.SendChatListStateChanged(
                userId, chat.Id, archived: false, chat.MemberPinnedAt, chat.MemberMarkedUnread);
        }
    }

    /// <summary>
    /// Снимает отметку «непрочитанный» при чтении чата и рассылает новое состояние, если отметка была.
    /// </summary>
    public async Task ClearMarkedUnreadAsync(
        long userId,
        IReadOnlyCollection<Guid> chatIds,
        CancellationToken cancellationToken)
    {
        var changed = await _chatsStorage.ClearMarkedUnreadAsync(userId, chatIds, cancellationToken);

        foreach (var member in changed)
        {
            await _queueSender.SendChatListStateChanged(
                userId, member.ChatId, member.ArchivedAt is not null, member.PinnedAt, markedUnread: false);
        }
    }
}

/// <summary>Результат запроса заглушённых чатов; Known=false означает недоступность Users.</summary>
public sealed record MutedChats(IReadOnlySet<Guid> Muted, bool Known);
