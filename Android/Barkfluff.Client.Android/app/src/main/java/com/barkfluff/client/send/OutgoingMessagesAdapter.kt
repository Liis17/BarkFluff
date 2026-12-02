package com.barkfluff.client.send

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.cache.OutgoingAttachmentKind
import com.barkfluff.client.cache.OutgoingFailureCategory
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.databinding.ItemOutgoingMessageBinding

class OutgoingMessagesAdapter(
    private val onOpenChat: (OutgoingMessageListItem) -> Unit,
    private val onRetry: (OutgoingMessageListItem) -> Unit,
    private val onRemove: (OutgoingMessageListItem) -> Unit,
) : ListAdapter<OutgoingMessageListItem, OutgoingMessagesAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(
        ItemOutgoingMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false),
        onOpenChat,
        onRetry,
        onRemove,
    )

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    class Holder(
        private val binding: ItemOutgoingMessageBinding,
        private val onOpenChat: (OutgoingMessageListItem) -> Unit,
        private val onRetry: (OutgoingMessageListItem) -> Unit,
        private val onRemove: (OutgoingMessageListItem) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: OutgoingMessageListItem) = with(binding) {
            val context = root.context
            chatTitle.text = item.chatTitle.ifBlank { context.getString(R.string.chat_title_default) }
            val attachment = attachmentDescription(context, item)
            messageText.text = item.text.ifBlank {
                attachment ?: context.getString(R.string.outgoing_queue_message_fallback)
            }
            attachmentSummary.isVisible = item.text.isNotBlank() && attachment != null
            attachmentSummary.text = attachment.orEmpty()
            messageStatus.setText(statusResource(item.state))

            val failureReasonResource = item.failureCategory?.let(::failureResource)
            failureReason.isVisible = item.state == OutgoingMessageState.FAILED
            failureReason.setText(failureReasonResource ?: R.string.outgoing_queue_reason_unknown)

            val showProgress = item.state == OutgoingMessageState.UPLOADING && item.progress > 0
            progressRow.isVisible = showProgress
            if (showProgress) {
                uploadProgress.progress = item.progress
                progressLabel.text = context.getString(R.string.outgoing_queue_progress, item.progress)
            }

            retryButton.visibility = if (item.state == OutgoingMessageState.FAILED) View.VISIBLE else View.GONE
            removeButton.visibility = if (item.state in outgoingCancelableStates) View.VISIBLE else View.GONE
            root.contentDescription = context.getString(
                R.string.outgoing_queue_open_chat,
                chatTitle.text,
            )
            root.setOnClickListener { onOpenChat(item) }
            retryButton.setOnClickListener { onRetry(item) }
            removeButton.setOnClickListener { onRemove(item) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<OutgoingMessageListItem>() {
            override fun areItemsTheSame(oldItem: OutgoingMessageListItem, newItem: OutgoingMessageListItem) =
                oldItem.operationId == newItem.operationId

            override fun areContentsTheSame(oldItem: OutgoingMessageListItem, newItem: OutgoingMessageListItem) =
                oldItem == newItem
        }
    }
}

private fun statusResource(state: OutgoingMessageState) = when (state) {
    OutgoingMessageState.QUEUED -> R.string.outgoing_queue_waiting
    OutgoingMessageState.PREPARING -> R.string.outgoing_queue_preparing
    OutgoingMessageState.UPLOADING -> R.string.outgoing_queue_uploading
    OutgoingMessageState.SENDING -> R.string.outgoing_queue_sending
    OutgoingMessageState.FAILED -> R.string.outgoing_queue_failed
    OutgoingMessageState.STAGING,
    OutgoingMessageState.SENT,
    OutgoingMessageState.CANCEL_REQUESTED -> R.string.outgoing_queue_failed
}

private fun failureResource(category: OutgoingFailureCategory) = when (category) {
    OutgoingFailureCategory.NETWORK -> R.string.outgoing_queue_reason_network
    OutgoingFailureCategory.SERVER -> R.string.outgoing_queue_reason_server
    OutgoingFailureCategory.AUTH_REQUIRED -> R.string.outgoing_queue_reason_auth
    OutgoingFailureCategory.ACCESS -> R.string.outgoing_queue_reason_access
    OutgoingFailureCategory.VALIDATION -> R.string.outgoing_queue_reason_validation
    OutgoingFailureCategory.SOURCE_UNAVAILABLE -> R.string.outgoing_queue_reason_source
    OutgoingFailureCategory.UNKNOWN -> R.string.outgoing_queue_reason_unknown
}

private fun attachmentDescription(context: Context, item: OutgoingMessageListItem): String? {
    if (item.attachmentCount > 1) {
        return context.getString(R.string.outgoing_queue_attachment_count, item.attachmentCount)
    }
    if (item.attachmentCount == 1) {
        return context.getString(when (item.firstAttachmentKind) {
            OutgoingAttachmentKind.RAW_IMAGE, OutgoingAttachmentKind.EDITED_IMAGE -> R.string.outgoing_queue_attachment_photo
            OutgoingAttachmentKind.VIDEO -> R.string.outgoing_queue_attachment_video
            OutgoingAttachmentKind.DOCUMENT -> R.string.outgoing_queue_attachment_file
            OutgoingAttachmentKind.STICKER -> R.string.outgoing_queue_attachment_sticker
            OutgoingAttachmentKind.VOICE -> R.string.outgoing_queue_attachment_voice
            null -> R.string.outgoing_queue_attachment_generic
        })
    }
    return if (item.hasExistingFiles) context.getString(R.string.outgoing_queue_attachment_generic) else null
}
