package com.barkfluff.client.chatlist

import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.barkfluff.client.R
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.security.AppLockGate

private const val CHAT_ACTIONS_RESULT_KEY = "chat_actions_result"
private const val RESULT_CHAT_ID = "chat_id"
private const val RESULT_ACTION = "action"
private const val SHEET_TAG = "chat_actions_sheet"

/**
 * Меню действий над чатом по долгому нажатию. Список пунктов приходит от [chatActionsFor],
 * выбор возвращается через fragment result в [ChatListActions].
 */
class ChatActionsBottomSheet : BottomSheetDialogFragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        val chatId = requireArguments().getString(ARG_CHAT_ID).orEmpty()
        val actions = requireArguments().getStringArray(ARG_ACTIONS).orEmpty()
            .map { ChatListAction.valueOf(it) }
        val padding = (8 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding * 2)
        }
        actions.forEach { action ->
            column.addView(
                MaterialButton(context, null, android.R.attr.borderlessButtonStyle).apply {
                    text = getString(action.labelRes())
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    if (action == ChatListAction.DELETE_CHAT || action == ChatListAction.LEAVE_GROUP) {
                        setTextColor(com.google.android.material.color.MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
                    }
                    setOnClickListener {
                        parentFragmentManager.setFragmentResult(
                            CHAT_ACTIONS_RESULT_KEY,
                            Bundle().apply {
                                putString(RESULT_CHAT_ID, chatId)
                                putString(RESULT_ACTION, action.name)
                            },
                        )
                        dismiss()
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        return column
    }

    companion object {
        private const val ARG_CHAT_ID = "chat_id"
        private const val ARG_ACTIONS = "actions"

        internal fun newInstance(chatId: String, actions: List<ChatListAction>): ChatActionsBottomSheet =
            ChatActionsBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_CHAT_ID, chatId)
                    putStringArray(ARG_ACTIONS, actions.map { it.name }.toTypedArray())
                }
            }
    }
}

private fun ChatListAction.labelRes(): Int = when (this) {
    ChatListAction.PIN -> R.string.chat_action_pin
    ChatListAction.UNPIN -> R.string.chat_action_unpin
    ChatListAction.MARK_READ -> R.string.chat_action_mark_read
    ChatListAction.MARK_UNREAD -> R.string.chat_action_mark_unread
    ChatListAction.MUTE -> R.string.chat_action_mute
    ChatListAction.UNMUTE -> R.string.chat_action_unmute
    ChatListAction.ARCHIVE -> R.string.chat_action_archive
    ChatListAction.UNARCHIVE -> R.string.chat_action_unarchive
    ChatListAction.DELETE_CHAT -> R.string.chat_action_delete
    ChatListAction.LEAVE_GROUP -> R.string.chat_action_leave
}

/** Действия над чатом в списке, которые вызывают меню, свайпы и диалоги: главный список или архив. */
interface ChatListActionTarget {
    /** false, когда нода не поддерживает состояние чата: пункты меню скрываются. */
    val chatListStateSupported: Boolean
    fun chatById(chatId: String): ChatSummary?
    fun displayTitle(chatId: String): String
    fun setArchived(chatId: String, archived: Boolean)
    fun setPinned(chatId: String, pinned: Boolean)
    fun setMarkedUnread(chatId: String, markedUnread: Boolean)
    fun markChatRead(chatId: String)
    fun setMuted(chatId: String, muted: Boolean)
    fun deleteChat(chatId: String, deleteForEveryone: Boolean)
    fun leaveChat(chatId: String)
}

/**
 * Общие действия списка чатов для главного экрана и архива: меню, предпросмотр, свайпы и диалоги
 * удаления и выхода. Результаты действий идут в [ChatListActionTarget], открытие чата — в [onOpenChat].
 */
internal class ChatListActions(
    private val context: Context,
    private val fragmentManager: FragmentManager,
    lifecycleOwner: LifecycleOwner,
    private val target: ChatListActionTarget,
    private val onOpenChat: (ChatSummary) -> Unit,
) {
    init {
        fragmentManager.setFragmentResultListener(CHAT_ACTIONS_RESULT_KEY, lifecycleOwner) { _, bundle ->
            val chatId = bundle.getString(RESULT_CHAT_ID) ?: return@setFragmentResultListener
            val action = bundle.getString(RESULT_ACTION)?.let { ChatListAction.valueOf(it) }
                ?: return@setFragmentResultListener
            val chat = target.chatById(chatId) ?: return@setFragmentResultListener
            perform(chat, action)
        }
        fragmentManager.setFragmentResultListener(CHAT_PREVIEW_RESULT_KEY, lifecycleOwner) { _, bundle ->
            bundle.getString(ChatPreviewDialogFragment.ARG_CHAT_ID)?.let(target::chatById)?.let(onOpenChat)
        }
    }

    fun showMenu(chat: ChatSummary) {
        val actions = chatActionsFor(chat, target.chatListStateSupported)
        ChatActionsBottomSheet.newInstance(chat.id, actions).show(fragmentManager, SHEET_TAG)
    }

    fun showPreview(chat: ChatSummary) {
        if (AppLockGate.isContentLocked(context) || fragmentManager.isStateSaved) return
        if (fragmentManager.findFragmentByTag(ChatPreviewDialogFragment.TAG) != null) return
        ChatPreviewDialogFragment.newInstance(chat.id, target).show(fragmentManager, ChatPreviewDialogFragment.TAG)
    }

    fun onSwipe(chat: ChatSummary, action: ChatSwipeAction) {
        when (action) {
            ChatSwipeAction.ARCHIVE -> target.setArchived(chat.id, true)
            ChatSwipeAction.UNARCHIVE -> target.setArchived(chat.id, false)
            ChatSwipeAction.DELETE -> confirmDelete(chat)
        }
    }

    private fun perform(chat: ChatSummary, action: ChatListAction) {
        when (action) {
            ChatListAction.PIN -> target.setPinned(chat.id, true)
            ChatListAction.UNPIN -> target.setPinned(chat.id, false)
            ChatListAction.MARK_READ -> target.markChatRead(chat.id)
            ChatListAction.MARK_UNREAD -> target.setMarkedUnread(chat.id, true)
            ChatListAction.MUTE -> target.setMuted(chat.id, true)
            ChatListAction.UNMUTE -> target.setMuted(chat.id, false)
            ChatListAction.ARCHIVE -> target.setArchived(chat.id, true)
            ChatListAction.UNARCHIVE -> target.setArchived(chat.id, false)
            ChatListAction.DELETE_CHAT -> confirmDelete(chat)
            ChatListAction.LEAVE_GROUP -> confirmLeave(chat)
        }
    }

    private fun confirmDelete(chat: ChatSummary) {
        if (chat.isGroupChat) {
            confirmLeave(chat)
            return
        }
        val padding = (20 * context.resources.displayMetrics.density).toInt()
        val checkBox = MaterialCheckBox(context).apply {
            text = context.getString(R.string.chat_delete_for_both, target.displayTitle(chat.id))
            isChecked = false
            // У федеративного чата удаление у собеседника недоступно.
            visibility = if (chat.isFederated) View.GONE else View.VISIBLE
        }
        val content = FrameLayout(context).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(checkBox)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.chat_delete_title)
            .setMessage(R.string.chat_delete_message)
            .setView(content)
            .setPositiveButton(R.string.chat_delete_action) { _, _ ->
                target.deleteChat(chat.id, deleteForEveryone = checkBox.isVisible && checkBox.isChecked)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmLeave(chat: ChatSummary) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.chat_leave_title)
            .setMessage(R.string.chat_leave_message)
            .setPositiveButton(R.string.chat_leave_action) { _, _ -> target.leaveChat(chat.id) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
