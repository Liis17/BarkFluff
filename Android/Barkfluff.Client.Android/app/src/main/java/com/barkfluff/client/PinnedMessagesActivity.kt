package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.app.Activity
import android.content.Intent
import android.graphics.Point
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.adapter.FileMediaAttachmentLoader
import com.barkfluff.client.adapter.MessageRowEventSink
import com.barkfluff.client.adapter.MessageAttachmentAction
import com.barkfluff.client.adapter.OfflineAttachment
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageRowProjector
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.adapter.ReadStatus
import com.barkfluff.client.chat.isLocalSender
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.AutoDownloadSettingsStore
import com.barkfluff.client.domain.media.AutoDownloadNetworkState
import com.barkfluff.client.adapter.AttachmentAutoDownloadViews
import com.barkfluff.client.databinding.ActivityPinnedMessagesBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.domain.gateway.RealtimeGateway
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.core.content.FileProvider
import com.barkfluff.client.utils.FileSaveUtils
import com.barkfluff.client.utils.OfflineMediaActions
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.OfflineMediaSaveOutcome
import com.barkfluff.client.utils.OfflineMediaShareFile
import com.barkfluff.client.view.M3ContextMenu
import com.barkfluff.client.viewer.MediaGallery

/**
 * Полноэкранный список всех закреплённых сообщений в чате.
 * Возвращает в ChatActivity ID сообщения для скролла при тапе на сообщение.
 */
@AndroidEntryPoint
class PinnedMessagesActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CHAT_ID = "chat_id"
        const val RESULT_SCROLL_TO_MESSAGE_ID = "scroll_to_message_id"
        private const val TAG = "PinnedMessagesActivity"
    }

    @javax.inject.Inject lateinit var audioPlayback: com.barkfluff.client.audio.AudioPlayback
    private lateinit var binding: ActivityPinnedMessagesBinding
    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    @javax.inject.Inject lateinit var autoDownloadSettings: AutoDownloadSettingsStore
    @javax.inject.Inject lateinit var autoDownloadNetwork: AutoDownloadNetworkState
    @javax.inject.Inject lateinit var messageGateway: MessageGateway
    @javax.inject.Inject lateinit var realtimeGateway: RealtimeGateway
    private lateinit var adapter: MessageAdapter
    private var chatId: String = ""
    private var currentUserId: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityPinnedMessagesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        chatId = intent.getStringExtra(EXTRA_CHAT_ID).orEmpty()
        if (chatId.isEmpty()) {
            finish(); return
        }

        globalParam = GlobalParam(this)
        currentUserId = globalParam.userId

        setupToolbar()
        setupRecyclerView()
        subscribeToRealtimeEvents()
        loadPinned()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
        M3ContextMenu.bindOverflow(binding.pinnedMore) { anchor ->
            M3ContextMenu.show(
                anchor = anchor,
                items = listOf(
                    M3ContextMenu.Item(R.string.pinned_unpin_all_title, getString(R.string.pinned_unpin_all_title), R.drawable.icon_unpin),
                ),
                alignEnd = true,
                onItemSelected = { confirmUnpinAll() },
            )
        }
    }

    private fun setupRecyclerView() {
        var lastTap: Point? = null
        binding.pinnedRecyclerView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL -> lastTap = null
                    MotionEvent.ACTION_UP -> lastTap = Point(event.rawX.toInt(), event.rawY.toInt())
                }
                return false
            }
        })
        val attachmentLoader = FileMediaAttachmentLoader(fileMediaGateway)
        adapter = MessageAdapter(
            playback = audioPlayback,
            playbackChatId = chatId,
            playbackChatTitle = intent.getStringExtra("chat_title").orEmpty(),
            playbackOtherUserId = intent.getLongExtra("other_user_id", 0L),
            currentUserId = currentUserId,
            isGroupChat = intent.getBooleanExtra("is_group_chat", false),
            attachmentLoader = attachmentLoader,
            autoDownloadViews = AttachmentAutoDownloadViews(attachmentLoader, this, autoDownloadSettings, autoDownloadNetwork),
            eventSink = object : MessageRowEventSink {
                override fun onAttachmentAction(action: MessageAttachmentAction) { handleAttachmentAction(action) }
                override fun onMessageActionRequested(bubble: View, item: MessageItem) {
                    val point = lastTap.takeIf { bubble.isInTouchMode }
                    lastTap = null
                    showUnpinMenu(bubble, item, point)
                }
            },
        )
        binding.pinnedRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.pinnedRecyclerView.adapter = adapter
    }

    private fun handleAttachmentAction(action: MessageAttachmentAction) {
        when (action) {
            is MessageAttachmentAction.OpenMedia -> MediaViewerActivity.openFromCell(
                this, mediaViewerLauncher, MediaGallery.fromRows(adapter.currentList, action.anchor, action.clicked),
                action.thumbnail,
            )
            is MessageAttachmentAction.OpenDocument -> {
                val mime = FileSaveUtils.getMimeType(action.fileName)
                MediaGallery.fromDocument(action.attachment, mime)?.let { gallery ->
                    if (action.openFile.isCurrent()) startActivity(MediaViewerActivity.createIntent(this, gallery))
                    return
                }
                val scopeId = action.openFile.sessionToken.scopeId
                val sessionToken = action.openFile.sessionToken
                lifecycleScope.launch {
                    try {
                        val shareFile = OfflineMediaShareFile.providerFile(
                            this@PinnedMessagesActivity, action.openFile.file, action.attachment.fileId, action.fileName, scopeId, sessionToken,
                        )
                        OfflineMediaShareFile.withCurrent(this@PinnedMessagesActivity, shareFile) { uri ->
                            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, mime)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }, getString(R.string.open_with)))
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Toast.makeText(this@PinnedMessagesActivity, R.string.file_open_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            is MessageAttachmentAction.Save -> lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) {
                    FileSaveUtils.saveToDownloads(this@PinnedMessagesActivity, action.cachedFile, action.fileName)
                }
                Toast.makeText(this@PinnedMessagesActivity,
                    if (saved) R.string.file_saved_to_downloads else R.string.file_save_failed, Toast.LENGTH_SHORT).show()
            }
            is MessageAttachmentAction.SaveOffline -> saveAttachmentsOffline(action.attachments)
            is MessageAttachmentAction.RemoveOffline -> removeOfflineAttachments(action.fileIds)
            is MessageAttachmentAction.ToastRes -> {
                val text = action.formatArg?.let { getString(action.resId, it) } ?: getString(action.resId)
                Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveAttachmentsOffline(attachments: List<OfflineAttachment>) {
        val scopeId = CacheScope.from(GlobalParam(this))?.id ?: run {
            Toast.makeText(this, R.string.offline_media_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val sessionToken = MediaSessionGate.capture(scopeId) ?: run {
            Toast.makeText(this, R.string.offline_media_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val outcomes = attachments.map { attachment ->
                OfflineMediaActions.save(
                    this@PinnedMessagesActivity,
                    fileMediaGateway,
                    scopeId,
                    attachment.fileId,
                    attachment.fileName,
                    sessionToken,
                )
            }
            val result = when {
                outcomes.any { it == OfflineMediaSaveOutcome.LIMIT_EXCEEDED } -> R.string.offline_media_limit_reached
                outcomes.any { it == OfflineMediaSaveOutcome.NOT_AVAILABLE || it == OfflineMediaSaveOutcome.SCOPE_CHANGED } -> R.string.offline_media_save_failed
                else -> R.string.offline_media_saved
            }
            adapter.recheckAttachments(attachments.mapTo(mutableSetOf()) { it.fileId })
            Toast.makeText(this@PinnedMessagesActivity, result, Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeOfflineAttachments(fileIds: List<String>) {
        val scopeId = CacheScope.from(GlobalParam(this))?.id ?: return
        lifecycleScope.launch {
            val removed = OfflineMediaActions.remove(scopeId, fileIds)
            adapter.recheckAttachments(fileIds.toSet())
            Toast.makeText(
                this@PinnedMessagesActivity,
                if (removed) R.string.offline_media_removed else R.string.offline_media_save_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun subscribeToRealtimeEvents() {
        lifecycleScope.launch {
            realtimeGateway.messagePinned.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) loadPinned()
            }
        }
        lifecycleScope.launch {
            realtimeGateway.messageUnpinned.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) loadPinned()
            }
        }
        lifecycleScope.launch {
            realtimeGateway.allMessagesUnpinned.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) {
                    setResult(Activity.RESULT_OK)
                    finish()
                }
            }
        }
    }

    private fun loadPinned() {
        lifecycleScope.launch {
            binding.loadingIndicator.visibility = View.VISIBLE
            binding.emptyState.visibility = View.GONE
            val result = messageGateway.pinnedMessages(chatId)
            binding.loadingIndicator.visibility = View.GONE
            if (result.isFailure) {
                Toast.makeText(this@PinnedMessagesActivity, R.string.pinned_load_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val list = result.getOrNull()?.messages ?: return@launch
            if (list.isEmpty()) {
                binding.emptyState.visibility = View.VISIBLE
                adapter.submitList(emptyList())
                return@launch
            }
            val items = list.map { p ->
                val msg = p.message
                val isSystem = msg.type == barkfluff.shared.Shared.MessageContentType.SYSTEM
                MessageItem(
                    messageId = msg.id,
                    senderId = msg.senderId,
                    text = msg.content?.text ?: "",
                    timestamp = msg.sentAt.seconds * 1000,
                    attachments = msg.content?.attachmentsList ?: emptyList(),
                    readStatus = if (!isSystem && isLocalSender(msg.senderId, currentUserId)) ReadStatus.READ else ReadStatus.NONE,
                    senderUuid = msg.senderUuid,
                    type = if (isSystem) MessageType.SYSTEM else MessageType.MESSAGE,
                    isEdited = msg.isEdited
                )
            }
            adapter.submitList(MessageRowProjector().project(items))
        }
    }

    private val mediaViewerLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        MediaViewerActivity.messageIdFrom(result)?.let(::openInChat)
    }

    private fun openInChat(messageId: Long) {
        setResult(Activity.RESULT_OK, Intent().putExtra(RESULT_SCROLL_TO_MESSAGE_ID, messageId))
        finish()
    }

    private fun showUnpinMenu(bubble: View, item: MessageItem, point: Point?) {
        M3ContextMenu.show(
            anchor = bubble,
            items = listOf(
                M3ContextMenu.Item(R.string.pinned_go_to_message, getString(R.string.pinned_go_to_message), R.drawable.icon_messages),
                M3ContextMenu.Item(R.string.message_unpin, getString(R.string.message_unpin), R.drawable.icon_unpin),
            ),
            alignEnd = isLocalSender(item.senderId, currentUserId),
            highlightView = bubble,
            touchPoint = point,
            viewport = binding.pinnedRecyclerView,
            onItemSelected = { action ->
                when (action.id) {
                    R.string.pinned_go_to_message -> openInChat(item.messageId)
                    R.string.message_unpin -> unpin(item.messageId)
                }
            },
        )
    }

    private fun unpin(messageId: Long) {
        lifecycleScope.launch {
            val result = messageGateway.unpinMessage(chatId, messageId)
            if (result.isFailure) {
                Toast.makeText(this@PinnedMessagesActivity, R.string.message_unpin_failed, Toast.LENGTH_SHORT).show()
            } else {
                loadPinned()
            }
        }
    }

    private fun confirmUnpinAll() {
        AlertDialog.Builder(this)
            .setTitle(R.string.pinned_unpin_all_title)
            .setMessage(R.string.pinned_unpin_all_message)
            .setPositiveButton(R.string.message_unpin) { _, _ ->
                lifecycleScope.launch {
                    val result = messageGateway.unpinAllMessages(chatId)
                    if (result.isSuccess) {
                        Toast.makeText(
                            this@PinnedMessagesActivity,
                            getString(R.string.pinned_unpinned_count, result.getOrNull() ?: 0),
                            Toast.LENGTH_SHORT
                        ).show()
                        setResult(Activity.RESULT_OK)
                        finish()
                    } else {
                        Toast.makeText(this@PinnedMessagesActivity, R.string.pinned_unpin_all_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }
    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        binding.pinnedRecyclerView.adapter = null
        super.onDestroy()
    }

}
