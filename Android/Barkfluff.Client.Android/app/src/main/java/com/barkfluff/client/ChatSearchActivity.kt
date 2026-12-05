package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import barkfluff.shared.Shared
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.domain.model.MessageSearchHit
import com.barkfluff.client.domain.model.SearchAttachmentPresence
import com.barkfluff.client.search.BarkFluffSearchTheme
import com.barkfluff.client.search.ChatSearchScreen
import com.barkfluff.client.search.ChatSearchViewModel
import com.barkfluff.client.search.MessageSearchViewModel
import com.barkfluff.client.search.SearchUser
import com.barkfluff.client.search.SearchViewModel
import com.barkfluff.client.search.createSearchUserChatIntent
import com.barkfluff.client.search.SearchTab
import com.barkfluff.client.search.linkAttachmentTypeChecks
import com.barkfluff.client.search.searchAttachmentTypes
import com.barkfluff.client.search.SearchChat
import com.google.android.material.color.DynamicColors
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.datepicker.MaterialDatePicker
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ChatSearchActivity : AppCompatActivity() {
    companion object {
        private const val STATE_ATTACHMENT_FILTER_OPEN = "chat_search_attachment_filter_open"
        private const val STATE_ATTACHMENT_FILTER_PRESENCE = "chat_search_attachment_filter_presence"
        private const val STATE_ATTACHMENT_FILTER_TYPES = "chat_search_attachment_filter_types"
        private const val STATE_AUTHOR_FILTER_OPEN = "chat_search_author_filter_open"
    }

    private val viewModel: ChatSearchViewModel by viewModels()
    private val userSearchViewModel: SearchViewModel by viewModels()
    private val messages: MessageSearchViewModel by viewModels()
    @Inject lateinit var fileMediaGateway: FileMediaGateway
    @Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    private var isUserActionInProgress by mutableStateOf(false)
    private var hasResumed = false
    private var attachmentFilterDialog: androidx.appcompat.app.AlertDialog? = null
    private var attachmentFilterChoices: List<MaterialRadioButton> = emptyList()
    private var attachmentFilterGroup: RadioGroup? = null
    private var attachmentFilterChecks: List<MaterialCheckBox> = emptyList()
    private var authorFilterDialog: androidx.appcompat.app.AlertDialog? = null
    private val authorPicker = AppLockGate.registerActivityResult(this, ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) result.data?.let { data ->
            val id = data.getLongExtra(SearchActivity.EXTRA_AUTHOR_ID, 0)
            if (id > 0) messages.setAuthor(MessageSearchAuthor(userId = id, name = data.getStringExtra(SearchActivity.EXTRA_AUTHOR_NAME).orEmpty()))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (messages.uiState.value.query.isEmpty()) messages.onQueryChanged(viewModel.uiState.value.query)
        if (messages.uiState.value.tab == SearchTab.Chats) {
            updateUserSearchQuery(viewModel.uiState.value.query, forceRefresh = true)
        }
        setContent {
            val state by viewModel.uiState.collectAsState()
            val userSearch by userSearchViewModel.uiState.collectAsState()
            val messageState by messages.uiState.collectAsState()
            BarkFluffSearchTheme {
                ChatSearchScreen(
                    state = state,
                    userSearch = userSearch,
                    isUserActionInProgress = isUserActionInProgress,
                    messages = messageState,
                    onQueryChanged = { query ->
                        messages.onQueryChanged(query)
                        val currentQuery = messages.uiState.value.query
                        viewModel.onQueryChanged(currentQuery)
                        if (messages.uiState.value.tab == SearchTab.Chats) {
                            updateUserSearchQuery(currentQuery)
                        }
                    },
                    onTabChanged = { tab ->
                        messages.onTabChanged(tab)
                        updateUserSearchQuery(
                            if (tab == SearchTab.Chats) messages.uiState.value.query else "",
                        )
                    },
                    onSubmit = messages::submitQuery,
                    onMessageRetry = messages::retry,
                    onLoadMore = messages::loadMore,
                    onAuthorFilter = ::showAuthorFilter,
                    onDateFilter = ::showDateFilter,
                    onAttachmentFilter = ::showAttachmentFilter,
                    onClearFilters = messages::clearFilters,
                    onRetry = viewModel::retry,
                    onBack = { onBackPressedDispatcher.onBackPressed() },
                    onUserClick = ::openUserChat,
                    onRecentUserLongClick = { userSearchViewModel.removeRecentProfile(it.userData.userId) },
                    onChatClick = ::openChat,
                    onMessageClick = ::openMessage,
                    getAvatarUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
                )
            }
        }
        savedInstanceState?.takeIf { it.getBoolean(STATE_ATTACHMENT_FILTER_OPEN) }?.let { state ->
            window.decorView.post {
                if (!isFinishing) showAttachmentFilter(state)
            }
        } ?: savedInstanceState?.takeIf { it.getBoolean(STATE_AUTHOR_FILTER_OPEN) }?.let {
            window.decorView.post {
                if (!isFinishing) showAuthorFilter()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        val dialogOpen = attachmentFilterDialog != null
        outState.putBoolean(STATE_ATTACHMENT_FILTER_OPEN, dialogOpen)
        outState.putBoolean(STATE_AUTHOR_FILTER_OPEN, authorFilterDialog != null)
        if (dialogOpen) {
            val selectedIndex = attachmentFilterChoices.indexOfFirst {
                it.id == attachmentFilterGroup?.checkedRadioButtonId
            }
            outState.putInt(STATE_ATTACHMENT_FILTER_PRESENCE, selectedIndex.coerceAtLeast(0))
            outState.putIntArray(
                STATE_ATTACHMENT_FILTER_TYPES,
                searchAttachmentTypes.mapIndexedNotNull { index, (type, _) ->
                    type.number.takeIf { attachmentFilterChecks.getOrNull(index)?.isChecked == true }
                }.toIntArray(),
            )
        }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        if (hasResumed) {
            viewModel.retry()
            if (messages.uiState.value.tab == SearchTab.Messages) messages.retry()
        }
        hasResumed = true
    }

    private fun updateUserSearchQuery(query: String, forceRefresh: Boolean = false) {
        if (userSearchViewModel.uiState.value.query != query) {
            userSearchViewModel.onQueryChanged(query)
        } else if (forceRefresh) {
            userSearchViewModel.submitQuery()
        }
    }

    private fun showAuthorFilter() {
        val me = MessageSearchAuthor(userId = GlobalParam(this).userId, name = getString(R.string.search_author_me))
        val selected = messages.uiState.value.filters.author
        val authors = (listOf(me) + listOfNotNull(selected) + messages.uiState.value.hits.map { it.author }).distinctBy { it.key }
        val labels = listOf(getString(R.string.search_author_any)) + authors.map { it.name.ifBlank { getString(R.string.search_unknown_author) } } + getString(R.string.search_author_choose)
        val checked = if (selected == null) 0 else authors.indexOfFirst { it.key == selected.key } + 1
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.search_filter_author)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, index ->
                dialog.dismiss()
                when (index) {
                    0 -> messages.setAuthor(null)
                    labels.lastIndex -> authorPicker.launch(Intent(this, SearchActivity::class.java).putExtra(SearchActivity.EXTRA_MODE, SearchActivity.MODE_PICK_AUTHOR))
                    else -> messages.setAuthor(authors[index - 1])
                }
            }.setNegativeButton(R.string.btn_cancel, null).show()
        authorFilterDialog = dialog
        dialog.setOnDismissListener { if (authorFilterDialog === dialog) authorFilterDialog = null }
    }

    private fun showDateFilter() {
        val filters = messages.uiState.value.filters
        val picker = MaterialDatePicker.Builder.dateRangePicker().setTitleText(R.string.search_filter_date)
            .setSelection(androidx.core.util.Pair(filters.fromEpochDay?.times(86_400_000L), filters.throughEpochDay?.times(86_400_000L)))
            .setNegativeButtonText(R.string.search_reset_filters).build()
        picker.addOnPositiveButtonClickListener { range -> messages.setDates(range.first?.div(86_400_000L), range.second?.div(86_400_000L)) }
        picker.addOnNegativeButtonClickListener { messages.setDates(null, null) }
        picker.show(supportFragmentManager, "message_search_dates")
    }

    private fun showAttachmentFilter(restore: Bundle? = null) {
        val filters = messages.uiState.value.filters
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (24 * resources.displayMetrics.density).toInt()
            setPadding(inset, 0, inset, 0)
        }
        val group = RadioGroup(this)
        val choices = SearchAttachmentPresence.entries.map { presence ->
            MaterialRadioButton(this).apply {
                id = View.generateViewId()
                text = getString(when (presence) {
                    SearchAttachmentPresence.Any -> R.string.search_attachments_any
                    SearchAttachmentPresence.With -> R.string.search_attachments_with
                    SearchAttachmentPresence.Without -> R.string.search_attachments_without
                })
                minimumHeight = (48 * resources.displayMetrics.density).toInt()
                group.addView(this)
            }
        }
        val selectedPresence = restore?.getInt(STATE_ATTACHMENT_FILTER_PRESENCE)
            ?.let(SearchAttachmentPresence.entries::getOrNull)
            ?: filters.attachmentPresence
        group.check(choices[selectedPresence.ordinal].id)
        val restoredTypes = restore?.getIntArray(STATE_ATTACHMENT_FILTER_TYPES)
            ?.asSequence()
            ?.mapNotNull { Shared.MessageAttachmentType.forNumber(it) }
            ?.toSet()
        val selectedTypes = restoredTypes ?: filters.attachmentTypes
        content.addView(group)
        val checks = searchAttachmentTypes.map { (type, label) ->
            MaterialCheckBox(this).apply {
                text = getString(label)
                isChecked = type in selectedTypes
                isEnabled = selectedPresence != SearchAttachmentPresence.Without
                minimumHeight = (48 * resources.displayMetrics.density).toInt()
                content.addView(this)
            }
        }
        linkAttachmentTypeChecks(group, choices[SearchAttachmentPresence.With.ordinal].id, choices[SearchAttachmentPresence.Without.ordinal].id, checks)
        val scroll = android.widget.ScrollView(this).apply { addView(content) }
        attachmentFilterChoices = choices
        attachmentFilterGroup = group
        attachmentFilterChecks = checks
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.search_filter_attachments).setView(scroll)
            .setNegativeButton(R.string.btn_cancel, null).setPositiveButton(R.string.search_filter_apply) { _, _ ->
                val presence = SearchAttachmentPresence.entries[choices.indexOfFirst { it.id == group.checkedRadioButtonId }]
                messages.setAttachments(presence, searchAttachmentTypes.filterIndexed { index, _ -> checks[index].isChecked }.map { it.first }.toSet())
            }.show()
        attachmentFilterDialog = dialog
        dialog.setOnDismissListener {
            if (attachmentFilterDialog === dialog) {
                attachmentFilterDialog = null
                attachmentFilterChoices = emptyList()
                attachmentFilterGroup = null
                attachmentFilterChecks = emptyList()
            }
        }
    }

    private fun openMessage(hit: MessageSearchHit) {
        if (!messages.isSearchHitCurrent(hit)) {
            messages.retry()
            Toast.makeText(this, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val title = hit.chatTitle.ifBlank { getString(R.string.chat_title_default) }
        val intent = if (hit.isPrivateChat) {
            val access = messages.privateNavigationAccess(hit) ?: run {
                messages.retry()
                Toast.makeText(this, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                return
            }
            ChatActivity.privateChatIntent(
                context = this,
                chatId = hit.chatId,
                title = title,
                inviteState = hit.privateInviteStateNumber,
                inviterUserId = hit.privateInviterUserId,
                otherUserId = hit.otherUserId,
                targetMessageId = hit.messageId,
                privateSearchScopeId = access.scopeId,
                privateSearchKeyEpoch = access.keyEpoch,
            )
        } else {
            Intent(this, ChatActivity::class.java).apply {
                putExtra("chat_id", hit.chatId)
                putExtra("chat_title", title)
                putExtra("chat_avatar_file_id", hit.chatPictureFileId.ifBlank { null })
                putExtra("is_group_chat", hit.isGroupChat)
                putExtra("other_user_id", hit.otherUserId)
                putExtra(ChatActivity.EXTRA_TARGET_MESSAGE_ID, hit.messageId)
                if (messages.uiState.value.isLocalScope) {
                    putExtra(ChatActivity.EXTRA_TARGET_FROM_LOCAL_CACHE, true)
                }
            }
        }
        startActivity(intent)
    }

    private fun openUserChat(user: SearchUser) {
        if (isUserActionInProgress) return
        userSearchViewModel.recordRecentProfile(user.userData)
        lifecycleScope.launch {
            isUserActionInProgress = true
            try {
                val result = createSearchUserChatIntent(this@ChatSearchActivity, userDirectoryGateway, user.userData)
                val error = result.exceptionOrNull()
                if (error != null) {
                    if (exitToLoginIfAccountRestricted(error)) return@launch
                    Toast.makeText(
                        this@ChatSearchActivity,
                        accountRestrictionRpcMessage(error)
                            ?: getString(R.string.chat_open_failed_detail, error.message.orEmpty()),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@launch
                }
                startActivity(result.getOrThrow())
            } finally {
                isUserActionInProgress = false
            }
        }
    }

    private fun openChat(result: SearchChat) {
        val chat = result.chat
        val title = result.title.ifBlank { getString(R.string.chat_title_default) }
        val chatIntent = when (chat.chatType) {
            Shared.ChatType.CHAT_TYPE_PRIVATE -> ChatActivity.privateChatIntent(
                this, chat.id, title, chat.privateInviteState.number, chat.privateInviterUserId,
                otherUserId = result.otherUserId,
                accountStatus = result.accountStatus,
            )
            Shared.ChatType.CHAT_TYPE_SECRET -> ChatActivity.secretChatIntent(this, chat.id).apply {
                putExtra("other_user_id", result.otherUserId)
                putExtra("account_status", result.accountStatus.ordinal)
            }
            else -> Intent(this, ChatActivity::class.java).apply {
                putExtra("chat_id", chat.id)
                putExtra("chat_title", title)
                putExtra("chat_avatar_file_id", result.avatarFileId)
                putExtra("is_group_chat", chat.isGroupChat)
                putExtra("other_user_id", result.otherUserId)
                putExtra("account_status", result.accountStatus.ordinal)
            }
        }
        startActivity(chatIntent)
    }
}
