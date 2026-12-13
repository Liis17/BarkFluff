package com.barkfluff.client

import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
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
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.search.SearchPhase
import com.barkfluff.client.search.SearchUiState
import com.barkfluff.client.search.SearchUser
import com.barkfluff.client.search.SearchViewModel
import com.barkfluff.client.search.SearchAvatar
import com.barkfluff.client.search.SearchUserResult
import com.barkfluff.client.search.BarkFluffSearchTheme
import com.barkfluff.client.search.searchBackgroundColor
import com.barkfluff.client.grpc.isPrivacyRestricted
import com.barkfluff.client.repository.isTerminalSecretInviteRefusal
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
    private val formViewModel: NewEncryptedChatFormViewModel by viewModels()

    @Inject lateinit var userProfileGateway: UserProfileGateway
    @Inject lateinit var fileMediaGateway: FileMediaGateway

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))

        // Поиск только по локальной директории: федеративные пользователи в создании чата не поддерживаются.
        searchViewModel.setFederatedSearchEnabled(false)

        val preselectedUserId = intent.getLongExtra(EXTRA_PEER_USER_ID, 0L)
        // Предвыбор повторяется при пересоздании (App Lock, поворот до ответа userProfileGateway), пока
        // не применится; после этого ручной сброс выбора не перезаписывается (флаг в SavedStateHandle).
        if (preselectedUserId > 0L && formViewModel.needsPreselection()) {
            lifecycleScope.launch {
                userProfileGateway.user(preselectedUserId).getOrNull()?.let(formViewModel::applyPreselection)
            }
        }

        setContent {
            val searchState by searchViewModel.uiState.collectAsState()
            val creation by creationViewModel.state.collectAsState()
            val peer = formViewModel.selectedPeer
            BarkFluffSearchTheme {
                NewEncryptedChatScreen(
                    chatType = chatType,
                    searchState = searchState,
                    selectedUser = peer?.let(searchViewModel::toSearchUser),
                    creating = creation == EncryptedChatCreationState.Creating,
                    passphrase = formViewModel.passphrase,
                    onPassphraseChange = { formViewModel.passphrase = it },
                    greeting = formViewModel.greeting,
                    onGreetingChange = { formViewModel.greeting = it },
                    onQueryChanged = searchViewModel::onQueryChanged,
                    onSelectUser = { formViewModel.selectPeer(it.userData) },
                    onChangeUser = { formViewModel.selectPeer(null) },
                    onCreate = { value, remember -> peer?.let { create(it.userId, value, remember) } },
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

    private fun create(peerUserId: Long, value: String, rememberKey: Boolean) {
        when (chatType) {
            EncryptedChatCreationType.PRIVATE -> creationViewModel.createPrivate(peerUserId, value, rememberKey)
            EncryptedChatCreationType.SECRET -> creationViewModel.createSecret(peerUserId, value)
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
                                otherUserId = formViewModel.selectedPeer?.userId ?: 0L,
                            ),
                        )
                    }
                    EncryptedChatCreationType.SECRET ->
                        startActivity(ChatActivity.secretChatIntent(this, secretChatId = created.chatId))
                }
                formViewModel.clearSecrets()
                finish()
            }
            is EncryptedChatCreationState.Uncertain -> {
                val uncertain = creationViewModel.claimUncertainNotice() ?: return
                val privacyRestricted = uncertain.error?.isPrivacyRestricted() == true
                val secretRefused = uncertain.type == EncryptedChatCreationType.SECRET &&
                    uncertain.error?.isTerminalSecretInviteRefusal() == true
                val definitive = privacyRestricted || secretRefused
                val failureMessage = when {
                    privacyRestricted -> getString(
                        if (uncertain.type == EncryptedChatCreationType.PRIVATE) R.string.private_chat_privacy_restricted
                        else R.string.secret_chat_privacy_restricted
                    )
                    else -> uncertain.error?.let { accountRestrictionRpcMessage(it) }
                        ?: getString(if (secretRefused) R.string.secret_chat_invite_refused else R.string.encrypted_chat_create_uncertain)
                }
                lifecycleScope.launch {
                    if (uncertain.error?.let { exitToLoginIfAccountRestricted(it) } == true) return@launch
                    AlertDialog.Builder(this@NewEncryptedChatActivity)
                        .setTitle(
                            if (definitive) R.string.encrypted_chat_create_failed_title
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

        /** Приватный и секретный чат создаются только с обычным собеседником: не с ботом и не с ограниченным аккаунтом. */
        fun canStartWith(peerUserId: Long, isBot: Boolean, accountActive: Boolean): Boolean =
            peerUserId > 0L && !isBot && accountActive

        /** Открывает создание чата с уже выбранным собеседником (из меню профиля или чата). */
        fun start(context: Context, target: Class<out NewEncryptedChatActivity>, peerUserId: Long) {
            context.startActivity(Intent(context, target).putExtra(EXTRA_PEER_USER_ID, peerUserId))
        }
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

/**
 * Форма создания чата. Выбранный собеседник (несекретные поля профиля) переживает пересоздание и process death
 * через [SavedStateHandle]. Passphrase и приветствие живут только в памяти ViewModel: в saved state не попадают
 * и после process death пустые.
 */
class NewEncryptedChatFormViewModel(private val savedState: SavedStateHandle) : ViewModel() {

    var selectedPeer: UserProfile? by mutableStateOf(restorePeer())
        private set

    var passphrase: String by mutableStateOf("")
    var greeting: String by mutableStateOf("")

    fun selectPeer(profile: UserProfile?) {
        // Секреты относятся к конкретному собеседнику: при смене или сбросе выбора они очищаются.
        clearSecrets()
        selectedPeer = profile
        savePeer(profile)
    }

    /** true — собеседник из Intent ещё не был применён на этом экране. */
    fun needsPreselection(): Boolean = selectedPeer == null && savedState.get<Boolean>(KEY_PRESELECTED) != true

    fun applyPreselection(profile: UserProfile) {
        if (!needsPreselection()) return
        savedState[KEY_PRESELECTED] = true
        selectPeer(profile)
    }

    fun clearSecrets() {
        passphrase = ""
        greeting = ""
    }

    private fun savePeer(profile: UserProfile?) {
        if (profile == null) {
            PEER_KEYS.forEach { savedState.remove<Any>(it) }
            return
        }
        savedState[KEY_PEER_USER_ID] = profile.userId
        savedState[KEY_PEER_USERNAME] = profile.username
        savedState[KEY_PEER_FIRST_NAME] = profile.firstName
        savedState[KEY_PEER_LAST_NAME] = profile.lastName
        savedState[KEY_PEER_AVATAR_URL] = profile.profilePictureUrl
        savedState[KEY_PEER_AVATAR_PREVIEW_URL] = profile.profilePicturePreviewUrl
        savedState[KEY_PEER_AVATAR_FILE_ID] = profile.profilePictureFileId
        savedState[KEY_PEER_AVATAR_PREVIEW_FILE_ID] = profile.profilePicturePreviewFileId
        savedState[KEY_PEER_ACCOUNT_STATUS] = profile.accountStatus.name
        savedState[KEY_PEER_IS_BOT] = profile.isBot
    }

    private fun restorePeer(): UserProfile? {
        val userId = savedState.get<Long>(KEY_PEER_USER_ID)?.takeIf { it > 0L } ?: return null
        return UserProfile(
            userId = userId,
            username = savedState.get<String>(KEY_PEER_USERNAME).orEmpty(),
            firstName = savedState.get<String>(KEY_PEER_FIRST_NAME).orEmpty(),
            lastName = savedState.get<String>(KEY_PEER_LAST_NAME).orEmpty(),
            bio = "",
            profilePictureUrl = savedState.get<String>(KEY_PEER_AVATAR_URL).orEmpty(),
            profilePicturePreviewUrl = savedState.get<String>(KEY_PEER_AVATAR_PREVIEW_URL).orEmpty(),
            profilePictureFileId = savedState.get<String>(KEY_PEER_AVATAR_FILE_ID).orEmpty(),
            profilePicturePreviewFileId = savedState.get<String>(KEY_PEER_AVATAR_PREVIEW_FILE_ID).orEmpty(),
            registrationDate = 0L,
            accountStatus = savedState.get<String>(KEY_PEER_ACCOUNT_STATUS)
                ?.let { name -> AccountStatus.entries.firstOrNull { it.name == name } }
                ?: AccountStatus.UNKNOWN,
            isBot = savedState.get<Boolean>(KEY_PEER_IS_BOT) == true,
        )
    }

    private companion object {
        const val KEY_PEER_USER_ID = "new_chat_peer_user_id"
        const val KEY_PRESELECTED = "new_encrypted_chat_preselected"
        const val KEY_PEER_USERNAME = "new_chat_peer_username"
        const val KEY_PEER_FIRST_NAME = "new_chat_peer_first_name"
        const val KEY_PEER_LAST_NAME = "new_chat_peer_last_name"
        const val KEY_PEER_AVATAR_URL = "new_chat_peer_avatar_url"
        const val KEY_PEER_AVATAR_PREVIEW_URL = "new_chat_peer_avatar_preview_url"
        const val KEY_PEER_AVATAR_FILE_ID = "new_chat_peer_avatar_file_id"
        const val KEY_PEER_AVATAR_PREVIEW_FILE_ID = "new_chat_peer_avatar_preview_file_id"
        const val KEY_PEER_ACCOUNT_STATUS = "new_chat_peer_account_status"
        const val KEY_PEER_IS_BOT = "new_chat_peer_is_bot"

        val PEER_KEYS = listOf(
            KEY_PEER_USER_ID, KEY_PEER_USERNAME, KEY_PEER_FIRST_NAME, KEY_PEER_LAST_NAME,
            KEY_PEER_AVATAR_URL, KEY_PEER_AVATAR_PREVIEW_URL, KEY_PEER_AVATAR_FILE_ID,
            KEY_PEER_AVATAR_PREVIEW_FILE_ID, KEY_PEER_ACCOUNT_STATUS, KEY_PEER_IS_BOT,
        )
    }
}

private const val MIN_PASSPHRASE_LENGTH = 6

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewEncryptedChatScreen(
    chatType: EncryptedChatCreationType,
    searchState: SearchUiState,
    selectedUser: SearchUser?,
    creating: Boolean,
    passphrase: String,
    onPassphraseChange: (String) -> Unit,
    greeting: String,
    onGreetingChange: (String) -> Unit,
    onQueryChanged: (String) -> Unit,
    onSelectUser: (SearchUser) -> Unit,
    onChangeUser: () -> Unit,
    onCreate: (String, Boolean) -> Unit,
    onBack: () -> Unit,
    getAvatarUrl: suspend (String) -> String?,
) {
    Scaffold(
        containerColor = searchBackgroundColor(),
        contentColor = MaterialTheme.colorScheme.onSurface,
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
                ChatParameters(
                    chatType = chatType,
                    user = selectedUser,
                    creating = creating,
                    passphrase = passphrase,
                    onPassphraseChange = onPassphraseChange,
                    greeting = greeting,
                    onGreetingChange = onGreetingChange,
                    onChangeUser = onChangeUser,
                    onCreate = onCreate,
                    getAvatarUrl = getAvatarUrl,
                )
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
    passphrase: String,
    onPassphraseChange: (String) -> Unit,
    greeting: String,
    onGreetingChange: (String) -> Unit,
    onChangeUser: () -> Unit,
    onCreate: (String, Boolean) -> Unit,
    getAvatarUrl: suspend (String) -> String?,
) {
    var rememberKey by rememberSaveable { mutableStateOf(false) }
    val isPrivate = chatType == EncryptedChatCreationType.PRIVATE
    val accountActive = user.userData.accountStatus == AccountStatus.ACTIVE
    val canCreate = accountActive && !creating &&
        (!isPrivate || passphrase.length >= MIN_PASSPHRASE_LENGTH)

    Column(
        modifier = Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.extraLarge)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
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
            Text(
                text = stringResource(R.string.encrypted_chat_passphrase_helper),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextField(
                shape = MaterialTheme.shapes.large,
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                value = passphrase,
                onValueChange = onPassphraseChange,
                label = { Text(stringResource(R.string.private_chat_password_hint)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.large)
                    .toggleable(rememberKey, enabled = !creating, role = Role.Switch) { rememberKey = it }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.private_chat_remember_password), Modifier.weight(1f))
                Switch(checked = rememberKey, onCheckedChange = null, enabled = !creating)
            }
        } else {
            Text(
                text = stringResource(R.string.secret_chat_greeting_helper),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = greeting,
                onValueChange = onGreetingChange,
                label = { Text(stringResource(R.string.secret_chat_greeting_label)) },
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
