using System.Diagnostics;
using System.Text.Json;

using BarkFluff.GrpcServer.Tracing;
using BarkFluff.Messages.Domain;
using BarkFluff.Shared.Queue.Messages;

using Microsoft.EntityFrameworkCore;
using Npgsql.EntityFrameworkCore.PostgreSQL;

namespace BarkFluff.Messages.Persistence.Services;

public class ChatsStorage
{
    private readonly MessagesContext _context;

    public ChatsStorage(MessagesContext context)
    {
        _context = context;
    }

    public async Task<List<Chat>> GetDmChatsWithUser(long userId)
    {
        var chats = await _context.Chats
            .Include(x => x.Members)
            .Where(x => x.IsGroupChat == false
                        && x.Members!.Any(m => m.UserId == userId)).ToListAsync();

        return chats;
    }

    public async Task<List<Chat>> GetUserChats(long userId, int skip, int count)
    {
        // PRIVATE чаты не имеют обычных Message: их активность и unread считаются
        // только по EncryptedMessages, не раскрывая ciphertext в списке.
        var chats = await _context
            .Chats
            .AsNoTracking()
            .Include(x => x.Members)
            .Where(x => x.Members!.Any(m => m.UserId == userId)
                || (x.Type == ChatType.Private
                    && x.PrivateInviteState == PrivateChatInviteState.Pending
                    && (x.PrivateUserLowId == userId || x.PrivateUserHighId == userId)))
            .Where(c => c.Type == ChatType.Private || _context.Messages.Any(m => m.ChatId == c.Id && !m.IsDeleted))
            .Select(c => new
            {
                Chat = c,
                MemberHiddenAt = c.Members!.Where(m => m.UserId == userId).Select(m => m.HiddenAt).FirstOrDefault(),
                MemberArchivedAt = c.Members!.Where(m => m.UserId == userId).Select(m => m.ArchivedAt).FirstOrDefault(),
                MemberPinnedAt = c.Members!.Where(m => m.UserId == userId).Select(m => m.PinnedAt).FirstOrDefault(),
                MemberMarkedUnread = c.Members!.Where(m => m.UserId == userId).Select(m => m.MarkedUnread).FirstOrDefault(),
                LastActivityAt = c.Type == ChatType.Private
                    ? _context.EncryptedMessages
                        .Where(m => m.ChatId == c.Id && !m.IsDeleted)
                        .Max(m => (DateTime?)m.SentAt) ?? c.CreatedAt
                    : _context.Messages
                        .Where(m => m.ChatId == c.Id && !m.IsDeleted)
                        .Max(m => (DateTime?)m.SentAt) ?? c.CreatedAt,
                // Архивный чат возвращается, если появилось видимое входящее сообщение новее ArchivedAt.
                // NULL ArchivedAt даёт NULL в сравнении, то есть false.
                HasMessageAfterArchive = c.Type == ChatType.Private
                    ? _context.EncryptedMessages.Any(m => m.ChatId == c.Id && !m.IsDeleted && m.SenderId != userId
                        && m.SentAt > c.Members!.Where(x => x.UserId == userId).Select(x => x.ArchivedAt).FirstOrDefault())
                    : _context.Messages.Any(m => m.ChatId == c.Id && !m.IsDeleted && m.SenderId != userId
                        && m.SentAt > c.Members!.Where(x => x.UserId == userId).Select(x => x.ArchivedAt).FirstOrDefault()),
            })
            // DeleteChat: чат скрыт у этого пользователя, пока после HiddenAt не появится
            // новое сообщение — тогда чат "воскресает" в списке без отдельного unhide-действия.
            .Where(x => x.MemberHiddenAt == null || x.LastActivityAt > x.MemberHiddenAt)
            // Закреплённые чаты идут первыми (по PinnedAt desc), далее прежний порядок по активности.
            // Сортировка в БД до Skip/Take, поэтому пагинация остаётся согласованной.
            .OrderByDescending(x => x.MemberPinnedAt != null)
            .ThenByDescending(x => x.MemberPinnedAt)
            .ThenByDescending(x => x.LastActivityAt)
            .ThenBy(x => x.Chat.Id)
            .Skip(skip)
            .Take(count)
            .Select(c => new Chat
            {
                Id = c.Chat.Id,
                Title = c.Chat.Title,
                Picture = c.Chat.Picture,
                IsGroupChat = c.Chat.IsGroupChat,
                Members = c.Chat.Members,
                Type = c.Chat.Type,
                KdfSalt = c.Chat.KdfSalt,
                PassphraseVerifier = c.Chat.PassphraseVerifier,
                CreatedAt = c.Chat.CreatedAt,
                PrivateUserLowId = c.Chat.PrivateUserLowId,
                PrivateUserHighId = c.Chat.PrivateUserHighId,
                PrivateInviteState = c.Chat.PrivateInviteState,
                IsFederated = c.Chat.IsFederated,
                LastActivityAt = c.LastActivityAt,
                MemberArchivedAt = c.MemberArchivedAt,
                MemberPinnedAt = c.MemberPinnedAt,
                MemberMarkedUnread = c.MemberMarkedUnread,
                HasMessageAfterArchive = c.HasMessageAfterArchive,
                CountUnread = c.Chat.Type == ChatType.Private
                    ? _context.EncryptedMessages.Count(m =>
                        m.ChatId == c.Chat.Id && !m.IsDeleted && m.SenderId != userId &&
                        m.Id > _context.PrivateChatReadStates
                            .Where(s => s.ChatId == c.Chat.Id && s.UserId == userId)
                            .Select(s => s.LastReadMessageId)
                            .FirstOrDefault())
                    : _context.Messages.Count(m => m.ChatId == c.Chat.Id && !m.IsDeleted && !m.ReadBy.Contains(userId)),
                FirstUnreadMessageId = c.Chat.Type == ChatType.Private
                    ? _context.EncryptedMessages
                        .Where(m => m.ChatId == c.Chat.Id && !m.IsDeleted && m.SenderId != userId &&
                            m.Id > _context.PrivateChatReadStates
                                .Where(s => s.ChatId == c.Chat.Id && s.UserId == userId)
                                .Select(s => s.LastReadMessageId)
                                .FirstOrDefault())
                        .Min(m => (long?)m.Id)
                    : _context.Messages
                        .Where(m => m.ChatId == c.Chat.Id && !m.IsDeleted && !m.ReadBy.Contains(userId))
                        .Min(m => (long?)m.Id),
                LastMessage = c.Chat.Type == ChatType.Private
                    ? null
                    : _context.Messages
                        .Where(m => m.ChatId == c.Chat.Id && !m.IsDeleted)
                        .OrderByDescending(m => m.SentAt)
                        .FirstOrDefault()
            })
            .ToListAsync();

        // Pending private chats have only the initiator in ChatMembers. Add the
        // peer to the response model so clients can resolve its title/avatar.
        foreach (var chat in chats.Where(c => c.Type == ChatType.Private && !c.IsGroupChat))
        {
            if (chat.PrivateInviteState != PrivateChatInviteState.Accepted && chat.Members is { Count: 1 })
            {
                chat.PrivateInviterUserId = chat.Members[0].UserId;
            }

            var peerId = chat.PrivateUserLowId == userId ? chat.PrivateUserHighId : chat.PrivateUserLowId;
            if (peerId.HasValue && chat.Members?.All(m => m.UserId != peerId.Value) == true)
            {
                chat.Members.Add(new ChatMember { UserId = peerId.Value, JoinedAt = chat.CreatedAt });
            }
        }

        return chats;
    }

    public async Task<Chat?> GetVisibleUserChat(long userId, Guid chatId, CancellationToken cancellationToken = default)
    {
        var chats = await GetVisibleUserChatsByIds(userId, [chatId], cancellationToken);
        return chats.FirstOrDefault();
    }

    public async Task<List<Chat>> GetVisibleUserChatsByIds(
        long userId,
        IReadOnlyCollection<Guid> chatIds,
        CancellationToken cancellationToken = default)
    {
        if (chatIds.Count == 0)
            return [];

        var ids = chatIds.Distinct().ToArray();
        var chats = await BuildVisibleUserChatProjection(userId)
            .Where(chat => ids.Contains(chat.Id))
            .ToListAsync(cancellationToken);
        AddPendingPrivateChatPeers(chats, userId);

        var order = ids.Select((id, index) => (id, index)).ToDictionary(item => item.id, item => item.index);
        return chats.OrderBy(chat => order[chat.Id]).ToList();
    }

    public async Task<List<ChatPeerIdentity>> GetVisibleChatPeerIdentities(
        long userId,
        CancellationToken cancellationToken = default)
    {
        var identities = await GetVisibleUserChatEntities(userId)
            .Where(chat => !chat.IsGroupChat)
            .Select(chat => new
            {
                LocalUserId = chat.Type == ChatType.Private && chat.PrivateInviteState != PrivateChatInviteState.Accepted
                    ? chat.PrivateUserLowId == userId ? chat.PrivateUserHighId : chat.PrivateUserLowId
                    : chat.Members!.Where(member => member.UserId.HasValue && member.UserId != userId)
                        .Select(member => member.UserId).FirstOrDefault(),
                PeerUuid = chat.Members!.Where(member => !member.UserId.HasValue && member.UserUuid.HasValue)
                    .Select(member => member.UserUuid).FirstOrDefault(),
            })
            .Where(identity => identity.LocalUserId.HasValue || identity.PeerUuid.HasValue)
            .Distinct()
            .ToListAsync(cancellationToken);

        return identities.Select(identity => new ChatPeerIdentity(identity.LocalUserId, identity.PeerUuid)).ToList();
    }

    public Task<List<Guid>> SearchVisibleUserChatIds(
        long userId,
        string query,
        IReadOnlyCollection<long> matchedPeerUserIds,
        IReadOnlyCollection<Guid> matchedPeerUuids,
        bool includeSavedMessages,
        Guid? afterChatId,
        int take,
        CancellationToken cancellationToken = default)
    {
        var pattern = $"%{EscapeLikePattern(query)}%";
        var userIds = matchedPeerUserIds.Distinct().ToArray();
        var peerUuids = matchedPeerUuids.Distinct().ToArray();
        var chats = GetVisibleUserChatEntities(userId)
            .Where(chat =>
                chat.IsGroupChat && chat.Title != null && EF.Functions.ILike(chat.Title, pattern, "\\")
                || !chat.IsGroupChat && (
                    userIds.Length > 0 && (
                        chat.Members!.Any(member => member.UserId.HasValue && member.UserId != userId && userIds.Contains(member.UserId.Value))
                        || chat.Type == ChatType.Private
                            && chat.PrivateInviteState != PrivateChatInviteState.Accepted
                            && ((chat.PrivateUserLowId == userId && chat.PrivateUserHighId.HasValue && userIds.Contains(chat.PrivateUserHighId.Value))
                                || (chat.PrivateUserHighId == userId && chat.PrivateUserLowId.HasValue && userIds.Contains(chat.PrivateUserLowId.Value))))
                    || peerUuids.Length > 0 && chat.Members!.Any(member =>
                        !member.UserId.HasValue && member.UserUuid.HasValue && peerUuids.Contains(member.UserUuid.Value))
                    || includeSavedMessages && chat.Type == ChatType.Regular && chat.Members!.Any()
                        && chat.Members.All(member => member.UserId == userId)));

        if (afterChatId.HasValue)
            chats = chats.Where(chat => chat.Id.CompareTo(afterChatId.Value) > 0);

        return chats.OrderBy(chat => chat.Id).Take(take).Select(chat => chat.Id).ToListAsync(cancellationToken);
    }

    public async Task<Guid?> GetUserChatIdWithPerson(
        long person,
        long userId,
        CancellationToken cancellationToken = default)
    {
        if (person == userId)
        {
            // Самочат: ищем личный чат, где оба участника — один и тот же пользователь
            return await _context.Chats
                .Where(x => !x.IsGroupChat
                            && x.Type == ChatType.Regular
                            && x.Members!.Count == 2
                            && x.Members!.All(m => m.UserId == userId))
                .Select(c => new
                {
                    c.Id,
                    LastMessageSentAt = _context.Messages
                        .Where(m => m.ChatId == c.Id && !m.IsDeleted)
                        .Max(m => (DateTime?)m.SentAt)
                })
                .OrderByDescending(x => x.LastMessageSentAt)
                .ThenBy(x => x.Id)
                .Select(x => (Guid?)x.Id)
                .FirstOrDefaultAsync(cancellationToken);
        }

        return await _context.Chats
            .Where(x => !x.IsGroupChat
                        && x.Type == ChatType.Regular
                        && x.Members!.Count == 2
                        && x.Members!.Any(m => m.UserId == person)
                        && x.Members!.Any(m => m.UserId == userId))
            .Select(c => new
            {
                c.Id,
                LastMessageSentAt = _context.Messages
                    .Where(m => m.ChatId == c.Id && !m.IsDeleted)
                    .Max(m => (DateTime?)m.SentAt)
            })
            .OrderByDescending(x => x.LastMessageSentAt)
            .ThenBy(x => x.Id)
            .Select(x => (Guid?)x.Id)
            .FirstOrDefaultAsync(cancellationToken);
    }

    public async Task<bool> CheckAccessToChat(
        Guid chatId,
        long userId,
        CancellationToken cancellationToken = default)
    {
        return await _context.ChatMembers
            .AnyAsync(m => m.ChatId == chatId && m.UserId == userId, cancellationToken);
    }

    public Task<Chat?> GetChatForUser(
        Guid chatId,
        long userId,
        CancellationToken cancellationToken = default) =>
        _context.Chats
            .Include(chat => chat.Members)
            .FirstOrDefaultAsync(chat => chat.Id == chatId && chat.Members!.Any(member => member.UserId == userId), cancellationToken);

    public async Task<List<Guid>> GetMemberChatIds(long userId, List<Guid> chatIds)
    {
        return await _context.ChatMembers
            .Where(m => m.UserId == userId && chatIds.Contains(m.ChatId))
            .Select(m => m.ChatId)
            .Distinct()
            .ToListAsync();
    }

    public async Task<int> GetTotalUserChats(long userId)
    {
        // Пустой PRIVATE чат — полноценный объект списка: он нужен создателю
        // до принятия инвайта и для идемпотентного повторного открытия.
        var count = await _context.Chats
            .Where(x => (x.Members.Any(c => c.UserId == userId)
                    || (x.Type == ChatType.Private
                        && x.PrivateInviteState == PrivateChatInviteState.Pending
                        && (x.PrivateUserLowId == userId || x.PrivateUserHighId == userId))) &&
                (x.Type == ChatType.Private || _context.Messages.Any(m => m.ChatId == x.Id && !m.IsDeleted)))
            // DeleteChat: то же правило видимости, что и в GetUserChats — иначе total_count
            // разойдётся со страницами списка.
            .Where(x =>
                x.Members.Where(m => m.UserId == userId).Select(m => m.HiddenAt).FirstOrDefault() == null
                || (x.Type == ChatType.Private
                    ? _context.EncryptedMessages.Any(m => m.ChatId == x.Id && !m.IsDeleted &&
                        m.SentAt > x.Members.Where(mm => mm.UserId == userId).Select(mm => mm.HiddenAt).FirstOrDefault())
                    : _context.Messages.Any(m => m.ChatId == x.Id && !m.IsDeleted &&
                        m.SentAt > x.Members.Where(mm => mm.UserId == userId).Select(mm => mm.HiddenAt).FirstOrDefault())))
            .CountAsync();

        return count;
    }

    public async Task<List<ChatMember>> GetChatMembers(
        Guid chatId,
        int skip,
        int count,
        CancellationToken cancellationToken = default)
    {
        var members = await _context
            .ChatMembers
            .Where(x => x.ChatId == chatId)
            .OrderBy(x => x.UserId)
            .Skip(skip)
            .Take(count)
            .ToListAsync(cancellationToken);

        return members;
    }

    public async Task<int> GetTotalChatMembers(Guid chatId)
    {
        return await _context.ChatMembers.CountAsync(x => x.ChatId == chatId);
    }

    public async Task<Chat> CreatePersonChat(
        long userId,
        long personId,
        CancellationToken cancellationToken = default)
    {
        var chat = new Chat()
        {
            Members = new List<ChatMember>()
            {
                new() { UserId = userId, JoinedAt = DateTime.UtcNow },
                new ChatMember() { UserId = personId, JoinedAt = DateTime.UtcNow }
            },

            IsGroupChat = false
        };

        var result = await _context.Chats.AddAsync(chat, cancellationToken);

        await _context.SaveChangesAsync(cancellationToken);

        return result.Entity;
    }

    public async Task<PrivateChatCreationResult> CreatePrivateChat(
        long initiatorUserId,
        long peerUserId,
        byte[] kdfSalt,
        byte[] passphraseVerifier)
    {
        var lowUserId = Math.Min(initiatorUserId, peerUserId);
        var highUserId = Math.Max(initiatorUserId, peerUserId);

        var existing = await FindPrivateChatAsync(lowUserId, highUserId);
        if (existing is not null)
        {
            return new PrivateChatCreationResult(existing, false);
        }

        var chat = new Chat
        {
            IsGroupChat = false,
            Type = ChatType.Private,
            KdfSalt = kdfSalt,
            PassphraseVerifier = passphraseVerifier,
            PrivateUserLowId = lowUserId,
            PrivateUserHighId = highUserId,
            PrivateInviteState = PrivateChatInviteState.Pending,
            Members = new List<ChatMember>
            {
                new() { UserId = initiatorUserId, JoinedAt = DateTime.UtcNow }
            }
        };

        await _context.Chats.AddAsync(chat);
        try
        {
            await _context.SaveChangesAsync();
            return new PrivateChatCreationResult(chat, true);
        }
        catch (DbUpdateException)
        {
            // Уникальный индекс пары устраняет гонку двух одновременных Create.
            _context.Entry(chat).State = EntityState.Detached;
            foreach (var member in chat.Members)
            {
                _context.Entry(member).State = EntityState.Detached;
            }

            existing = await FindPrivateChatAsync(lowUserId, highUserId);
            if (existing is not null)
            {
                return new PrivateChatCreationResult(existing, false);
            }

            throw;
        }
    }

    public async Task<Chat> AcceptPrivateChat(Guid chatId, long inviteeUserId)
    {
        var chat = await _context.Chats
            .Include(x => x.Members)
            .FirstAsync(x => x.Id == chatId);

        if (chat.Members?.All(m => m.UserId != inviteeUserId) == true)
        {
            chat.Members.Add(new ChatMember { ChatId = chatId, UserId = inviteeUserId, JoinedAt = DateTime.UtcNow });
        }

        chat.PrivateInviteState = PrivateChatInviteState.Accepted;

        if (!await _context.PrivateChatReadStates.AnyAsync(s => s.ChatId == chatId && s.UserId == inviteeUserId))
        {
            await _context.PrivateChatReadStates.AddAsync(new PrivateChatReadState
            {
                ChatId = chatId,
                UserId = inviteeUserId,
            });
        }

        await _context.SaveChangesAsync();
        return chat;
    }

    public async Task<Chat> RejectPrivateChat(Guid chatId)
    {
        var chat = await _context.Chats
            .Include(x => x.Members)
            .FirstAsync(x => x.Id == chatId);

        chat.PrivateInviteState = PrivateChatInviteState.Rejected;
        await _context.SaveChangesAsync();
        return chat;
    }

    private Task<Chat?> FindPrivateChatAsync(long lowUserId, long highUserId)
    {
        return _context.Chats
            .Include(x => x.Members)
            .FirstOrDefaultAsync(x => x.Type == ChatType.Private &&
                x.PrivateUserLowId == lowUserId && x.PrivateUserHighId == highUserId);
    }

    public async Task<ChatMember> AddChatMember(Guid chatId, long userId)
    {
        var member = new ChatMember
        {
            ChatId = chatId,
            UserId = userId,
            JoinedAt = DateTime.UtcNow
        };

        await _context.ChatMembers.AddAsync(member);
        await _context.SaveChangesAsync();
        return member;
    }

    public async Task DeleteChat(Guid chatId)
    {
        var chat = await _context.Chats.FirstOrDefaultAsync(x => x.Id == chatId);
        if (chat == null) return;

        _context.Chats.Remove(chat);
        await _context.SaveChangesAsync();
    }

    public async Task<Chat> CreateGroupChat(List<long> members, string title, string? picture)
    {
        var chat = new Chat()
        {
            IsGroupChat = true,
            Title = title,
            Picture = picture,
            Members = members.Select(x => new ChatMember() { UserId = x, JoinedAt = DateTime.UtcNow })
                .ToList()
        };

        var result = await _context.Chats.AddAsync(chat);

        await _context.SaveChangesAsync();

        return result.Entity;
    }

    public async Task CreateGroupChatInfo(GroupChatInfo groupChatInfo)
    {
        await _context.GroupChatInfos.AddAsync(groupChatInfo);
        await _context.SaveChangesAsync();
    }

    public async Task<GroupChatInfo?> GetGroupChatInfo(Guid chatId)
    {
        return await _context.GroupChatInfos.FirstOrDefaultAsync(x => x.ChatId == chatId);
    }

    public async Task<Chat?> GetChat(Guid chatId, CancellationToken cancellationToken = default)
    {
        return await _context
            .Chats
            .Include(x => x.Members)
            .FirstOrDefaultAsync(x => x.Id == chatId, cancellationToken);
    }

    public async Task UpdateGroupChat(Guid chatId, string? title, string? picture)
    {
        var chat = await _context.Chats.FirstOrDefaultAsync(x => x.Id == chatId);
        if (chat is null)
        {
            return;
        }

        if (title is not null)
        {
            chat.Title = title;
        }

        if (picture is not null)
        {
            chat.Picture = picture;
        }

        await _context.SaveChangesAsync();
    }

    public async Task RemoveChatMember(Guid chatId, long userId)
    {
        var chatMember = await _context.ChatMembers.FirstOrDefaultAsync(x => x.ChatId == chatId && x.UserId == userId);
        if (chatMember is null)
        {
            return;
        }

        _context.ChatMembers.Remove(chatMember);
        await _context.SaveChangesAsync();
    }

    /// <summary>
    /// DeleteChat: помечает чат скрытым для перечисленных участников (себя — всегда,
    /// себя и собеседника — при delete_for_everyone). Чат "воскресает" в ListChats сам,
    /// как только после этой метки появляется новое неудалённое сообщение.
    /// Состояние списка (закрепление, архив, отметка «непрочитанный») у скрытого чата сбрасывается:
    /// иначе чат занимал бы слот закрепления и возвращался бы закреплённым. Изменённые участники
    /// ставят состояние в outbox в той же транзакции.
    /// </summary>
    public async Task HideChatForUsers(Guid chatId, IReadOnlyCollection<long> userIds, DateTime hiddenAt, bool saveChanges = true)
    {
        var members = await _context.ChatMembers
            .Where(x => x.ChatId == chatId && x.UserId != null && userIds.Contains(x.UserId.Value))
            .ToListAsync();

        foreach (var member in members)
        {
            member.HiddenAt = hiddenAt;

            var listStateChanged = member.PinnedAt is not null || member.ArchivedAt is not null || member.MarkedUnread;
            if (!listStateChanged)
                continue;

            member.PinnedAt = null;
            member.ArchivedAt = null;
            member.MarkedUnread = false;
            EnqueueChatListStateChanged(member.UserId!.Value, chatId, null, null, markedUnread: false);
        }

        if (saveChanges && members.Count > 0)
        {
            await _context.SaveChangesAsync();
        }
    }

    /// <summary>Сохраняет изменения отслеживаемых участников чата (состояние списка текущего пользователя).</summary>
    public Task SaveChangesAsync(CancellationToken cancellationToken = default) =>
        _context.SaveChangesAsync(cancellationToken);

    /// <summary>
    /// Сколько чатов закреплено у пользователя (лимит закрепления). Скрытый через DeleteChat чат
    /// слот не занимает, пока в нём не появится сообщение новее HiddenAt.
    /// </summary>
    public Task<int> CountPinnedChatsAsync(long userId, CancellationToken cancellationToken = default) =>
        _context.ChatMembers.CountAsync(m => m.UserId == userId && m.PinnedAt != null
            && (m.HiddenAt == null
                || _context.Messages.Any(x => x.ChatId == m.ChatId && !x.IsDeleted && x.SentAt > m.HiddenAt)
                || _context.EncryptedMessages.Any(x => x.ChatId == m.ChatId && !x.IsDeleted && x.SentAt > m.HiddenAt)),
            cancellationToken);

    /// <summary>
    /// Ставит в outbox состояние списка чата пользователя. Вызывать перед SaveChangesAsync, который
    /// сохраняет изменение участника: запись и изменение коммитятся одной транзакцией.
    /// </summary>
    public void EnqueueChatListStateChanged(
        long userId,
        Guid chatId,
        DateTime? archivedAt,
        DateTime? pinnedAt,
        bool markedUnread)
    {
        var queueEvent = new ChatListStateChangedEvent
        {
            UserId = userId,
            ChatId = chatId,
            Archived = archivedAt is not null,
            Pinned = pinnedAt is not null,
            PinnedAt = pinnedAt,
            MarkedUnread = markedUnread,
        };

        var now = DateTime.UtcNow;
        _context.MessageOutbox.Add(new MessageOutboxEntry
        {
            EventId = Guid.NewGuid(),
            // У состояния списка нет сообщения; уникальный индекс MessageId действует только для NewMessage.
            MessageId = 0,
            EventKind = MessageOutboxEventKind.ChatListStateChanged,
            Payload = JsonSerializer.SerializeToUtf8Bytes(queueEvent),
            TraceParent = Activity.Current?.Id,
            TraceState = Activity.Current?.TraceStateString,
            CorrelationId = TraceContext.CorrelationId,
            CreatedAt = now,
            NextAttemptAt = now,
            Status = MessageOutboxStatus.Pending,
        });
    }

    /// <summary>
    /// Снимает отметку «непрочитанный» у чатов при чтении и ставит в outbox новое состояние
    /// каждого чата, у которого отметка была снята.
    /// </summary>
    public async Task ClearMarkedUnreadAsync(
        long userId,
        IReadOnlyCollection<Guid> chatIds,
        CancellationToken cancellationToken = default)
    {
        if (chatIds.Count == 0)
            return;

        var members = await _context.ChatMembers
            .Where(m => m.UserId == userId && m.MarkedUnread && chatIds.Contains(m.ChatId))
            .ToListAsync(cancellationToken);
        if (members.Count == 0)
            return;

        foreach (var member in members)
        {
            member.MarkedUnread = false;
            EnqueueChatListStateChanged(userId, member.ChatId, member.ArchivedAt, member.PinnedAt, markedUnread: false);
        }

        await _context.SaveChangesAsync(cancellationToken);
    }

    /// <summary>
    /// Возвращает вернувшиеся из архива чаты. ArchivedAt сбрасывается только там, где он всё ещё равен
    /// прочитанному значению: свежая повторная архивация не затрагивается. Каждая реально сброшенная строка
    /// ставит состояние в outbox в той же транзакции.
    /// На реляционной БД сброс — условный UPDATE; InMemory не поддерживает ExecuteUpdate, поэтому там
    /// проверка и сброс идут через отслеживаемые сущности.
    /// </summary>
    public async Task ResetArchivedAtAsync(
        long userId,
        IReadOnlyCollection<(Guid ChatId, DateTime ArchivedAt)> archived,
        CancellationToken cancellationToken = default)
    {
        if (archived.Count == 0)
            return;

        var archivedAtByChat = archived.ToDictionary(item => item.ChatId, item => item.ArchivedAt);
        var chatIds = archivedAtByChat.Keys.ToList();

        if (!_context.Database.IsRelational())
        {
            var trackedMembers = await _context.ChatMembers
                .Where(m => m.UserId == userId && chatIds.Contains(m.ChatId))
                .ToListAsync(cancellationToken);
            var returned = trackedMembers.Where(m => m.ArchivedAt == archivedAtByChat[m.ChatId]).ToList();
            if (returned.Count == 0)
                return;

            foreach (var member in returned)
            {
                member.ArchivedAt = null;
                EnqueueChatListStateChanged(userId, member.ChatId, null, member.PinnedAt, member.MarkedUnread);
            }

            await _context.SaveChangesAsync(cancellationToken);
            return;
        }

        var strategy = _context.Database.CreateExecutionStrategy();
        await strategy.ExecuteAsync(async () =>
        {
            // Повтор после сбоя не должен переиспользовать outbox-записи прошлой попытки.
            _context.ChangeTracker.Clear();
            await using var transaction = await _context.Database.BeginTransactionAsync(cancellationToken);

            var members = await _context.ChatMembers.AsNoTracking()
                .Where(m => m.UserId == userId && chatIds.Contains(m.ChatId))
                .ToListAsync(cancellationToken);
            foreach (var member in members)
            {
                var expectedArchivedAt = archivedAtByChat[member.ChatId];
                if (member.ArchivedAt != expectedArchivedAt)
                    continue;

                // Условие в UPDATE: если архивация обновилась после чтения, строка не сбрасывается.
                var resetRows = await _context.ChatMembers
                    .Where(m => m.Id == member.Id && m.ArchivedAt == expectedArchivedAt)
                    .ExecuteUpdateAsync(
                        update => update.SetProperty(m => m.ArchivedAt, (DateTime?)null),
                        cancellationToken);
                if (resetRows == 0)
                    continue;

                EnqueueChatListStateChanged(userId, member.ChatId, null, member.PinnedAt, member.MarkedUnread);
            }

            await _context.SaveChangesAsync(cancellationToken);
            await transaction.CommitAsync(cancellationToken);
        });
    }

    public async Task<ChatInfoDto?> GetChatInfo(Guid chatId, long userId)
    {
        var chat = await _context.Chats
            .Where(x => x.Id == chatId)
            .Select(c => new ChatInfoDto
            {
                Title = c.Title,
                Picture = c.Picture,
                IsGroupChat = c.IsGroupChat,
                IsFederated = c.IsFederated,
                FederatedStatus = c.IsFederated ? c.FederatedStatus : null,
                FederatedPeerUuid = c.Members
                    .Where(m => m.UserId == null && m.UserUuid != null)
                    .Select(m => m.UserUuid!.Value.ToString())
                    .FirstOrDefault(),
                FederatedPeerServerName = c.Members
                    .Where(m => m.UserId == null && m.UserUuid != null)
                    .Select(m => m.ServerName)
                    .FirstOrDefault(),
                CountUnread = _context.Messages
                    .Count(m => m.ChatId == c.Id && !m.IsDeleted && !m.ReadBy.Contains(userId)),
                FirstUnreadMessageId = _context.Messages
                    .Where(m => m.ChatId == c.Id && !m.IsDeleted && !m.ReadBy.Contains(userId))
                    .Min(m => (long?)m.Id) ?? 0,
                LastMessageId = _context.Messages
                    .Where(m => m.ChatId == c.Id && !m.IsDeleted)
                    .Max(m => (long?)m.Id) ?? 0
            })
            .FirstOrDefaultAsync();

        return chat;
    }

    // ---- Федеративные DM (этап 2.3) ---------------------------------------

    /// <summary>
    /// FederatedStatus чата (для нефедеративных всегда Active — поле для них не используется).
    /// Null, если чат не найден.
    /// </summary>
    public Task<FederatedStatus?> GetFederatedStatusAsync(
        Guid chatId,
        CancellationToken cancellationToken = default)
    {
        return _context.Chats
            .Where(c => c.Id == chatId)
            .Select(c => (FederatedStatus?)c.FederatedStatus)
            .FirstOrDefaultAsync(cancellationToken);
    }

    public Task<Chat?> GetFederatedChatAsync(Guid chatId)
    {
        return _context.Chats
            .Include(c => c.Members)
            .FirstOrDefaultAsync(c => c.Id == chatId && c.IsFederated);
    }

    /// <summary>
    /// Помечает fed-чат Rejected (этап 2.5, FederatedChatRejectedEvent). No-op, если чат не найден
    /// или уже не Active (идемпотентно — повторная доставка события не должна ничего сломать).
    /// </summary>
    public async Task<bool> MarkFederatedChatRejectedAsync(Guid chatId)
    {
        var chat = await _context.Chats.FirstOrDefaultAsync(c => c.Id == chatId && c.IsFederated);
        if (chat is null || chat.FederatedStatus != Domain.FederatedStatus.Active)
            return false;

        chat.FederatedStatus = Domain.FederatedStatus.Rejected;
        await _context.SaveChangesAsync();
        return true;
    }

    public Task<Chat?> FindActiveFederatedChatByUuidPairAsync(
        Guid uuidLow,
        Guid uuidHigh,
        CancellationToken cancellationToken = default)
    {
        return _context.Chats
            .Include(c => c.Members)
            .FirstOrDefaultAsync(c => c.IsFederated
                && c.FederatedStatus == Domain.FederatedStatus.Active
                && c.FederatedUuidLow == uuidLow
                && c.FederatedUuidHigh == uuidHigh, cancellationToken);
    }

    /// <summary>
    /// Создать fed-DM с локальным участником и remote-участником.
    /// Возвращает существующий Active-чат пары, если гонка создания прошла раньше (unique index).
    /// </summary>
    public virtual async Task<Chat> CreateFederatedChatAsync(
        Guid chatId,
        long localUserId,
        Guid localUserUuid,
        Guid remoteUuid,
        string remoteServerName,
        Guid uuidLow,
        Guid uuidHigh,
        CancellationToken cancellationToken = default)
    {
        var chat = new Chat
        {
            Id = chatId,
            IsGroupChat = false,
            Type = ChatType.Regular,
            IsFederated = true,
            FederatedStatus = Domain.FederatedStatus.Active,
            FederatedUuidLow = uuidLow,
            FederatedUuidHigh = uuidHigh,
            Members = new List<ChatMember>
            {
                new()
                {
                    UserId = localUserId,
                    UserUuid = localUserUuid,
                    JoinedAt = DateTime.UtcNow,
                },
                new()
                {
                    UserId = null,
                    UserUuid = remoteUuid,
                    ServerName = remoteServerName,
                    JoinedAt = DateTime.UtcNow,
                },
            },
        };

        _context.Chats.Add(chat);
        try
        {
            await _context.SaveChangesAsync(cancellationToken);
            return chat;
        }
        catch (DbUpdateException)
        {
            // Уникальный индекс пары устраняет гонку одновременного создания.
            _context.Entry(chat).State = EntityState.Detached;
            foreach (var member in chat.Members)
                _context.Entry(member).State = EntityState.Detached;

            var existing = await FindActiveFederatedChatByUuidPairAsync(uuidLow, uuidHigh, cancellationToken);
            if (existing is not null)
                return existing;

            throw;
        }
    }

    // ---- Presence/typing через федерацию (этап 4.1) -------------------------

    /// <summary>
    /// Членство пользователя в запрошенных чатах вместе с федеративным контекстом.
    /// Идентификатор задаётся либо <paramref name="userId"/>, либо <paramref name="userUuid"/>.
    /// </summary>
    /// <remarks>
    /// Метод зовётся на каждом typing-heartbeat, поэтому запросов ровно столько, сколько нужно:
    /// первый по стоимости равен прежнему <see cref="GetMemberChatIds"/>, второй (remote-участники)
    /// выполняется только когда среди чатов есть активные федеративные. Локальные и групповые
    /// чаты второй запрос не оплачивают, N+1 по чатам не возникает.
    /// </remarks>
    public virtual async Task<ChatMembershipContext> GetMembershipContext(
        long? userId,
        Guid? userUuid,
        List<Guid> chatIds)
    {
        var query = _context.ChatMembers
            .AsNoTracking()
            .Where(m => chatIds.Contains(m.ChatId));

        query = userUuid.HasValue
            ? query.Where(m => m.UserUuid == userUuid.Value)
            : query.Where(m => m.UserId == userId);

        var rows = await query
            .Select(m => new
            {
                m.ChatId,
                m.UserUuid,
                m.Chat.IsFederated,
                m.Chat.FederatedStatus,
            })
            .ToListAsync();

        var memberChatIds = rows.Select(r => r.ChatId).Distinct().ToList();

        // Для uuid-ветки эхо запрошенного uuid; для user_id-ветки — uuid из членства
        // (у локального участника fed-чата он заполнен с 2.3). В Users не ходим — hot-path.
        var requesterUuid = userUuid
            ?? rows.Select(r => r.UserUuid).FirstOrDefault(u => u.HasValue);

        var federatedChatIds = rows
            .Where(r => r.IsFederated && r.FederatedStatus == Domain.FederatedStatus.Active)
            .Select(r => r.ChatId)
            .Distinct()
            .ToList();

        if (federatedChatIds.Count == 0)
        {
            return new ChatMembershipContext(memberChatIds, requesterUuid, []);
        }

        var peers = await _context.ChatMembers
            .AsNoTracking()
            .Where(m => federatedChatIds.Contains(m.ChatId)
                && m.ServerName != null
                && m.UserUuid != null)
            .Select(m => new FederatedChatPeerRow(m.ChatId, m.UserUuid!.Value, m.ServerName!))
            .ToListAsync();

        return new ChatMembershipContext(memberChatIds, requesterUuid, peers);
    }

    /// <summary>
    /// Снапшот federated-вложения, если пользователь вправе его скачать (этап 3.3), иначе null.
    /// </summary>
    /// <remarks>
    /// Право даёт участие в чате, где это вложение лежит. Ищем в двух местах:
    /// обычные вложения и <b>форварднутые</b> — форварднувший пользователь легитимно видел файл,
    /// и получатель форварда должен уметь его открыть.
    ///
    /// Отклонение от плана 3.3: план предполагал, что forwarded-вложения лежат в jsonb и их
    /// придётся искать seq scan'ом. Фактически это обычная таблица <c>ForwardedMessageAttachment</c>
    /// с FK на вложение — запрос обычный, без сканирования.
    /// </remarks>
    public virtual async Task<FederatedAttachmentSnapshot?> GetFederatedAttachmentForUserAsync(
        long userId,
        string originServer,
        string fileId)
    {
        var chatIds = _context.ChatMembers
            .AsNoTracking()
            .Where(m => m.UserId == userId)
            .Select(m => m.ChatId);

        var direct = await _context.Messages
            .AsNoTracking()
            .Where(m => chatIds.Contains(m.ChatId) && !m.IsDeleted)
            .SelectMany(m => m.Content!.Attachments!)
            .Where(a => a.FileId == fileId && a.OriginServer == originServer)
            .Select(a => new FederatedAttachmentSnapshot(a.FileName, a.FileSize, (int)a.Type))
            .FirstOrDefaultAsync();

        if (direct is not null)
        {
            return direct;
        }

        return await _context.Messages
            .AsNoTracking()
            .Where(m => chatIds.Contains(m.ChatId) && !m.IsDeleted)
            .SelectMany(m => m.Content!.Attachments!)
            .SelectMany(a => a.ForwardedAttachments!)
            .Where(f => f.FileId == fileId && f.OriginServer == originServer)
            // У форварднутой копии имени нет — снапшот имени хранится только у оригинала.
            .Select(f => new FederatedAttachmentSnapshot(null, f.FileSize, (int)f.Type))
            .FirstOrDefaultAsync();
    }

    /// <summary>
    /// Разрешено ли отдать файл ноде <paramref name="requestingServer"/> (этап 3.2):
    /// file_id должен фигурировать во вложении активного федеративного чата, участником
    /// которого является эта нода.
    /// </summary>
    /// <remarks>
    /// Только НАШИ файлы (<c>OriginServer == null</c>): файл, пришедший с чужой ноды, мы не
    /// реэкспортируем — за ним следует идти на его origin. Удалённые сообщения исключены:
    /// после репликации delete (2.4) партнёр за таким файлом и не придёт.
    /// «Файла нет», «файл только в локальном чате» и «чат с другой нодой» снаружи неразличимы —
    /// иначе перебором file_id можно было бы выяснять, что у нас есть.
    /// </remarks>
    public virtual Task<bool> IsFileSharedWithServerAsync(string fileId, string requestingServer)
    {
        return _context.Chats
            .AsNoTracking()
            .AnyAsync(c => c.IsFederated
                && c.FederatedStatus == Domain.FederatedStatus.Active
                && c.Members!.Any(m => m.ServerName == requestingServer)
                && _context.Messages.Any(msg => msg.ChatId == c.Id
                    && !msg.IsDeleted
                    && msg.Content!.Attachments!.Any(a => a.FileId == fileId && a.OriginServer == null)));
    }

    /// <summary>
    /// Подмножество <paramref name="userUuids"/> — наших пользователей, у которых есть активный
    /// федеративный чат с нодой <paramref name="requestingServer"/> (этап 4.1, риск №42).
    /// Один запрос на весь батч.
    /// </summary>
    public virtual Task<List<Guid>> GetUuidsSharingFederatedChatWithServer(
        string requestingServer,
        List<Guid> userUuids)
    {
        return _context.ChatMembers
            .AsNoTracking()
            .Where(m => m.UserUuid != null
                && userUuids.Contains(m.UserUuid.Value)
                // Наш пользователь: у локального участника ServerName пуст.
                && m.ServerName == null
                && m.Chat.IsFederated
                && m.Chat.FederatedStatus == Domain.FederatedStatus.Active
                && m.Chat.Members!.Any(p => p.ServerName == requestingServer))
            .Select(m => m.UserUuid!.Value)
            .Distinct()
            .ToListAsync();
    }

    private IQueryable<Chat> GetVisibleUserChatEntities(long userId)
    {
        var eligibleChats = _context.Chats
            .AsNoTracking()
            .Include(chat => chat.Members)
            .Where(chat => chat.Type == ChatType.Regular || chat.Type == ChatType.Private)
            .Where(chat => chat.Members!.Any(member => member.UserId == userId)
                || chat.Type == ChatType.Private
                    && chat.PrivateInviteState == PrivateChatInviteState.Pending
                    && (chat.PrivateUserLowId == userId || chat.PrivateUserHighId == userId))
            .Where(chat => chat.Type == ChatType.Private
                || _context.Messages.Any(message => message.ChatId == chat.Id && !message.IsDeleted));

        return FilterUserChatVisibility(eligibleChats, userId);
    }

    // History requires actual membership, including for accepted private chats. Empty
    // member chats can still return an authoritative empty tail before the first send.
    internal IQueryable<Chat> GetUserVisibleMemberChats(long userId) => FilterUserChatVisibility(
        _context.Chats.AsNoTracking().Where(chat => chat.Members!.Any(member => member.UserId == userId)), userId);

    private IQueryable<Chat> FilterUserChatVisibility(IQueryable<Chat> eligibleChats, long userId) =>
        eligibleChats.Select(chat => new
            {
                Chat = chat,
                HiddenAt = chat.Members!.Where(member => member.UserId == userId)
                    .Select(member => member.HiddenAt).FirstOrDefault(),
                LastActivityAt = chat.Type == ChatType.Private
                    ? _context.EncryptedMessages.Where(message => message.ChatId == chat.Id && !message.IsDeleted)
                        .Max(message => (DateTime?)message.SentAt) ?? chat.CreatedAt
                    : _context.Messages.Where(message => message.ChatId == chat.Id && !message.IsDeleted)
                        .Max(message => (DateTime?)message.SentAt) ?? chat.CreatedAt,
            })
            .Where(item => item.HiddenAt == null || item.LastActivityAt > item.HiddenAt)
            .Select(item => item.Chat);

    private IQueryable<Chat> BuildVisibleUserChatProjection(long userId)
    {
        return GetVisibleUserChatEntities(userId)
            .Select(chat => new
            {
                Chat = chat,
                LastActivityAt = chat.Type == ChatType.Private
                    ? _context.EncryptedMessages.Where(message => message.ChatId == chat.Id && !message.IsDeleted)
                        .Max(message => (DateTime?)message.SentAt) ?? chat.CreatedAt
                    : _context.Messages.Where(message => message.ChatId == chat.Id && !message.IsDeleted)
                        .Max(message => (DateTime?)message.SentAt) ?? chat.CreatedAt,
            })
            .Select(item => new Chat
            {
                Id = item.Chat.Id,
                Title = item.Chat.Title,
                Picture = item.Chat.Picture,
                IsGroupChat = item.Chat.IsGroupChat,
                Members = item.Chat.Members,
                Type = item.Chat.Type,
                KdfSalt = item.Chat.KdfSalt,
                PassphraseVerifier = item.Chat.PassphraseVerifier,
                CreatedAt = item.Chat.CreatedAt,
                PrivateUserLowId = item.Chat.PrivateUserLowId,
                PrivateUserHighId = item.Chat.PrivateUserHighId,
                PrivateInviteState = item.Chat.PrivateInviteState,
                IsFederated = item.Chat.IsFederated,
                FederatedStatus = item.Chat.FederatedStatus,
                LastActivityAt = item.LastActivityAt,
                MemberArchivedAt = item.Chat.Members!.Where(member => member.UserId == userId)
                    .Select(member => member.ArchivedAt).FirstOrDefault(),
                MemberPinnedAt = item.Chat.Members!.Where(member => member.UserId == userId)
                    .Select(member => member.PinnedAt).FirstOrDefault(),
                MemberMarkedUnread = item.Chat.Members!.Where(member => member.UserId == userId)
                    .Select(member => member.MarkedUnread).FirstOrDefault(),
                HasMessageAfterArchive = item.Chat.Type == ChatType.Private
                    ? _context.EncryptedMessages.Any(message => message.ChatId == item.Chat.Id && !message.IsDeleted && message.SenderId != userId
                        && message.SentAt > item.Chat.Members!.Where(member => member.UserId == userId)
                            .Select(member => member.ArchivedAt).FirstOrDefault())
                    : _context.Messages.Any(message => message.ChatId == item.Chat.Id && !message.IsDeleted && message.SenderId != userId
                        && message.SentAt > item.Chat.Members!.Where(member => member.UserId == userId)
                            .Select(member => member.ArchivedAt).FirstOrDefault()),
                CountUnread = item.Chat.Type == ChatType.Private
                    ? _context.EncryptedMessages.Count(message =>
                        message.ChatId == item.Chat.Id && !message.IsDeleted && message.SenderId != userId
                        && message.Id > _context.PrivateChatReadStates
                            .Where(state => state.ChatId == item.Chat.Id && state.UserId == userId)
                            .Select(state => state.LastReadMessageId).FirstOrDefault())
                    : _context.Messages.Count(message =>
                        message.ChatId == item.Chat.Id && !message.IsDeleted && !message.ReadBy.Contains(userId)),
                FirstUnreadMessageId = item.Chat.Type == ChatType.Private
                    ? _context.EncryptedMessages
                        .Where(message => message.ChatId == item.Chat.Id && !message.IsDeleted
                            && message.SenderId != userId
                            && message.Id > _context.PrivateChatReadStates
                                .Where(state => state.ChatId == item.Chat.Id && state.UserId == userId)
                                .Select(state => state.LastReadMessageId).FirstOrDefault())
                        .Min(message => (long?)message.Id)
                    : _context.Messages
                        .Where(message => message.ChatId == item.Chat.Id && !message.IsDeleted
                            && !message.ReadBy.Contains(userId))
                        .Min(message => (long?)message.Id),
                LastMessage = item.Chat.Type == ChatType.Private
                    ? null
                    : _context.Messages.Where(message => message.ChatId == item.Chat.Id && !message.IsDeleted)
                        .OrderByDescending(message => message.SentAt).FirstOrDefault(),
            });
    }

    private static void AddPendingPrivateChatPeers(List<Chat> chats, long userId)
    {
        foreach (var chat in chats.Where(chat => chat.Type == ChatType.Private && !chat.IsGroupChat))
        {
            if (chat.PrivateInviteState != PrivateChatInviteState.Accepted && chat.Members is { Count: 1 })
                chat.PrivateInviterUserId = chat.Members[0].UserId;

            var peerId = chat.PrivateUserLowId == userId ? chat.PrivateUserHighId : chat.PrivateUserLowId;
            if (peerId.HasValue && chat.Members?.All(member => member.UserId != peerId.Value) == true)
                chat.Members.Add(new ChatMember { UserId = peerId.Value, JoinedAt = chat.CreatedAt });
        }
    }

    private static string EscapeLikePattern(string value) =>
        value.Replace("\\", "\\\\", StringComparison.Ordinal)
            .Replace("%", "\\%", StringComparison.Ordinal)
            .Replace("_", "\\_", StringComparison.Ordinal);
}

public sealed record ChatPeerIdentity(long? LocalUserId, Guid? PeerUuid);

public record PrivateChatCreationResult(Chat Chat, bool Created);

/// <summary>Членство + федеративный контекст для одного запроса CheckChatMembership (этап 4.1).</summary>
public record ChatMembershipContext(
    IReadOnlyList<Guid> MemberChatIds,
    Guid? RequesterUuid,
    IReadOnlyList<FederatedChatPeerRow> FederatedPeers);

/// <summary>Remote-участник активного федеративного чата: куда маршрутизировать typing/presence.</summary>
public record FederatedChatPeerRow(Guid ChatId, Guid UserUuid, string ServerName);

/// <summary>Снапшот метаданных federated-вложения, доступного пользователю (этап 3.3).</summary>
public record FederatedAttachmentSnapshot(string? FileName, long SizeBytes, int AttachmentType);

public class ChatInfoDto
{
    public long LastMessageId { get; set; }
    public long FirstUnreadMessageId { get; set; }
    public string? Title { get; set; }
    public string? Picture { get; set; }
    public bool IsGroupChat { get; set; }
    public long CountUnread { get; set; }
    public bool IsFederated { get; set; }
    public FederatedStatus? FederatedStatus { get; set; }
    public string? FederatedPeerUuid { get; set; }
    public string? FederatedPeerServerName { get; set; }
}
