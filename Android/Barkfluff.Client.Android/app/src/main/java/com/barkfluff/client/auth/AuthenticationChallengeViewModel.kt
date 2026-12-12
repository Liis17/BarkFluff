package com.barkfluff.client.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.domain.auth.AuthenticationChallengeController
import com.barkfluff.client.domain.gateway.AuthenticationChallengeGateway
import com.barkfluff.client.domain.model.AuthenticationChallengeReference
import com.barkfluff.client.domain.model.AuthenticationFactor
import com.barkfluff.client.domain.model.OtpEnrollment
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Activity-retained home for a challenge reference; it is never written to saved state. */
@HiltViewModel
class AuthenticationChallengeViewModel @Inject constructor(
    gateway: AuthenticationChallengeGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    val wasRestoredAfterProcessDeath: Boolean =
        savedStateHandle.get<Boolean>(STATE_ACTIVITY_CREATED) == true

    val controller = AuthenticationChallengeController(gateway)
    val hasActiveChallenge: Boolean
        get() = controller.hasActiveChallenge

    /** A short-lived recovery proof; Activity-retained but never saved or persisted. */
    var recoveryProof: AuthenticationChallengeReference? = null

    /** Security-settings action metadata survives configuration changes; secrets below do not. */
    var pendingSecurityAction: PendingSecurityAction?
        get() {
            val kind = savedStateHandle.get<String>(KEY_SECURITY_ACTION) ?: return null
            return PendingSecurityAction(
                kind = kind,
                argument = savedStateHandle.get<String>(KEY_SECURITY_ARGUMENT).orEmpty(),
                flag = savedStateHandle.get<Boolean>(KEY_SECURITY_FLAG) ?: false,
            )
        }
        set(value) {
            savedStateHandle[KEY_SECURITY_ACTION] = value?.kind
            savedStateHandle[KEY_SECURITY_ARGUMENT] = value?.argument
            savedStateHandle[KEY_SECURITY_FLAG] = value?.flag
        }

    var securityFlowStage: String?
        get() = savedStateHandle.get(KEY_SECURITY_STAGE)
        set(value) { savedStateHandle[KEY_SECURITY_STAGE] = value }

    /** Reauthentication inputs, proofs, and enrollment payloads are memory-only. */
    var reauthenticationPassword: String = ""
    var useRecoveryCode: Boolean = false
    var securityProof: AuthenticationChallengeReference? = null
    var pendingOtpEnrollment: OtpEnrollment? = null
    var pendingOtpFactor: AuthenticationFactor? = null
    var pendingRecoveryCodes: List<String>? = null

    fun clearPendingSecurityAction() {
        pendingSecurityAction = null
        securityFlowStage = null
        reauthenticationPassword = ""
        useRecoveryCode = false
        securityProof = null
        pendingOtpEnrollment = null
        pendingOtpFactor = null
        pendingRecoveryCodes = null
        clearConfirmationCode()
    }

    /** Challenge codes survive configuration changes in memory but are never included in saved state. */
    var confirmationCode: String = ""
        private set

    fun setConfirmationCode(code: String) {
        confirmationCode = code
    }

    fun clearConfirmationCode() {
        confirmationCode = ""
    }

    override fun onCleared() {
        clearConfirmationCode()
        recoveryProof = null
        clearPendingSecurityAction()
        super.onCleared()
    }

    init {
        savedStateHandle[STATE_ACTIVITY_CREATED] = true
    }

    private companion object {
        const val STATE_ACTIVITY_CREATED = "authentication_activity_created"
        const val KEY_SECURITY_ACTION = "security_action"
        const val KEY_SECURITY_ARGUMENT = "security_action_argument"
        const val KEY_SECURITY_FLAG = "security_action_flag"
        const val KEY_SECURITY_STAGE = "security_action_stage"
    }
}

data class PendingSecurityAction(
    val kind: String,
    val argument: String = "",
    val flag: Boolean = false,
)
