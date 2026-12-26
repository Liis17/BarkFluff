package com.barkfluff.client.chatlist

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.barkfluff.client.R
import com.barkfluff.client.adapter.CallbackAttachmentLoader
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.adapter.MessageContentRenderer
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageRowEventSink
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.audio.AudioPlayback
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.chat.isOwnMessage
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.AppearanceStore
import com.barkfluff.client.databinding.DialogChatPreviewBinding
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.history.MessageHistoryHub
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.isSavedMessages
import dagger.hilt.android.AndroidEntryPoint
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val CHAT_PREVIEW_RESULT_KEY = "chat_preview_result"

/**
 * Предпросмотр сохранённой переписки. Чат не считается открытым: прочтения и уведомления не меняются,
 * пока пользователь не нажмёт на окно, тогда [ChatListActions] откроет чат обычным путём.
 *
 * Именно DialogFragment: экран блокировки закрывает своим слоем только такие окна.
 */
@AndroidEntryPoint
class ChatPreviewDialogFragment : DialogFragment() {

    @Inject lateinit var chatCache: ChatCacheRepository
    @Inject lateinit var messageHistoryHub: MessageHistoryHub
    @Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @Inject lateinit var audioPlayback: AudioPlayback

    /** Не сохраняется: после пересоздания окно закрывается, а не восстанавливает переписку. */
    internal var target: ChatListActionTarget? = null

    private val memberNames = mutableMapOf<Long, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, 0)
        if (savedInstanceState != null || target == null || AppLockGate.isContentLocked(requireContext())) {
            showsDialog = false
            dismissAllowingStateLoss()
        }
    }

    // Цвета берутся из темы экрана, а не из темы диалога: пузыри рассчитаны на фон чата.
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        DialogChatPreviewBinding.inflate(LayoutInflater.from(requireActivity()), container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (!showsDialog) return
        val target = target ?: return
        val chat = target.chatById(requireArguments().getString(ARG_CHAT_ID).orEmpty())
        val globalParam = GlobalParam(requireContext())
        val scope = CacheScope.from(globalParam)
        if (chat == null || scope == null) {
            dismissAllowingStateLoss()
            return
        }
        val binding = DialogChatPreviewBinding.bind(view)
        val title = if (chat.isSavedMessages(globalParam.userId)) getString(R.string.saved_messages_title)
            else target.displayTitle(chat.id).trim()
        binding.previewTitle.text = title
        binding.root.setOnClickListener { openChat(chat.id) }
        ViewCompat.replaceAccessibilityAction(
            binding.root, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.chat_preview_open), null,
        )

        val adapter = createAdapter(chat, title, scope, globalParam)
        binding.previewMessages.apply {
            layoutManager = LinearLayoutManager(context).apply { stackFromEnd = true }
            itemAnimator = null
            onTap = { openChat(chat.id) }
            rowDescription = { position ->
                adapter.currentList.getOrNull(position)?.let { describe(it, chat, title, globalParam.userId) }
            }
            this.adapter = adapter
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val history = ChatPreviewHistory(
                currentScope = { CacheScope.from(globalParam) },
                historyStore = { messageHistoryHub.sessionFor(it)?.store },
                latestMessages = chatCache::latestMessages,
            )
            val messages = withContext(Dispatchers.IO) { history.load(chat.id) }
            if (messages == null || CacheScope.from(globalParam) != scope || AppLockGate.isContentLocked(requireContext())) {
                dismissAllowingStateLoss()
                return@launch
            }
            binding.previewEmpty.isVisible = messages.isEmpty()
            adapter.submitList(chatPreviewRows(messages, ::formatDate))
            if (chat.isGroupChat && messages.isNotEmpty()) {
                val members = chatDirectoryGateway.members(chat.id).getOrNull() ?: return@launch
                members.forEach { memberNames[it.userId] = "${it.firstName} ${it.lastName}".trim() }
                adapter.notifyItemRangeChanged(0, adapter.itemCount, MessageAdapter.PAYLOAD_SENDER_INFO)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val window = dialog?.window ?: return
        val metrics = resources.displayMetrics
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setWindowAnimations(0)
        window.setLayout(
            minOf((metrics.widthPixels * 0.92f).toInt(), (MAX_WIDTH_DP * metrics.density).toInt()),
            (metrics.heightPixels * 0.7f).toInt(),
        )
    }

    /** Переписка не должна остаться на экране после возврата в приложение. */
    override fun onStop() {
        super.onStop()
        dismissAllowingStateLoss()
    }

    override fun onDestroyView() {
        // Отсоединение адаптера отменяет загрузки строк и подписку на воспроизведение.
        view?.let { DialogChatPreviewBinding.bind(it).previewMessages.adapter = null }
        super.onDestroyView()
    }

    private fun createAdapter(chat: ChatSummary, title: String, scope: CacheScope, globalParam: GlobalParam) =
        MessageAdapter(
            playback = audioPlayback,
            playbackChatId = chat.id,
            playbackChatTitle = title,
            currentUserId = globalParam.userId,
            isGroupChat = chat.isGroupChat,
            attachmentLoader = CallbackAttachmentLoader(
                urlProvider = { null },
                downloadProvider = { _, _ -> null },
                cachedProvider = { FileCache.getFile(it, scope.id) },
            ),
            messageCornerRadiusDp = globalParam.chatMessageCornerRadius,
            stickerSizeDp = globalParam.chatStickerSizeDp,
            appearance = AppearanceStore(requireContext()).forChat(scope.id, chat.id),
            eventSink = object : MessageRowEventSink {
                override fun senderInfo(senderId: Long): Pair<String?, String?> = senderName(senderId) to null
            },
            allowOfflineActions = false,
        )

    private fun senderName(senderId: Long): String =
        memberNames[senderId].orEmpty().ifBlank { getString(R.string.group_member_id, senderId) }

    private fun describe(item: MessageItem, chat: ChatSummary, title: String, currentUserId: Long): String {
        if (item.type != MessageType.MESSAGE) return item.text.ifBlank { item.dateText }
        val renderer = MessageContentRenderer()
        val sender = when {
            item.isOwnMessage(currentUserId) -> getString(R.string.voice_sender_you)
            chat.isGroupChat -> senderName(item.senderId)
            else -> title
        }
        val text = if (item.text.isBlank()) getString(R.string.attachment_generic) else renderer.plainText(item.text)
        return "$sender, $text, ${renderer.formatTime(item.timestamp)}"
    }

    private fun formatDate(date: LocalDate): String {
        val today = LocalDate.now()
        return when (date) {
            today -> getString(R.string.date_today)
            today.minusDays(1) -> getString(R.string.date_yesterday)
            else -> date.format(DateTimeFormatter.ofPattern("dd MMMM yyyy", resources.configuration.locales[0]))
        }
    }

    private fun openChat(chatId: String) {
        if (AppLockGate.isContentLocked(requireContext())) return
        parentFragmentManager.setFragmentResult(
            CHAT_PREVIEW_RESULT_KEY,
            Bundle().apply { putString(ARG_CHAT_ID, chatId) },
        )
        dismissAllowingStateLoss()
    }

    companion object {
        internal const val ARG_CHAT_ID = "chat_id"
        internal const val TAG = "chat_preview"
        private const val MAX_WIDTH_DP = 480

        internal fun newInstance(chatId: String, target: ChatListActionTarget) = ChatPreviewDialogFragment().apply {
            arguments = Bundle().apply { putString(ARG_CHAT_ID, chatId) }
            this.target = target
        }
    }
}
