package com.barkfluff.client.security

import android.content.Context
import android.content.SharedPreferences
import com.barkfluff.client.data.GlobalParam
import java.security.MessageDigest
import java.util.UUID

internal class AppLockStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(SETTINGS_FILE, Context.MODE_PRIVATE)

    fun settings(scopeId: String): AppLockSettings {
        val key = settingsPrefix(scopeId)
        return AppLockSettings(
            enabled = preferences.getBoolean("${key}enabled", false),
            timeout = AppLockTimeout.fromStorageKey(preferences.getString("${key}timeout", null)),
            hideMessageText = preferences.getBoolean("${key}hide_message_text", false),
        )
    }

    fun saveSettings(scopeId: String, value: AppLockSettings): Boolean {
        val key = settingsPrefix(scopeId)
        return preferences.edit()
            .putBoolean("${key}enabled", value.enabled)
            .putString("${key}timeout", value.timeout.storageKey)
            .putBoolean("${key}hide_message_text", value.hideMessageText)
            .commit()
    }

    fun sessionGeneration(): String? {
        val current = runCatching { preferences.getString(SESSION_GENERATION_KEY, null) }
            .getOrNull()?.takeIf(String::isNotBlank)
        if (current != null) return current
        val next = UUID.randomUUID().toString()
        return next.takeIf {
            runCatching { preferences.edit().putString(SESSION_GENERATION_KEY, next).commit() }.getOrDefault(false)
        }
    }

    fun beginNewSession(): Boolean = runCatching {
        preferences.edit().putString(SESSION_GENERATION_KEY, UUID.randomUUID().toString()).commit()
    }.getOrDefault(false)

    fun grant(scopeId: String): AppLockGrant? {
        val raw = runCatching { securePreferences()?.getString(grantKey(scopeId), null) }.getOrNull() ?: return null
        val parts = raw.split('|')
        if (parts.size != 5 || parts[0] != GRANT_VERSION) return null
        val bootCount = parts[4].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        if (parts.drop(1).take(3).any(String::isBlank)) return null
        return AppLockGrant(parts[1], parts[2], parts[3], bootCount)
    }

    fun saveGrant(scopeId: String, grant: AppLockGrant): Boolean = runCatching {
        (securePreferences() ?: return false).edit()
            .putString(
                grantKey(scopeId),
                listOf(GRANT_VERSION, grant.scopeHash, grant.deviceHash, grant.sessionHash, grant.bootCount.toString())
                    .joinToString("|"),
            )
            .commit()
    }.getOrDefault(false)

    fun clearGrant(scopeId: String) {
        runCatching { securePreferences()?.edit()?.remove(grantKey(scopeId))?.commit() }
    }

    fun clearSecureValues(prefix: String) {
        runCatching {
            val secure = securePreferences() ?: return
            secure.edit().apply {
                secure.all.keys.filter { it.startsWith(prefix) }.forEach(::remove)
            }.commit()
        }
    }

    fun secureValue(key: String): String? =
        runCatching { securePreferences()?.getString(key, null) }.getOrNull()

    fun saveSecureValue(key: String, value: String): Boolean = runCatching {
        val secure = securePreferences() ?: return false
        secure.edit().putString(key, value).apply()
        true
    }.getOrDefault(false)

    fun saveSecureValueDurably(key: String, value: String): Boolean = runCatching {
        (securePreferences() ?: return false).edit().putString(key, value).commit()
    }.getOrDefault(false)

    fun removeSecureValue(key: String) {
        runCatching { securePreferences()?.edit()?.remove(key)?.apply() }
    }

    fun secureKeys(prefix: String): Set<String> =
        runCatching { securePreferences()?.all?.keys?.filterTo(linkedSetOf()) { it.startsWith(prefix) }.orEmpty() }
            .getOrDefault(emptySet())

    fun markPickerResultPending(scopeId: String): Boolean =
        saveSecureValueDurably(pickerResultPendingKey(scopeId), "1")

    fun markPickerResultLocked(scopeId: String) {
        if (secureValue(pickerResultPendingKey(scopeId)) == "1") {
            saveSecureValueDurably(pickerResultLockedKey(scopeId), "1")
        }
    }

    fun hasPickerResultPending(scopeId: String): Boolean =
        secureValue(pickerResultPendingKey(scopeId)) == "1"

    fun consumePickerResultWasLocked(scopeId: String): Boolean {
        val wasLocked = secureValue(pickerResultLockedKey(scopeId)) == "1"
        removeSecureValue(pickerResultPendingKey(scopeId))
        removeSecureValue(pickerResultLockedKey(scopeId))
        return wasLocked
    }

    fun clearPickerResult(scopeId: String) {
        removeSecureValue(pickerResultPendingKey(scopeId))
        removeSecureValue(pickerResultLockedKey(scopeId))
        clearPendingPickerCameraUri(scopeId)
    }

    fun savePendingPickerCameraUri(scopeId: String, uri: String): Boolean =
        saveSecureValueDurably(pickerCameraUriKey(scopeId), uri)

    fun consumePendingPickerCameraUri(scopeId: String): String? =
        secureValue(pickerCameraUriKey(scopeId)).also { removeSecureValue(pickerCameraUriKey(scopeId)) }

    fun clearPendingPickerCameraUri(scopeId: String) = removeSecureValue(pickerCameraUriKey(scopeId))

    fun saveDeferredActivityResultState(scopeId: String, token: String, value: String): Boolean =
        saveSecureValueDurably(deferredActivityResultStateKey(scopeId, token), value)

    fun deferredActivityResultState(scopeId: String, token: String): String? =
        secureValue(deferredActivityResultStateKey(scopeId, token))

    fun clearDeferredActivityResultState(scopeId: String, token: String) =
        removeSecureValue(deferredActivityResultStateKey(scopeId, token))

    fun clearDeferredActivityResultStates(scopeId: String) =
        clearSecureValues(deferredActivityResultStatePrefix(scopeId))

    fun saveDeferredActivityStateIfAbsent(scopeId: String, token: String, value: String): Boolean = runCatching {
        val secure = securePreferences() ?: return false
        val key = deferredActivityStateKey(scopeId, token)
        if (secure.contains(key)) true else secure.edit().putString(key, value).commit()
    }.getOrDefault(false)

    fun deferredActivityState(scopeId: String, token: String): String? =
        secureValue(deferredActivityStateKey(scopeId, token))

    fun clearDeferredActivityState(scopeId: String, token: String) =
        removeSecureValue(deferredActivityStateKey(scopeId, token))

    fun clearDeferredActivityStates(scopeId: String) =
        clearSecureValues(deferredActivityStatePrefix(scopeId))

    private fun securePreferences(): SharedPreferences? = runCatching {
        GlobalParam(appContext).appLockSecurePreferences
    }.getOrNull()

    private fun settingsPrefix(scopeId: String) = "scope_${sha256(scopeId)}_"
    private fun grantKey(scopeId: String) = "$GRANT_PREFIX${sha256(scopeId)}"
    private fun pickerResultPendingKey(scopeId: String) = "picker_result_${sha256(scopeId)}_pending"
    private fun pickerResultLockedKey(scopeId: String) = "picker_result_${sha256(scopeId)}_locked"
    private fun pickerCameraUriKey(scopeId: String) = "picker_camera_uri_${sha256(scopeId)}"
    private fun deferredActivityResultStatePrefix(scopeId: String) = "deferred_result_state_${sha256(scopeId)}_"
    private fun deferredActivityResultStateKey(scopeId: String, token: String) =
        "${deferredActivityResultStatePrefix(scopeId)}${sha256(token)}"
    private fun deferredActivityStatePrefix(scopeId: String) = "deferred_activity_state_${sha256(scopeId)}_"
    private fun deferredActivityStateKey(scopeId: String, token: String) =
        "${deferredActivityStatePrefix(scopeId)}${sha256(token)}"

    companion object {
        private const val SETTINGS_FILE = "barkfluff_app_lock_settings"
        private const val SESSION_GENERATION_KEY = "active_session_generation"
        private const val GRANT_PREFIX = "grant_"
        private const val GRANT_VERSION = "v1"

        fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    }
}
