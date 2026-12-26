package com.barkfluff.client.adapter

import com.barkfluff.client.SecretInviteText
import com.barkfluff.client.utils.isSavedMessages
import com.barkfluff.client.utils.showSavedMessagesAvatar
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.shape.ShapeAppearanceModel
import barkfluff.shared.Shared
import com.barkfluff.client.R
import com.barkfluff.client.badges.PrimaryBadgeView
import com.barkfluff.client.databinding.ItemChatBinding
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.chat.isLocalSender
import com.barkfluff.client.chatlist.canPreviewChat
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.ChatAppearance
import com.barkfluff.client.AvatarShape
import com.barkfluff.client.bind
import com.barkfluff.client.AppearanceStore
import com.barkfluff.client.utils.MarkdownRenderer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Строка секретного чата: локальная, без серверного чата. Жесты и меню чата для неё не действуют. */
data class SecretChatListRow(
    val chatId: String,
    val peerUserId: Long,
    val kind: SecretChatRowKind,
    /** Для входящего приглашения — ID инвайта; для остальных пусто. */
    val inviteId: String,
    /** Приветствие входящего приглашения; пусто, если его не было. */
    val greeting: String,
)

enum class SecretChatRowKind { INCOMING_INVITE, OUTGOING_PENDING, ACCEPTED }

class ChatAdapter(
    private val onChatClick: (ChatSummary) -> Unit,
    private val getFileUrl: suspend (String) -> String?,
    private val onChatLongClick: (ChatSummary) -> Unit = {},
    private val onSecretRowClick: (SecretChatListRow) -> Unit = {},
    private val onSecretAccept: (SecretChatListRow) -> Unit = {},
    private val onSecretReject: (SecretChatListRow) -> Unit = {},
    private val onSecretCancel: (SecretChatListRow) -> Unit = {},
    /** Удержание аватара; null — предпросмотра нет, вся строка по удержанию вызывает [onChatLongClick]. */
    private val onChatPreview: ((ChatSummary) -> Unit)? = null,
) : ListAdapter<ChatAdapter.ChatDisplayItem, RecyclerView.ViewHolder>(ChatDiffCallback()) {

    var currentUserId: Long = 0
    private var appearance: ChatAppearance? = null

    fun refreshAppearance(style: ChatAppearance) {
        if (appearance?.sameChatListStyle(style) == true) return
        appearance = style
        notifyItemRangeChanged(0, itemCount)
    }

    /** Элемент списка по позиции для жестов и меню (без спейсера). */
    fun displayItemAt(position: Int): ChatDisplayItem = getItem(position)

    data class ChatDisplayItem(
        val chatData: ChatSummary,
        val displayTitle: String,
        val displayAvatarFileId: String?,
        val otherUserId: Long = 0,
        val unreadGroupPosition: UnreadGroupPosition = UnreadGroupPosition.NONE,
        val isFooter: Boolean = false,
        val accountStatus: AccountStatus = AccountStatus.ACTIVE,
        val secret: SecretChatListRow? = null,
        val sendFailed: Boolean = false,
    )

    enum class UnreadGroupPosition { NONE, SINGLE, FIRST, MIDDLE, LAST }

    companion object {
        private const val VIEW_TYPE_CHAT = 0
        private const val VIEW_TYPE_FOOTER = 1

        /** Прозрачный спейсер, всегда находящийся в конце списка. */
        private val FOOTER_ITEM = ChatDisplayItem(
            chatData = ChatSummary(
                id = "__footer__",
                title = "",
                picture = "",
                isGroupChat = false,
                lastMessage = null,
                memberIds = emptyList(),
                countUnread = 0,
                firstUnreadMessageId = 0
            ),
            displayTitle = "",
            displayAvatarFileId = null,
            isFooter = true
        )
    }

    /**
     * Удаляет все footer-элементы из списка (в любом месте) и добавляет один в конец.
     * Вызывается перед каждым submitList, чтобы footer всегда был в самом низу.
     */
    private fun MutableList<ChatDisplayItem>.ensureFooter() {
        removeAll { it.isFooter }
        add(FOOTER_ITEM)
    }

    /** Группы назначаются до DiffUtil, чтобы при смене соседей обновились все затронутые карточки. */
    override fun submitList(list: List<ChatDisplayItem>?) = submitList(list, null)

    override fun submitList(list: List<ChatDisplayItem>?, commitCallback: Runnable?) {
        val mutable = assignUnreadGroupPositions(list.orEmpty().filterNot { it.isFooter })
            .toMutableList()
            .also { it.ensureFooter() }
        super.submitList(mutable, commitCallback)
    }

    override fun getItemViewType(position: Int): Int {
        return if (getItem(position).isFooter) VIEW_TYPE_FOOTER else VIEW_TYPE_CHAT
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == VIEW_TYPE_FOOTER) {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_footer, parent, false)
            FooterViewHolder(view)
        } else {
            val binding = ItemChatBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            ChatViewHolder(binding)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is ChatViewHolder) {
            holder.bind(getItem(position))
        }
    }

    /** ViewHolder для прозрачного спейсера — не требует биндинга. */
    class FooterViewHolder(view: View) : RecyclerView.ViewHolder(view)

    inner class ChatViewHolder(
        private val binding: ItemChatBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        /** Палец лёг на аватар и ещё не отпущен. */
        private var avatarPressed = false
        private var previewActionId = View.NO_ID

        init {
            // Слушатель на самом аватаре забрал бы у строки тап и ripple, поэтому строка только запоминает касание.
            binding.root.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> avatarPressed = isInsideAvatar(event)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> avatarPressed = false
                }
                false
            }
        }

        private fun isInsideAvatar(event: MotionEvent): Boolean {
            val bounds = Rect(0, 0, binding.avatarContainer.width, binding.avatarContainer.height)
            binding.root.offsetDescendantRectToMyCoords(binding.avatarContainer, bounds)
            return bounds.contains(event.x.toInt(), event.y.toInt())
        }

        /** Для TalkBack предпросмотр — отдельное действие строки: удержание у него открывает меню. */
        private fun bindPreviewAction(chat: ChatSummary?) {
            if (previewActionId != View.NO_ID) ViewCompat.removeAccessibilityAction(binding.root, previewActionId)
            previewActionId = View.NO_ID
            if (chat == null || onChatPreview == null || !canPreviewChat(chat)) {
                avatarPressed = false
                return
            }
            previewActionId = ViewCompat.addAccessibilityAction(
                binding.root, binding.root.context.getString(R.string.chat_preview_action),
            ) { _, _ ->
                onChatPreview(chat)
                true
            }
        }

        fun bind(item: ChatDisplayItem) {
            val style = appearance ?: AppearanceStore(binding.root.context).style.also { appearance = it }
            style.avatar.bind(binding.chatAvatar, binding.chatAvatarPlaceholder)
            val padding = ((if (style.compact) 5 else 12) * binding.root.resources.displayMetrics.density + .5f).toInt()
            binding.chatRow.run { setPaddingRelative(paddingStart, padding, paddingEnd, padding) }
            val secret = item.secret
            bindPreviewAction(item.chatData.takeIf { secret == null })
            if (secret != null) {
                bindSecret(item, secret)
                return
            }
            val chat = item.chatData

            applyUnreadStyle(item.unreadGroupPosition, chat.countUnread > 0 || chat.markedUnread)
            // Переиспользованная строка секретного инвайта не должна сохранить кнопки
            binding.secretInviteActions.visibility = View.GONE

            // Название чата
            val savedMessages = chat.isSavedMessages(currentUserId)
            binding.chatTitle.text = if (savedMessages) binding.root.context.getString(R.string.saved_messages_title) else item.displayTitle.trim()
            val isPrivateChat = chat.chatType == Shared.ChatType.CHAT_TYPE_PRIVATE
            binding.privateChatLock.visibility = if (isPrivateChat) View.VISIBLE else View.GONE
            binding.privateChatLock.contentDescription = null
            val badgeUserId = item.otherUserId.takeIf {
                !savedMessages && !chat.isGroupChat && item.accountStatus == AccountStatus.ACTIVE
            } ?: 0L
            PrimaryBadgeView.bind(binding.chatPrimaryBadge, badgeUserId)
            binding.chatPinnedIcon.visibility = if (chat.pinned) View.VISIBLE else View.GONE
            binding.chatMutedIcon.visibility = if (chat.muted) View.VISIBLE else View.GONE

            // Аватар через AvatarLoader с fileId
            if (savedMessages) {
                showSavedMessagesAvatar(binding.chatAvatar, binding.chatAvatarPlaceholder)
            } else AvatarLoader.loadByFileId(
                imageView = binding.chatAvatar,
                placeholderView = binding.chatAvatarPlaceholder,
                fileId = item.displayAvatarFileId,
                displayName = item.displayTitle,
                userId = item.otherUserId.takeIf { it != 0L }
                    ?: chat.id.hashCode().toLong(),
                size = 128,
                circleCrop = style.avatar == AvatarShape.CIRCLE
            ) {
                // Callback для получения URL по fileId
                getFileUrl(item.displayAvatarFileId ?: "")
            }

            // Последнее сообщение
            val lastMessage = chat.lastMessage
            if (isPrivateChat) {
                if (chat.privateInviteState != Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED) {
                    // Запрос на приватный чат: вместо скелетона — статус инвайта.
                    val isInvitee = chat.privateInviterUserId != 0L && chat.privateInviterUserId != currentUserId
                    binding.privatePreviewSkeleton.visibility = View.GONE
                    binding.lastMessage.text = binding.root.context.getString(
                        when {
                            chat.privateInviteState == Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_REJECTED ->
                                R.string.private_chat_invite_rejected
                            isInvitee -> R.string.private_chat_invite_incoming
                            else -> R.string.private_chat_invite_waiting
                        }
                    )
                    binding.lastMessage.visibility = View.VISIBLE
                } else {
                    binding.lastMessage.visibility = View.GONE
                    binding.privatePreviewSkeleton.visibility = View.VISIBLE
                }
                binding.messageTime.text = formatTime(chat.lastActivityAt)
                binding.messageTime.visibility = if (chat.lastActivityAt > 0) View.VISIBLE else View.GONE
            } else if (chat.hasDraft) {
                binding.privatePreviewSkeleton.visibility = View.GONE
                binding.lastMessage.setText(R.string.chat_draft_preview)
                binding.lastMessage.setTextColor(
                    com.google.android.material.color.MaterialColors.getColor(binding.lastMessage, androidx.appcompat.R.attr.colorPrimary)
                )
                binding.lastMessage.visibility = View.VISIBLE
                binding.messageTime.visibility = View.GONE
            } else if (lastMessage != null) {
                binding.privatePreviewSkeleton.visibility = View.GONE
                val text = lastMessage.text
                binding.lastMessage.text = when {
                    text.isNotBlank() -> MarkdownRenderer.strip(text)
                    else -> binding.root.context.getString(R.string.attachment_generic)
                }
                binding.lastMessage.visibility = View.VISIBLE
                binding.messageTime.text = formatTime(lastMessage.sentAt)
                binding.messageTime.visibility = View.VISIBLE
            } else {
                binding.privatePreviewSkeleton.visibility = View.GONE
                binding.lastMessage.text = binding.root.context.getString(R.string.messages_empty)
                binding.lastMessage.visibility = View.VISIBLE
                binding.messageTime.visibility = View.GONE
            }

            if (item.sendFailed) {
                binding.lastMessage.setText(R.string.outgoing_queue_failed)
                binding.lastMessage.setTextColor(com.google.android.material.color.MaterialColors.getColor(
                    binding.root, androidx.appcompat.R.attr.colorError
                ))
                binding.lastMessage.visibility = View.VISIBLE
                binding.privatePreviewSkeleton.visibility = View.GONE
            }

            // Непрочитанные: счётчик, либо точка для отметки «непрочитанный» без сообщений
            when {
                chat.countUnread > 0 -> {
                    bindUnreadBadgeSize(dot = false)
                    binding.unreadBadgeCard.visibility = View.VISIBLE
                    binding.unreadBadge.visibility = View.VISIBLE
                    binding.unreadBadge.text = when {
                        chat.countUnread > 99 -> "99+"
                        else -> chat.countUnread.toString()
                    }
                }
                chat.markedUnread -> {
                    bindUnreadBadgeSize(dot = true)
                    binding.unreadBadgeCard.visibility = View.VISIBLE
                    binding.unreadBadge.visibility = View.GONE
                }
                else -> binding.unreadBadgeCard.visibility = View.GONE
            }

            // Статус прочтения (галочки)
            val lastMsg = chat.lastMessage
            if (!isPrivateChat && !chat.hasDraft && lastMsg != null && isLocalSender(lastMsg.senderId, currentUserId)) {
                val readByOthers = lastMsg.readBy.any { it != currentUserId }
                if (readByOthers) {
                    binding.readStatus.setImageResource(R.drawable.ic_status_read)
                } else {
                    binding.readStatus.setImageResource(R.drawable.ic_status_sent)
                }
                binding.readStatus.visibility = View.VISIBLE
            } else {
                binding.readStatus.visibility = View.GONE
            }

            binding.root.setOnClickListener {
                onChatClick(chat)
            }
            binding.root.setOnLongClickListener {
                if (avatarPressed && onChatPreview != null && canPreviewChat(chat)) {
                    // Палец ещё на экране: без запрета его движение начало бы свайп, прокрутку или листание папок.
                    binding.root.parent?.requestDisallowInterceptTouchEvent(true)
                    onChatPreview(chat)
                } else {
                    onChatLongClick(chat)
                }
                true
            }
        }

        /**
         * Секретный чат в общем списке: замок вместо аватара-статуса, без превью сообщений, галочек и меню.
         * Входящий инвайт показывает приветствие и кнопки; строка принятого чата открывает его.
         */
        private fun bindSecret(item: ChatDisplayItem, secret: SecretChatListRow) {
            val context = binding.root.context
            applyUnreadStyle(UnreadGroupPosition.NONE, false)
            binding.chatTitle.text = item.displayTitle.trim()
            binding.privateChatLock.visibility = View.VISIBLE
            binding.privateChatLock.contentDescription = context.getString(R.string.secret_chat_icon_description)
            PrimaryBadgeView.bind(binding.chatPrimaryBadge, 0L)
            binding.chatPinnedIcon.visibility = View.GONE
            binding.chatMutedIcon.visibility = View.GONE
            AvatarLoader.loadByFileId(
                imageView = binding.chatAvatar,
                placeholderView = binding.chatAvatarPlaceholder,
                fileId = null,
                displayName = item.displayTitle,
                userId = item.otherUserId,
                size = 128
            ) { null }
            binding.privatePreviewSkeleton.visibility = View.GONE
            binding.readStatus.visibility = View.GONE
            binding.messageTime.visibility = View.GONE
            binding.unreadBadgeCard.visibility = View.GONE
            when (secret.kind) {
                SecretChatRowKind.INCOMING_INVITE -> {
                    binding.lastMessage.text = SecretInviteText.incomingLine(context, item.displayTitle, secret.greeting)
                    binding.lastMessage.visibility = View.VISIBLE
                }
                SecretChatRowKind.OUTGOING_PENDING -> {
                    binding.lastMessage.text = context.getString(R.string.secret_invite_waiting)
                    binding.lastMessage.visibility = View.VISIBLE
                }
                SecretChatRowKind.ACCEPTED -> binding.lastMessage.visibility = View.GONE
            }
            binding.secretInviteActions.visibility =
                if (secret.kind == SecretChatRowKind.INCOMING_INVITE) View.VISIBLE else View.GONE
            binding.secretInviteAccept.setOnClickListener { onSecretAccept(secret) }
            binding.secretInviteReject.setOnClickListener { onSecretReject(secret) }
            binding.root.setOnClickListener { onSecretRowClick(secret) }
            // Долгое нажатие отменяет только собственное ожидающее приглашение; остальные строки его поглощают.
            binding.root.setOnLongClickListener {
                if (secret.kind == SecretChatRowKind.OUTGOING_PENDING) onSecretCancel(secret)
                true
            }
        }

        /** Точка для «непрочитанного» — маленький круг; со счётчиком — обычная пилюля. */
        private fun bindUnreadBadgeSize(dot: Boolean) {
            val density = binding.root.resources.displayMetrics.density
            val card = binding.unreadBadgeCard
            card.updateLayoutParams<ViewGroup.LayoutParams> {
                width = if (dot) (12 * density).toInt() else ViewGroup.LayoutParams.WRAP_CONTENT
                height = if (dot) (12 * density).toInt() else (26 * density).toInt()
            }
            card.minimumWidth = if (dot) 0 else (26 * density).toInt()
        }

        /**
         * Оформление строки по наличию непрочитанных: форма, фон и типографика
         * (макет M3E, вариант 3).
         */
        private fun applyUnreadStyle(groupPosition: UnreadGroupPosition, isUnread: Boolean) {
            val density = binding.root.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()

            val card = binding.chatCard
            val largeRadius = dp(if (isUnread) 28 else 20).toFloat()
            val smallRadius = dp(6).toFloat()
            val (topLeft, topRight, bottomRight, bottomLeft) = when (groupPosition) {
                UnreadGroupPosition.SINGLE, UnreadGroupPosition.NONE ->
                    listOf(largeRadius, largeRadius, largeRadius, largeRadius)
                UnreadGroupPosition.FIRST ->
                    listOf(largeRadius, largeRadius, smallRadius, smallRadius)
                UnreadGroupPosition.MIDDLE ->
                    listOf(smallRadius, smallRadius, smallRadius, smallRadius)
                UnreadGroupPosition.LAST ->
                    listOf(smallRadius, smallRadius, largeRadius, largeRadius)
            }
            card.shapeAppearanceModel = ShapeAppearanceModel.builder()
                .setTopLeftCornerSize(topLeft)
                .setTopRightCornerSize(topRight)
                .setBottomRightCornerSize(bottomRight)
                .setBottomLeftCornerSize(bottomLeft)
                .build()
            card.setCardBackgroundColor(
                if (isUnread) {
                    com.google.android.material.color.MaterialColors.getColor(
                        card, com.google.android.material.R.attr.colorPrimaryContainer
                    )
                } else if (groupPosition != UnreadGroupPosition.NONE) {
                    com.google.android.material.color.MaterialColors.getColor(card, com.google.android.material.R.attr.colorSurfaceContainer)
                } else {
                    Color.TRANSPARENT
                }
            )
            card.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = dp(2)
            }

            val onPrimaryContainer = com.google.android.material.color.MaterialColors.getColor(
                card, com.google.android.material.R.attr.colorOnPrimaryContainer
            )
            val onSurface = com.google.android.material.color.MaterialColors.getColor(
                card, com.google.android.material.R.attr.colorOnSurface
            )
            val onSurfaceVariant = com.google.android.material.color.MaterialColors.getColor(
                card, com.google.android.material.R.attr.colorOnSurfaceVariant
            )
            val secondaryColor = if (isUnread) onPrimaryContainer else onSurfaceVariant

            binding.chatTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            binding.chatTitle.typeface = Typeface.create(Typeface.SANS_SERIF, if (isUnread) 700 else 400, false)
            binding.chatTitle.setTextColor(if (isUnread) onPrimaryContainer else onSurface)

            binding.lastMessage.typeface = Typeface.SANS_SERIF
            binding.lastMessage.setTextColor(secondaryColor)
            binding.messageTime.setTextColor(secondaryColor)
            binding.readStatus.imageTintList = ColorStateList.valueOf(secondaryColor)
        }

        private fun formatTime(timestampMillis: Long): String {
            if (timestampMillis <= 0) return ""

            val date = Date(timestampMillis)
            val now = Calendar.getInstance()
            val messageDate = Calendar.getInstance().apply { time = date }

            return when {
                // Сегодня — показываем время
                now.get(Calendar.YEAR) == messageDate.get(Calendar.YEAR) &&
                    now.get(Calendar.DAY_OF_YEAR) == messageDate.get(Calendar.DAY_OF_YEAR) -> {
                    SimpleDateFormat(appearance?.timePattern ?: "HH:mm", Locale.getDefault()).format(date)
                }
                // Вчера
                now.get(Calendar.YEAR) == messageDate.get(Calendar.YEAR) &&
                    now.get(Calendar.DAY_OF_YEAR) - messageDate.get(Calendar.DAY_OF_YEAR) == 1 -> {
                    binding.root.context.getString(R.string.date_yesterday)
                }
                // На этой неделе — день недели
                now.get(Calendar.YEAR) == messageDate.get(Calendar.YEAR) &&
                    now.get(Calendar.WEEK_OF_YEAR) == messageDate.get(Calendar.WEEK_OF_YEAR) -> {
                    SimpleDateFormat("EE", binding.root.context.resources.configuration.locales[0]).format(date)
                }
                // Старше — дата
                else -> {
                    SimpleDateFormat("dd.MM.yy", Locale.getDefault()).format(date)
                }
            }
        }
    }

    class ChatDiffCallback : DiffUtil.ItemCallback<ChatDisplayItem>() {
        override fun areItemsTheSame(oldItem: ChatDisplayItem, newItem: ChatDisplayItem): Boolean {
            if (oldItem.isFooter && newItem.isFooter) return true
            if (oldItem.isFooter || newItem.isFooter) return false
            return oldItem.chatData.id == newItem.chatData.id
        }

        override fun areContentsTheSame(oldItem: ChatDisplayItem, newItem: ChatDisplayItem): Boolean {
            if (oldItem.isFooter && newItem.isFooter) return true
            return oldItem == newItem
        }
    }
}

internal fun assignUnreadGroupPositions(
    items: List<ChatAdapter.ChatDisplayItem>,
): List<ChatAdapter.ChatDisplayItem> = items.mapIndexed { index, item ->
    val pinned = item.chatData.pinned
    fun belongsToGroup(row: ChatAdapter.ChatDisplayItem): Boolean =
        !row.isFooter && row.secret == null && row.chatData.pinned == pinned &&
            (pinned || row.chatData.countUnread > 0L || row.chatData.markedUnread)

    if (!belongsToGroup(item)) {
        item.copy(unreadGroupPosition = ChatAdapter.UnreadGroupPosition.NONE)
    } else {
        val previousUnread = index > 0 && belongsToGroup(items[index - 1])
        val nextUnread = index < items.lastIndex && belongsToGroup(items[index + 1])
        val position = when {
            !previousUnread && !nextUnread -> ChatAdapter.UnreadGroupPosition.SINGLE
            !previousUnread -> ChatAdapter.UnreadGroupPosition.FIRST
            nextUnread -> ChatAdapter.UnreadGroupPosition.MIDDLE
            else -> ChatAdapter.UnreadGroupPosition.LAST
        }
        item.copy(unreadGroupPosition = position)
    }
}
