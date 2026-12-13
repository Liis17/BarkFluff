package com.barkfluff.client

import android.content.Intent
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import com.barkfluff.client.databinding.ActivityAppLockSettingsBinding
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockPolicy
import com.barkfluff.client.security.AppLockSettings
import com.barkfluff.client.security.AppLockTimeout
import com.barkfluff.client.security.PlatformDeviceAuthenticator
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar

class AppLockSettingsActivity : AppCompatActivity() {
    companion object {
        private const val STATE_TIMEOUT_DIALOG_OPEN = "app_lock_timeout_dialog_open"
    }

    private lateinit var binding: ActivityAppLockSettingsBinding
    private val authenticator = PlatformDeviceAuthenticator()
    private var currentSettings = AppLockSettings()
    private var isRendering = false
    private var authenticationAttemptId: Long? = null
    private var cancellationSignal: CancellationSignal? = null
    private var timeoutDialogOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityAppLockSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.itemAppLockTimeout.setOnClickListener { showTimeoutPicker() }
        binding.switchAppLock.setOnCheckedChangeListener { _, checked ->
            if (!isRendering) requestSettings(currentSettings.copy(enabled = checked))
        }
        binding.switchAppLockHideText.setOnCheckedChangeListener { _, checked ->
            if (!isRendering) requestSettings(currentSettings.copy(hideMessageText = checked))
        }
        renderSettings()
        if (savedInstanceState?.getBoolean(STATE_TIMEOUT_DIALOG_OPEN) == true) showTimeoutPicker()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_TIMEOUT_DIALOG_OPEN, timeoutDialogOpen)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        if (::binding.isInitialized) renderSettings()
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        authenticationAttemptId?.let { AppLockGate.finishAuthentication(this, it, succeeded = false) }
        cancellationSignal?.cancel()
        super.onDestroy()
    }

    private fun renderSettings() {
        val state = AppLockGate.settings(this)
        if (state == null) {
            Snackbar.make(binding.root, R.string.app_lock_settings_session_required, Snackbar.LENGTH_LONG).show()
            return
        }
        currentSettings = state.second
        isRendering = true
        binding.switchAppLock.isChecked = currentSettings.enabled
        binding.switchAppLockHideText.isChecked = currentSettings.hideMessageText
        binding.itemAppLockTimeout.isEnabled = currentSettings.enabled
        binding.itemAppLockTimeout.alpha = if (currentSettings.enabled) 1f else 0.55f
        binding.textAppLockTimeout.setText(timeoutLabel(currentSettings.timeout))
        isRendering = false
    }

    private fun requestSettings(requested: AppLockSettings) {
        val state = AppLockGate.settings(this) ?: run {
            renderSettings()
            return
        }
        val current = state.second
        if (!AppLockPolicy.requiresFreshAuthentication(current, requested)) {
            if (AppLockGate.updateSettings(this, requested, authenticated = false)) {
                currentSettings = requested
                renderSettings()
            } else {
                showSaveError()
            }
            return
        }
        if (!authenticator.isAvailable(this)) {
            renderSettings()
            showDeviceSecurityRequired()
            return
        }
        authenticateFor(requested)
    }

    private fun authenticateFor(requested: AppLockSettings) {
        val attemptId = AppLockGate.beginAuthentication(this) ?: return
        authenticationAttemptId = attemptId
        cancellationSignal = authenticator.authenticate(this, object : PlatformDeviceAuthenticator.Callback {
            override fun onSuccess() {
                val id = authenticationAttemptId ?: return
                authenticationAttemptId = null
                cancellationSignal = null
                if (!AppLockGate.finishAuthentication(this@AppLockSettingsActivity, id, succeeded = true)) {
                    renderSettings()
                    showSaveError()
                    return
                }
                if (AppLockGate.updateSettings(this@AppLockSettingsActivity, requested, authenticated = true)) {
                    currentSettings = requested
                    renderSettings()
                } else {
                    renderSettings()
                    showSaveError()
                }
            }

            override fun onAttemptFailed() = Unit

            override fun onError(message: CharSequence, requiresDeviceSecuritySettings: Boolean) {
                val id = authenticationAttemptId ?: return
                authenticationAttemptId = null
                cancellationSignal = null
                AppLockGate.finishAuthentication(this@AppLockSettingsActivity, id, succeeded = false)
                renderSettings()
                if (requiresDeviceSecuritySettings) showDeviceSecurityRequired()
                else Snackbar.make(binding.root, R.string.app_lock_auth_cancelled, Snackbar.LENGTH_LONG).show()
            }
        })
    }

    private fun showTimeoutPicker() {
        if (!currentSettings.enabled) return
        timeoutDialogOpen = true
        val timeouts = AppLockTimeout.entries
        val labels = timeouts.map { getString(timeoutLabel(it)) }.toTypedArray()
        val selectedIndex = timeouts.indexOf(currentSettings.timeout).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_lock_timeout_title)
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                dialog.dismiss()
                timeouts.getOrNull(which)?.let { timeout ->
                    requestSettings(currentSettings.copy(timeout = timeout))
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
            .setOnDismissListener { timeoutDialogOpen = false }
    }

    private fun timeoutLabel(timeout: AppLockTimeout): Int = when (timeout) {
        AppLockTimeout.IMMEDIATELY -> R.string.app_lock_timeout_immediately
        AppLockTimeout.THIRTY_SECONDS -> R.string.app_lock_timeout_30_seconds
        AppLockTimeout.ONE_MINUTE -> R.string.app_lock_timeout_1_minute
        AppLockTimeout.FIVE_MINUTES -> R.string.app_lock_timeout_5_minutes
        AppLockTimeout.UNTIL_REBOOT -> R.string.app_lock_timeout_until_reboot
    }

    private fun showDeviceSecurityRequired() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_lock_device_security_title)
            .setMessage(R.string.app_lock_auth_unavailable)
            .setPositiveButton(R.string.app_lock_open_device_settings) { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showSaveError() {
        Snackbar.make(binding.root, R.string.app_lock_settings_save_error, Snackbar.LENGTH_LONG).show()
    }
}
