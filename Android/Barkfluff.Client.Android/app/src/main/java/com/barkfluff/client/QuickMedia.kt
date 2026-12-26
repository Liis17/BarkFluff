package com.barkfluff.client

import android.net.Uri
import barkfluff.files.FilesApiOuterClass.StickerInfo
import com.barkfluff.client.send.AttachmentSpec
import com.barkfluff.client.send.SendJob
import com.barkfluff.client.stickers.StickerPackSection

internal sealed interface QuickMedia {
    data class Photo(val uri: Uri) : QuickMedia
    data class Sticker(val info: StickerInfo) : QuickMedia

    fun job(chatId: String, title: String, reply: PendingReply?) = SendJob(
        chatId = chatId,
        chatTitle = title,
        text = "",
        attachments = if (this is Photo) listOf(AttachmentSpec.RawImage(uri, webpAsPhoto = true)) else emptyList(),
        existingFileIds = if (this is Sticker) listOf(info.fileId) else emptyList(),
        replyId = reply?.messageId ?: 0L,
        replyQuote = reply?.quote,
    )
}

internal fun recentQuickStickers(ids: List<String>, packs: List<StickerPackSection>): List<QuickMedia.Sticker> {
    val recent = ids.toSet()
    val byId = packs.asSequence().flatMap { it.stickers }
        .filter { it.fileId.isNotBlank() && it.id in recent }.associateBy { it.id }
    return recent.mapNotNull(byId::get).map(QuickMedia::Sticker)
}

internal fun ComposerState.allowsQuickMedia() =
    text.isEmpty() && pendingEdit == null && attachmentPaths.isEmpty() && voiceSourcePath == null &&
        !isVoiceStaging && !isRestoring && !isRestoringAttachments && !isSending

/** Only a visible selection confirmed by a move can be committed by the same gesture. */
internal class QuickMediaSelection {
    private var selected: QuickMedia? = null

    fun move(item: QuickMedia?) {
        selected = item
    }

    fun finish(hit: QuickMedia?): QuickMedia? {
        val result = selected?.takeIf { it == hit }
        selected = null
        return result
    }
}
