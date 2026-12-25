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
import androidx.recyclerview.widget.RecyclerView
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
 * Архив чатов. Данные берутся из [ArchiveViewModel]: кеш, затем страницы ListChats по мере прокрутки.
 * Открытие чата возвращается в [ChatsFragment] результатом активности.
 */
@AndroidEntryPoint
class ArchiveActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_CHAT_ID = "open_chat_id"
        /** За сколько строк до конца списка догружаем следующую страницу. */
        private const val PREFETCH_DISTANCE = 5
    }

    private val viewModel: ArchiveViewModel by viewModels()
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

        chatListActions = ChatListActions(this, supportFragmentManager, this, viewModel, ::openChat)
        adapter = ChatAdapter(
            { chat -> openChat(chat) },
            { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onChatLongClick = { chat -> chatListActions.showMenu(chat) },
            onChatPreview = { chat -> chatListActions.showPreview(chat) },
        )
        adapter.currentUserId = globalParam.userId
        binding.archiveList.layoutManager = LinearLayoutManager(this)
        binding.archiveList.adapter = adapter
        binding.archiveList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lastVisible = (recyclerView.layoutManager as LinearLayoutManager).findLastVisibleItemPosition()
                if (lastVisible >= adapter.itemCount - PREFETCH_DISTANCE) viewModel.loadNextPage()
            }
        })
        ChatRowGestures(
            recyclerView = binding.archiveList,
            chatAt = ::chatAtPosition,
            isChatListStateSupported = { viewModel.chatListStateSupported },
            onSwipeAction = { chat, action -> chatListActions.onSwipe(chat, action) },
        )

        viewModel.initialize()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    adapter.submitList(state.displayItems)
                    binding.archiveEmpty.isVisible = state.contentAvailable && state.displayItems.isEmpty() &&
                        !state.hasMorePages
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.events.collect { event ->
                    if (event is ChatsEvent.ChatActionFailed) {
                        Snackbar.make(binding.root, getString(event.messageRes), Snackbar.LENGTH_LONG).show()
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
