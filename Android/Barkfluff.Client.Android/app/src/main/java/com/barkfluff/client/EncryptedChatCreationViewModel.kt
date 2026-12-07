package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.grpc.isPrivacyRestricted
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.repository.isTerminalSecretInviteRefusal
import com.barkfluff.client.repository.SecretChatRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class EncryptedChatCreationType { PRIVATE, SECRET }

sealed interface EncryptedChatCreationState {
    data object Idle : EncryptedChatCreationState
    data object Creating : EncryptedChatCreationState
    data class Created(
        val type: EncryptedChatCreationType,
        val chatId: String,
        val title: String = "",
        val created: Boolean = true,
    ) : EncryptedChatCreationState
    data class Uncertain(
        val type: EncryptedChatCreationType,
        val error: Throwable? = null,
    ) : EncryptedChatCreationState
}

@HiltViewModel
class EncryptedChatCreationViewModel private constructor(
    private val createPrivateOperation: suspend (Long, String, Boolean) -> Result<EncryptedChatCreationResult>,
    private val createSecretOperation: suspend (Long, String) -> Result<EncryptedChatCreationResult>,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    @Inject
    constructor(
        privateChatRepository: PrivateChatRepository,
        secretChatRepository: SecretChatRepository,
        savedStateHandle: SavedStateHandle,
    ) : this(
        createPrivateOperation = { peerUserId, passphrase, rememberKey ->
            privateChatRepository.createPrivateChat(peerUserId, passphrase, rememberKey).map {
                EncryptedChatCreationResult(it.chat.id, it.chat.title, it.created)
            }
        },
        createSecretOperation = { peerUserId, greeting ->
            secretChatRepository.createSecretChat(peerUserId, greeting).map {
                EncryptedChatCreationResult(it.id)
            }
        },
        savedStateHandle = savedStateHandle,
    )

    internal constructor(
        createPrivateOperation: suspend (Long, String, Boolean) -> Result<EncryptedChatCreationResult>,
        createSecretOperation: suspend (Long, String) -> Result<EncryptedChatCreationResult>,
        savedStateHandle: SavedStateHandle,
        testConstructorMarker: Unit,
    ) : this(createPrivateOperation, createSecretOperation, savedStateHandle)

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<EncryptedChatCreationState> = _state.asStateFlow()
    private var resultClaimed = false
    private var uncertainNoticeClaimed = false

    fun createPrivate(peerUserId: Long, passphrase: String, rememberKey: Boolean = false) {
        start(EncryptedChatCreationType.PRIVATE) {
            createPrivateOperation(peerUserId, passphrase, rememberKey).map {
                EncryptedChatCreationState.Created(EncryptedChatCreationType.PRIVATE, it.chatId, it.title, it.wasCreated)
            }
        }
    }

    fun createSecret(peerUserId: Long, greeting: String) {
        start(EncryptedChatCreationType.SECRET) {
            createSecretOperation(peerUserId, greeting).map {
                EncryptedChatCreationState.Created(EncryptedChatCreationType.SECRET, it.chatId)
            }
        }
    }

    fun claimCreatedResult(): EncryptedChatCreationState.Created? {
        val created = _state.value as? EncryptedChatCreationState.Created ?: return null
        if (resultClaimed) return null
        resultClaimed = true
        return created
    }

    fun claimUncertainNotice(): EncryptedChatCreationState.Uncertain? {
        val uncertain = _state.value as? EncryptedChatCreationState.Uncertain ?: return null
        if (uncertainNoticeClaimed) return null
        uncertainNoticeClaimed = true
        return uncertain
    }

    private fun start(
        type: EncryptedChatCreationType,
        operation: suspend () -> Result<EncryptedChatCreationState.Created>,
    ) {
        val current = _state.value
        val retryAfterRefusal = current is EncryptedChatCreationState.Uncertain && current.isDefinitiveRefusal()
        if (current != EncryptedChatCreationState.Idle && !retryAfterRefusal) return
        uncertainNoticeClaimed = false
        savedStateHandle[KEY_OPERATION] = type.name
        _state.value = EncryptedChatCreationState.Creating
        viewModelScope.launch {
            val result = try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            result.fold(
                onSuccess = { created ->
                    if (created.chatId.isBlank()) {
                        _state.value = EncryptedChatCreationState.Uncertain(type)
                    } else {
                        savedStateHandle[KEY_COMPLETED] = true
                        savedStateHandle[KEY_CHAT_ID] = created.chatId
                        savedStateHandle[KEY_CHAT_TITLE] = created.title
                        savedStateHandle[KEY_WAS_CREATED] = created.created
                        _state.value = created
                    }
                },
                onFailure = { error ->
                    val uncertain = EncryptedChatCreationState.Uncertain(type, error)
                    // A definitive refusal created nothing (the secret-chat repository already dropped its local
                    // pending chat), so a later attempt is allowed.
                    if (uncertain.isDefinitiveRefusal()) savedStateHandle.remove<String>(KEY_OPERATION)
                    _state.value = uncertain
                },
            )
        }
    }

    private fun EncryptedChatCreationState.Uncertain.isDefinitiveRefusal(): Boolean {
        val failure = error ?: return false
        return when (type) {
            EncryptedChatCreationType.PRIVATE -> failure.isPrivacyRestricted()
            EncryptedChatCreationType.SECRET -> failure.isTerminalSecretInviteRefusal()
        }
    }

    private fun restoreState(): EncryptedChatCreationState {
        val operationType = savedStateHandle.get<String>(KEY_OPERATION)
            ?.let { runCatching { EncryptedChatCreationType.valueOf(it) }.getOrNull() }
        if (savedStateHandle.get<Boolean>(KEY_COMPLETED) == true && operationType != null) {
            val chatId = savedStateHandle.get<String>(KEY_CHAT_ID).orEmpty()
            if (chatId.isNotBlank()) {
                return EncryptedChatCreationState.Created(
                    operationType,
                    chatId,
                    savedStateHandle.get<String>(KEY_CHAT_TITLE).orEmpty(),
                    savedStateHandle.get<Boolean>(KEY_WAS_CREATED) ?: true,
                )
            }
        }
        return operationType?.let { EncryptedChatCreationState.Uncertain(it) } ?: EncryptedChatCreationState.Idle
    }

    private companion object {
        const val KEY_OPERATION = "encrypted_chat_creation_operation"
        const val KEY_COMPLETED = "encrypted_chat_creation_completed"
        const val KEY_CHAT_ID = "encrypted_chat_creation_chat_id"
        const val KEY_CHAT_TITLE = "encrypted_chat_creation_chat_title"
        const val KEY_WAS_CREATED = "encrypted_chat_creation_was_created"
    }
}

internal data class EncryptedChatCreationResult(
    val chatId: String,
    val title: String = "",
    val wasCreated: Boolean = true,
)
