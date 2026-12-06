package com.barkfluff.client

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.barkfluff.client.adapter.ChatAdapter
import com.barkfluff.client.chatlist.ChatListActions
import com.barkfluff.client.chatlist.ChatRowGestures
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityArchiveBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.model.ChatSummary
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Архив чатов. Список тот же, что на главном экране: данные берутся из [ChatsViewModel]
 * в режиме архива. Открытие чата возвращается в [ChatsFragment] результатом активности.
 */
@AndroidEntryPoint
class ArchiveActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_CHAT_ID = "open_chat_id"
    }

    private val viewModel: ChatsViewModel by viewModels()
    @Inject lateinit var fileMediaGateway: FileMediaGateway
    private lateinit var binding: ActivityArchiveBinding
    private lateinit var adapter: ChatAdapter
    private lateinit var chatListActions: ChatListActions
    private lateinit var globalParam: GlobalParam

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityArchiveBinding.inflate(layoutInflater)
        setContentView(binding.root)
        globalParam = GlobalParam(this)

        binding.toolbar.setNavigationOnClickListener { finish() }

        chatListActions = ChatListActions(this, supportFragmentManager, this, viewModel)
        adapter = ChatAdapter(
            { chat -> openChat(chat) },
            { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onChatLongClick = { chat -> chatListActions.showMenu(chat) },
        )
        adapter.currentUserId = globalParam.userId
        binding.archiveList.layoutManager = LinearLayoutManager(this)
        binding.archiveList.adapter = adapter
        ChatRowGestures(
            recyclerView = binding.archiveList,
            chatAt = ::chatAtPosition,
            isChatListStateSupported = { viewModel.chatListStateSupported },
            onSwipeAction = { chat, action -> chatListActions.onSwipe(chat, action) },
            onFolderFling = {},
        )

        viewModel.setArchiveMode(true)
        viewModel.initialize()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    adapter.submitList(state.displayItems)
                    adapter.updateMutedChats(globalParam.mutedChatIds)
                    binding.archiveEmpty.isVisible = state.contentAvailable && state.displayItems.isEmpty()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.events.collect { event ->
                    when (event) {
                        ChatsEvent.NavigateToLogin, is ChatsEvent.SessionRejected -> finish()
                        is ChatsEvent.ChatLoadError -> Snackbar.make(binding.root, event.message, Snackbar.LENGTH_LONG).show()
                        is ChatsEvent.ChatActionFailed -> Snackbar.make(binding.root, getString(event.messageRes), Snackbar.LENGTH_LONG).show()
                        ChatsEvent.RefreshUserAvatar -> Unit
                    }
                }
            }
        }
    }

    private fun chatAtPosition(position: Int): ChatSummary? {
        if (position !in 0 until adapter.itemCount) return null
        val item = adapter.displayItemAt(position)
        return if (item.isFooter) null else item.chatData
    }

    private fun openChat(chat: ChatSummary) {
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_OPEN_CHAT_ID, chat.id))
        finish()
    }
}
