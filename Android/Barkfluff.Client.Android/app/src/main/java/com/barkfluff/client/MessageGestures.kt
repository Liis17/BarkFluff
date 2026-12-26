package com.barkfluff.client

import android.content.Context
import com.barkfluff.client.chat.MessageItem
import com.barkfluff.client.chat.MessageType
import com.barkfluff.client.chat.isOwnMessage
import kotlin.math.abs

internal enum class MessageGesture(val label: Int) {
    REPLY(R.string.msg_action_reply),
    COPY(R.string.msg_action_copy_text),
    FORWARD(R.string.msg_action_forward),
    EDIT(R.string.msg_action_edit);

    fun available(item: MessageItem, userId: Long): Boolean =
        item.type == MessageType.MESSAGE && item.messageId > 0 && item.outgoingState == null &&
            when (this) {
                COPY -> item.text.isNotBlank()
                EDIT -> item.isOwnMessage(userId)
                else -> true
            }
}

internal fun ComposerState.allowsGestureEdit(): Boolean =
    text.isEmpty() && pendingReply == null && pendingEdit == null &&
        attachmentPaths.isEmpty() && voiceSourcePath == null && !isVoiceStaging &&
        !isRestoring && !isRestoringAttachments && !isSending

internal data class MessageGestures(
    val swipe: List<MessageGesture> = MessageGesture.entries,
    val incoming: MessageGesture? = null,
    val own: MessageGesture? = null,
) {
    fun swipeActions(item: MessageItem, userId: Long, canEdit: Boolean): List<MessageGesture?> =
        swipe.filter { it.available(item, userId) }.map { action ->
            // Keep a busy editor's slot empty so release never triggers its neighbour.
            action.takeUnless { it == MessageGesture.EDIT && !canEdit }
        }

    fun doubleTap(item: MessageItem, userId: Long, canEdit: Boolean): MessageGesture? =
        (if (item.isOwnMessage(userId)) own else incoming)?.takeIf {
            it.available(item, userId) && (it != MessageGesture.EDIT || canEdit)
        }

    fun save(context: Context) {
        context.getSharedPreferences("message_gestures", Context.MODE_PRIVATE).edit()
            .putString("swipe", swipe.joinToString(",") { it.name })
            .putString("incoming", incoming?.name)
            .putString("own", own?.name)
            .apply()
    }

    companion object {
        fun load(context: Context): MessageGestures {
            val prefs = context.getSharedPreferences("message_gestures", Context.MODE_PRIVATE)
            fun action(name: String?) = MessageGesture.entries.find { it.name == name }
            return MessageGestures(
                prefs.getString("swipe", null)?.split(',')?.mapNotNull(::action)?.distinct()
                    ?: MessageGesture.entries,
                action(prefs.getString("incoming", null)),
                action(prefs.getString("own", null)),
            )
        }
    }
}

internal fun swipeChoice(actions: List<MessageGesture?>, leftDp: Float, verticalDp: Float): MessageGesture? {
    if (leftDp < 64f || actions.isEmpty()) return null
    return actions[(abs(verticalDp) / 44f).toInt().coerceAtMost(actions.lastIndex)]
}

internal data class MessageTap(val id: Long, val x: Int, val y: Int, val time: Long) {
    fun matches(previous: MessageTap, timeout: Long, slop: Int): Boolean {
        val dx = x - previous.x
        val dy = y - previous.y
        return id == previous.id && time - previous.time in 1..timeout && dx * dx + dy * dy <= slop * slop
    }
}
