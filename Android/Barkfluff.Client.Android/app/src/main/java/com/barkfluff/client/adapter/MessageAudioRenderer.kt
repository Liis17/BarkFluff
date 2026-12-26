package com.barkfluff.client.adapter

import android.media.MediaMetadataRetriever
import android.view.LayoutInflater
import android.view.textclassifier.TextClassifier
import androidx.core.view.isVisible
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ItemAttachmentAudioBinding
import com.barkfluff.client.databinding.VoiceTranscriptionBinding
import com.barkfluff.client.utils.AttachmentOpenFile
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.voice.WhisperModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Audio-specific presentation helpers; playback/cache ownership stays in AudioPlaybackController. */
class MessageAudioRenderer(private val playback: AudioPlaybackController) {
    fun duration(file: File): Int = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
        } finally {
            retriever.release()
        }
    }.getOrDefault(0)

    fun isActive(fileId: String): Boolean = playback.isActiveFile(fileId)

    internal fun bindTranscription(
        row: ItemAttachmentAudioBinding,
        operations: ViewBoundOperationController,
        openable: () -> AttachmentOpenFile?,
    ) {
        val context = row.root.context
        val ui = VoiceTranscriptionBinding.inflate(LayoutInflater.from(context), row.root, true)
        val model by lazy { WhisperModel(context.noBackupFilesDir) }
        ui.transcript.setTextClassifier(TextClassifier.NO_OP)
        ui.transcript.setTextColor(row.fileNameText.textColors)
        ui.transcribe.setTextColor(row.fileNameText.textColors)
        ui.modelAction.setTextColor(row.fileNameText.textColors)
        var result: String? = null
        var downloadOffered = false

        fun show(text: CharSequence, busy: Boolean = false, offerDownload: Boolean = false) {
            ui.transcript.text = text
            ui.transcript.isVisible = true
            ui.transcribe.setText(if (busy) android.R.string.cancel else R.string.voice_hide)
            downloadOffered = offerDownload
            ui.modelAction.isVisible = !busy && (offerDownload || model.installed)
            ui.modelAction.setText(if (offerDownload) R.string.voice_download else R.string.voice_delete)
        }

        fun run(delete: Boolean = false, download: Boolean = false) {
            operations.launch(ui.root) {
                try {
                    if (delete) {
                        show(context.getString(R.string.voice_deleting), busy = true)
                        model.remove()
                        result = null
                        show(context.getString(R.string.voice_removed))
                        return@launch
                    }
                    val source = openable()
                    if (source == null) {
                        show(context.getString(R.string.voice_missing))
                        return@launch
                    }
                    val token = source.sessionToken
                    // Keep watching after recognition completes, including while the text is collapsed.
                    operations.launch(ui.transcript) {
                        MediaSessionGate.awaitInvalidation(token)
                        operations.cancel(ui.root)
                        result = null
                        ui.transcript.text = null
                        ui.root.isVisible = false
                    }
                    ensureActive()
                    result?.let {
                        MediaSessionGate.withCurrent(token) { show(it) }
                        return@launch
                    }
                    val working = context.getString(R.string.voice_working)
                    show(if (download) context.getString(R.string.voice_downloading) else working, busy = true)
                    val text = model.transcribe(source.file, download) {
                        if (download) launch { show(working, busy = true) }
                    }
                    ensureActive()
                    when {
                        text == null -> show(context.getString(R.string.voice_prompt), offerDownload = true)
                        text.isBlank() -> show(context.getString(R.string.voice_empty))
                        else -> MediaSessionGate.withCurrent(token) {
                            result = text
                            show(text)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ensureActive()
                    show(context.getString(R.string.voice_failed))
                } catch (_: LinkageError) {
                    ensureActive()
                    show(context.getString(R.string.voice_failed))
                }
            }
        }

        ui.transcribe.setOnClickListener {
            if (ui.transcript.isVisible) {
                operations.cancel(ui.root)
                ui.transcript.isVisible = false
                ui.modelAction.isVisible = false
                ui.transcribe.setText(R.string.voice_transcribe)
            } else run()
        }
        ui.modelAction.setOnClickListener {
            if (downloadOffered) {
                run(download = true)
            } else {
                MaterialAlertDialogBuilder(context)
                    .setMessage(R.string.voice_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.voice_delete) { _, _ ->
                        if (ui.root.isAttachedToWindow) run(delete = true)
                    }.show()
            }
        }
    }
}
