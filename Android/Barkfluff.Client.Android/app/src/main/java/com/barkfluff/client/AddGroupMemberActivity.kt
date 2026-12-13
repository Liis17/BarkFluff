package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.DeferredCreateTeardown

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.barkfluff.client.adapter.UserAdapter
import com.barkfluff.client.databinding.ActivitySearchBinding
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dagger.hilt.android.AndroidEntryPoint

/**
 * Экран поиска и добавления пользователя в групповой чат.
 * Переиспользует разметку и адаптер экрана поиска.
 */
@AndroidEntryPoint
class AddGroupMemberActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySearchBinding
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private val addMemberViewModel: AddGroupMemberViewModel by viewModels()
    private lateinit var userAdapter: UserAdapter

    private var chatId: String = ""
    private var searchJob: Job? = null

    companion object {
        private const val TAG = "AddGroupMemberActivity"
        private const val SEARCH_DELAY_MS = 300L
        private const val MIN_SEARCH_LENGTH = 3
        private const val EXTRA_CHAT_ID = "chat_id"

        fun createIntent(context: Context, chatId: String): Intent {
            return Intent(context, AddGroupMemberActivity::class.java).apply {
                putExtra(EXTRA_CHAT_ID, chatId)
            }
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

        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyImeInsetsToBottomPadding()

        chatId = intent.getStringExtra(EXTRA_CHAT_ID) ?: run { finish(); return }

        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        setupSearchField()
        setupResultsList()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                addMemberViewModel.state.collect { state ->
                    val adding = state is AddGroupMemberState.Adding
                    showLoading(adding)
                    when (state) {
                        is AddGroupMemberState.Added -> if (!isFinishing) {
                            if (addMemberViewModel.claimSuccessNotice()) {
                                Toast.makeText(this@AddGroupMemberActivity, R.string.group_member_added, Toast.LENGTH_SHORT).show()
                            }
                            setResult(RESULT_OK)
                            finish()
                        }
                        is AddGroupMemberState.PrivacyRestricted -> if (addMemberViewModel.claimPrivacyNotice()) {
                            Toast.makeText(this@AddGroupMemberActivity, R.string.group_privacy_restricted, Toast.LENGTH_LONG).show()
                        }
                        is AddGroupMemberState.Uncertain -> {
                            if (addMemberViewModel.claimUncertainNotice()) {
                                Toast.makeText(this@AddGroupMemberActivity, R.string.group_member_result_uncertain, Toast.LENGTH_LONG).show()
                            }
                            if (!isFinishing) {
                                setResult(RESULT_OK)
                                finish()
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun setupSearchField() {
        binding.searchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchJob?.cancel()
                searchJob = lifecycleScope.launch {
                    delay(SEARCH_DELAY_MS)
                    val query = s?.toString()?.trim().orEmpty()
                    if (query.length >= MIN_SEARCH_LENGTH) {
                        searchUsers(query)
                    } else {
                        showHintState()
                    }
                }
            }
        })

        binding.searchEditText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val query = binding.searchEditText.text.toString().trim()
                if (query.length >= MIN_SEARCH_LENGTH) searchUsers(query)
                true
            } else false
        }
    }

    private fun setupResultsList() {
        userAdapter = UserAdapter(
            onUserClick = { userData -> addMember(userData) },
            getFileUrlCallback = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() }
        )
        binding.searchResultsRecyclerView.apply {
            layoutManager = LinearLayoutManager(this@AddGroupMemberActivity)
            adapter = userAdapter
            setHasFixedSize(false)
        }
    }

    private fun searchUsers(query: String) {
        lifecycleScope.launch {
            showLoading(true)
            val result = userDirectoryGateway.search(query)
            if (result.isSuccess) {
                val users = result.getOrNull() ?: emptyList()
                val displayItems = users.map { user ->
                    val avatarFileId = user.profilePicturePreviewFileId.ifBlank { user.profilePictureFileId }
                    UserAdapter.UserDisplayItem(
                        userData = user,
                        displayAvatarFileId = avatarFileId.ifBlank { null },
                        displayFullName = "${user.firstName} ${user.lastName}".trim().ifBlank { user.username },
                        displayUsername = if (user.username.isNotBlank()) "@${user.username}" else ""
                    )
                }
                userAdapter.submitList(displayItems)
                showEmptyState(displayItems.isEmpty())
            } else {
                showEmptyState(true)
            }
            showLoading(false)
        }
    }

    private fun addMember(userData: UserProfile) {
        addMemberViewModel.addMember(chatId, userData.userId)
    }

    private fun showLoading(show: Boolean) {
        binding.loadingIndicator.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun showEmptyState(show: Boolean) {
        binding.emptyState.visibility = if (show) View.VISIBLE else View.GONE
        binding.searchResultsRecyclerView.visibility = if (show) View.GONE else View.VISIBLE
        binding.hintState.visibility = View.GONE
    }

    private fun showHintState() {
        binding.hintState.visibility = View.VISIBLE
        binding.emptyState.visibility = View.GONE
        binding.searchResultsRecyclerView.visibility = View.GONE
        binding.loadingIndicator.visibility = View.GONE
    }

    override fun onDestroy() {
        DeferredCreateTeardown.run(
            isDeferredCreate = { AppLockGate.isDeferredCreate(this) },
            superOnDestroy = { super.onDestroy() },
            cleanup = { searchJob?.cancel() },
        )
    }
}
