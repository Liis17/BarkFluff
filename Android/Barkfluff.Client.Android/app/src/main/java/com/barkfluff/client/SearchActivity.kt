package com.barkfluff.client

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.FederatedUserProfile
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.drafts.FederatedFirstMessageDraftRepository
import com.barkfluff.client.search.BarkFluffSearchTheme
import com.barkfluff.client.search.SearchScreen
import com.barkfluff.client.search.SearchUser
import com.barkfluff.client.search.SearchViewModel
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import com.barkfluff.client.search.createSearchUserChatIntent
import com.barkfluff.client.search.searchUserDisplayName
import com.barkfluff.client.security.AppLockGate
import com.google.android.material.color.DynamicColors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Самостоятельный экран поиска пользователей.
 *
 * UI живёт в Compose, а backend-контракт и интенты остаются прежними.
 * activity_search.xml намеренно не используется: его переиспользует AddGroupMemberActivity.
 */
@AndroidEntryPoint
class SearchActivity : AppCompatActivity() {

    private val searchViewModel: SearchViewModel by viewModels()

    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    @javax.inject.Inject lateinit var federatedFirstMessageDraftRepository: FederatedFirstMessageDraftRepository
    private var isActionInProgress by mutableStateOf(false)

    companion object {
        private const val TAG = "SearchActivity"
        const val EXTRA_MODE = "search_mode"
        const val MODE_PICK_AUTHOR = "pick_author"
        const val EXTRA_AUTHOR_ID = "author_user_id"
        const val EXTRA_AUTHOR_NAME = "author_name"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))

        WindowCompat.setDecorFitsSystemWindows(window, false)

        searchViewModel.setFederatedSearchEnabled(intent.getStringExtra(EXTRA_MODE) != MODE_PICK_AUTHOR)

        setContent {
            val uiState by searchViewModel.uiState.collectAsState()

            BarkFluffSearchTheme {
                SearchScreen(
                    uiState = uiState,
                    isActionInProgress = isActionInProgress,
                    onQueryChanged = searchViewModel::onQueryChanged,
                    onSubmit = searchViewModel::submitQuery,
                    onRetry = searchViewModel::retry,
                    onClear = { searchViewModel.onQueryChanged("") },
                    onBack = { onBackPressedDispatcher.onBackPressed() },
                    onUserClick = ::onUserClick,
                    onRecentUserLongClick = { searchViewModel.removeRecentProfile(it.userData.userId) },
                    onFederatedUserClick = ::openChatWithFederatedUser,
                    getAvatarUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() }
                )
            }
        }
    }

    private fun onUserClick(user: SearchUser) {
        if (isActionInProgress) return
        if (intent.getStringExtra(EXTRA_MODE) == MODE_PICK_AUTHOR) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_AUTHOR_ID, user.userData.userId)
                .putExtra(EXTRA_AUTHOR_NAME, searchUserDisplayName(this, user.userData)))
            finish()
            return
        }
        searchViewModel.recordRecentProfile(user.userData)
        openChatWithUser(user.userData)
    }

    private fun openChatWithUser(userData: UserProfile) {
        Log.d(TAG, "openChatWithUser: userId=${userData.userId}, username=${userData.username}")

        lifecycleScope.launch {
            isActionInProgress = true
            try {
                val result = createSearchUserChatIntent(this@SearchActivity, userDirectoryGateway, userData)
                val error = result.exceptionOrNull()
                if (error == null) {
                    startActivity(result.getOrThrow())
                } else {
                    Log.e(TAG, "Ошибка получения chatId", error)
                    if (exitToLoginIfAccountRestricted(error)) return@launch
                    Toast.makeText(
                        this@SearchActivity,
                        accountRestrictionRpcMessage(error)
                            ?: getString(R.string.chat_open_failed_detail, error.message.orEmpty()),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } finally {
                isActionInProgress = false
            }
        }
    }

    private fun openChatWithFederatedUser(user: FederatedUserProfile) {
        if (isActionInProgress) return
        val scope = CacheScope.from(GlobalParam(this))
        if (scope == null) {
            Toast.makeText(this, R.string.deep_link_chat_open_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val session = federatedFirstMessageDraftRepository.captureSession(scope) ?: return

        lifecycleScope.launch {
            isActionInProgress = true
            try {
                val lookup = userDirectoryGateway.personChatId(user.uuid)
                if (!federatedFirstMessageDraftRepository.isCurrent(session)) return@launch
                val error = lookup.exceptionOrNull()
                if (error != null) {
                    Toast.makeText(
                        this@SearchActivity,
                        getString(R.string.chat_open_failed_detail, error.message.orEmpty()),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@launch
                }

                val chatIntent = ChatActivity.federatedChatIntentForOpen(
                    context = this@SearchActivity,
                    drafts = federatedFirstMessageDraftRepository,
                    chatId = lookup.getOrNull().orEmpty(),
                    title = user.displayName,
                    peerUuid = user.uuid,
                    serverName = user.serverName,
                    session = session,
                    avatarUrl = user.avatarUrl,
                ) ?: return@launch
                startActivity(chatIntent)
            } finally {
                isActionInProgress = false
            }
        }
    }
}
