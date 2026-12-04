package com.barkfluff.client.editor

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

internal class MediaEditStore(private val directory: File) {

    fun put(uri: String, edited: MediaEditCache.EditedImage) {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Could not create media edit checkpoint directory")
        }

        val destination = fileFor(uri)
        val temporary = File(directory, "${destination.name}.tmp")
        val fileOutput = FileOutputStream(temporary)
        DataOutputStream(fileOutput).use { output ->
            output.writeInt(FILE_MAGIC)
            output.writeInt(FILE_VERSION)
            output.writeBoolean(edited.wasCropped)
            output.writeBoolean(edited.wasRotated)
            output.writeBoolean(edited.wasFlipped)
            output.writeBoolean(edited.wasDrawn)
            output.writeInt(edited.bytes.size)
            output.write(edited.bytes)
            fileOutput.fd.sync()
        }
        if (!runCatching {
                java.nio.file.Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }.isSuccess
        ) {
            temporary.delete()
            throw IOException("Could not commit media edit checkpoint")
        }
    }

    fun get(uri: String): MediaEditCache.EditedImage? {
        val file = fileFor(uri)
        if (!file.isFile) return null
        return try {
            DataInputStream(FileInputStream(file)).use { input ->
                if (input.readInt() != FILE_MAGIC || input.readInt() != FILE_VERSION) {
                    throw IOException("Unsupported media edit checkpoint")
                }
                val cropped = input.readBoolean()
                val rotated = input.readBoolean()
                val flipped = input.readBoolean()
                val drawn = input.readBoolean()
                val size = input.readInt()
                if (size < 0 || size > input.available()) {
                    throw IOException("Invalid media edit checkpoint length")
                }
                val bytes = ByteArray(size)
                input.readFully(bytes)
                MediaEditCache.EditedImage(bytes, cropped, rotated, flipped, drawn)
            }
        } catch (_: IOException) {
            file.delete()
            null
        }
    }

    fun has(uri: String): Boolean = fileFor(uri).isFile

    fun clearAll() {
        directory.listFiles()?.forEach(File::delete)
        directory.delete()
    }

    private fun fileFor(uri: String): File = File(directory, uri.hashSha256() + ".edit")

    private fun String.hashSha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private companion object {
        const val FILE_MAGIC = 0x42464544
        const val FILE_VERSION = 1
    }
}
