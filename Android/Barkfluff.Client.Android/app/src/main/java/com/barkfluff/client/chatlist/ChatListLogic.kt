package com.barkfluff.client.chatlist

import barkfluff.shared.Shared
import com.barkfluff.client.domain.model.ChatFolder
import com.barkfluff.client.domain.model.ChatSummary
import kotlin.math.abs

/** Доля ширины экрана у каждого края, с которой начинается свайп по чату, а не листание папок. */
internal const val CHAT_SWIPE_EDGE_FRACTION = 0.15f

/** Сдвиг строки, после которого свайп по чату выполняет действие (доля ширины строки). */
internal const val CHAT_SWIPE_COMMIT_FRACTION = 0.35f

internal enum class ChatGestureZone { FOLDER_PAGING, CHAT_ARCHIVE, CHAT_DELETE }

/** Жест, начатый у правого края, — архив; у левого — удаление; в центральных 70% — листание папок. */
internal fun chatGestureZoneForStart(startX: Float, width: Float): ChatGestureZone {
    if (width <= 0f) return ChatGestureZone.FOLDER_PAGING
    return when {
        startX < width * CHAT_SWIPE_EDGE_FRACTION -> ChatGestureZone.CHAT_DELETE
        startX > width * (1f - CHAT_SWIPE_EDGE_FRACTION) -> ChatGestureZone.CHAT_ARCHIVE
        else -> ChatGestureZone.FOLDER_PAGING
    }
}

/**
 * Изменение состояния чата в списке. Заданы только изменяемые поля: остальные (последнее сообщение,
 * счётчики) берутся из текущего чата, поэтому откат и применение не затирают чужие изменения.
 */
internal data class ChatStatePatch(
    val archived: Boolean? = null,
    val pinned: Boolean? = null,
    val pinnedAt: Long? = null,
    val markedUnread: Boolean? = null,
    val muted: Boolean? = null,
    val mutedUntil: Long? = null,
) {
    fun applyTo(chat: ChatSummary): ChatSummary = chat.copy(
        archived = archived ?: chat.archived,
        pinned = pinned ?: chat.pinned,
        pinnedAt = pinnedAt ?: chat.pinnedAt,
        markedUnread = markedUnread ?: chat.markedUnread,
        muted = muted ?: chat.muted,
        mutedUntil = mutedUntil ?: chat.mutedUntil,
    )

    /** Патч, который возвращает поля, затронутые этим патчем, к значениям [chat] до изменения. */
    fun rollbackFor(chat: ChatSummary): ChatStatePatch = ChatStatePatch(
        archived = archived?.let { chat.archived },
        pinned = pinned?.let { chat.pinned },
        pinnedAt = if (pinned != null || pinnedAt != null) chat.pinnedAt else null,
        markedUnread = markedUnread?.let { chat.markedUnread },
        muted = muted?.let { chat.muted },
        mutedUntil = if (muted != null || mutedUntil != null) chat.mutedUntil else null,
    )
}

/** Полное состояние списка с сервера (событие ChatListStateChanged): без закрепления время сбрасывается. */
internal fun chatStateFromRemote(
    archived: Boolean,
    pinned: Boolean,
    pinnedAtMillis: Long,
    markedUnread: Boolean,
): ChatStatePatch = ChatStatePatch(
    archived = archived,
    pinned = pinned,
    pinnedAt = if (pinned) pinnedAtMillis else 0L,
    markedUnread = markedUnread,
)

/** Вытянутую строку архива оставляем открытой, если она раскрыта больше чем наполовину. */
internal fun isArchiveRowExpanded(revealPx: Float, fullHeightPx: Float): Boolean =
    fullHeightPx > 0f && revealPx > fullHeightPx / 2f

/** Насколько строку архива можно растянуть сверх полной высоты, доля этой высоты. */
internal const val ARCHIVE_PULL_MAX_STRETCH = 0.6f

/**
 * Высота строки архива при вытягивании: до полной высоты следует за пальцем, дальше тянется
 * с нарастающим сопротивлением и не превышает полную высоту больше чем на [maxStretchPx].
 */
internal fun archivePullHeight(
    startHeightPx: Float,
    dragPx: Float,
    fullHeightPx: Float,
    maxStretchPx: Float = fullHeightPx * ARCHIVE_PULL_MAX_STRETCH,
): Float {
    val full = fullHeightPx.coerceAtLeast(0f)
    val raw = (startHeightPx + dragPx).coerceAtLeast(0f)
    if (raw <= full) return raw
    if (maxStretchPx <= 0f) return full
    val extra = raw - full
    return full + extra * maxStretchPx / (extra + maxStretchPx)
}

/**
 * Жест вытягивает строку архива, если он вертикальный, перешёл порог касания и идёт вниз
 * (открыть) или вверх при уже раскрытой строке (закрыть). Горизонтальный жест листает страницы.
 */
internal fun startsArchivePull(dxPx: Float, dyPx: Float, touchSlopPx: Float, startHeightPx: Float): Boolean =
    abs(dyPx) > touchSlopPx && abs(dyPx) > abs(dxPx) && (dyPx > 0f || startHeightPx > 0f)

internal enum class ChatSwipeAction { ARCHIVE, UNARCHIVE, DELETE }

/**
 * Действие свайпа по чату. Архив работает только тогда, когда нода поддерживает состояние чата;
 * секретные чаты состояние списка не поддерживают вовсе.
 */
internal fun chatSwipeActionFor(zone: ChatGestureZone, chat: ChatSummary, chatListStateSupported: Boolean): ChatSwipeAction? =
    when (zone) {
        ChatGestureZone.FOLDER_PAGING -> null
        ChatGestureZone.CHAT_DELETE -> ChatSwipeAction.DELETE
        ChatGestureZone.CHAT_ARCHIVE -> when {
            !chatListStateSupported || chat.chatType == Shared.ChatType.CHAT_TYPE_SECRET -> null
            chat.archived -> ChatSwipeAction.UNARCHIVE
            else -> ChatSwipeAction.ARCHIVE
        }
    }

/** Предпросмотр есть у обычных чатов: переписка приватных и секретных чатов видна только в самом чате. */
internal fun canPreviewChat(chat: ChatSummary): Boolean = chat.chatType == Shared.ChatType.CHAT_TYPE_REGULAR

/** Счётчик непрочитанного для папок и архива: отметка «непрочитанный» без сообщений даёт одну точку. */
internal fun chatUnreadBadgeCount(chat: ChatSummary): Long = when {
    chat.countUnread > 0L -> chat.countUnread
    chat.markedUnread -> 1L
    else -> 0L
}

/**
 * Входящее сообщение возвращает архивный чат из архива, если его уведомления не выключены.
 * Своё сообщение чат из архива не возвращает: так же, как ListChats на сервере.
 * Возврат только локальный: сервер фиксирует его сам при следующем чтении списка, RPC не нужен.
 */
internal fun archiveReturnOnNewMessage(chat: ChatSummary, senderId: Long, currentUserId: Long): ChatStatePatch? =
    if (chat.archived && !chat.muted && senderId != currentUserId) ChatStatePatch(archived = false) else null

/**
 * Чаты одной страницы списка: «Все» (без архивных и, если включено, без чатов из папок) либо папка.
 * Архивные чаты не попадают ни в «Все», ни в папки.
 */
internal fun chatsForPage(
    allChats: List<ChatSummary>,
    folders: List<ChatFolder>,
    folderId: String?,
    excludeFolderChatsFromAll: Boolean,
): List<ChatSummary> {
    val visible = allChats.filterNot { it.archived }
    if (folderId == null) {
        if (!excludeFolderChatsFromAll || folders.isEmpty()) return visible
        val inFolders = folders.flatMapTo(HashSet()) { it.chatIds }
        return visible.filter { it.id !in inFolders }
    }
    val folder = folders.firstOrNull { it.folderId == folderId } ?: return visible
    val ids = folder.chatIds.toSet()
    return visible.filter { it.id in ids }
}

internal enum class ChatListAction {
    PIN, UNPIN, MARK_READ, MARK_UNREAD, MUTE, UNMUTE, ARCHIVE, UNARCHIVE, DELETE_CHAT, LEAVE_GROUP,
}

/**
 * Пункты меню долгого нажатия. Закрепление, архив и отметка «непрочитанный» скрыты для секретных
 * чатов и для нод без RPC состояния; остальные действия доступны всегда.
 */
internal fun chatActionsFor(
    chat: ChatSummary,
    chatListStateSupported: Boolean,
): List<ChatListAction> {
    val stateSupported = chatListStateSupported && chat.chatType != Shared.ChatType.CHAT_TYPE_SECRET
    val hasUnread = chat.countUnread > 0L || chat.markedUnread
    return buildList {
        if (stateSupported) add(if (chat.pinned) ChatListAction.UNPIN else ChatListAction.PIN)
        // Прочитанным можно пометить и без сервера состояния: чтение идёт обычным путём.
        if (hasUnread && (chat.countUnread > 0L || stateSupported)) add(ChatListAction.MARK_READ)
        if (!hasUnread && stateSupported) add(ChatListAction.MARK_UNREAD)
        add(if (chat.muted) ChatListAction.UNMUTE else ChatListAction.MUTE)
        if (stateSupported) add(if (chat.archived) ChatListAction.UNARCHIVE else ChatListAction.ARCHIVE)
        add(if (chat.isGroupChat) ChatListAction.LEAVE_GROUP else ChatListAction.DELETE_CHAT)
    }
}

/** Представление иконки папки: векторная из пака, emoji старого клиента или нейтральная folder. */
internal sealed interface FolderIconPresentation {
    data class Vector(val key: String) : FolderIconPresentation
    data class Emoji(val text: String) : FolderIconPresentation
    data object Neutral : FolderIconPresentation
}

internal fun folderIconPresentation(
    iconKey: String,
    legacyIcon: String,
    hasVector: (String) -> Boolean,
): FolderIconPresentation = when {
    iconKey.isNotBlank() && hasVector(iconKey) -> FolderIconPresentation.Vector(iconKey)
    legacyIcon.isNotBlank() -> FolderIconPresentation.Emoji(legacyIcon)
    else -> FolderIconPresentation.Neutral
}

/** Выбираемые иконки папок: имена файлов корневого пака Icons/ без расширения и emoji-фолбэк. */
internal object FolderIconCatalog {
    /** Ключ пакета для папки без иконки. */
    const val NEUTRAL_KEY = "folder"

    private val emojiByKey: Map<String, String> = linkedMapOf(
        "all-chats" to "💬",
        "folder" to "📁",
        "work" to "💼",
        "personal" to "👤",
        "family" to "👨‍👩‍👧",
        "friends" to "🧑‍🤝‍🧑",
        "groups" to "👥",
        "channels" to "📢",
        "bots" to "🤖",
        "unread" to "✉️",
        "favorites" to "⭐",
        "important" to "❗",
        "news" to "📰",
        "gaming" to "🎮",
        "music" to "🎵",
        "study" to "🎓",
        "travel" to "✈️",
        "finance" to "💰",
        "shopping" to "🛒",
        "sports" to "⚽",
        "pets" to "🐾",
        "food" to "🍕",
        "health" to "💊",
        "home" to "🏠",
        "science" to "🔬",
        "art" to "🎨",
        "movies" to "🎬",
        "books" to "📖",
        "photography" to "📷",
        "bookmark" to "🔖",
    )

    val keys: List<String> = emojiByKey.keys.toList()

    /** Emoji, которое пишется в folder_icon вместе с ключом: для старых клиентов. */
    fun emojiFor(key: String): String = emojiByKey[key] ?: DEFAULT_EMOJI

    /** Имя drawable, которое генерирует сборка из Icons/ (дефисы → подчёркивания). */
    fun drawableName(key: String): String = "icon_" + key.lowercase().replace(Regex("[^a-z0-9_]"), "_")

    private const val DEFAULT_EMOJI = "📁"
}
