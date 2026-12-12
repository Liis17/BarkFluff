package com.barkfluff.client.editor

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * Хранит отредактированные версии изображений в приватном файле до завершения пикера.
 * ByteArray остаётся вне Bundle; clearAll() вызывается при отправке, отмене и выходе из аккаунта.
 */
object MediaEditCache {

    data class EditedImage(
        val bytes: ByteArray,
        val wasCropped: Boolean = false,
        val wasRotated: Boolean = false,
        val wasFlipped: Boolean = false,
        val wasDrawn: Boolean = false
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EditedImage) return false
            return bytes.contentEquals(other.bytes) &&
                    wasCropped == other.wasCropped &&
                    wasRotated == other.wasRotated &&
                    wasFlipped == other.wasFlipped &&
                    wasDrawn == other.wasDrawn
        }

        override fun hashCode(): Int {
            var result = bytes.contentHashCode()
            result = 31 * result + wasCropped.hashCode()
            result = 31 * result + wasRotated.hashCode()
            result = 31 * result + wasFlipped.hashCode()
            result = 31 * result + wasDrawn.hashCode()
            return result
        }
    }

    @Volatile
    private var store: MediaEditStore? = null
    private var editorCheckpointDirectory: File? = null

    fun initialize(context: Context) {
        if (store == null) {
            synchronized(this) {
                if (store == null) {
                    val appContext = context.applicationContext
                    store = MediaEditStore(File(appContext.noBackupFilesDir, "media-edits"))
                    editorCheckpointDirectory = File(appContext.noBackupFilesDir, "media-editor-checkpoints")
                }
            }
        }
    }

    @Synchronized
    fun put(uri: Uri, edited: EditedImage) {
        requireStore().put(uri.toString(), edited)
    }

    @Synchronized
    fun get(uri: Uri): EditedImage? = requireStore().get(uri.toString())

    @Synchronized
    fun has(uri: Uri): Boolean = requireStore().has(uri.toString())

    @Synchronized
    fun clearAll() {
        requireStore().clearAll()
        editorCheckpointDirectory?.deleteRecursively()
    }

    @Synchronized
    private fun requireStore(): MediaEditStore = requireNotNull(store) {
        "MediaEditCache must be initialized by BarkFluffApplication before use"
    }
}
