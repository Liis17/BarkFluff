package com.barkfluff.client.adapter

import java.io.File
import android.view.View
import com.barkfluff.client.utils.AttachmentOpenFile

/** UI event boundary for a rendered row; the adapter never performs navigation or domain work. */
interface MessageRowEventSink {
    fun onMessageTextAttached(item: MessageItem, row: View) {}
    fun onMessageActionRequested(bubble: View, item: MessageItem) {}
    fun onReplyQuoteClick(originalMessageId: Long) {}
    fun onSelectionToggle(messageId: Long) {}
    fun isSelectionActive(): Boolean = false
    fun onCancelOutgoing(operationId: String) {}
    fun senderInfo(senderId: Long): Pair<String?, String?>? = null
    fun onAttachmentAction(action: MessageAttachmentAction) {}

    /** Клик по стикеру в ленте: true — открыто окно набора, false — обычное действие с сообщением. */
    fun onStickerPackRequested(fileId: String): Boolean = false
}

/**
 * Actions that need an Activity or a system-owned storage surface. Keeping these events outside
 * the adapter prevents row recycling from owning navigation, Toasts, FileProvider or MediaStore.
 */
sealed interface MessageAttachmentAction {
    data class OpenImage(
        val fileIds: List<String>,
        val previewUrls: List<String>,
        val clickedIndex: Int,
        val fileNames: List<String>,
        val sourceMessageIds: List<Long>,
    ) : MessageAttachmentAction

    data class OpenVideo(
        val fileId: String,
        val fileName: String,
        val openFile: AttachmentOpenFile?,
        val originServer: String = "",
    ) : MessageAttachmentAction

    data class OpenDocument(
        val fileId: String,
        val fileName: String,
        val cachedFile: File,
        val openFile: AttachmentOpenFile,
        val previewUrl: String,
    ) : MessageAttachmentAction

    data class Save(
        val fileName: String,
        val cachedFile: File,
    ) : MessageAttachmentAction

    data class SaveOffline(val attachments: List<OfflineAttachment>) : MessageAttachmentAction

    data class RemoveOffline(val fileIds: List<String>) : MessageAttachmentAction

    data class ToastRes(val resId: Int, val formatArg: String? = null) : MessageAttachmentAction
}

data class OfflineAttachment(val fileId: String, val fileName: String)
