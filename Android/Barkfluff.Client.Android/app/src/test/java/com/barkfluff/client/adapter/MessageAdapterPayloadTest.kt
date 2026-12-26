package com.barkfluff.client.adapter

import com.barkfluff.client.cache.OutgoingAttachmentKind
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.send.OutgoingAttachmentUi
import com.barkfluff.client.send.OutgoingAttachmentUploadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageAdapterPayloadTest {
    @Test
    fun `decoded original stays openable after file removal while previews keep download action`() {
        for (state in listOf(AttachmentDownloadState.Waiting, AttachmentDownloadState.Failed)) {
            assertEquals(MediaCellAction.PLAY, mediaCellAction(state, originalShown = true, isVideo = true))
            assertEquals(MediaCellAction.OPEN, mediaCellAction(state, originalShown = true, isVideo = false))
            assertEquals(MediaCellAction.DOWNLOAD, mediaCellAction(state, originalShown = false, isVideo = true))
        }
        assertEquals(MediaCellAction.PROGRESS, mediaCellAction(AttachmentDownloadState.Downloading(50), true, true))
        assertEquals(MediaCellAction.PLAY, mediaCellAction(AttachmentDownloadState.Cached(java.io.File("video")), false, true))
    }

    @Test
    fun `search highlight merges with other partial payloads`() {
        val merged = MessageAdapter.mergePayloads(listOf(MessageAdapter.PAYLOAD_SEARCH, MessageAdapter.PAYLOAD_SELECTION))

        assertEquals(MessageAdapter.PAYLOAD_SEARCH or MessageAdapter.PAYLOAD_SELECTION, merged?.flags)
    }

    @Test
    fun `outgoing progress changes use the partial payload`() {
        val old = optimistic()
        val new = old.copy(
            outgoingState = OutgoingMessageState.UPLOADING,
            uploadProgress = 5,
            outgoingAttachments = listOf(old.outgoingAttachments.single().copy(
                uploadState = OutgoingAttachmentUploadState.UPLOADING,
                progress = 5,
            )),
        )
        val diff = MessageAdapter.MessageDiffCallback()

        assertEquals(MessageAdapter.PAYLOAD_OUTGOING_PROGRESS, diff.getChangePayload(old, new))
    }

    @Test
    fun `outgoing geometry changes require a full bind`() {
        val old = optimistic()
        val new = old.copy(
            outgoingAttachments = listOf(old.outgoingAttachments.single().copy(imageWidth = 1080, imageHeight = 1920)),
            uploadProgress = 10,
        )

        assertNull(MessageAdapter.MessageDiffCallback().getChangePayload(old, new))
    }

    @Test
    fun `outgoing source and composition changes require a full bind`() {
        val old = optimistic()
        val sourceChanged = old.copy(
            outgoingAttachments = listOf(old.outgoingAttachments.single().copy(previewPath = "/staged/new-preview.jpg")),
            uploadProgress = 10,
        )
        val compositionChanged = old.copy(
            outgoingAttachments = old.outgoingAttachments + old.outgoingAttachments.single().copy(index = 1),
            uploadProgress = 10,
        )

        val diff = MessageAdapter.MessageDiffCallback()
        assertNull(diff.getChangePayload(old, sourceChanged))
        assertNull(diff.getChangePayload(old, compositionChanged))
    }

    @Test
    fun `queued network status returns to normal on progress using the partial payload`() {
        val pending = optimistic()
        val waiting = pending.copy(isWaitingForNetwork = true)
        val progressing = waiting.copy(
            outgoingState = OutgoingMessageState.PREPARING,
            isWaitingForNetwork = false,
        )
        val diff = MessageAdapter.MessageDiffCallback()

        assertEquals(false, diff.areContentsTheSame(pending, waiting))
        assertEquals(false, diff.areContentsTheSame(waiting, progressing))
        assertEquals(MessageAdapter.PAYLOAD_OUTGOING_PROGRESS, diff.getChangePayload(pending, waiting))
        assertEquals(MessageAdapter.PAYLOAD_OUTGOING_PROGRESS, diff.getChangePayload(waiting, progressing))
    }

    @Test
    fun `selection changes use the selection payload without changing progress`() {
        val old = optimistic()
        val new = old.copy(selectionEnabled = true, isSelected = true)

        assertEquals(MessageAdapter.PAYLOAD_SELECTION, MessageAdapter.MessageDiffCallback().getChangePayload(old, new))
    }

    @Test
    fun `progress and selection changes combine their payload flags`() {
        val old = optimistic()
        val new = old.copy(
            outgoingState = OutgoingMessageState.UPLOADING,
            uploadProgress = 5,
            outgoingAttachments = listOf(old.outgoingAttachments.single().copy(
                uploadState = OutgoingAttachmentUploadState.UPLOADING,
                progress = 5,
            )),
            selectionEnabled = true,
            isSelected = true,
        )

        assertEquals(
            MessageAdapter.PAYLOAD_OUTGOING_PROGRESS or MessageAdapter.PAYLOAD_SELECTION,
            MessageAdapter.MessageDiffCallback().getChangePayload(old, new),
        )
    }

    @Test
    fun `payload flags are merged while sender info remains a string payload`() {
        val merged = MessageAdapter.mergePayloads(listOf(
            MessageAdapter.PAYLOAD_OUTGOING_PROGRESS,
            MessageAdapter.PAYLOAD_SELECTION,
            MessageAdapter.PAYLOAD_SENDER_INFO,
        ))

        assertEquals(
            MessageAdapter.PAYLOAD_OUTGOING_PROGRESS or MessageAdapter.PAYLOAD_SELECTION,
            merged?.flags,
        )
        assertEquals(true, merged?.senderInfoChanged)
    }

    @Test
    fun `empty and unknown payloads require a full bind`() {
        assertEquals(null, MessageAdapter.mergePayloads(emptyList()))
        assertEquals(null, MessageAdapter.mergePayloads(listOf(1 shl 4)))
        assertEquals(null, MessageAdapter.mergePayloads(listOf("unknown")))
    }

    @Test
    fun `confirmation with same local id remains the same adapter row`() {
        val old = optimistic()
        val confirmed = old.copy(
            messageId = 55L,
            readStatus = ReadStatus.SENT,
            outgoingState = null,
            uploadProgress = null,
            outgoingAttachments = emptyList(),
        )

        assertTrue(MessageAdapter.MessageDiffCallback().areItemsTheSame(old, confirmed))
    }

    private fun optimistic() = MessageItem(
        messageId = -55L,
        senderId = 7L,
        text = "",
        timestamp = 100L,
        attachments = emptyList(),
        readStatus = ReadStatus.SENDING,
        localId = "op-1",
        outgoingState = OutgoingMessageState.QUEUED,
        uploadProgress = 0,
        outgoingAttachments = listOf(
            OutgoingAttachmentUi(
                index = 0,
                kind = OutgoingAttachmentKind.VIDEO,
                fileName = "clip.mp4",
                mimeType = "video/mp4",
                previewPath = "/staged/clip.mp4",
                stagedPath = "/staged/clip.mp4",
                sizeBytes = 16L,
                uploadState = OutgoingAttachmentUploadState.WAITING,
                progress = 0,
            ),
        ),
    )
}
