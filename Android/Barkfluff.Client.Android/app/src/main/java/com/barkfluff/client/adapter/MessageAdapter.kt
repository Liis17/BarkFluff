package com.barkfluff.client.adapter

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.net.Uri
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.imageLoader
import coil.load
import coil.dispose
import com.barkfluff.client.R
import com.barkfluff.client.badges.PrimaryBadgeView
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ItemAttachmentAudioBinding
import com.google.android.material.card.MaterialCardView
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.color.MaterialColors
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel
import com.barkfluff.client.databinding.ItemAttachmentDocumentBinding
import com.barkfluff.client.databinding.ItemAttachmentVideoBinding
import com.barkfluff.client.databinding.ItemMessageDateSeparatorBinding
import com.barkfluff.client.databinding.ItemMessageReceivedBinding
import com.barkfluff.client.databinding.ItemMessageSentBinding
import com.barkfluff.client.databinding.ViewMessageQuoteBinding
import com.barkfluff.client.audio.AudioPlayback
import com.barkfluff.client.audio.AudioTrack
import com.barkfluff.client.utils.AudioWaveformExtractor
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.chat.isOwnMessage
import com.barkfluff.client.cache.OutgoingAttachmentKind
import com.barkfluff.client.send.OutgoingAttachmentUi
import com.barkfluff.client.send.OutgoingAttachmentUploadState
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.view.M3ContextMenu
import barkfluff.shared.Shared
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.WeakHashMap

internal enum class MediaCellAction { DOWNLOAD, PROGRESS, PLAY, OPEN }

internal fun mediaCellAction(state: AttachmentDownloadState, originalShown: Boolean, isVideo: Boolean): MediaCellAction =
    when {
        state is AttachmentDownloadState.Downloading -> MediaCellAction.PROGRESS
        state !is AttachmentDownloadState.Cached && !originalShown -> MediaCellAction.DOWNLOAD
        isVideo -> MediaCellAction.PLAY
        else -> MediaCellAction.OPEN
    }

/**
 * Адаптер для отображения сообщений в чате с разделителями дат.
 * Поддерживает четыре типа view: отправленные сообщения, полученные сообщения,
 * разделители дат и разделитель непрочитанных сообщений.
 */
class MessageAdapter(
    private val playback: AudioPlayback,
    private val playbackChatId: String = "",
    private val playbackChatTitle: String = "",
    private val playbackOtherUserId: Long = 0L,
    private val currentUserId: Long,
    private val isGroupChat: Boolean,
    private val attachmentLoader: AttachmentLoader = EmptyAttachmentLoader,
    /** Закругление облачков сообщений в dp (0..30). */
    var messageCornerRadiusDp: Int = 28,
    /** Размер стикеров в чате в dp. */
    var stickerSizeDp: Int = GlobalParam.DEFAULT_STICKER_SIZE_DP,
    /** Единственная граница событий строки; adapter не знает о навигации и domain side effects. */
    private val eventSink: MessageRowEventSink? = null,
    private val autoDownloadViews: AttachmentAutoDownloadViews? = null,
    private val allowOfflineActions: Boolean = true,
    /** После голосового включать следующие голосовые списка. */
    private val queueVoices: Boolean = false,
    private val inlineTextSelection: Boolean = false,
) : ListAdapter<MessageItem, RecyclerView.ViewHolder>(MessageDiffCallback()) {

    /** Запрос поиска по чату, совпадения с которым подсвечены в пузырях. */
    var searchQuery: String = ""
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount, PAYLOAD_SEARCH)
        }

    private val audioPlaybackController = AudioPlaybackController(playback)
    private val viewOperations = ViewBoundOperationController()
    private val contentRenderer = MessageContentRenderer()
    private val attachmentRenderer = MessageAttachmentRenderer(attachmentLoader)
    private val audioRenderer = MessageAudioRenderer(audioPlaybackController)
    private val boundMediaWidthsPx = WeakHashMap<View, Int>()
    private val mediaWidthLayoutListeners = WeakHashMap<View, View.OnLayoutChangeListener>()
    private val pendingStickers = WeakHashMap<ImageView, Shared.MessageAttachment>()

    fun recheckAttachments(fileIds: Set<String>) {
        autoDownloadViews?.recheck(fileIds)
    }

    fun retryPendingStickers() {
        pendingStickers.toMap().forEach { (view, attachment) ->
            if (view.isAttachedToWindow && view.isShown) loadStickerImage(view, attachment)
        }
    }

    /** Возвращает MessageItem по позиции для обработчика свайпа (ItemTouchHelper). null если позиция вне диапазона или не сообщение. */
    fun isAttachmentCached(fileId: String): Boolean = attachmentLoader.hasCached(fileId)

    /** Удаляет аудио из кеша; [row] — видимая строка вложения, её сразу переводим в состояние «не скачано». */
    fun removeCachedAudio(fileId: String, isVoice: Boolean, row: View?) {
        audioPlaybackController.remove(fileId)
        attachmentLoader.deleteCached(fileId)
        val binding = row?.let(ItemAttachmentAudioBinding::bind) ?: return
        resetAudioRow(binding, isVoice)
    }

    private fun resetAudioRow(binding: ItemAttachmentAudioBinding, isVoice: Boolean) {
        if (binding.playPauseButton.isEnabled) {
            viewOperations.cancel(binding.voiceWaveform)
            binding.voiceWaveform.resetAmplitudes()
            binding.voiceWaveform.contentDescription = null
        }
        binding.downloadButton.visibility = View.VISIBLE
        binding.downloadButton.isEnabled = true
        binding.downloadButton.alpha = 1f
        binding.downloadProgressBar.visibility = View.GONE
        binding.audioSeekBar.visibility = View.GONE
        binding.audioSeekBar.progress = 0
        binding.voiceWaveform.visibility = if (isVoice) View.VISIBLE else View.GONE
        binding.voiceWaveform.isEnabled = false
        binding.fileNameText.visibility = if (isVoice) View.GONE else View.VISIBLE
        binding.playPauseButton.isEnabled = false
        binding.playPauseButton.alpha = 0.4f
        binding.durationText.text = formatAudioTime(0L)
    }

    fun getMessageAt(position: Int): MessageItem? {
        if (position < 0 || position >= itemCount) return null
        val item = getItem(position)
        return if (item.type == MessageType.MESSAGE) item else null
    }

    /**
     * Показывает/скрывает индикатор выделения и переключает его иконку по состоянию выбора.
     * Для [contentColumn] (только у входящих — у исходящих под индикатор уже есть готовый
     * отступ) сдвигает содержимое вправо через translationX, освобождая место слева.
     */
    private fun bindSelectionIndicator(root: View, indicator: ImageView, contentColumn: View?, item: MessageItem) {
        val isSelectable = item.selectionEnabled && item.type == MessageType.MESSAGE
        val density = root.resources.displayMetrics.density
        val hiddenOffset = -12f * density
        indicator.animate().cancel()
        if (isSelectable) {
            val wasVisible = indicator.visibility == View.VISIBLE
            if (!wasVisible) {
                indicator.visibility = View.VISIBLE
                indicator.alpha = 0f
                indicator.translationX = hiddenOffset
            }
            val previousSelection = indicator.getTag(R.id.tag_message_selection_checked) as? Boolean
            indicator.setImageResource(
                if (item.isSelected) R.drawable.icon_select else R.drawable.ic_circle_outline
            )
            indicator.setTag(R.id.tag_message_selection_checked, item.isSelected)
            if (!ValueAnimator.areAnimatorsEnabled()) {
                indicator.alpha = 1f
                indicator.translationX = 0f
                indicator.scaleX = 1f
                indicator.scaleY = 1f
            } else {
                indicator.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setDuration(SELECTION_ANIMATION_MS)
                    .setInterpolator(SELECTION_INTERPOLATOR)
                    .start()
                if (wasVisible && previousSelection != null && previousSelection != item.isSelected) {
                    indicator.scaleX = 0.72f
                    indicator.scaleY = 0.72f
                    indicator.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(CHECK_ANIMATION_MS)
                        .setInterpolator(SELECTION_INTERPOLATOR)
                        .start()
                }
            }
            indicator.setOnClickListener {
                eventSink?.onSelectionToggle(item.messageId)
            }
        } else {
            indicator.setOnClickListener(null)
            if (indicator.visibility == View.VISIBLE && ValueAnimator.areAnimatorsEnabled()) {
                indicator.animate()
                    .alpha(0f)
                    .translationX(hiddenOffset)
                    .setDuration(SELECTION_ANIMATION_MS)
                    .setInterpolator(SELECTION_INTERPOLATOR)
                    .withEndAction {
                        indicator.visibility = View.GONE
                        indicator.alpha = 1f
                        indicator.translationX = 0f
                    }
                    .start()
            } else {
                indicator.visibility = View.GONE
                indicator.alpha = 1f
                indicator.translationX = 0f
            }
        }
        if (contentColumn != null) {
            val targetTranslation = if (isSelectable) SELECTION_SHIFT_DP * density else 0f
            contentColumn.animate().cancel()
            if (ValueAnimator.areAnimatorsEnabled()) {
                contentColumn.animate()
                    .translationX(targetTranslation)
                    .setDuration(SELECTION_ANIMATION_MS)
                    .setInterpolator(SELECTION_INTERPOLATOR)
                    .start()
            } else {
                contentColumn.translationX = targetTranslation
            }
        }
        bindSelectionBackground(root, item.isSelected && isSelectable)
    }

    private fun bindSelectionBackground(root: View, selected: Boolean) {
        val existing = root.getTag(R.id.tag_message_selection_background) as? ColorDrawable
        val oldAnimator = root.getTag(R.id.tag_message_selection_animator) as? ValueAnimator
        root.setTag(R.id.tag_message_selection_animator, null)
        oldAnimator?.cancel()
        if (!selected && existing == null) return

        val drawable = existing ?: ColorDrawable().also {
            it.alpha = 0
            root.setTag(R.id.tag_message_selection_background, it)
            root.foreground = it
        }
        drawable.color = MaterialColors.getColor(root, androidx.appcompat.R.attr.colorPrimary)
        if (root.foreground !== drawable) root.foreground = drawable
        val targetAlpha = if (selected) SELECTION_BACKGROUND_ALPHA else 0
        if (!ValueAnimator.areAnimatorsEnabled()) {
            drawable.alpha = targetAlpha
            if (!selected) {
                root.foreground = null
                root.setTag(R.id.tag_message_selection_background, null)
            }
            return
        }
        val animator = ValueAnimator.ofInt(drawable.alpha, targetAlpha).apply {
            duration = SELECTION_ANIMATION_MS
            interpolator = SELECTION_INTERPOLATOR
            addUpdateListener { drawable.alpha = it.animatedValue as Int }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (root.getTag(R.id.tag_message_selection_animator) !== animation) return
                    root.setTag(R.id.tag_message_selection_animator, null)
                    if (!selected) {
                        root.foreground = null
                        root.setTag(R.id.tag_message_selection_background, null)
                    }
                }
            })
        }
        root.setTag(R.id.tag_message_selection_animator, animator)
        animator.start()
    }

    companion object {
        /** Совпадает с layout_marginTop у timeStatusLayout в item_message_sent/received. */
        private const val TIME_STATUS_TOP_MARGIN_DP = 2f
        /** Поднимает строку времени на уровень длительности под волной голосового. */
        private const val VOICE_INLINE_TIME_OVERLAP_DP = 27f
        /** Насколько низ строки времени выше низа последней строки текста. */
        private const val INLINE_TIME_RAISE_DP = 2f
        /** Зазор между концом текста и временем в одной строке. */
        private const val INLINE_TIME_GAP_DP = 8f
        private const val VIEW_TYPE_SENT = 1
        private const val VIEW_TYPE_RECEIVED = 2
        private const val VIEW_TYPE_DATE_SEPARATOR = 3
        private const val VIEW_TYPE_UNREAD_SEPARATOR = 4
        private const val VIEW_TYPE_FOOTER = 5
        private const val VIEW_TYPE_SYSTEM = 6

        /**
         * Payload для случая, когда подгрузился кэш участников группы: меняются только
         * имя и мини-аватар отправителя, полный ребинд (с перезапуском загрузки вложений)
         * не нужен.
         */
        const val PAYLOAD_SENDER_INFO = "sender_info"

        /** Only outgoing upload indicators/status changed; media views stay bound and keep previews. */
        const val PAYLOAD_OUTGOING_PROGRESS = 1 shl 0
        /** Selection state changed; only the indicator, row tint and inbound content offset are rebound. */
        const val PAYLOAD_SELECTION = 1 shl 1
        /** Search query changed; only match spans over the rendered text are replaced. */
        const val PAYLOAD_SEARCH = 1 shl 2

        internal data class MergedPayload(val flags: Int, val senderInfoChanged: Boolean)

        internal fun mergePayloads(payloads: List<Any>): MergedPayload? {
            if (payloads.isEmpty()) return null
            var flags = 0
            var senderInfoChanged = false
            val knownFlags = PAYLOAD_OUTGOING_PROGRESS or PAYLOAD_SELECTION or PAYLOAD_SEARCH
            payloads.forEach { payload ->
                when (payload) {
                    PAYLOAD_SENDER_INFO -> senderInfoChanged = true
                    is Int -> {
                        if (payload and knownFlags.inv() != 0) return null
                        flags = flags or payload
                    }
                    else -> return null
                }
            }
            return if (flags == 0 && !senderInfoChanged) null
            else MergedPayload(flags = flags, senderInfoChanged = senderInfoChanged)
        }

        /** «Хвостик» последнего пузыря в серии. */
        private const val BUBBLE_TAIL_CORNER_DP = 8f
        /** Отступ между сериями сообщений. */
        private const val BUBBLE_GROUP_GAP_DP = 8
        /** Отступ между сообщениями внутри одной серии. */
        private const val BUBBLE_INNER_GAP_DP = 2
        /** Без скругления (для мест, где форма пузыря не пробрасывается, напр. вложения в forward-цитате). */
        private val ZERO_CORNERS = floatArrayOf(0f, 0f, 0f, 0f)
        /** Сдвиг contentColumn у входящих в режиме выделения: 24dp индикатор + 8dp зазор. */
        private const val SELECTION_SHIFT_DP = 32f
        private const val SELECTION_ANIMATION_MS = 180L
        private const val CHECK_ANIMATION_MS = 150L
        private const val SELECTION_BACKGROUND_ALPHA = 36
        private val SELECTION_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)

    }

    /** Резолвит цветной theme-атрибут (?attr/colorPrimary и т.п.) в int color. */
    private fun resolveThemeColor(ctx: Context, attr: Int): Int {
        val tv = android.util.TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    /**
     * Применяет иконку статуса доставки к ImageView. Маппинг ReadStatus → drawable + tint
     * соответствует M3 Expressive feedback (часы → одна галочка → две → две filled primary).
     * FAILED перекрывает текущий tint на colorError.
     */
    private fun applyDeliveryStatusIcon(
        view: ImageView,
        status: ReadStatus,
        useLightTint: Boolean = false
    ) {
        val ctx = view.context
        val lightTint = if (useLightTint) ColorStateList.valueOf(android.graphics.Color.WHITE) else null
        when (status) {
            ReadStatus.NONE -> view.visibility = View.GONE
            ReadStatus.SENDING -> {
                view.setImageResource(R.drawable.ic_status_sending)
                view.imageTintList = lightTint
                view.visibility = View.VISIBLE
            }
            ReadStatus.SENT -> {
                view.setImageResource(R.drawable.ic_status_sent)
                view.imageTintList = lightTint
                view.visibility = View.VISIBLE
            }
            ReadStatus.DELIVERED -> {
                view.setImageResource(R.drawable.ic_status_delivered)
                view.imageTintList = lightTint
                view.visibility = View.VISIBLE
            }
            ReadStatus.READ -> {
                view.setImageResource(R.drawable.ic_status_read)
                view.imageTintList = lightTint
                    ?: ColorStateList.valueOf(resolveThemeColor(ctx, androidx.appcompat.R.attr.colorPrimary))
                view.visibility = View.VISIBLE
            }
            ReadStatus.FAILED -> {
                view.setImageResource(R.drawable.ic_status_error)
                view.imageTintList = ColorStateList.valueOf(resolveThemeColor(ctx, androidx.appcompat.R.attr.colorError))
                view.visibility = View.VISIBLE
            }
        }
    }

    private fun messageTimeText(item: MessageItem, context: Context): String =
        if (item.isWaitingForNetwork) context.getString(R.string.message_waiting_for_network)
        else contentRenderer.formatTime(item.timestamp)

    private fun applyOutgoingStatusIcon(view: ImageView, item: MessageItem, useLightTint: Boolean = false) {
        if (item.isWaitingForNetwork) view.visibility = View.GONE
        else applyDeliveryStatusIcon(view, item.readStatus, useLightTint)
    }

    override fun getItemViewType(position: Int): Int {
        val item = getItem(position)
        return when (item.type) {
            MessageType.FOOTER -> VIEW_TYPE_FOOTER
            MessageType.DATE_SEPARATOR -> VIEW_TYPE_DATE_SEPARATOR
            MessageType.UNREAD_SEPARATOR -> VIEW_TYPE_UNREAD_SEPARATOR
            MessageType.SYSTEM -> VIEW_TYPE_SYSTEM
            MessageType.MESSAGE -> if (item.isOwnMessage(currentUserId)) VIEW_TYPE_SENT else VIEW_TYPE_RECEIVED
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            VIEW_TYPE_SENT -> SentMessageViewHolder(
                ItemMessageSentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
            VIEW_TYPE_RECEIVED -> ReceivedMessageViewHolder(
                ItemMessageReceivedBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
            VIEW_TYPE_UNREAD_SEPARATOR -> UnreadSeparatorViewHolder(
                ItemMessageDateSeparatorBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
            VIEW_TYPE_FOOTER -> FooterViewHolder(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_message_footer, parent, false)
            )
            VIEW_TYPE_SYSTEM -> SystemMessageViewHolder(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_message_system, parent, false)
            )
            else -> DateSeparatorViewHolder(
                ItemMessageDateSeparatorBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        autoDownloadViews?.recycleTree(holder.itemView)
        clearMediaImages(holder.itemView)
        viewOperations.cancelTree(holder.itemView)
        val item = getItem(position)
        when (holder) {
            is SentMessageViewHolder -> holder.bind(item, groupPositionOf(position))
            is ReceivedMessageViewHolder -> holder.bind(item, groupPositionOf(position))
            is DateSeparatorViewHolder -> holder.bind(item)
            is UnreadSeparatorViewHolder -> holder.bind(item)
            is SystemMessageViewHolder -> holder.bind(item)
            is FooterViewHolder -> { /* спейсер, биндинг не нужен */ }
        }
        if (searchQuery.isNotBlank()) bindSearchMatches(holder)
        eventSink?.onMessageTextAttached(item, holder.itemView)
    }

    private fun bindSearchMatches(holder: RecyclerView.ViewHolder) {
        val container = holder.itemView.findViewById<ViewGroup>(R.id.messageMarkdownContainer) ?: return
        MessageSearchHighlighter.apply(
            container,
            searchQuery,
            background = resolveThemeColor(container.context, com.google.android.material.R.attr.colorTertiaryContainer),
            foreground = resolveThemeColor(container.context, com.google.android.material.R.attr.colorOnTertiaryContainer),
        )
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }

        val mergedPayload = mergePayloads(payloads)
        if (mergedPayload == null) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }

        val item = getItem(position)
        if (mergedPayload.senderInfoChanged && holder is ReceivedMessageViewHolder) {
            holder.bindSenderInfo(item)
        }
        if (mergedPayload.flags and PAYLOAD_OUTGOING_PROGRESS != 0 && holder is SentMessageViewHolder) {
            holder.bindOutgoingProgress(item)
        }
        if (mergedPayload.flags and PAYLOAD_SELECTION != 0) {
            when (holder) {
                is SentMessageViewHolder -> holder.bindSelection(item)
                is ReceivedMessageViewHolder -> holder.bindSelection(item)
            }
        }
        if (mergedPayload.flags and PAYLOAD_SEARCH != 0) {
            bindSearchMatches(holder)
            eventSink?.onMessageTextAttached(item, holder.itemView)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        autoDownloadViews?.recycleTree(holder.itemView)
        mediaWidthLayoutListeners.remove(holder.itemView)?.let(holder.itemView::removeOnLayoutChangeListener)
        boundMediaWidthsPx.remove(holder.itemView)
        clearMediaImages(holder.itemView)
        viewOperations.cancelTree(holder.itemView)
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        autoDownloadViews?.detach(recyclerView)
        mediaWidthLayoutListeners.toMap().forEach { (view, listener) ->
            view.removeOnLayoutChangeListener(listener)
        }
        mediaWidthLayoutListeners.clear()
        pendingStickers.clear()
        boundMediaWidthsPx.clear()
        viewOperations.cancelAll()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        autoDownloadViews?.attach(recyclerView)
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        getMessageAt(holder.bindingAdapterPosition)?.let { eventSink?.onMessageTextAttached(it, holder.itemView) }
        autoDownloadViews?.refresh()
    }

    private fun clearMediaImages(root: View) {
        if (root is ImageView && pendingStickers.remove(root) != null) root.tag = null
        if (root is ImageView && root.id == R.id.thumbnailImage) {
            root.dispose()
            root.tag = null
        }
        if (root is ViewGroup) for (index in 0 until root.childCount) clearMediaImages(root.getChildAt(index))
    }

    /** Место сообщения в серии подряд идущих сообщений одного отправителя. */
    data class GroupPosition(val isFirst: Boolean, val isLast: Boolean)

    private fun groupPositionOf(position: Int): GroupPosition {
        val item = getItem(position)
        val previous = if (position > 0) getItem(position - 1) else null
        val next = if (position < itemCount - 1) getItem(position + 1) else null
        fun continues(neighbour: MessageItem?) =
            neighbour != null && neighbour.type == MessageType.MESSAGE && neighbour.senderId == item.senderId
        return GroupPosition(isFirst = !continues(previous), isLast = !continues(next))
    }

    /**
     * Форма пузыря по макету M3E: серия сообщений одного отправителя срастается,
     * «хвостик» (маленький угол) остаётся только у последнего сообщения серии.
     */
    /** Радиусы углов пузыря [topLeft, topRight, bottomRight, bottomLeft] в px, по той же логике, что и облачко. */
    private fun computeBubbleCorners(density: Float, group: GroupPosition, isSentByMe: Boolean): FloatArray {
        val big = messageCornerRadiusDp * density
        val mid = big / 2f
        val small = minOf(BUBBLE_TAIL_CORNER_DP * density, mid)
        return if (isSentByMe) {
            floatArrayOf(
                big,
                if (group.isFirst) big else mid,
                if (group.isLast) small else mid,
                big
            )
        } else {
            floatArrayOf(
                if (group.isFirst) big else mid,
                big,
                big,
                if (group.isLast) small else mid
            )
        }
    }

    /**
     * Радиусы углов одной ячейки медиа-сетки: угол пузыря наследуется только той ячейкой,
     * что физически стоит в соответствующем углу сетки, внутренние стыки ячеек — прямые.
     */
    private fun mediaCellCorners(
        bubbleCorners: FloatArray,
        roundTop: Boolean,
        roundBottom: Boolean,
        isTopRow: Boolean,
        isBottomRow: Boolean,
        isLeftCol: Boolean,
        isRightCol: Boolean
    ): FloatArray = floatArrayOf(
        if (isTopRow && isLeftCol && roundTop) bubbleCorners[0] else 0f,
        if (isTopRow && isRightCol && roundTop) bubbleCorners[1] else 0f,
        if (isBottomRow && isRightCol && roundBottom) bubbleCorners[2] else 0f,
        if (isBottomRow && isLeftCol && roundBottom) bubbleCorners[3] else 0f
    )

    /** Применяет per-corner скругление к превью и видео-оверлею ячейки медиа-сетки. */
    private fun applyMediaCellCorners(cellView: View, corners: FloatArray) {
        val thumbnail = cellView.findViewById<ShapeableImageView>(R.id.thumbnailImage)
        thumbnail.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setTopLeftCornerSize(corners[0])
            .setTopRightCornerSize(corners[1])
            .setBottomRightCornerSize(corners[2])
            .setBottomLeftCornerSize(corners[3])
            .build()

        cellView.findViewById<View>(R.id.videoOverlay).background = GradientDrawable().apply {
            setColor(0x52000000)
            cornerRadii = floatArrayOf(
                corners[0], corners[0],
                corners[1], corners[1],
                corners[2], corners[2],
                corners[3], corners[3]
            )
        }
    }

    private fun applyBubbleShape(card: MaterialCardView, group: GroupPosition, isSentByMe: Boolean) {
        val density = card.resources.displayMetrics.density
        val c = computeBubbleCorners(density, group, isSentByMe)
        // Однострочный пузырь ниже двух радиусов из настроек: без ограничения соседние углы
        // перекрываются и форма рисуется с «шипом» сбоку.
        fun clamped(px: Float) = com.google.android.material.shape.CornerSize { bounds ->
            minOf(px, bounds.height() / 2f, bounds.width() / 2f)
        }
        card.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setTopLeftCornerSize(clamped(c[0]))
            .setTopRightCornerSize(clamped(c[1]))
            .setBottomRightCornerSize(clamped(c[2]))
            .setBottomLeftCornerSize(clamped(c[3]))
            .build()
    }

    /** Сообщения внутри серии стоят плотнее, чем соседние серии. */
    private fun applyGroupSpacing(root: View, group: GroupPosition) {
        val density = root.resources.displayMetrics.density
        val spacing = if (group.isLast) BUBBLE_GROUP_GAP_DP else BUBBLE_INNER_GAP_DP
        root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            bottomMargin = (spacing * density).toInt()
        }
    }

    inner class SystemMessageViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val systemText: android.widget.TextView = view.findViewById(R.id.systemText)
        fun bind(item: MessageItem) {
            systemText.text = item.text.ifBlank { item.dateText }
        }
    }

    /** Тап в пустую часть строки сообщения ведёт себя как тап по видимому пузырю (или стикеру). */
    private fun bindRowClick(row: View, card: View, sticker: View, listener: View.OnClickListener) {
        row.setOnClickListener { listener.onClick(if (sticker.visibility == View.VISIBLE) sticker else card) }
    }

    // ─── Sent Message ViewHolder ───────────────────────────────────────────────

    inner class FooterViewHolder(view: View) : RecyclerView.ViewHolder(view)

    inner class SentMessageViewHolder(
        private val binding: ItemMessageSentBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private var renderedWaitingForNetwork = false

        fun bind(item: MessageItem, group: GroupPosition) {
            renderedWaitingForNetwork = item.isWaitingForNetwork
            applyGroupSpacing(binding.root, group)
            // Индикатор выделения уже попадает в существующий отступ слева — сдвигать нечего.
            bindSelectionIndicator(binding.root, binding.selectionIndicator, contentColumn = null, item)

            // Клик по пузырю или в пустое место строки рядом с ним открывает меню действий:
            // у сообщения из одной картинки тап по пузырю открывает просмотр, а удержание — выделение.
            // В режиме выделения клик по пузырю переключает выбор вместо открытия меню.
            val bubbleClickListener = View.OnClickListener { v ->
                if (eventSink?.isSelectionActive() ?: item.selectionEnabled) {
                    eventSink?.onSelectionToggle(item.messageId)
                } else {
                    eventSink?.onMessageActionRequested(v, item)
                }
            }
            binding.messageCard.setOnClickListener(bubbleClickListener)
            binding.stickerContainer.setOnClickListener(bubbleClickListener)
            bindRowClick(binding.root, binding.messageCard, binding.stickerContainer, bubbleClickListener)

            // Цитата reply (выше текста) и forward (ниже текста) — выбираем какую показать
            bindQuoteSplit(binding.replyQuote, binding.forwardQuotesContainer, item.attachments, item.replyTo, binding.root, item.messageId)

            // Вложения для основного отображения (без FORWARDED_MESSAGE — он рендерится через quote)
            val displayedAttachments = item.attachments.filter {
                it.type != Shared.MessageAttachmentType.FORWARDED_MESSAGE
            }

            // Определяем, является ли сообщение «чистым стикером»
            val isPureSticker = item.text.isBlank() &&
                displayedAttachments.size == 1 &&
                displayedAttachments[0].type == Shared.MessageAttachmentType.STICKER

            if (isPureSticker) {
                // Показать стикер без облачка
                binding.messageCard.visibility = View.GONE
                binding.stickerContainer.visibility = View.VISIBLE
                binding.stickerTimeStatusLayout.visibility = View.VISIBLE

                val attachment = displayedAttachments[0]
                applyStickerSize(binding.stickerImageView)
                loadStickerImage(binding.stickerImageView, attachment)
                bindStickerInteractions(binding.stickerContainer, attachment.fileId, bubbleClickListener)

                binding.stickerTimeTextView.text = messageTimeText(item, binding.root.context)
                applyOutgoingStatusIcon(binding.stickerReadStatusImageView, item, useLightTint = true)
            } else {
                // Обычное сообщение с облачком
                binding.messageCard.visibility = View.VISIBLE
                binding.stickerContainer.visibility = View.GONE
                binding.stickerTimeStatusLayout.visibility = View.GONE

                // Форма пузыря: базовый радиус — из настроек персонализации
                applyBubbleShape(binding.messageCard, group, isSentByMe = true)
                val bubbleCorners = computeBubbleCorners(
                    binding.root.resources.displayMetrics.density, group, isSentByMe = true
                )
                val roundMediaTop = binding.replyQuote.quoteContainer.visibility != View.VISIBLE
                val roundMediaBottom = item.text.isBlank() &&
                    binding.forwardQuotesContainer.visibility != View.VISIBLE

                if (item.text.isNotBlank()) {
                    binding.messageTextView.messageBubble = binding.messageCard.takeIf { inlineTextSelection }
                    contentRenderer.renderText(
                        binding.messageMarkdownContainer,
                        binding.messageTextView,
                        item.text
                    )
                    binding.messageTextView.visibility = View.VISIBLE
                } else {
                    contentRenderer.clearText(
                        binding.messageMarkdownContainer,
                        binding.messageTextView
                    )
                }

                binding.timeTextView.text = messageTimeText(item, binding.root.context)
                binding.editedLabelTextView.visibility = if (item.isEdited) View.VISIBLE else View.GONE

                applyOutgoingStatusIcon(binding.readStatusImageView, item)

                val hasOutgoingMedia = item.outgoingAttachments.any { it.isOutgoingMedia() }
                val hasLocalMediaPreview = item.outgoingAttachments.isEmpty() && item.localPreviewUris.isNotEmpty()
                val showMediaTimeOverlay = item.text.isBlank() &&
                    (hasOutgoingMedia || hasLocalMediaPreview || displayedAttachments.isPureMedia())
                binding.timeStatusLayout.visibility = if (showMediaTimeOverlay) View.GONE else View.VISIBLE
                applyTimePlacement(
                    binding.timeStatusLayout,
                    binding.messageTextView,
                    binding.messageMarkdownContainer,
                    item,
                    displayedAttachments,
                    binding.forwardQuotesContainer,
                )

                if (item.outgoingAttachments.isNotEmpty()) {
                    val mediaWidthPx = if (hasOutgoingMedia) calcMediaWidthPx(binding.root) else 0
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = if (mediaWidthPx > 0) mediaWidthPx else ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                    binding.attachmentsContainer.removeAllViews()
                    val (outgoingView, mediaGrid) = buildOutgoingAttachments(
                        binding.attachmentsContainer,
                        item.outgoingAttachments,
                        item,
                        mediaWidthPx,
                        bubbleCorners,
                        roundMediaTop,
                        roundMediaBottom,
                    )
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = outgoingView.layoutParams.width
                    }
                    binding.attachmentsContainer.addView(outgoingView)
                    if (showMediaTimeOverlay && mediaGrid != null) bindMediaTimeOverlay(mediaGrid, item)
                    binding.attachmentsContainer.visibility = View.VISIBLE
                } else if (item.localPreviewUris.isNotEmpty()) {
                    // Оптимистичное сообщение: вложения ещё не на сервере — рендерим локальные превью.
                    val mediaWidthPx = calcMediaWidthPx(binding.root)
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = mediaWidthPx
                    }
                    binding.attachmentsContainer.removeAllViews()
                    val localGrid = buildLocalMediaGrid(
                        binding.root.context, item.localPreviewUris, mediaWidthPx,
                        bubbleCorners, roundMediaTop, roundMediaBottom
                    )
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = localGrid.layoutParams.width
                    }
                    binding.attachmentsContainer.addView(localGrid)
                    if (showMediaTimeOverlay) {
                        bindMediaTimeOverlay(binding.attachmentsContainer, item)
                    }
                    binding.attachmentsContainer.visibility = View.VISIBLE
                } else if (displayedAttachments.isNotEmpty()) {
                    val hasMedia = displayedAttachments.any {
                        it.type == Shared.MessageAttachmentType.IMAGE ||
                        it.type == Shared.MessageAttachmentType.GIF  ||
                        it.type == Shared.MessageAttachmentType.VIDEO
                    }
                    val mediaWidthPx = if (hasMedia) calcMediaWidthPx(binding.root) else 0
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = if (mediaWidthPx > 0) mediaWidthPx else ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                    setupAttachmentsContainer(
                        binding.attachmentsContainer,
                        displayedAttachments,
                        mediaWidthPx,
                        isSentByMe = true,
                        allowOfflineActions = allowOfflineActions && item.outgoingState == null,
                        sourceMessageId = item.messageId,
                        mediaCorners = bubbleCorners,
                        roundMediaTop = roundMediaTop,
                        roundMediaBottom = roundMediaBottom
                    )
                    if (showMediaTimeOverlay) {
                        bindMediaTimeOverlay(binding.attachmentsContainer, item)
                    }
                    binding.attachmentsContainer.visibility = View.VISIBLE
                } else {
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                    binding.attachmentsContainer.visibility = View.GONE
                    binding.attachmentsContainer.removeAllViews()
                }

            }
        }

        fun bindOutgoingProgress(item: MessageItem) {
            val waitingChanged = renderedWaitingForNetwork != item.isWaitingForNetwork
            if (waitingChanged) {
                renderedWaitingForNetwork = item.isWaitingForNetwork
                val label = messageTimeText(item, binding.root.context)
                binding.timeTextView.text = label
                binding.stickerTimeTextView.text = label
                binding.attachmentsContainer.findViewById<android.widget.TextView>(R.id.mediaTimeTextView)?.text = label
            }
            applyOutgoingStatusIcon(binding.readStatusImageView, item)
            applyOutgoingStatusIcon(binding.stickerReadStatusImageView, item, useLightTint = true)
            binding.attachmentsContainer.findViewById<ImageView>(R.id.mediaReadStatusImageView)?.let {
                applyOutgoingStatusIcon(it, item, useLightTint = true)
            }
            if (waitingChanged && binding.timeStatusLayout.visibility == View.VISIBLE) {
                applyTimePlacement(
                    binding.timeStatusLayout,
                    binding.messageTextView,
                    binding.messageMarkdownContainer,
                    item,
                    item.attachments.filter { it.type != Shared.MessageAttachmentType.FORWARDED_MESSAGE },
                    binding.forwardQuotesContainer,
                )
            }
            updateOutgoingUploadViews(binding.attachmentsContainer, item)
        }

        fun bindSelection(item: MessageItem) {
            bindSelectionIndicator(binding.root, binding.selectionIndicator, contentColumn = null, item)
        }
    }

    // ─── Received Message ViewHolder ──────────────────────────────────────────

    inner class ReceivedMessageViewHolder(
        private val binding: ItemMessageReceivedBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        /** Вызывается и из полного bind, и из частичного обновления по PAYLOAD_SENDER_INFO. */
        fun bindSenderInfo(item: MessageItem) {
            if (!isGroupChat || item.continuesSenderGroup) {
                binding.senderInfoLayout.visibility = View.GONE
                return
            }
            binding.senderInfoLayout.visibility = View.VISIBLE

            // Имя и аватар отправителя берём из резолвера (кэш участников чата),
            // с фолбэком на поля самого сообщения.
            val resolved = eventSink?.senderInfo(item.senderId)
            val senderName = resolved?.first ?: item.senderName
            val senderAvatarFileId = resolved?.second ?: item.senderAvatarFileId

            binding.senderNameTextView.text = senderName
            PrimaryBadgeView.bind(binding.senderPrimaryBadge, item.senderId)

            if (!senderAvatarFileId.isNullOrBlank()) {
                AvatarLoader.loadByFileId(
                    imageView = binding.senderAvatarImageView,
                    placeholderView = binding.senderAvatarPlaceholder,
                    fileId = senderAvatarFileId,
                    displayName = senderName ?: "",
                    userId = item.senderId,
                    size = 48
                ) {
                    attachmentLoader.url(senderAvatarFileId)
                }
            } else {
                binding.senderAvatarImageView.visibility = View.GONE
                AvatarLoader.showPlaceholder(
                    binding.senderAvatarPlaceholder,
                    senderName ?: "",
                    item.senderId
                )
            }
        }

        fun bindSelection(item: MessageItem) {
            bindSelectionIndicator(binding.root, binding.selectionIndicator, binding.contentColumn, item)
        }

        fun bind(item: MessageItem, group: GroupPosition) {
            applyGroupSpacing(binding.root, group)
            // У входящих своего отступа под индикатор нет — в режиме выделения сдвигаем
            // весь контент вправо, освобождая место индикатору у левого края.
            bindSelectionIndicator(binding.root, binding.selectionIndicator, binding.contentColumn, item)

            // Клик по пузырю или в пустое место строки рядом с ним открывает меню действий:
            // у сообщения из одной картинки тап по пузырю открывает просмотр, а удержание — выделение.
            // В режиме выделения клик по пузырю переключает выбор вместо открытия меню.
            val bubbleClickListener = View.OnClickListener { v ->
                if (eventSink?.isSelectionActive() ?: item.selectionEnabled) {
                    eventSink?.onSelectionToggle(item.messageId)
                } else {
                    eventSink?.onMessageActionRequested(v, item)
                }
            }
            binding.messageCard.setOnClickListener(bubbleClickListener)
            binding.stickerContainer.setOnClickListener(bubbleClickListener)
            bindRowClick(binding.root, binding.messageCard, binding.stickerContainer, bubbleClickListener)

            // Цитата reply (выше текста) и forward (ниже текста)
            bindQuoteSplit(
                binding.replyQuote,
                binding.forwardQuotesContainer,
                item.attachments,
                item.replyTo,
                binding.root,
                item.messageId,
            )

            // Вложения для основного отображения (без FORWARDED_MESSAGE — рендерится через quote)
            val displayedAttachments = item.attachments.filter {
                it.type != Shared.MessageAttachmentType.FORWARDED_MESSAGE
            }

            bindSenderInfo(item)

            // Определяем, является ли сообщение «чистым стикером»
            val isPureSticker = item.text.isBlank() &&
                displayedAttachments.size == 1 &&
                displayedAttachments[0].type == Shared.MessageAttachmentType.STICKER

            if (isPureSticker) {
                // Показать стикер без облачка
                binding.messageCard.visibility = View.GONE
                binding.stickerContainer.visibility = View.VISIBLE
                binding.stickerTimeStatusLayout.visibility = View.VISIBLE

                val attachment = displayedAttachments[0]
                applyStickerSize(binding.stickerImageView)
                loadStickerImage(binding.stickerImageView, attachment)
                bindStickerInteractions(binding.stickerContainer, attachment.fileId, bubbleClickListener)

                binding.stickerTimeTextView.text = contentRenderer.formatTime(item.timestamp)
            } else {
                // Обычное сообщение с облачком
                binding.messageCard.visibility = View.VISIBLE
                binding.stickerContainer.visibility = View.GONE
                binding.stickerTimeStatusLayout.visibility = View.GONE

                // Форма пузыря: базовый радиус — из настроек персонализации
                applyBubbleShape(binding.messageCard, group, isSentByMe = false)
                val bubbleCorners = computeBubbleCorners(
                    binding.root.resources.displayMetrics.density, group, isSentByMe = false
                )
                val roundMediaTop = binding.replyQuote.quoteContainer.visibility != View.VISIBLE
                val roundMediaBottom = item.text.isBlank() &&
                    binding.forwardQuotesContainer.visibility != View.VISIBLE

                if (item.text.isNotBlank()) {
                    binding.messageTextView.messageBubble = binding.messageCard.takeIf { inlineTextSelection }
                    contentRenderer.renderText(
                        binding.messageMarkdownContainer,
                        binding.messageTextView,
                        item.text
                    )
                    binding.messageTextView.visibility = View.VISIBLE
                } else {
                    contentRenderer.clearText(
                        binding.messageMarkdownContainer,
                        binding.messageTextView
                    )
                }

                binding.timeTextView.text = contentRenderer.formatTime(item.timestamp)
                binding.editedLabelTextView.visibility = if (item.isEdited) View.VISIBLE else View.GONE

                val showMediaTimeOverlay = item.text.isBlank() && displayedAttachments.isPureMedia()
                binding.timeStatusLayout.visibility = if (showMediaTimeOverlay) View.GONE else View.VISIBLE
                applyTimePlacement(
                    binding.timeStatusLayout,
                    binding.messageTextView,
                    binding.messageMarkdownContainer,
                    item,
                    displayedAttachments,
                    binding.forwardQuotesContainer,
                )

                if (displayedAttachments.isNotEmpty()) {
                    val hasMedia = displayedAttachments.any {
                        it.type == Shared.MessageAttachmentType.IMAGE ||
                        it.type == Shared.MessageAttachmentType.GIF  ||
                        it.type == Shared.MessageAttachmentType.VIDEO
                    }
                    val mediaWidthPx = if (hasMedia) {
                        calcMediaWidthPx(binding.root)
                    } else 0
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = if (mediaWidthPx > 0) mediaWidthPx else ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                    setupAttachmentsContainer(
                        binding.attachmentsContainer,
                        displayedAttachments,
                        mediaWidthPx,
                        sourceMessageId = item.messageId,
                        mediaCorners = bubbleCorners,
                        roundMediaTop = roundMediaTop,
                        roundMediaBottom = roundMediaBottom
                    )
                    if (showMediaTimeOverlay) {
                        bindMediaTimeOverlay(binding.attachmentsContainer, item)
                    }
                    binding.attachmentsContainer.visibility = View.VISIBLE
                } else {
                    binding.attachmentsContainer.layoutParams = binding.attachmentsContainer.layoutParams.also {
                        it.width = ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                    binding.attachmentsContainer.visibility = View.GONE
                    binding.attachmentsContainer.removeAllViews()
                }
            }
        }
    }

    // ─── Separator ViewHolders ─────────────────────────────────────────────────

    inner class DateSeparatorViewHolder(
        private val binding: ItemMessageDateSeparatorBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: MessageItem) { binding.dateTextView.text = item.dateText }
    }

    inner class UnreadSeparatorViewHolder(
        private val binding: ItemMessageDateSeparatorBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: MessageItem) { binding.dateTextView.text = item.dateText }
    }

    // ─── Forward / Reply Quote ────────────────────────────────────────────────

    /**
     * Биндит цитату по явным данным сервера, а не по догадке:
     *   - reply: заполнено [replyTo] → компактный блок в [replyBinding] выше основного текста
     *   - forward: есть вложения FORWARDED_MESSAGE → блок на каждое пересланное в [forwardContainer] ниже текста
     *
     * Reply и forward больше не исключают друг друга: можно переслать сообщение, отвечая на
     * другое. Когда нет ни того, ни другого — оба контейнера скрыты.
     */
    private fun bindQuoteSplit(
        replyBinding: ViewMessageQuoteBinding,
        forwardContainer: LinearLayout,
        attachments: List<Shared.MessageAttachment>,
        replyTo: Shared.ReplyInfo?,
        messageRow: View,
        rowId: Long,
    ) {
        if (replyTo != null) {
            renderReply(replyBinding, replyTo)
        } else {
            hideQuote(replyBinding)
        }

        val forwarded = attachments.forwardsWithVoiceOffsets()

        forwardContainer.removeAllViews()

        if (forwarded.isEmpty()) {
            forwardContainer.visibility = View.GONE
            return
        }

        // Каждое пересланное сообщение — свой блок: пачку нельзя схлопнуть в один,
        // иначе часть пересланного просто не будет показана.
        val inflater = LayoutInflater.from(forwardContainer.context)
        val maxMediaWidthPx = (calcMediaWidthPx(messageRow) * 0.85f).toInt()
        for ((data, voiceOffset) in forwarded) {
            val quote = ViewMessageQuoteBinding.inflate(inflater, forwardContainer, false)
            renderForward(quote, data, maxMediaWidthPx, rowId, voiceOffset)
            forwardContainer.addView(quote.root)
        }
        forwardContainer.visibility = View.VISIBLE
    }

    private fun hideQuote(quote: ViewMessageQuoteBinding) {
        quote.quoteContainer.visibility = View.GONE
        quote.replyView.visibility = View.GONE
        quote.forwardView.visibility = View.GONE
    }

    private fun renderReply(quote: ViewMessageQuoteBinding, data: Shared.ReplyInfo) {
        quote.quoteContainer.visibility = View.VISIBLE
        quote.replyView.visibility = View.VISIBLE
        quote.forwardView.visibility = View.GONE

        if (data.isDeleted) {
            // Сервер не отдаёт ни текст, ни автора удалённого оригинала — цитата не должна
            // оставаться способом прочитать удалённое сообщение.
            quote.replyAuthorTextView.text = quote.replyView.context.getString(R.string.message_deleted)
            quote.replyPreviewTextView.text = ""
            quote.replyView.setOnClickListener(null)
            quote.replyView.isClickable = false
            return
        }

        quote.replyAuthorTextView.text = data.senderName.ifBlank {
            quote.replyView.context.getString(R.string.message_placeholder)
        }
        quote.replyPreviewTextView.text = buildReplyPreviewLine(data, quote.replyView.context)

        // Click по reply-блоку — переход к оригиналу
        val origId = data.messageId
        quote.replyView.isClickable = true
        quote.replyView.setOnClickListener {
            eventSink?.onReplyQuoteClick(origId)
        }
    }

    /** Превью для reply: текст оригинала, а если его нет — тип первого вложения. */
    private fun buildReplyPreviewLine(data: Shared.ReplyInfo, context: Context): String {
        if (data.textPreview.isNotBlank()) return contentRenderer.plainText(data.textPreview)

        return when (data.firstAttachmentType) {
            Shared.MessageAttachmentType.IMAGE, Shared.MessageAttachmentType.GIF -> context.getString(R.string.reply_photo)
            Shared.MessageAttachmentType.VIDEO -> context.getString(R.string.reply_video)
            Shared.MessageAttachmentType.VOICE -> context.getString(R.string.reply_voice)
            Shared.MessageAttachmentType.AUDIO -> context.getString(R.string.reply_audio)
            Shared.MessageAttachmentType.STICKER -> context.getString(R.string.reply_sticker)
            Shared.MessageAttachmentType.DOCUMENT -> context.getString(R.string.reply_file)
            else -> ""
        }
    }

    private fun renderForward(
        quote: ViewMessageQuoteBinding,
        data: Shared.ForwardedMessageAttachment,
        maxMediaWidthPx: Int,
        rowId: Long,
        voiceOffset: Int,
    ) {
        quote.quoteContainer.visibility = View.VISIBLE
        quote.replyView.visibility = View.GONE
        quote.forwardView.visibility = View.VISIBLE
        quote.forwardAuthorTextView.text = data.authorName.ifBlank {
            quote.forwardView.context.getString(R.string.forwarded_message)
        }

        // Медиа-вложения внутри пересланного сообщения (картинки/видео)
        val nestedAtts = data.attachmentsList
        if (nestedAtts.isNotEmpty()) {
            quote.forwardAttachmentsContainer.removeAllViews()
            setupAttachmentsContainer(
                quote.forwardAttachmentsContainer,
                nestedAtts,
                maxMediaWidthPx,
                isSentByMe = false,
                sourceMessageId = data.originalMessageId,
                rowId = rowId,
                voiceOffset = voiceOffset,
            )
            quote.forwardAttachmentsContainer.visibility = View.VISIBLE
        } else {
            quote.forwardAttachmentsContainer.visibility = View.GONE
            quote.forwardAttachmentsContainer.removeAllViews()
        }

        if (data.text.isNotBlank()) {
            quote.forwardTextTextView.text = contentRenderer.plainText(data.text)
            quote.forwardTextTextView.visibility = View.VISIBLE
        } else {
            quote.forwardTextTextView.visibility = View.GONE
        }
    }

    // ─── Sticker Helper ───────────────────────────────────────────────────────

    /** Клик по стикеру открывает окно набора; долгое нажатие — действия с сообщением. */
    private fun bindStickerInteractions(container: View, fileId: String, bubbleClickListener: View.OnClickListener) {
        container.setOnClickListener { v ->
            if (eventSink?.onStickerPackRequested(fileId) != true) bubbleClickListener.onClick(v)
        }
        container.setOnLongClickListener { v ->
            bubbleClickListener.onClick(v)
            true
        }
    }

    private fun loadStickerImage(imageView: ImageView, attachment: Shared.MessageAttachment) {
        pendingStickers[imageView] = attachment
        val fileId = if (attachment.previewFileId.isNotBlank()) attachment.previewFileId else attachment.fileId
        val previewUrl = attachmentRenderer.previewUrl(imageView.context, attachment)

        val getUrl: suspend () -> String? = if (previewUrl.isNotBlank()) {
            { previewUrl }
        } else {
            { attachmentLoader.url(fileId) }
        }

        ImageLoadHelper.loadByFileId(
            imageView = imageView,
            fileId = fileId,
            getUrlCallback = getUrl,
            onSuccess = { pendingStickers.remove(imageView) },
        )
    }

    private fun applyStickerSize(imageView: ImageView) {
        val sizePx = (stickerSizeDp * imageView.context.resources.displayMetrics.density + 0.5f).toInt()
        val params = imageView.layoutParams
        if (params.width != sizePx || params.height != sizePx) {
            params.width = sizePx
            params.height = sizePx
            imageView.layoutParams = params
        }
    }

    private fun List<Shared.MessageAttachment>.isPureMedia(): Boolean =
        isNotEmpty() && all {
            it.type == Shared.MessageAttachmentType.IMAGE ||
                it.type == Shared.MessageAttachmentType.GIF ||
                it.type == Shared.MessageAttachmentType.VIDEO
        }

    private fun bindMediaTimeOverlay(
        container: android.widget.FrameLayout,
        item: MessageItem
    ) {
        val overlay = LayoutInflater.from(container.context)
            .inflate(R.layout.view_media_time_status, container, false)
        overlay.findViewById<android.widget.TextView>(R.id.mediaTimeTextView).text =
            messageTimeText(item, container.context)
        applyOutgoingStatusIcon(
            overlay.findViewById(R.id.mediaReadStatusImageView),
            item,
            useLightTint = item.readStatus != ReadStatus.NONE
        )
        container.addView(overlay)
    }

    // ─── Color Helpers ─────────────────────────────────────────────────────────

    private fun resolveColor(context: Context, attr: Int): Int {
        val tv = android.util.TypedValue()
        context.theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    private fun resolveOnPrimaryContainerColor(context: Context): Int =
        resolveColor(context, com.google.android.material.R.attr.colorOnPrimaryContainer)

    private fun resolveOnPrimaryContainerVariantColor(context: Context): Int =
        androidx.core.graphics.ColorUtils.setAlphaComponent(resolveOnPrimaryContainerColor(context), 180)

    private fun resolvePrimaryContainerColor(context: Context): Int =
        resolveColor(context, com.google.android.material.R.attr.colorPrimaryContainer)

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /** Available row content width, including existing XML insets exactly once. */
    private fun calcMediaWidthPx(row: View): Int {
        val parent = row.parent as? View
        val rowWidth = row.width.takeIf { it > 0 } ?: parent?.let {
            it.width - it.paddingLeft - it.paddingRight
        }?.takeIf { it > 0 } ?: row.resources.displayMetrics.widthPixels
        val width = mediaContentWidthPx(rowWidth, row.paddingLeft, row.paddingRight)
        boundMediaWidthsPx[row] = width
        if (mediaWidthLayoutListeners[row] == null) {
            val listener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                if (view.width <= 0) return@OnLayoutChangeListener
                val measuredWidth = mediaContentWidthPx(view.width, view.paddingLeft, view.paddingRight)
                val previousWidth = boundMediaWidthsPx.put(view, measuredWidth)
                if (previousWidth == null || previousWidth == measuredWidth) return@OnLayoutChangeListener
                view.post {
                    val recyclerView = view.parent as? RecyclerView ?: return@post
                    val position = recyclerView.getChildViewHolder(view).bindingAdapterPosition
                    if (position != RecyclerView.NO_POSITION) notifyItemChanged(position)
                }
            }
            mediaWidthLayoutListeners[row] = listener
            row.addOnLayoutChangeListener(listener)
        }
        return width
    }

    // ─── Attachment Container Setup ───────────────────────────────────────────

    private fun setupAttachmentsContainer(
        container: ViewGroup,
        attachments: List<Shared.MessageAttachment>,
        mediaWidthPx: Int = 0,
        isSentByMe: Boolean = false,
        sourceMessageId: Long? = null,
        allowOfflineActions: Boolean = this.allowOfflineActions,
        mediaCorners: FloatArray = ZERO_CORNERS,
        roundMediaTop: Boolean = false,
        roundMediaBottom: Boolean = false,
        rowId: Long? = sourceMessageId,
        voiceOffset: Int = 0,
    ) {
        container.removeAllViews()

        // IMAGE + GIF + VIDEO → единая медиа-сетка
        val mediaItems = attachments.filter {
            it.type == Shared.MessageAttachmentType.IMAGE ||
            it.type == Shared.MessageAttachmentType.GIF  ||
            it.type == Shared.MessageAttachmentType.VIDEO
        }
        val stickers = attachments.filter { it.type == Shared.MessageAttachmentType.STICKER }
        val audios = attachments.filter {
            it.type == Shared.MessageAttachmentType.AUDIO ||
            it.type == Shared.MessageAttachmentType.VOICE
        }
        val docs   = attachments.filter {
            it.type == Shared.MessageAttachmentType.DOCUMENT ||
            it.type == Shared.MessageAttachmentType.MESSAGE_ATTACHMENT_TYPE_UNKNOWN
        }

        val context = container.context
        val wrapper = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Медиа-сетка (IMAGE / GIF / VIDEO) — ряды по алгоритму WPF MultiImageGrid.
        // Низ сетки скругляется под форму пузыря, только если медиа — последнее видимое
        // содержимое (иначе за ней идут стикеры/аудио/документы и низ должен остаться прямым).
        if (mediaItems.isNotEmpty() && mediaWidthPx > 0) {
            val effectiveRoundBottom = roundMediaBottom &&
                stickers.isEmpty() && audios.isEmpty() && docs.isEmpty()
            val mediaGrid = buildMediaGrid(
                context, mediaItems, mediaWidthPx, sourceMessageId,
                mediaCorners, roundMediaTop, effectiveRoundBottom
            )
            if (mediaItems.size == 1 && stickers.isEmpty() && audios.isEmpty() && docs.isEmpty()) {
                wrapper.layoutParams = (wrapper.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                    width = mediaGrid.layoutParams.width
                }
                container.layoutParams = container.layoutParams?.apply { width = mediaGrid.layoutParams.width }
            }
            wrapper.addView(mediaGrid)
        }

        // Стикеры (внутри облачка, когда есть текст или другие вложения)
        for (sticker in stickers) {
            val dm = context.resources.displayMetrics
            val stickerSizePx = (stickerSizeDp * dm.density + 0.5f).toInt()
            val cornerRadiusPx = 15 * dm.density
            val stickerView = ShapeableImageView(context).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(stickerSizePx, stickerSizePx).apply {
                    topMargin = (4 * dm.density + 0.5f).toInt()
                    bottomMargin = (4 * dm.density + 0.5f).toInt()
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                shapeAppearanceModel = ShapeAppearanceModel.builder()
                    .setAllCorners(CornerFamily.ROUNDED, cornerRadiusPx)
                    .build()
            }
            loadStickerImage(stickerView, sticker)
            wrapper.addView(stickerView)
        }

        // Audio rows
        var voiceIndex = voiceOffset
        for (audio in audios) {
            val rowIndex = if (queueVoices && audio.type == Shared.MessageAttachmentType.VOICE) voiceIndex++ else 0
            val audioView = inflateAudioRow(container, audio, isSentByMe, sourceMessageId, rowId ?: 0L, rowIndex)
            wrapper.addView(audioView)
        }

        // Document rows
        for (doc in docs) {
            val docView = inflateDocRow(container, doc, isSentByMe, allowOfflineActions)
            wrapper.addView(docView)
        }

        container.addView(wrapper)
    }

    // ─── Media Grid ───────────────────────────────────────────────────────────

    private fun buildMediaGrid(
        context: Context,
        mediaItems: List<Shared.MessageAttachment>,
        maxWidth: Int,
        sourceMessageId: Long?,
        bubbleCorners: FloatArray = ZERO_CORNERS,
        roundTop: Boolean = false,
        roundBottom: Boolean = false,
    ): View {
        val capped = mediaItems.take(10)
        return createMediaGrid(
            context = context,
            aspects = capped.map { MediaAspect(it.imageWidth, it.imageHeight) },
            maxWidth = maxWidth,
            bubbleCorners = bubbleCorners,
            roundTop = roundTop,
            roundBottom = roundBottom,
        ) { cell, index, corners ->
            bindMediaCell(cell, capped[index], capped, index, sourceMessageId, corners)
        }
    }

    private fun buildLocalMediaGrid(
        context: Context,
        uris: List<Uri>,
        maxWidth: Int,
        bubbleCorners: FloatArray = ZERO_CORNERS,
        roundTop: Boolean = false,
        roundBottom: Boolean = false,
    ): View {
        val capped = uris.take(10)
        return createMediaGrid(
            context = context,
            aspects = List(capped.size) { MediaAspect(0, 0) },
            maxWidth = maxWidth,
            bubbleCorners = bubbleCorners,
            roundTop = roundTop,
            roundBottom = roundBottom,
        ) { cell, index, corners ->
            applyMediaCellCorners(cell, corners)
            val uri = capped[index]
            val isVideo = context.contentResolver.getType(uri)?.startsWith("video/") == true
            cell.findViewById<View>(R.id.videoOverlay).visibility = if (isVideo) View.VISIBLE else View.GONE
            cell.findViewById<ImageView>(R.id.playIcon).visibility = if (isVideo) View.VISIBLE else View.GONE
            cell.findViewById<ImageView>(R.id.thumbnailImage).load(uri) {
                crossfade(150)
                error(R.drawable.bg_media_placeholder)
            }
        }
    }

    private fun createMediaGrid(
        context: Context,
        aspects: List<MediaAspect>,
        maxWidth: Int,
        bubbleCorners: FloatArray,
        roundTop: Boolean,
        roundBottom: Boolean,
        bindCell: (View, Int, FloatArray) -> Unit,
    ): android.widget.FrameLayout {
        val density = context.resources.displayMetrics.density
        val plan = MediaAlbumLayout.create(
            aspects = aspects,
            maxWidth = maxWidth,
            gap = (2 * density + 0.5f).toInt(),
            minTileSize = (56 * density + 0.5f).toInt(),
            minSingleHeight = (120 * density + 0.5f).toInt(),
            singleHeightExtra = (100 * density + 0.5f).toInt(),
        )
        return android.widget.FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(plan.width, plan.height)
            plan.cells.forEach { rect ->
                val cell = LayoutInflater.from(context).inflate(R.layout.item_attachment_media_cell, this, false)
                cell.layoutParams = android.widget.FrameLayout.LayoutParams(rect.width, rect.height).apply {
                    leftMargin = rect.left
                    topMargin = rect.top
                    gravity = Gravity.LEFT or Gravity.TOP
                }
                val corners = mediaCellCorners(
                    bubbleCorners,
                    roundTop,
                    roundBottom,
                    isTopRow = rect.top == 0,
                    isBottomRow = rect.bottom == plan.height,
                    isLeftCol = rect.left == 0,
                    isRightCol = rect.right == plan.width,
                )
                bindCell(cell, rect.index, corners)
                cell.findViewById<ImageView>(R.id.thumbnailImage).scaleType =
                    if (plan.cells.size == 1) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                addView(cell)
            }
        }
    }

    private fun OutgoingAttachmentUi.isOutgoingMedia(): Boolean = when (kind) {
        OutgoingAttachmentKind.RAW_IMAGE,
        OutgoingAttachmentKind.EDITED_IMAGE,
        OutgoingAttachmentKind.VIDEO,
        OutgoingAttachmentKind.STICKER -> true
        else -> false
    }

    private fun OutgoingAttachmentUi.isOutgoingAudio(): Boolean =
        kind == OutgoingAttachmentKind.VOICE || mimeType.startsWith("audio/", ignoreCase = true)

    private fun buildOutgoingAttachments(
        container: ViewGroup,
        attachments: List<OutgoingAttachmentUi>,
        item: MessageItem,
        mediaWidthPx: Int,
        bubbleCorners: FloatArray,
        roundMediaTop: Boolean,
        roundMediaBottom: Boolean,
    ): Pair<View, android.widget.FrameLayout?> {
        val context = container.context
        val ordered = attachments.sortedBy { it.index }
        val media = ordered.filter { it.isOutgoingMedia() }
        val other = ordered.filterNot { it.isOutgoingMedia() }
        var mediaGrid: android.widget.FrameLayout? = null
        if (media.isNotEmpty() && mediaWidthPx > 0) {
            mediaGrid = buildOutgoingMediaGrid(
                context = context,
                attachments = media,
                item = item,
                maxWidth = mediaWidthPx,
                bubbleCorners = bubbleCorners,
                roundTop = roundMediaTop,
                roundBottom = roundMediaBottom && other.isEmpty(),
            )
        }
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                when {
                    mediaWidthPx <= 0 -> ViewGroup.LayoutParams.WRAP_CONTENT
                    other.isEmpty() && media.size == 1 -> mediaGrid?.layoutParams?.width ?: mediaWidthPx
                    else -> mediaWidthPx
                },
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        mediaGrid?.let(wrapper::addView)
        other.forEach { attachment ->
            val row = if (attachment.isOutgoingAudio()) {
                buildOutgoingAudioRow(container, attachment, item)
            } else {
                buildOutgoingDocumentRow(container, attachment, item)
            }
            wrapper.addView(row)
        }
        return wrapper to mediaGrid
    }

    private fun buildOutgoingMediaGrid(
        context: Context,
        attachments: List<OutgoingAttachmentUi>,
        item: MessageItem,
        maxWidth: Int,
        bubbleCorners: FloatArray,
        roundTop: Boolean,
        roundBottom: Boolean,
    ): android.widget.FrameLayout {
        val capped = attachments.take(10)
        return createMediaGrid(
            context = context,
            aspects = capped.map { MediaAspect(it.imageWidth, it.imageHeight) },
            maxWidth = maxWidth,
            bubbleCorners = bubbleCorners,
            roundTop = roundTop,
            roundBottom = roundBottom,
        ) { cell, index, corners ->
            val attachment = capped[index]
            applyMediaCellCorners(cell, corners)
            cell.tag = attachment
            val thumbnail = cell.findViewById<ImageView>(R.id.thumbnailImage)
            val localFile = File(attachment.previewPath ?: attachment.stagedPath)
            // Перерисовка пузыря во время отправки берёт уже декодированное превью из памяти,
            // чтобы картинка не пропадала на кадр-заглушку.
            val memoryKey = "outgoing:${localFile.path}"
            val seeded = ImageLoadHelper.peekMemory(context.imageLoader, memoryKey)
            if (seeded != null) {
                thumbnail.setImageBitmap(seeded)
            } else {
                thumbnail.setImageResource(R.drawable.bg_media_placeholder)
                if (localFile.isFile) {
                    thumbnail.load(localFile) {
                        memoryCacheKey(memoryKey)
                        crossfade(150)
                        error(R.drawable.bg_media_placeholder)
                    }
                }
            }
            renderOutgoingAttachmentIndicator(cell, attachment, item)
        }
    }

    private fun buildOutgoingAudioRow(
        container: ViewGroup,
        attachment: OutgoingAttachmentUi,
        item: MessageItem,
    ): View {
        val binding = ItemAttachmentAudioBinding.inflate(LayoutInflater.from(container.context), container, false)
        binding.root.tag = attachment
        binding.fileNameText.text = attachment.fileName.ifBlank { container.context.getString(R.string.attachment_file) }
        binding.fileNameText.visibility = View.VISIBLE
        binding.voiceWaveform.visibility = View.GONE
        binding.durationText.text = formatFileSize(container.context, attachment.sizeBytes)
        binding.downloadButton.visibility = View.GONE
        binding.downloadProgressBar.visibility = View.GONE
        binding.audioSeekBar.visibility = View.GONE
        binding.playPauseButton.isEnabled = false
        binding.playPauseButton.alpha = 0.6f
        binding.outgoingUploadProgress.setIndicatorColor(resolveOnPrimaryContainerColor(container.context))
        renderOutgoingAttachmentIndicator(binding.root, attachment, item)
        return binding.root
    }

    private fun buildOutgoingDocumentRow(
        container: ViewGroup,
        attachment: OutgoingAttachmentUi,
        item: MessageItem,
    ): View {
        val binding = ItemAttachmentDocumentBinding.inflate(LayoutInflater.from(container.context), container, false)
        binding.root.tag = attachment
        binding.docFileName.text = attachment.fileName.ifBlank { container.context.getString(R.string.attachment_file) }
        binding.docFileSize.text = formatFileSize(container.context, attachment.sizeBytes)
        binding.docDownloadButton.visibility = View.GONE
        binding.docOpenButton.visibility = View.GONE
        binding.docMenuButton.visibility = View.GONE
        binding.docDownloadProgress.visibility = View.GONE
        applySentDocumentColors(binding)
        renderOutgoingAttachmentIndicator(binding.root, attachment, item)
        return binding.root
    }

    private fun updateOutgoingUploadViews(root: View, item: MessageItem) {
        val boundAttachment = root.tag as? OutgoingAttachmentUi
        if (boundAttachment != null) {
            val attachment = item.outgoingAttachments.firstOrNull { it.index == boundAttachment.index }
                ?: boundAttachment
            updateOutgoingAttachmentMetadata(root, boundAttachment, attachment)
            root.tag = attachment
            renderOutgoingAttachmentIndicator(root, attachment, item)
        }
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) updateOutgoingUploadViews(root.getChildAt(index), item)
        }
    }

    private fun updateOutgoingAttachmentMetadata(
        root: View,
        old: OutgoingAttachmentUi,
        new: OutgoingAttachmentUi,
    ) {
        if (old.fileName == new.fileName && old.sizeBytes == new.sizeBytes) return
        val fileName = new.fileName.ifBlank { root.context.getString(R.string.attachment_file) }
        root.findViewById<android.widget.TextView>(R.id.docFileName)?.text = fileName
        root.findViewById<android.widget.TextView>(R.id.fileNameText)?.text = fileName
        val size = formatFileSize(root.context, new.sizeBytes)
        root.findViewById<android.widget.TextView>(R.id.docFileSize)?.text = size
        root.findViewById<android.widget.TextView>(R.id.durationText)?.text = size
    }

    private fun renderOutgoingAttachmentIndicator(
        root: View,
        attachment: OutgoingAttachmentUi,
        item: MessageItem,
    ) {
        val context = root.context
        val progress = root.findViewById<com.google.android.material.progressindicator.CircularProgressIndicator>(
            R.id.outgoingUploadProgress,
        )
        val mediaIndicator = root.findViewById<View>(R.id.outgoingUploadIndicator)
        val cancelButton = root.findViewById<View>(R.id.outgoingCancelButton)
        val showProgress = item.outgoingState != OutgoingMessageState.FAILED &&
            attachment.uploadState != OutgoingAttachmentUploadState.DONE
        mediaIndicator?.visibility = if (showProgress) View.VISIBLE else View.GONE
        if (mediaIndicator == null) progress?.visibility = if (showProgress) View.VISIBLE else View.GONE
        progress?.let {
            it.isIndeterminate = attachment.uploadState != OutgoingAttachmentUploadState.UPLOADING
            if (!it.isIndeterminate) it.progress = attachment.progress
            if (mediaIndicator == null) it.contentDescription = context.getString(
                R.string.message_upload_progress,
                attachment.progress,
            )
        }
        cancelButton?.let { button ->
            button.visibility = if (showProgress && !item.localId.isNullOrBlank()) View.VISIBLE else View.GONE
            button.contentDescription = context.getString(R.string.btn_cancel)
            button.setOnClickListener {
                item.localId?.takeIf(String::isNotBlank)?.let { operationId ->
                    eventSink?.onCancelOutgoing(operationId)
                }
            }
        }
        root.findViewById<View>(R.id.mediaDownloadIcon)?.visibility = View.GONE
        root.findViewById<View>(R.id.mediaDownloadProgress)?.visibility = View.GONE
        root.findViewById<View>(R.id.videoOverlay)?.visibility = if (attachment.kind == OutgoingAttachmentKind.VIDEO) View.VISIBLE else View.GONE
        root.findViewById<ImageView>(R.id.playIcon)?.visibility = if (
            attachment.kind == OutgoingAttachmentKind.VIDEO && attachment.uploadState == OutgoingAttachmentUploadState.DONE
        ) View.VISIBLE else View.GONE
    }

    /**
     * Привязывает данные к ячейке медиа-сетки: превью, оверлей видео, клик.
     */
    private fun bindMediaCell(
        cellView: View,
        attachment: Shared.MessageAttachment,
        allMedia: List<Shared.MessageAttachment>,
        position: Int,
        sourceMessageId: Long?,
        cellCorners: FloatArray = ZERO_CORNERS
    ) {
        applyMediaCellCorners(cellView, cellCorners)
        val isVideo = attachment.type == Shared.MessageAttachmentType.VIDEO
        val federatedVideo = attachment.isFederatedVideo()
        bindMediaPreview(
            cellView, attachment,
            seeded = if (federatedVideo) null else ImageLoadHelper.peekMemory(cellView.context, attachment.fileId),
            loadLocal = { file, onSuccess -> ImageLoadHelper.loadLocal(this, attachment, file, onSuccess = onSuccess) },
            loadCached = { ImageLoadHelper.loadCached(this, attachment, checkOriginalFile = autoDownloadViews == null) },
        )

        // Navigation is owned by the Activity/controller; recycled rows only emit a typed event.
        if (isVideo) {
            cellView.setOnClickListener {
                eventSink?.onAttachmentAction(
                    MessageAttachmentAction.OpenVideo(
                        fileId = attachment.fileId,
                        fileName = attachment.fileName.ifBlank { "video" },
                        openFile = if (federatedVideo) null else attachmentLoader.openable(attachment.fileId),
                        originServer = attachment.originServer,
                    )
                )
            }
        } else {
            cellView.setOnClickListener {
                val imageItems = allMedia.filter {
                    it.type == Shared.MessageAttachmentType.IMAGE ||
                    it.type == Shared.MessageAttachmentType.GIF
                }
                val clickedIndex = imageGalleryIndex(allMedia, position)
                val allFileIds    = imageItems.map { it.fileId }
                val allPreviewUrls = imageItems.map { attachmentRenderer.previewUrl(cellView.context, it) }
                eventSink?.onAttachmentAction(
                    MessageAttachmentAction.OpenImage(
                        fileIds = allFileIds,
                        previewUrls = allPreviewUrls,
                        clickedIndex = clickedIndex,
                        fileNames = imageItems.map { it.fileName },
                        sourceMessageIds = List(imageItems.size) { sourceMessageId ?: 0L },
                    )
                )
            }

        }
    }

    internal fun bindMediaPreview(
        cellView: View,
        attachment: Shared.MessageAttachment,
        seeded: android.graphics.Bitmap?,
        loadLocal: ImageView.(File, () -> Unit) -> Unit,
        loadCached: suspend ImageView.() -> Boolean,
    ) {
        val thumbnail = cellView.findViewById<ImageView>(R.id.thumbnailImage)
        val videoOverlay = cellView.findViewById<View>(R.id.videoOverlay)
        val playIcon = cellView.findViewById<ImageView>(R.id.playIcon)

        thumbnail.setRenderEffect(null)
        thumbnail.setImageDrawable(null)

        val isVideo = attachment.type == Shared.MessageAttachmentType.VIDEO
        videoOverlay.visibility = if (isVideo) View.VISIBLE else View.GONE
        playIcon.visibility = View.GONE

        val downloadIcon = cellView.findViewById<View>(R.id.mediaDownloadIcon)
        val progress = cellView.findViewById<com.google.android.material.progressindicator.CircularProgressIndicator>(R.id.mediaDownloadProgress)
        progress.setOnClickListener { autoDownloadViews?.cancelDownload(cellView) }
        // Только что отправленное вложение уже лежит в памяти — показываем его без кадра-заглушки.
        if (seeded != null) thumbnail.setImageBitmap(seeded) else thumbnail.setImageResource(R.drawable.bg_media_placeholder)
        var originalShown = seeded != null
        var downloadState: AttachmentDownloadState? = null

        fun updateControls() {
            val action = mediaCellAction(downloadState ?: AttachmentDownloadState.Waiting, originalShown, isVideo)
            downloadIcon.visibility = if (action == MediaCellAction.DOWNLOAD) View.VISIBLE else View.GONE
            playIcon.visibility = if (action == MediaCellAction.PLAY) View.VISIBLE else View.GONE
            progress.visibility = if (action == MediaCellAction.PROGRESS) View.VISIBLE else View.GONE
            val context = thumbnail.context
            cellView.contentDescription = context.getString(when (action) {
                MediaCellAction.DOWNLOAD, MediaCellAction.PROGRESS -> R.string.cd_download_file
                MediaCellAction.PLAY -> R.string.cd_play_video
                MediaCellAction.OPEN -> R.string.cd_open_file
            })
            cellView.stateDescription = when (val state = downloadState) {
                is AttachmentDownloadState.Downloading -> {
                    progress.isIndeterminate = state.progress == 0
                    progress.progress = state.progress
                    context.getString(R.string.cd_auto_download_progress, state.progress)
                }
                AttachmentDownloadState.Failed -> if (originalShown) null else context.getString(R.string.auto_download_failed)
                else -> null
            }
        }

        fun render(state: AttachmentDownloadState) {
            val previous = downloadState
            downloadState = state
            updateControls()
            if (originalShown) return
            if (state is AttachmentDownloadState.Cached) {
                viewOperations.cancel(thumbnail)
                thumbnail.loadLocal(state.file) {
                    originalShown = true
                    updateControls()
                }
            } else if (state !is AttachmentDownloadState.Downloading || previous == null) {
                // The viewer can populate Coil without writing the original to FileCache.
                viewOperations.launch(thumbnail) {
                    if (thumbnail.loadCached()) {
                        originalShown = true
                        updateControls()
                    }
                }
            }
        }

        if (autoDownloadViews != null) {
            updateControls()
            autoDownloadViews.bind(cellView, attachment, replayOnLookup = true, onState = ::render)
        } else {
            val file = if (attachment.isFederatedVideo()) null else attachmentLoader.cached(attachment.fileId)
            render(file?.let(AttachmentDownloadState::Cached) ?: AttachmentDownloadState.Waiting)
        }
    }

    /** У голосового без текста время и статус встают справа в строку длительности, как в Telegram. */
    /**
     * Положение строки времени: у голосового — на уровне длительности, у простого текста —
     * в конце последней строки (как в Telegram), иначе — отдельной строкой под содержимым.
     * Вызывать после renderText и установки текста времени/метки «изменено».
     */
    private fun applyTimePlacement(
        timeStatus: ViewGroup,
        textView: android.widget.TextView,
        markdownContainer: ViewGroup,
        item: MessageItem,
        displayed: List<Shared.MessageAttachment>,
        forwardQuotes: View,
    ) {
        removeInlineTimeSpacer(textView)
        val density = timeStatus.resources.displayMetrics.density
        val forwardHidden = forwardQuotes.visibility != View.VISIBLE
        val voiceInline = item.text.isBlank() && item.outgoingAttachments.isEmpty() && forwardHidden &&
            displayed.size == 1 && displayed[0].type == Shared.MessageAttachmentType.VOICE
        val text = textView.text
        val textInline = !voiceInline && forwardHidden &&
            timeStatus.visibility == View.VISIBLE &&
            textView.visibility == View.VISIBLE && !text.isNullOrEmpty() &&
            markdownContainer.childCount == 1 && markdownContainer.getChildAt(0) === textView &&
            !android.text.TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, 0, text.length)
        val topMargin = when {
            voiceInline -> -(VOICE_INLINE_TIME_OVERLAP_DP * density).toInt()
            textInline -> -(appendInlineTimeSpacer(timeStatus, textView, item.isWaitingForNetwork) +
                (INLINE_TIME_RAISE_DP * density).toInt())
            else -> (TIME_STATUS_TOP_MARGIN_DP * density).toInt()
        }
        val params = timeStatus.layoutParams as ViewGroup.MarginLayoutParams
        if (params.topMargin != topMargin) {
            params.topMargin = topMargin
            timeStatus.layoutParams = params
        }
    }

    /**
     * Дописывает в конец текста невидимый отступ шириной со строку времени, чтобы время
     * встало в последнюю строку, а если места нет — перенеслось на новую. Возвращает высоту
     * строки времени в px. Место под значок остаётся зарезервированным при обновлении прогресса.
     * Переход между временем и подписью ожидания пересчитывает ширину строки.
     */
    private fun removeInlineTimeSpacer(textView: android.widget.TextView) {
        val text = textView.text as? android.text.Spanned ?: return
        val spans = text.getSpans(0, text.length, InlineTimeSpacerSpan::class.java)
        if (spans.isEmpty()) return

        val builder = android.text.SpannableStringBuilder(text)
        spans.map { span ->
            Triple(builder.getSpanStart(span), builder.getSpanEnd(span), span)
        }.sortedByDescending { it.first }.forEach { (start, end, span) ->
            builder.removeSpan(span)
            builder.delete((start - 1).coerceAtLeast(0), end)
        }
        textView.text = builder
    }

    private fun appendInlineTimeSpacer(
        timeStatus: ViewGroup,
        textView: android.widget.TextView,
        waitingForNetwork: Boolean,
    ): Int {
        val density = timeStatus.resources.displayMetrics.density
        val time = timeStatus.findViewById<android.widget.TextView>(R.id.timeTextView)
        val edited = timeStatus.findViewById<android.widget.TextView>(R.id.editedLabelTextView)
        val hasStatusIcon = timeStatus.findViewById<View>(R.id.readStatusImageView) != null
        var width = time.paint.measureText(time.text.toString()) + INLINE_TIME_GAP_DP * density
        if (edited.visibility == View.VISIBLE) {
            width += edited.paint.measureText(edited.text.toString()) + 6 * density
        }
        if (hasStatusIcon && !waitingForNetwork) width += (4 + 16) * density
        val spacer = android.text.SpannableStringBuilder(textView.text).append(' ')
        val start = spacer.length
        spacer.append('￼')
        spacer.setSpan(InlineTimeSpacerSpan(kotlin.math.ceil(width).toInt()), start, spacer.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        textView.text = spacer
        val fm = time.paint.fontMetricsInt
        val iconHeight = if (hasStatusIcon && !waitingForNetwork) (16 * density).toInt() else 0
        return maxOf(fm.bottom - fm.top, iconHeight)
    }

    /** Пустое место фиксированной ширины в конце текста под строку времени. */
    internal class InlineTimeSpacerSpan(private val widthPx: Int) : android.text.style.ReplacementSpan() {
        override fun getSize(
            paint: android.graphics.Paint,
            text: CharSequence?,
            start: Int,
            end: Int,
            fm: android.graphics.Paint.FontMetricsInt?,
        ): Int = widthPx

        override fun draw(
            canvas: android.graphics.Canvas,
            text: CharSequence?,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: android.graphics.Paint,
        ) = Unit
    }

    // ─── Audio Row ────────────────────────────────────────────────────────────

    private fun inflateAudioRow(
        container: ViewGroup,
        attachment: Shared.MessageAttachment,
        isSentByMe: Boolean,
        sourceMessageId: Long?,
        rowId: Long,
        rowIndex: Int,
    ): View {
        val binding = ItemAttachmentAudioBinding.inflate(
            LayoutInflater.from(container.context), container, false
        )
        val context = container.context
        val fileId = attachment.fileId
        val isVoice = attachment.type == Shared.MessageAttachmentType.VOICE
        val queuedVoice = queueVoices && isVoice
        fun matches(track: AudioTrack? = playback.state.value.track) =
            track.matchesAudioRow(fileId, playbackChatId, rowId, rowIndex, queuedVoice)

        val fileName = attachment.fileName.ifBlank { if (isVoice) "voice.ogg" else "audio" }

        binding.root.tag = fileId
        binding.downloadButton.tag = fileId
        binding.fileNameText.text = fileName
        binding.fileNameText.visibility = if (isVoice) View.GONE else View.VISIBLE
        binding.voiceWaveform.visibility = if (isVoice) View.VISIBLE else View.GONE
        binding.voiceWaveform.isEnabled = false
        binding.voiceWaveform.resetAmplitudes()
        binding.playPauseButton.isEnabled = false
        var cachedDurationMillis = 0L
        binding.durationText.text = formatAudioTime(0L)

        if (isSentByMe) {
            val onContainer = resolveOnPrimaryContainerColor(context)
            val onContainerVariant = resolveOnPrimaryContainerVariantColor(context)
            val containerColor = resolvePrimaryContainerColor(context)
            val onContainerCsl = ColorStateList.valueOf(onContainer)
            val onContainerVariantCsl = ColorStateList.valueOf(onContainerVariant)

            binding.fileNameText.setTextColor(onContainer)
            binding.durationText.setTextColor(onContainerVariant)
            binding.voiceWaveform.setColors(onContainer, onContainerVariant)

            val playBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(onContainer)
            }
            binding.playPauseButton.background = playBg
            binding.playPauseButton.imageTintList = ColorStateList.valueOf(containerColor)

            val dlBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(onContainer)
            }
            binding.downloadButton.background = dlBg
            binding.downloadButton.imageTintList = ColorStateList.valueOf(containerColor)

            binding.audioSeekBar.thumbTintList = onContainerCsl
            binding.audioSeekBar.progressTintList = onContainerCsl
            binding.audioSeekBar.progressBackgroundTintList = onContainerVariantCsl
        } else {
            binding.voiceWaveform.setColors(
                resolveThemeColor(context, androidx.appcompat.R.attr.colorPrimary),
                resolveThemeColor(context, com.google.android.material.R.attr.colorOutlineVariant)
            )
        }

        fun updateUiForCached(durationMs: Int = 0) {
            binding.downloadButton.visibility = View.GONE
            binding.downloadProgressBar.visibility = View.GONE
            binding.playPauseButton.isEnabled = true
            binding.playPauseButton.alpha = 1f

            if (isVoice) {
                binding.fileNameText.visibility = View.GONE
                binding.voiceWaveform.visibility = View.VISIBLE
                binding.voiceWaveform.isEnabled = true
                binding.audioSeekBar.visibility = View.GONE
            } else {
                binding.fileNameText.visibility = View.VISIBLE
                binding.voiceWaveform.visibility = View.GONE
                binding.audioSeekBar.visibility = View.VISIBLE
                binding.audioSeekBar.isEnabled = true
            }

            cachedDurationMillis = durationMs.toLong()
            binding.durationText.text = formatAudioTime(cachedDurationMillis)
        }

        fun updateUiForNotCached() {
            if (binding.playPauseButton.isEnabled) audioPlaybackController.clearWaveform(fileId)
            resetAudioRow(binding, isVoice)
        }

        fun updateUiForDownloading() {
            binding.downloadButton.visibility = View.VISIBLE
            binding.downloadButton.isEnabled = false
            binding.downloadButton.alpha = 0.4f
            binding.downloadProgressBar.visibility = View.VISIBLE
            binding.playPauseButton.isEnabled = false
            binding.playPauseButton.alpha = 0.4f
            binding.audioSeekBar.visibility = View.GONE
            if (isVoice) {
                binding.fileNameText.visibility = View.GONE
                binding.voiceWaveform.visibility = View.VISIBLE
                binding.voiceWaveform.isEnabled = false
            }
        }

        fun startDownload() {
            autoDownloadViews?.setManualDownloading(binding.root, true)
            binding.downloadProgressBar.isIndeterminate = false
            updateUiForDownloading()
            binding.downloadProgressBar.progress = 0
            binding.root.tag = fileId
            binding.downloadButton.tag = fileId

            viewOperations.launch(binding.downloadButton) {
                try {
                    val file = attachmentLoader.download(fileId) { progress ->
                        binding.root.post {
                            if (binding.root.tag == fileId) {
                                binding.downloadProgressBar.progress = progress
                            }
                        }
                    }
                    if (binding.root.tag != fileId) return@launch

                    if (file != null) {
                        val durationMs = audioRenderer.duration(file)
                        updateUiForCached(durationMs)
                        loadVoiceWaveform(fileId, file, binding)
                    } else {
                        updateUiForNotCached()
                    }
                } finally {
                    if (binding.root.tag == fileId) autoDownloadViews?.setManualDownloading(binding.root, false)
                }
            }
        }

        val cachedFile = attachmentLoader.cached(fileId)
        if (cachedFile != null) {
            val durationMs = audioRenderer.duration(cachedFile)
            updateUiForCached(durationMs)
            loadVoiceWaveform(fileId, cachedFile, binding)
            if (matches()) {
                updateAudioPlaybackUI(binding, audioPlaybackController.isPlaying())
                val duration = audioPlaybackController.duration()
                if (duration > 0) {
                    val progress = audioPlaybackController.currentPosition().toFloat() / duration
                    if (isVoice) binding.voiceWaveform.setProgress(progress) else binding.audioSeekBar.progress = (progress * 1000).toInt()
                }
            }
        } else {
            updateUiForNotCached()
        }

        binding.downloadButton.setOnClickListener {
            startDownload()
        }

        binding.downloadProgressBar.setOnClickListener {
            autoDownloadViews?.cancelDownload(binding.root)
            viewOperations.cancel(binding.downloadButton)
            updateUiForNotCached()
        }

        // The voice queue can cache a file independently of the download controller.
        autoDownloadViews?.bind(binding.root, attachment, replayOnLookup = true) { state ->
            binding.root.stateDescription = if (state == AttachmentDownloadState.Failed) context.getString(R.string.auto_download_failed) else null
            when (state) {
                is AttachmentDownloadState.Cached -> {
                    // The initial bind and a manual download already prepared the row.
                    if (!binding.playPauseButton.isEnabled) {
                        updateUiForCached(audioRenderer.duration(state.file))
                        loadVoiceWaveform(fileId, state.file, binding)
                    }
                }
                is AttachmentDownloadState.Downloading -> {
                    updateUiForDownloading()
                    binding.downloadProgressBar.isIndeterminate = state.progress == 0
                    binding.downloadProgressBar.progress = state.progress
                    binding.downloadProgressBar.stateDescription = context.getString(R.string.cd_auto_download_progress, state.progress)
                }
                AttachmentDownloadState.Waiting, AttachmentDownloadState.Failed -> updateUiForNotCached()
            }
        }

        binding.playPauseButton.setOnClickListener {
            val file = attachmentLoader.cached(fileId) ?: return@setOnClickListener
            if (matches()) {
                if (audioPlaybackController.isPlaying()) audioPlaybackController.pause()
                else audioPlaybackController.resume(queuedVoice)
            } else {
                val voices = if (queuedVoice) voiceTracks(context) else emptyList()
                val track = voices.firstOrNull { matches(it) }
                    ?: audioTrack(context, fileId, isVoice, isSentByMe, sourceMessageId, rowId, rowIndex)
                audioPlaybackController.play(track, file, voices)
            }
        }
        viewOperations.launch(binding.playPauseButton) {
            playback.state.collect { state ->
                val active = matches(state.track)
                // Загруженный очередью файл доступен во всех копиях, прогресс только у выбранной.
                if (!binding.playPauseButton.isEnabled && state.track?.fileId == fileId) attachmentLoader.cached(fileId)?.let { file ->
                    updateUiForCached(audioRenderer.duration(file))
                    loadVoiceWaveform(fileId, file, binding)
                }
                if (!binding.playPauseButton.isEnabled) return@collect
                updateAudioPlaybackUI(binding, active && state.isPlaying)
                if (active && state.durationMillis > 0L) {
                    val progress = (state.positionMillis.toFloat() / state.durationMillis).coerceIn(0f, 1f)
                    if (!binding.voiceWaveform.isPressed) binding.voiceWaveform.setProgress(progress)
                    if (!binding.audioSeekBar.isPressed) binding.audioSeekBar.progress = (progress * 1000).toInt()
                    binding.durationText.text = context.getString(R.string.audio_position,
                        formatAudioTime(state.positionMillis), formatAudioTime(state.durationMillis))
                    binding.voiceWaveform.contentDescription = context.getString(R.string.cd_voice_seek,
                        formatAudioTime(state.positionMillis), formatAudioTime(state.durationMillis))
                } else if (!active) {
                    binding.voiceWaveform.setProgress(0f)
                    if (queuedVoice) binding.voiceWaveform.contentDescription = null
                    binding.audioSeekBar.progress = 0
                    binding.durationText.text = formatAudioTime(cachedDurationMillis)
                }
            }
        }

        binding.audioSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && matches()) {
                    val duration = audioPlaybackController.duration()
                    if (duration > 0) {
                        audioPlaybackController.seekTo((progress.toLong() * duration / 1000L).toInt())
                    }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {
                if (matches()) audioPlaybackController.beginScrub()
            }
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                if (matches()) audioPlaybackController.endScrub()
            }
        })

        binding.voiceWaveform.onScrubChanged = { started ->
            if (matches()) {
                if (started) audioPlaybackController.beginScrub() else audioPlaybackController.endScrub()
            }
        }
        binding.voiceWaveform.onSeekRequested = { progress ->
            if (matches()) {
                val duration = audioPlaybackController.duration()
                if (duration > 0) {
                    audioPlaybackController.seekTo((progress * duration).toInt())
                }
            } else if (queuedVoice) {
                // VoiceWaveformView сдвигает индикатор до вызова onSeekRequested.
                binding.voiceWaveform.setProgress(0f)
            }
        }

        return binding.root
    }

    /** Все голосовые списка в порядке показа: внутри строки сначала её вложения, затем пересланные сообщения. */
    fun voiceTracks(context: Context): List<AudioTrack> {
        val rows = currentList
        // Для пересылок сохраняем первое совпадение, как при одиночном поиске оригинала.
        val originals by lazy { rows.asReversed().associateBy { it.messageId } }
        return rows.filter { it.type == MessageType.MESSAGE && it.messageId > 0L && it.outgoingState == null }.flatMap { item ->
            val own = item.attachments.filter { it.type == Shared.MessageAttachmentType.VOICE }
                .mapIndexed { index, voice ->
                    audioTrack(context, voice.fileId, true, item.isOwnMessage(currentUserId),
                        item.messageId, item.messageId, index, source = item)
                }
            val forwarded = item.attachments.forwardsWithVoiceOffsets().flatMap { (data, offset) ->
                data.attachmentsList.filter { it.type == Shared.MessageAttachmentType.VOICE }
                    .mapIndexed { index, voice ->
                        audioTrack(context, voice.fileId, true, false, data.originalMessageId,
                            item.messageId, offset + index, source = originals[data.originalMessageId])
                    }
            }
            own + forwarded
        }
    }

    private fun audioTrack(
        context: Context,
        fileId: String,
        isVoice: Boolean,
        isSentByMe: Boolean,
        sourceMessageId: Long?,
        rowId: Long,
        rowIndex: Int,
        source: MessageItem? = currentList.firstOrNull { it.messageId == sourceMessageId },
    ): AudioTrack {
        val sender = if (isSentByMe) context.getString(R.string.voice_sender_you) else
            source?.let { item ->
                eventSink?.senderInfo(item.senderId)?.first?.takeIf(String::isNotBlank)
                    ?: item.senderName?.takeIf(String::isNotBlank)
                    ?: playbackChatTitle.takeIf { !isGroupChat && it.isNotBlank() }
                    ?: context.getString(R.string.group_member_id, item.senderId)
            }.orEmpty()
        return AudioTrack(fileId, playbackChatId, playbackChatTitle,
            sender, sourceMessageId ?: 0L, isVoice, isGroupChat, playbackOtherUserId, rowId, rowIndex)
    }

    private fun loadVoiceWaveform(
        fileId: String,
        file: File,
        binding: ItemAttachmentAudioBinding
    ) {
        if (binding.voiceWaveform.visibility != View.VISIBLE) return

        val cached = audioPlaybackController.waveform(fileId)
        if (cached != null) {
            binding.voiceWaveform.setAmplitudes(cached)
            return
        }

        binding.voiceWaveform.resetAmplitudes()
        viewOperations.launch(binding.voiceWaveform) {
            val waveform = withContext(Dispatchers.IO) {
                AudioWaveformExtractor.extract(file)
            }
            if (binding.root.tag == fileId) {
                audioPlaybackController.cacheWaveform(fileId, waveform)
                binding.voiceWaveform.setAmplitudes(waveform)
            }
        }
    }
    private fun updateAudioPlaybackUI(
        binding: ItemAttachmentAudioBinding,
        isPlaying: Boolean
    ) {
        binding.playPauseButton.setImageResource(
            if (isPlaying) R.drawable.icon_pause else R.drawable.icon_play
        )
        binding.playPauseButton.contentDescription = binding.root.context.getString(if (isPlaying) R.string.cd_pause else R.string.cd_play)
    }

    // ─── Video Row ────────────────────────────────────────────────────────────

    private fun inflateVideoRow(container: ViewGroup, attachment: Shared.MessageAttachment): View {
        val binding = ItemAttachmentVideoBinding.inflate(
            LayoutInflater.from(container.context), container, false
        )
        val fileId = attachment.fileId
        val fileName = attachment.fileName.ifBlank { "video" }

        // Load thumbnail
        val thumbnailFileId = attachment.previewFileId.ifBlank { "" }
        val thumbnailUrl = attachmentRenderer.previewUrl(binding.root.context, attachment)

        if (thumbnailUrl.isNotBlank()) {
            ImageLoadHelper.loadByFileId(
                imageView = binding.videoThumbnail,
                fileId = thumbnailFileId.ifBlank { fileId },
                getUrlCallback = { thumbnailUrl },
                onError = { binding.videoThumbnail.setImageResource(R.drawable.bg_media_placeholder) }
            )
        } else if (thumbnailFileId.isNotBlank()) {
            ImageLoadHelper.loadByFileId(
                imageView = binding.videoThumbnail,
                fileId = thumbnailFileId,
                getUrlCallback = { attachmentLoader.url(thumbnailFileId) },
                onError = { binding.videoThumbnail.setImageResource(R.drawable.bg_media_placeholder) }
            )
        }

        if (attachmentLoader.hasCached(fileId)) {
            binding.videoDownloadButton.visibility = View.GONE
            binding.videoPlayButton.alpha = 1f
            binding.videoPlayButton.isEnabled = true
        } else {
            binding.videoDownloadButton.visibility = View.VISIBLE
            binding.videoPlayButton.alpha = 0.4f
            binding.videoPlayButton.isEnabled = false
        }

        // Download button
        binding.videoDownloadProgress.setOnClickListener {
            viewOperations.cancel(binding.root)
            binding.videoDownloadProgress.visibility = View.GONE
            binding.videoDownloadButton.visibility = View.VISIBLE
        }
        binding.videoDownloadButton.setOnClickListener {
            binding.videoDownloadProgress.isIndeterminate = true
            binding.videoDownloadButton.visibility = View.GONE
            binding.videoDownloadProgress.visibility = View.VISIBLE

            viewOperations.launch(binding.root) {
                val file = attachmentLoader.download(fileId) { value ->
                    binding.videoDownloadProgress.post {
                        binding.videoDownloadProgress.isIndeterminate = value == 0
                        binding.videoDownloadProgress.progress = value
                    }
                }
                binding.videoDownloadProgress.visibility = View.GONE
                if (file != null) {
                    binding.videoPlayButton.alpha = 1f
                    binding.videoPlayButton.isEnabled = true
                } else {
                    binding.videoDownloadButton.visibility = View.VISIBLE
                }
            }
        }

        // Play button
        binding.videoPlayButton.setOnClickListener {
            eventSink?.onAttachmentAction(
                MessageAttachmentAction.OpenVideo(
                    fileId = fileId,
                    fileName = fileName,
                    openFile = attachmentLoader.openable(fileId),
                )
            )
        }

        return binding.root
    }

    // ─── Document Row ─────────────────────────────────────────────────────────

    private fun inflateDocRow(
        container: ViewGroup,
        attachment: Shared.MessageAttachment,
        isSentByMe: Boolean = false,
        allowOfflineActions: Boolean = this.allowOfflineActions,
    ): View {
        val binding = ItemAttachmentDocumentBinding.inflate(
            LayoutInflater.from(container.context), container, false
        )
        val context = container.context
        val fileId = attachment.fileId
        val fileName = attachment.fileName.ifBlank { context.getString(R.string.attachment_file) }
        val previewUrl = attachmentRenderer.previewUrl(context, attachment)

        binding.docFileName.text = fileName
        binding.root.tag = fileId
        binding.docFileSize.text = formatFileSize(context, attachment.attachmentSize)
        binding.docDownloadProgress.visibility = View.GONE

        if (isSentByMe) applySentDocumentColors(binding)

        fun updateUiForCached() {
            binding.docDownloadButton.visibility = View.GONE
            binding.docOpenButton.visibility = View.VISIBLE
            binding.docDownloadProgress.visibility = View.GONE
            binding.docMenuButton.visibility = View.VISIBLE
        }

        fun updateUiForNotCached() {
            binding.docDownloadButton.visibility = View.VISIBLE
            binding.docOpenButton.visibility = View.GONE
            binding.docDownloadProgress.visibility = View.GONE
            binding.docMenuButton.visibility = if (allowOfflineActions) View.VISIBLE else View.GONE
            binding.docDownloadButton.isEnabled = true
        }

        fun updateUiForDownloading() {
            binding.docDownloadButton.visibility = View.VISIBLE
            binding.docDownloadButton.isEnabled = false
            binding.docOpenButton.visibility = View.GONE
            binding.docDownloadProgress.isIndeterminate = false
            binding.docDownloadProgress.visibility = View.VISIBLE
            binding.docDownloadProgress.progress = 0
            binding.docMenuButton.visibility = View.GONE
        }

        if (attachmentLoader.hasCached(fileId)) {
            updateUiForCached()
        } else {
            updateUiForNotCached()
        }

        // Download button
        binding.docDownloadButton.setOnClickListener {
            autoDownloadViews?.setManualDownloading(binding.root, true)
            updateUiForDownloading()

            viewOperations.launch(binding.docDownloadButton) {
                try {
                    val file = attachmentLoader.download(fileId) { progress ->
                        binding.root.post {
                            if (binding.root.tag == fileId) binding.docDownloadProgress.progress = progress
                        }
                    }
                    if (binding.root.tag != fileId) return@launch
                    if (file != null) updateUiForCached() else updateUiForNotCached()
                } finally {
                    if (binding.root.tag == fileId) autoDownloadViews?.setManualDownloading(binding.root, false)
                }
            }
        }

        binding.docDownloadProgress.setOnClickListener {
            autoDownloadViews?.cancelDownload(binding.root)
            viewOperations.cancel(binding.docDownloadButton)
            updateUiForNotCached()
        }

        autoDownloadViews?.bind(binding.root, attachment, replayOnLookup = true) { state ->
            binding.root.stateDescription = if (state == AttachmentDownloadState.Failed) context.getString(R.string.auto_download_failed) else null
            when (state) {
                is AttachmentDownloadState.Cached -> updateUiForCached()
                is AttachmentDownloadState.Downloading -> {
                    updateUiForDownloading()
                    binding.docDownloadProgress.isIndeterminate = state.progress == 0
                    binding.docDownloadProgress.progress = state.progress
                    binding.docDownloadProgress.stateDescription = context.getString(R.string.cd_auto_download_progress, state.progress)
                }
                AttachmentDownloadState.Waiting, AttachmentDownloadState.Failed -> updateUiForNotCached()
            }
        }

        // Open button
        binding.docOpenButton.setOnClickListener {
            val openFile = attachmentLoader.openable(fileId) ?: run {
                updateUiForNotCached()
                return@setOnClickListener
            }
            eventSink?.onAttachmentAction(
                MessageAttachmentAction.OpenDocument(
                    fileId = fileId,
                    fileName = fileName,
                    cachedFile = openFile.file,
                    openFile = openFile,
                    previewUrl = previewUrl,
                )
            )
        }

        binding.docMenuButton.setOnClickListener { view ->
            showDocumentContextMenu(view, context, fileId, fileName, binding, allowOfflineActions)
        }

        return binding.root
    }

    /** Перекраска строки файла для отправленных сообщений (контраст на primaryContainer). */
    private fun applySentDocumentColors(binding: ItemAttachmentDocumentBinding) {
        val context = binding.root.context
        val onContainer = resolveOnPrimaryContainerColor(context)
        val onContainerCsl = ColorStateList.valueOf(onContainer)
        val containerCsl = ColorStateList.valueOf(resolvePrimaryContainerColor(context))

        binding.docFileIcon.backgroundTintList = onContainerCsl
        binding.docFileIcon.imageTintList = containerCsl
        binding.docDownloadButton.backgroundTintList = onContainerCsl
        binding.docDownloadButton.imageTintList = containerCsl
        binding.docFileName.setTextColor(onContainer)
        binding.docFileSize.setTextColor(resolveOnPrimaryContainerVariantColor(context))
        binding.docMenuButton.imageTintList = onContainerCsl
        binding.outgoingUploadProgress.setIndicatorColor(onContainer)
    }

    private fun showDocumentContextMenu(
        anchor: View,
        context: Context,
        fileId: String,
        fileName: String,
        binding: ItemAttachmentDocumentBinding,
        allowOfflineActions: Boolean,
    ) {
        val isCached = attachmentLoader.hasOrdinaryCached(fileId)
        val isOfflineSaved = attachmentLoader.isOfflineSaved(fileId)
        val items = buildList {
            if (allowOfflineActions) {
                if (isOfflineSaved) add(M3ContextMenu.Item(
                    id = R.id.action_remove_doc_offline,
                    title = context.getString(R.string.offline_media_remove),
                    icon = R.drawable.icon_delete,
                    danger = true,
                )) else add(M3ContextMenu.Item(
                    id = R.id.action_save_doc_offline,
                    title = context.getString(R.string.offline_media_save),
                    icon = R.drawable.icon_save,
                ))
            }
            if (isCached) add(M3ContextMenu.Item(
                id = R.id.action_delete_doc_from_cache,
                title = context.getString(R.string.file_remove_from_cache),
                icon = R.drawable.icon_delete,
                danger = true,
            ))
        }
        if (items.isEmpty()) return
        M3ContextMenu.show(
            anchor = anchor,
            items = items,
            alignEnd = true,
            onItemSelected = { menuItem ->
            when (menuItem.id) {
                R.id.action_save_doc_offline -> {
                    eventSink?.onAttachmentAction(MessageAttachmentAction.SaveOffline(listOf(OfflineAttachment(fileId, fileName))))
                    true
                }
                R.id.action_remove_doc_offline -> {
                    eventSink?.onAttachmentAction(MessageAttachmentAction.RemoveOffline(listOf(fileId)))
                    true
                }
                R.id.action_delete_doc_from_cache -> {
                    attachmentLoader.deleteCached(fileId)
                    binding.docDownloadButton.visibility = View.VISIBLE
                    binding.docDownloadButton.isEnabled = true
                    binding.docOpenButton.visibility = View.GONE
                    binding.docDownloadProgress.visibility = View.GONE
                    binding.docMenuButton.visibility = if (allowOfflineActions) View.VISIBLE else View.GONE
                    eventSink?.onAttachmentAction(
                        MessageAttachmentAction.ToastRes(R.string.file_removed_from_cache)
                    )
                    true
                }
                else -> false
            }
            },
        )
    }

    // ─── Formatting Helpers ───────────────────────────────────────────────────

    private fun formatAudioTime(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return "%d:%02d".format(min, sec)
    }

    private fun formatFileSize(context: android.content.Context, bytes: Long): String {
        return when {
            bytes <= 0 -> ""
            bytes < 1024 -> context.getString(R.string.file_size_bytes, bytes)
            bytes < 1024 * 1024 -> context.getString(R.string.file_size_kilobytes, bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> context.getString(
                R.string.file_size_megabytes,
                bytes / (1024.0 * 1024.0)
            )
            else -> context.getString(
                R.string.file_size_gigabytes,
                bytes / (1024.0 * 1024.0 * 1024.0)
            )
        }
    }

    // ─── DiffCallback ─────────────────────────────────────────────────────────

    class MessageDiffCallback : DiffUtil.ItemCallback<MessageItem>() {
        override fun areItemsTheSame(oldItem: MessageItem, newItem: MessageItem): Boolean {
            if (oldItem.type == MessageType.FOOTER && newItem.type == MessageType.FOOTER) return true
            if (oldItem.type == MessageType.FOOTER || newItem.type == MessageType.FOOTER) return false
            if (oldItem.type != newItem.type) return false
            if (oldItem.type == MessageType.UNREAD_SEPARATOR) return true
            if (!oldItem.localId.isNullOrBlank() && oldItem.localId == newItem.localId) return true
            return oldItem.messageId == newItem.messageId
        }
        override fun areContentsTheSame(oldItem: MessageItem, newItem: MessageItem) =
            if (oldItem.type == MessageType.FOOTER && newItem.type == MessageType.FOOTER) true
            else oldItem == newItem

        override fun getChangePayload(oldItem: MessageItem, newItem: MessageItem): Any? {
            if (!sameOutgoingAttachmentLayout(oldItem.outgoingAttachments, newItem.outgoingAttachments)) return null
            val progressChanged = oldItem.uploadProgress != newItem.uploadProgress ||
                oldItem.outgoingState != newItem.outgoingState ||
                oldItem.outgoingAttachments != newItem.outgoingAttachments ||
                oldItem.readStatus != newItem.readStatus ||
                oldItem.isWaitingForNetwork != newItem.isWaitingForNetwork
            val selectionChanged = oldItem.isSelected != newItem.isSelected ||
                oldItem.selectionEnabled != newItem.selectionEnabled
            var flags = 0
            if (progressChanged) flags = flags or PAYLOAD_OUTGOING_PROGRESS
            if (selectionChanged) flags = flags or PAYLOAD_SELECTION
            if (flags == 0) return null
            return oldItem.copy(
                uploadProgress = newItem.uploadProgress,
                outgoingState = newItem.outgoingState,
                isWaitingForNetwork = newItem.isWaitingForNetwork,
                outgoingAttachments = newItem.outgoingAttachments,
                readStatus = newItem.readStatus,
                isSelected = newItem.isSelected,
                selectionEnabled = newItem.selectionEnabled,
            ).takeIf { it == newItem }?.let { flags }
        }

        private fun sameOutgoingAttachmentLayout(
            old: List<OutgoingAttachmentUi>,
            new: List<OutgoingAttachmentUi>,
        ): Boolean = old.size == new.size && old.zip(new).all { (before, after) ->
            before.index == after.index &&
                before.kind == after.kind &&
                before.mimeType == after.mimeType &&
                before.previewPath == after.previewPath &&
                before.stagedPath == after.stagedPath &&
                before.imageWidth == after.imageWidth &&
                before.imageHeight == after.imageHeight
        }
    }
}

internal fun AudioTrack?.matchesAudioRow(
    fileId: String,
    chatId: String,
    rowId: Long,
    rowIndex: Int,
    queuedVoice: Boolean,
): Boolean = this != null && this.fileId == fileId &&
    (!queuedVoice || (isVoice && this.chatId == chatId && this.rowId == rowId && this.rowIndex == rowIndex))

/** Сначала идут голосовые самой строки, затем голосовые пересылок в порядке показа. */
internal fun List<Shared.MessageAttachment>.forwardsWithVoiceOffsets(): List<Pair<Shared.ForwardedMessageAttachment, Int>> {
    val forwards = filter { it.type == Shared.MessageAttachmentType.FORWARDED_MESSAGE && it.hasForwardedMessage() }
        .map { it.forwardedMessage }
        .sortedBy { it.order }
    if (forwards.isEmpty()) return emptyList()
    var offset = count { it.type == Shared.MessageAttachmentType.VOICE }
    return forwards.map { data ->
        val start = offset
        offset += data.attachmentsList.count { it.type == Shared.MessageAttachmentType.VOICE }
        data to start
    }
}

// Compatibility aliases keep existing pinned/E2E imports stable while the row model lives outside
// the adapter package.
typealias MessageItem = com.barkfluff.client.chat.MessageItem
typealias MessageRowUi = com.barkfluff.client.chat.MessageRowUi
typealias MessageType = com.barkfluff.client.chat.MessageType
typealias ReadStatus = com.barkfluff.client.chat.ReadStatus
