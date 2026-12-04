package com.barkfluff.client

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.FederatedUserProfile
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.auth.TransientSecretViewModel
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.drafts.FederatedFirstMessageDraftRepository
import com.barkfluff.client.search.BarkFluffSearchTheme
import com.barkfluff.client.search.SearchScreen
import com.barkfluff.client.search.SearchUser
import com.barkfluff.client.search.SearchViewModel
import com.barkfluff.client.utils.showImeAware
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import com.barkfluff.client.search.createSearchUserChatIntent
import com.barkfluff.client.search.searchUserDisplayName
import com.barkfluff.client.security.AppLockGate
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

/**
 * Самостоятельный экран поиска пользователей.
 *
 * UI живёт в Compose, а backend-контракт, интенты и private-mode остаются прежними.
 * activity_search.xml намеренно не используется: его переиспользует AddGroupMemberActivity.
 */
@AndroidEntryPoint
class SearchActivity : AppCompatActivity() {

    private val searchViewModel: SearchViewModel by viewModels()
    private val privateChatCreation: PrivateChatCreationViewModel by viewModels()
    private val transientSecrets: TransientSecretViewModel by viewModels()

    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    @javax.inject.Inject lateinit var federatedFirstMessageDraftRepository: FederatedFirstMessageDraftRepository
    private var isPrivateMode = false
    private var isActionInProgress by mutableStateOf(false)
    private var privateChatDialogRestoreInProgress = false
    private var privateChatUncertainDialogShown = false

    companion object {
        private const val TAG = "SearchActivity"
        const val EXTRA_MODE = "search_mode"
        const val MODE_PRIVATE = "private"
        const val MODE_PICK_AUTHOR = "pick_author"
        const val EXTRA_AUTHOR_ID = "author_user_id"
        const val EXTRA_AUTHOR_NAME = "author_name"
        private const val STATE_PRIVATE_CHAT_DIALOG_USER_ID = "private_chat_dialog_user_id"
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

        isPrivateMode = intent.getStringExtra(EXTRA_MODE) == MODE_PRIVATE
        searchViewModel.setFederatedSearchEnabled(
            intent.getStringExtra(EXTRA_MODE) != MODE_PRIVATE &&
                intent.getStringExtra(EXTRA_MODE) != MODE_PICK_AUTHOR
        )

        setContent {
            val uiState by searchViewModel.uiState.collectAsState()

            BarkFluffSearchTheme {
                SearchScreen(
                    isPrivateMode = isPrivateMode,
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

        observePrivateChatCreation()
        val restoredDialogUserId = savedInstanceState?.getLong(STATE_PRIVATE_CHAT_DIALOG_USER_ID, 0L) ?: 0L
        if (restoredDialogUserId > 0L) {
            transientSecrets.privateChatDialogUserId = restoredDialogUserId
            restorePrivateChatPasswordDialog(restoredDialogUserId)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        transientSecrets.privateChatDialogUserId?.let { outState.putLong(STATE_PRIVATE_CHAT_DIALOG_USER_ID, it) }
        super.onSaveInstanceState(outState)
    }

    private fun observePrivateChatCreation() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                privateChatCreation.state.collect { state ->
                    when (state) {
                        PrivateChatCreationState.Idle -> Unit
                        PrivateChatCreationState.Creating -> isActionInProgress = true
                        is PrivateChatCreationState.Uncertain -> {
                            isActionInProgress = true
                            if (state.error != null && exitToLoginIfAccountRestricted(state.error)) {
                                finish()
                                return@collect
                            }
                            if (!privateChatUncertainDialogShown) {
                                privateChatUncertainDialogShown = true
                                MaterialAlertDialogBuilder(this@SearchActivity)
                                    .setTitle(R.string.private_chat_create_uncertain_title)
                                    .setMessage(R.string.private_chat_create_uncertain)
                                    .setPositiveButton(R.string.btn_close) { _, _ -> finish() }
                                    .setCancelable(false)
                                    .show()
                            }
                        }
                        is PrivateChatCreationState.Created -> {
                            isActionInProgress = true
                            if (privateChatCreation.claimCreatedResult()) {
                                val accountStatus = runCatching { AccountStatus.valueOf(state.accountStatusName) }
                                    .getOrDefault(AccountStatus.ACTIVE)
                                startActivity(
                                    ChatActivity.privateChatIntent(
                                        context = this@SearchActivity,
                                        chatId = state.chatId,
                                        title = state.displayName,
                                        otherUserId = state.peerUserId,
                                        accountStatus = accountStatus,
                                    ),
                                )
                                finish()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun restorePrivateChatPasswordDialog(userId: Long) {
        if (privateChatDialogRestoreInProgress) return
        privateChatDialogRestoreInProgress = true
        lifecycleScope.launch {
            val user = userProfileGateway.user(userId).getOrNull()
            privateChatDialogRestoreInProgress = false
            if (user != null && !isFinishing) {
                showPrivateChatPassword(user)
            } else {
                transientSecrets.clear()
                Toast.makeText(this@SearchActivity, R.string.deep_link_chat_open_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onPrivateChatDialogCancelled() {
        if (!isChangingConfigurations) transientSecrets.clear()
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
        if (isPrivateMode) {
            if (privateChatCreation.state.value != PrivateChatCreationState.Idle) return
            showPrivateChatPassword(user.userData)
        } else {
            openChatWithUser(user.userData)
        }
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

    private fun showPrivateChatPassword(userData: UserProfile) {
        transientSecrets.privateChatDialogUserId = userData.userId
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (24 * resources.displayMetrics.density).toInt()
            setPadding(margin, 0, margin, 0)
        }
        val passwordLayout = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            hint = getString(R.string.private_chat_password_hint)
        }
        val password = TextInputEditText(passwordLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            setText(transientSecrets.primary)
        }
        password.doAfterTextChanged { transientSecrets.primary = it?.toString().orEmpty() }
        passwordLayout.addView(password)
        val remember = MaterialCheckBox(this).apply {
            text = getString(R.string.private_chat_remember_password)
            isChecked = transientSecrets.rememberPrivateChatKey
        }
        remember.setOnCheckedChangeListener { _, checked -> transientSecrets.rememberPrivateChatKey = checked }
        content.addView(passwordLayout)
        content.addView(remember)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.private_chat_password_title)
            .setMessage(R.string.private_chat_password_description)
            .setView(content)
            .setNegativeButton(R.string.btn_cancel) { _, _ -> transientSecrets.clear() }
            .setPositiveButton(R.string.encrypted_chat_create) { _, _ ->
                val passphrase = password.text?.toString().orEmpty()
                if (passphrase.length < 6) {
                    Toast.makeText(
                        this,
                        R.string.private_chat_password_too_short,
                        Toast.LENGTH_SHORT
                    ).show()
                    transientSecrets.clear()
                    return@setPositiveButton
                }
                val rememberKey = remember.isChecked
                transientSecrets.clear()
                isActionInProgress = true
                privateChatCreation.create(
                    user = userData,
                    displayName = searchUserDisplayName(this, userData),
                    passphrase = passphrase,
                    rememberKey = rememberKey,
                )
            }
            .showImeAware()
        dialog.setOnCancelListener { onPrivateChatDialogCancelled() }
    }

}
