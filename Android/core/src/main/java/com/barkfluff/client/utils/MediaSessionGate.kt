package com.barkfluff.client.utils

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Token for work that must stop when the authenticated media session is closed or replaced. */
class MediaSessionToken internal constructor(
    val scopeId: String,
    val generation: Long,
)

class MediaSessionActivationAttempt internal constructor(internal val generation: Long)

/** Persisted active-session marker plus an in-process generation for rejecting stale callbacks. */
internal class ScopedMediaSessionGate(
    restoredScopeId: String? = null,
    closedUntilAuthentication: Boolean = false,
    private val generations: MutableStateFlow<Long> = MutableStateFlow(0L),
    private val persistState: (String?, Boolean) -> Unit = { _, _ -> },
) {
    private var activeScopeId: String? = restoredScopeId.takeUnless { closedUntilAuthentication }
    private var requiresAuthentication = closedUntilAuthentication
    private val generation get() = generations.value

    suspend fun awaitInvalidation(token: MediaSessionToken) {
        if (isCurrent(token)) generations.first { it != token.generation }
    }

    @Synchronized
    fun activate(scopeId: String): MediaSessionToken {
        require(scopeId.isNotBlank())
        check(!requiresAuthentication) { "A new authentication is required to open media access" }
        return activateInternal(scopeId)
    }

    @Synchronized
    fun activateAfterAuthentication(scopeId: String, attempt: MediaSessionActivationAttempt): MediaSessionToken? {
        require(scopeId.isNotBlank())
        if (attempt.generation != generation) return null
        requiresAuthentication = false
        activeScopeId = scopeId
        generations.value++
        persistState(scopeId, false)
        return MediaSessionToken(scopeId, generation)
    }

    private fun activateInternal(scopeId: String): MediaSessionToken {
        require(scopeId.isNotBlank())
        if (activeScopeId == scopeId) return MediaSessionToken(scopeId, generation)
        activeScopeId = scopeId
        generations.value++
        persistState(scopeId, requiresAuthentication)
        return MediaSessionToken(scopeId, generation)
    }

    @Synchronized
    fun captureActivationAttempt(): MediaSessionActivationAttempt = MediaSessionActivationAttempt(generation)

    @Synchronized
    fun activate(scopeId: String, attempt: MediaSessionActivationAttempt): MediaSessionToken? {
        if (requiresAuthentication || attempt.generation != generation) return null
        return activateInternal(scopeId)
    }

    @Synchronized
    fun close(scopeId: String): Boolean {
        if (activeScopeId != null && activeScopeId != scopeId) return false
        activeScopeId = null
        requiresAuthentication = true
        generations.value++
        persistState(null, true)
        return true
    }

    @Synchronized
    fun capture(scopeId: String): MediaSessionToken? =
        if (activeScopeId == scopeId) MediaSessionToken(scopeId, generation) else null

    @Synchronized
    fun isCurrent(token: MediaSessionToken): Boolean =
        activeScopeId == token.scopeId && generation == token.generation

    @Synchronized
    fun <T> withCurrent(token: MediaSessionToken, action: () -> T): T? =
        if (activeScopeId == token.scopeId && generation == token.generation) action() else null
}

/** App-wide media access gate. Only a validated login/current-user response activates it. */
object MediaSessionGate {
    private const val PREFS_NAME = "media_session_gate"
    private const val ACTIVE_SCOPE_KEY = "active_scope_hash"
    private const val CLOSED_UNTIL_AUTHENTICATION_KEY = "closed_until_authentication"

    private val lock = Any()
    @Volatile private var scopeProvider: () -> String? = { null }
    private var preferences: SharedPreferences? = null
    private val generations = MutableStateFlow(0L)
    private var gate = ScopedMediaSessionGate(generations = generations)

    fun initialize(context: Context, currentScope: () -> String?) {
        val appContext = context.applicationContext
        synchronized(lock) {
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val currentScopeId = runCatching(currentScope).getOrNull()?.takeIf(String::isNotBlank)
            val storedHash = prefs.getString(ACTIVE_SCOPE_KEY, null)
            val closedUntilAuthentication = prefs.getBoolean(CLOSED_UNTIL_AUTHENTICATION_KEY, false)
            val restoredScope = currentScopeId?.takeIf {
                !closedUntilAuthentication && scopeHash(it) == storedHash
            }
            preferences = prefs
            scopeProvider = currentScope
            gate = ScopedMediaSessionGate(
                restoredScopeId = restoredScope,
                closedUntilAuthentication = closedUntilAuthentication,
                generations = generations,
                persistState = { activeScope, closed ->
                    val editor = requireNotNull(preferences).edit()
                    if (activeScope == null) editor.remove(ACTIVE_SCOPE_KEY)
                    else editor.putString(ACTIVE_SCOPE_KEY, scopeHash(activeScope))
                    editor.putBoolean(CLOSED_UNTIL_AUTHENTICATION_KEY, closed)
                    editor.commit()
                },
            )
            generations.value++
        }
    }

    fun captureActivationAttempt(): MediaSessionActivationAttempt = synchronized(lock) {
        gate.captureActivationAttempt()
    }

    fun activate(scopeId: String?, attempt: MediaSessionActivationAttempt): MediaSessionToken? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        synchronized(lock) {
            if (currentScope() != scope) return null
            return gate.activate(scope, attempt)
        }
    }

    /** Only a successful Login/Register identity lookup may reopen access after session close. */
    fun activateAfterAuthentication(
        scopeId: String?,
        attempt: MediaSessionActivationAttempt,
    ): MediaSessionToken? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        synchronized(lock) {
            if (currentScope() != scope) return null
            return gate.activateAfterAuthentication(scope, attempt)
        }
    }

    /** Closes access synchronously before logout/revocation cleanup or network calls. */
    fun close(scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        synchronized(lock) { return gate.close(scope) }
    }

    fun capture(scopeId: String?): MediaSessionToken? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        synchronized(lock) {
            if (currentScope() != scope) return null
            return gate.capture(scope)
        }
    }

    fun isOpen(scopeId: String?): Boolean = capture(scopeId) != null

    /** Returns immediately for stale work. Cancellation removes the suspended collector. */
    suspend fun awaitInvalidation(token: MediaSessionToken) {
        val session = synchronized(lock) {
            if (currentScope() != token.scopeId) return
            gate
        }
        session.awaitInvalidation(token)
    }

    fun scopeKey(scopeId: String): String = scopeHash(scopeId)

    fun attachmentCacheKey(scopeId: String, fileId: String): String =
        "attachment:${scopeHash(scopeId)}:$fileId"

    fun isCurrent(token: MediaSessionToken?): Boolean {
        token ?: return false
        synchronized(lock) {
            if (currentScope() != token.scopeId) return false
            return gate.isCurrent(token)
        }
    }

    /** Runs a short publication/URI-grant operation atomically against logout. */
    fun <T> withCurrent(token: MediaSessionToken, action: () -> T): T? {
        synchronized(lock) {
            if (currentScope() != token.scopeId) return null
            return gate.withCurrent(token, action)
        }
    }

    private fun currentScope(): String? =
        runCatching(scopeProvider).getOrNull()?.takeIf(String::isNotBlank)

    private fun scopeHash(scopeId: String): String = MessageDigest.getInstance("SHA-256")
        .digest(scopeId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
