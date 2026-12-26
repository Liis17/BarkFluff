package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.databinding.ActivityOutgoingMessagesBinding
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.perf.PerfTrace
import com.barkfluff.client.send.OutgoingMessageListItem
import com.barkfluff.client.send.OutgoingMessageQueue
import com.barkfluff.client.send.OutgoingMessagesAdapter
import com.barkfluff.client.utils.isSelfChat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class OutgoingMessagesActivity : AppCompatActivity() {
    @Inject lateinit var outgoingMessageQueue: OutgoingMessageQueue
    @Inject lateinit var chatCacheRepository: ChatCacheRepository

    private lateinit var binding: ActivityOutgoingMessagesBinding
    private lateinit var outgoingAdapter: OutgoingMessagesAdapter
    private var expectedScope: CacheScope? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityOutgoingMessagesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val scope = CacheScope.from(GlobalParam(applicationContext))
        if (scope == null) {
            finish()
            return
        }
        expectedScope = scope

        binding.toolbar.setNavigationOnClickListener { finish() }
        outgoingAdapter = OutgoingMessagesAdapter(
            onOpenChat = ::openChat,
            onRetry = ::retry,
            onRemove = ::confirmRemove,
        )
        binding.outgoingRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.outgoingRecyclerView.adapter = outgoingAdapter

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                outgoingMessageQueue.observeAll(scope.id).collect { items ->
                    if (!ensureCurrentScope(scope)) return@collect
                    outgoingAdapter.submitList(items)
                    val isEmpty = items.isEmpty()
                    binding.emptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
                    binding.outgoingRecyclerView.visibility = if (isEmpty) View.GONE else View.VISIBLE
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                chatCacheRepository.observeCurrentScope().collect { currentScope ->
                    if (currentScope != scope) ensureCurrentScope(scope)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        expectedScope?.let(::ensureCurrentScope)
    }

    private fun openChat(item: OutgoingMessageListItem) {
        val scope = expectedScope ?: return
        if (!ensureCurrentScope(scope)) return
        lifecycleScope.launch {
            val chat = chatCacheRepository.readCachedChatSummary(scope, item.chatId)
            if (!ensureCurrentScope(scope)) return@launch

            val globalParam = GlobalParam(applicationContext)
            val otherUserId = chat?.takeIf { !it.isGroupChat }?.let {
                it.memberIds.firstOrNull { memberId -> memberId != globalParam.userId }
                    ?: globalParam.userId.takeIf { userId -> isSelfChat(it.memberIds, userId) }
            } ?: 0L
            val title = chat?.title?.takeIf(String::isNotBlank)
                ?: item.chatTitle.takeIf(String::isNotBlank)
                ?: getString(R.string.chat_title_default)

            startActivity(Intent(this@OutgoingMessagesActivity, ChatActivity::class.java).apply {
                putExtra("chat_id", item.chatId)
                putExtra(NotificationHelper.EXTRA_SCOPE_ID, scope.id)
                putExtra("first_unread_message_id", chat?.firstUnreadMessageId ?: 0L)
                putExtra("chat_title", title)
                putExtra("chat_avatar_file_id", chat?.pictureFileId?.takeIf(String::isNotBlank))
                putExtra("is_group_chat", chat?.isGroupChat ?: false)
                putExtra("other_user_id", otherUserId)
                putExtra("account_status", AccountStatus.ACTIVE.ordinal)
                putExtra(PerfTrace.EXTRA_CHAT_OPEN, true)
            })
        }
    }

    private fun retry(item: OutgoingMessageListItem) {
        val scope = expectedScope ?: return
        if (!ensureCurrentScope(scope)) return
        lifecycleScope.launch {
            if (ensureCurrentScope(scope)) {
                outgoingMessageQueue.retry(item.operationId, expectedScopeId = scope.id)
            }
        }
    }

    private fun confirmRemove(item: OutgoingMessageListItem) {
        val scope = expectedScope ?: return
        if (!ensureCurrentScope(scope)) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.outgoing_queue_remove_title)
            .setMessage(R.string.outgoing_queue_remove_message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.outgoing_queue_remove) { _, _ ->
                lifecycleScope.launch {
                    if (ensureCurrentScope(scope)) {
                        outgoingMessageQueue.cancel(
                            item.operationId,
                            expectedScopeId = scope.id,
                            expectedState = item.state,
                        )
                    }
                }
            }
            .show()
    }

    private fun ensureCurrentScope(scope: CacheScope): Boolean {
        if (CacheScope.from(GlobalParam(applicationContext)) == scope) return true
        if (::outgoingAdapter.isInitialized) outgoingAdapter.submitList(emptyList())
        finish()
        return false
    }
}
