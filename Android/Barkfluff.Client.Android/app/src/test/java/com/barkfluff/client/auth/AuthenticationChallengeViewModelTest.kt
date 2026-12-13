package com.barkfluff.client.auth

import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.domain.gateway.AuthenticationChallengeGateway
import com.barkfluff.client.domain.model.AuthenticationChallengeReference
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthenticationChallengeViewModelTest {
    @Test
    fun securityActionRestoresAcrossConfigurationButSecretsStayInMemory() {
        val savedState = SavedStateHandle()
        val viewModel = AuthenticationChallengeViewModel(gateway(), savedState)
        viewModel.pendingSecurityAction = PendingSecurityAction("email_binding", "person@example.test")
        viewModel.securityFlowStage = "reauth"
        viewModel.reauthenticationPassword = "password-only-in-memory"
        viewModel.setConfirmationCode("123456")
        viewModel.securityProof = AuthenticationChallengeReference("challenge-id", "opaque-secret")

        assertFalse(savedState.keys().any { key ->
            savedState.get<Any?>(key)?.toString()?.contains("password-only-in-memory") == true ||
                savedState.get<Any?>(key)?.toString()?.contains("123456") == true ||
                savedState.get<Any?>(key)?.toString()?.contains("opaque-secret") == true
        })

        val restoredState = SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) })
        val restored = AuthenticationChallengeViewModel(gateway(), restoredState)
        assertEquals(PendingSecurityAction("email_binding", "person@example.test"), restored.pendingSecurityAction)
        assertEquals("reauth", restored.securityFlowStage)
        assertTrue(restored.wasRestoredAfterProcessDeath)
        assertEquals("", restored.reauthenticationPassword)
        assertEquals("", restored.confirmationCode)
        assertNull(restored.securityProof)
    }

    private fun gateway(): AuthenticationChallengeGateway = Proxy.newProxyInstance(
        AuthenticationChallengeGateway::class.java.classLoader,
        arrayOf(AuthenticationChallengeGateway::class.java),
    ) { _, _, _ -> null } as AuthenticationChallengeGateway
}
