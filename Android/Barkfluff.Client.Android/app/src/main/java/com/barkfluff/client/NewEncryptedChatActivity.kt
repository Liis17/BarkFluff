package com.barkfluff.client

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.search.SearchPhase
import com.barkfluff.client.search.SearchUiState
import com.barkfluff.client.search.SearchUser
import com.barkfluff.client.search.SearchViewModel
import com.barkfluff.client.search.SearchAvatar
import com.barkfluff.client.search.SearchUserResult
import com.barkfluff.client.search.BarkFluffSearchTheme
import com.barkfluff.client.search.searchBackgroundColor
import com.barkfluff.client.grpc.isPrivacyRestricted
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import com.google.android.material.color.DynamicColors
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway

/**
 * Общий экран создания приватного и секретного чата: сначала поиск собеседника, затем параметр чата.
 * Собеседника можно передать через [EXTRA_PEER_USER_ID] (например, из меню профиля или чата).
 * Конкретный тип задаёт подкласс: [NewPrivateChatActivity] или [NewSecretChatActivity].
 */
@AndroidEntryPoint
abstract class NewEncryptedChatActivity : AppCompatActivity() {

    protected abstract val chatType: EncryptedChatCreationType

    private val searchViewModel: SearchViewModel by viewModels()
    private val creationViewModel: EncryptedChatCreationViewModel by viewModels()

    @Inject lateinit var userProfileGateway: UserProfileGateway
    @Inject lateinit var fileMediaGateway: FileMediaGateway

    private var selectedUser by mutableStateOf<SearchUser?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)

        // Поиск только по локальной директории: федеративные пользователи в создании чата не поддерживаются.
        searchViewModel.setFederatedSearchEnabled(false)

        val preselectedUserId = intent.getLongExtra(EXTRA_PEER_USER_ID, 0L)
        if (savedInstanceState == null && preselectedUserId > 0L) {
            lifecycleScope.launch {
                userProfileGateway.user(preselectedUserId).getOrNull()?.let { profile ->
                    selectedUser = searchViewModel.toSearchUser(profile)
                }
            }
        }

        setContent {
            val searchState by searchViewModel.uiState.collectAsState()
            val creation by creationViewModel.state.collectAsState()
            BarkFluffSearchTheme {
                NewEncryptedChatScreen(
                    chatType = chatType,
                    searchState = searchState,
                    selectedUser = selectedUser,
                    creating = creation == EncryptedChatCreationState.Creating,
                    onQueryChanged = searchViewModel::onQueryChanged,
                    onSelectUser = { selectedUser = it },
                    onChangeUser = { selectedUser = null },
                    onCreate = { value, remember -> selectedUser?.let { create(it, value, remember) } },
                    onBack = { onBackPressedDispatcher.onBackPressed() },
                    getAvatarUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
                )
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                creationViewModel.state.collect(::onCreationState)
            }
        }
    }

    private fun create(user: SearchUser, value: String, rememberKey: Boolean) {
        when (chatType) {
            EncryptedChatCreationType.PRIVATE -> creationViewModel.createPrivate(user.userData.userId, value, rememberKey)
            EncryptedChatCreationType.SECRET -> creationViewModel.createSecret(user.userData.userId, value)
        }
    }

    private fun onCreationState(state: EncryptedChatCreationState) {
        when (state) {
            EncryptedChatCreationState.Idle, EncryptedChatCreationState.Creating -> Unit
            is EncryptedChatCreationState.Created -> {
                val created = creationViewModel.claimCreatedResult() ?: return
                when (created.type) {
                    EncryptedChatCreationType.PRIVATE -> {
                        android.widget.Toast.makeText(
                            this,
                            getString(if (created.created) R.string.private_chat_created else R.string.private_chat_existing_opened),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        startActivity(
                            ChatActivity.privateChatIntent(
                                this,
                                chatId = created.chatId,
                                title = created.title.ifBlank { getString(R.string.private_chat_title) },
                                otherUserId = selectedUser?.userData?.userId ?: 0L,
                            ),
                        )
                    }
                    EncryptedChatCreationType.SECRET ->
                        startActivity(ChatActivity.secretChatIntent(this, secretChatId = created.chatId))
                }
                finish()
            }
            is EncryptedChatCreationState.Uncertain -> {
                val uncertain = creationViewModel.claimUncertainNotice() ?: return
                val privacyRestricted = uncertain.error?.isPrivacyRestricted() == true
                val failureMessage = when {
                    privacyRestricted -> getString(
                        if (uncertain.type == EncryptedChatCreationType.PRIVATE) R.string.private_chat_privacy_restricted
                        else R.string.secret_chat_privacy_restricted
                    )
                    else -> uncertain.error?.let { accountRestrictionRpcMessage(it) }
                        ?: getString(R.string.encrypted_chat_create_uncertain)
                }
                lifecycleScope.launch {
                    if (uncertain.error?.let { exitToLoginIfAccountRestricted(it) } == true) return@launch
                    AlertDialog.Builder(this@NewEncryptedChatActivity)
                        .setTitle(
                            if (privacyRestricted) R.string.encrypted_chat_create_failed_title
                            else R.string.encrypted_chat_create_uncertain_title
                        )
                        .setMessage(failureMessage)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    companion object {
        const val EXTRA_PEER_USER_ID = "new_encrypted_chat_peer_user_id"
    }
}

/** Экран создания приватного чата: собеседник и общий пароль (passphrase). */
@AndroidEntryPoint
class NewPrivateChatActivity : NewEncryptedChatActivity() {
    override val chatType: EncryptedChatCreationType = EncryptedChatCreationType.PRIVATE
}

/** Экран создания секретного чата: собеседник и необязательное приветствие. */
@AndroidEntryPoint
class NewSecretChatActivity : NewEncryptedChatActivity() {
    override val chatType: EncryptedChatCreationType = EncryptedChatCreationType.SECRET
}

private const val MIN_PASSPHRASE_LENGTH = 6

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewEncryptedChatScreen(
    chatType: EncryptedChatCreationType,
    searchState: SearchUiState,
    selectedUser: SearchUser?,
    creating: Boolean,
    onQueryChanged: (String) -> Unit,
    onSelectUser: (SearchUser) -> Unit,
    onChangeUser: () -> Unit,
    onCreate: (String, Boolean) -> Unit,
    onBack: () -> Unit,
    getAvatarUrl: suspend (String) -> String?,
) {
    Scaffold(
        containerColor = searchBackgroundColor(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (chatType == EncryptedChatCreationType.PRIVATE) R.string.new_private_chat_title
                            else R.string.new_secret_chat_title,
                        ),
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(R.drawable.icon_back),
                            contentDescription = stringResource(R.string.btn_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (selectedUser == null) {
                UserPicker(searchState, onQueryChanged, onSelectUser, getAvatarUrl)
            } else {
                ChatParameters(chatType, selectedUser, creating, onChangeUser, onCreate, getAvatarUrl)
            }
        }
    }
}

@Composable
private fun ColumnScope.UserPicker(
    searchState: SearchUiState,
    onQueryChanged: (String) -> Unit,
    onSelectUser: (SearchUser) -> Unit,
    getAvatarUrl: suspend (String) -> String?,
) {
    OutlinedTextField(
        value = searchState.query,
        onValueChange = onQueryChanged,
        singleLine = true,
        placeholder = { Text(stringResource(R.string.search_users_hint)) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
    val users = if (searchState.query.isBlank()) searchState.recentProfiles else searchState.users
    when {
        users.isNotEmpty() -> LazyColumn(modifier = Modifier.weight(1f)) {
            itemsIndexed(users, key = { _, user -> user.userData.userId }) { index, user ->
                SearchUserResult(
                    user = user,
                    index = index,
                    count = users.size,
                    enabled = true,
                    onClick = { onSelectUser(user) },
                    getAvatarUrl = getAvatarUrl,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
        searchState.query.isBlank() -> PickerMessage(stringResource(R.string.search_users_hint_long))
        searchState.phase == SearchPhase.TooShort -> PickerMessage(stringResource(R.string.search_too_short))
        searchState.phase == SearchPhase.Loading -> PickerMessage(stringResource(R.string.search_loading))
        searchState.phase == SearchPhase.Error -> PickerMessage(stringResource(R.string.search_error_title))
        else -> PickerMessage(stringResource(R.string.search_nothing_found))
    }
}

@Composable
private fun PickerMessage(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(16.dp),
    )
}

@Composable
private fun ChatParameters(
    chatType: EncryptedChatCreationType,
    user: SearchUser,
    creating: Boolean,
    onChangeUser: () -> Unit,
    onCreate: (String, Boolean) -> Unit,
    getAvatarUrl: suspend (String) -> String?,
) {
    var passphrase by rememberSaveable { mutableStateOf("") }
    var greeting by rememberSaveable { mutableStateOf("") }
    var rememberKey by rememberSaveable { mutableStateOf(false) }
    val isPrivate = chatType == EncryptedChatCreationType.PRIVATE
    val accountActive = user.userData.accountStatus == AccountStatus.ACTIVE
    val canCreate = accountActive && !creating &&
        (!isPrivate || passphrase.length >= MIN_PASSPHRASE_LENGTH)

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SearchAvatar(
                fileId = if (accountActive) user.displayAvatarFileId else null,
                displayName = user.displayFullName,
                userId = user.userData.userId,
                getAvatarUrl = getAvatarUrl,
            )
            Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
                Text(
                    text = user.displayFullName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                )
                if (user.displayUsername.isNotBlank()) {
                    Text(
                        text = user.displayUsername,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            TextButton(onClick = onChangeUser) {
                Text(stringResource(R.string.new_chat_change_user))
            }
        }

        if (isPrivate) {
            OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = { Text(stringResource(R.string.private_chat_password_hint)) },
                supportingText = { Text(stringResource(R.string.encrypted_chat_passphrase_helper)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = rememberKey, onCheckedChange = { rememberKey = it })
                Text(stringResource(R.string.private_chat_remember_password))
            }
        } else {
            OutlinedTextField(
                value = greeting,
                onValueChange = { greeting = it },
                label = { Text(stringResource(R.string.secret_chat_greeting_label)) },
                supportingText = { Text(stringResource(R.string.secret_chat_greeting_helper)) },
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Button(
            onClick = { onCreate(if (isPrivate) passphrase else greeting.trim(), rememberKey) },
            enabled = canCreate,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (creating) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Text(
                    stringResource(
                        if (isPrivate) R.string.new_chat_create_private else R.string.new_chat_create_secret,
                    ),
                )
            }
        }
    }
}
