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

    fun removeSecureValue(key: String) {
        runCatching { securePreferences()?.edit()?.remove(key)?.apply() }
    }

    fun secureKeys(prefix: String): Set<String> =
        runCatching { securePreferences()?.all?.keys?.filterTo(linkedSetOf()) { it.startsWith(prefix) }.orEmpty() }
            .getOrDefault(emptySet())

    private fun securePreferences(): SharedPreferences? = runCatching {
        GlobalParam(appContext).appLockSecurePreferences
    }.getOrNull()

    private fun settingsPrefix(scopeId: String) = "scope_${sha256(scopeId)}_"
    private fun grantKey(scopeId: String) = "$GRANT_PREFIX${sha256(scopeId)}"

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
