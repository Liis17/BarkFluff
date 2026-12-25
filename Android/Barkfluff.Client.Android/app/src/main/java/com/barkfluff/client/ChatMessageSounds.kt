package com.barkfluff.client

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import barkfluff.shared.Shared
import com.barkfluff.client.chat.isLocalSender

internal class ChatSoundEvents(
    private val chatId: String,
    private val currentUserId: Long,
    private val play: (Boolean) -> Unit,
) {
    private val recentIds = linkedSetOf<Long>()

    fun onMessage(chat: String, message: Shared.Message) {
        if (message.type != Shared.MessageContentType.SYSTEM) {
            onMessage(chat, message.id, message.senderId)
        }
    }

    fun onMessage(chat: String, id: Long, senderId: Long) {
        if (chat != chatId || id <= 0L || !recentIds.add(id)) return
        if (recentIds.size > 64) recentIds.remove(recentIds.first())
        play(isLocalSender(senderId, currentUserId))
    }
}

internal class ChatMessageSounds(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val pool = SoundPool.Builder()
        .setMaxStreams(2)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()
    private val sent = pool.load(context, R.raw.message_send, 1)
    private val received = pool.load(context, R.raw.message_receive, 1)

    fun play(outgoing: Boolean) {
        if (audio?.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        pool.play(if (outgoing) sent else received, 1f, 1f, 1, 0, 1f)
    }

    fun release() = pool.release()
}
