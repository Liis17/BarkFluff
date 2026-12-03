package com.barkfluff.client

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.Settings
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.barkfluff.client.databinding.ActivityAppLockBinding
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.PlatformDeviceAuthenticator

class AppLockActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAppLockBinding
    private val authenticator = PlatformDeviceAuthenticator()
    private var deferredIntent: Intent? = null
    private var authenticationAttemptId: Long? = null
    private var cancellationSignal: CancellationSignal? = null
    private var finishingAfterUnlock = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppLockBinding.inflate(layoutInflater)
        setContentView(binding.root)
        deferredIntent = deferredIntentFrom(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
        binding.buttonUnlock.setOnClickListener { startAuthentication() }
        binding.buttonDeviceSecurity.setOnClickListener { openDeviceSecuritySettings() }
        binding.buttonExit.setOnClickListener { finishAndRemoveTask() }

        renderUnavailableIfNeeded()
        if (savedInstanceState == null && authenticator.isAvailable(this)) {
            binding.root.post { startAuthentication() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        deferredIntent = deferredIntentFrom(intent) ?: deferredIntent
    }

    override fun onDestroy() {
        if (isFinishing && !finishingAfterUnlock) {
            authenticationAttemptId?.let { AppLockGate.finishAuthentication(this, it, succeeded = false) }
            cancellationSignal?.cancel()
        }
        AppLockGate.lockActivityDestroyed(this)
        super.onDestroy()
    }

    private fun startAuthentication() {
        if (!authenticator.isAvailable(this)) {
            showAuthenticationError(getString(R.string.app_lock_auth_unavailable), requiresSettings = true)
            return
        }
        val attempt = AppLockGate.beginAuthentication(this) ?: return
        authenticationAttemptId = attempt
        binding.buttonUnlock.isEnabled = false
        binding.buttonDeviceSecurity.visibility = View.GONE
        binding.textLockStatus.setText(R.string.app_lock_auth_in_progress)
        cancellationSignal = authenticator.authenticate(this, object : PlatformDeviceAuthenticator.Callback {
            override fun onSuccess() {
                val attemptId = authenticationAttemptId ?: return
                authenticationAttemptId = null
                cancellationSignal = null
                if (!AppLockGate.finishAuthentication(this@AppLockActivity, attemptId, succeeded = true) ||
                    AppLockGate.isContentLocked(this@AppLockActivity)) {
                    showAuthenticationError(getString(R.string.app_lock_auth_storage_error), requiresSettings = false)
                    return
                }
                finishingAfterUnlock = true
                deferredIntent?.let(::startActivity)
                finish()
            }

            override fun onAttemptFailed() {
                binding.textLockStatus.setText(R.string.app_lock_auth_failed)
            }

            override fun onError(message: CharSequence, requiresDeviceSecuritySettings: Boolean) {
                val attemptId = authenticationAttemptId ?: return
                authenticationAttemptId = null
                cancellationSignal = null
                AppLockGate.finishAuthentication(this@AppLockActivity, attemptId, succeeded = false)
                showAuthenticationError(
                    if (requiresDeviceSecuritySettings) getString(R.string.app_lock_auth_unavailable) else message,
                    requiresSettings = requiresDeviceSecuritySettings,
                )
            }
        })
    }

    private fun renderUnavailableIfNeeded() {
        if (authenticator.isAvailable(this)) {
            binding.textLockStatus.setText(R.string.app_lock_locked_message)
            binding.buttonDeviceSecurity.visibility = View.GONE
        } else {
            showAuthenticationError(getString(R.string.app_lock_auth_unavailable), requiresSettings = true)
        }
    }

    private fun showAuthenticationError(message: CharSequence, requiresSettings: Boolean) {
        binding.textLockStatus.text = message
        binding.buttonUnlock.isEnabled = true
        binding.buttonDeviceSecurity.visibility = if (requiresSettings) View.VISIBLE else View.GONE
    }

    private fun openDeviceSecuritySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            .onFailure { showAuthenticationError(getString(R.string.app_lock_auth_unavailable), requiresSettings = true) }
    }

    @Suppress("DEPRECATION")
    private fun deferredIntentFrom(source: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) source.getParcelableExtra(EXTRA_DEFERRED_INTENT, Intent::class.java)
        else source.getParcelableExtra(EXTRA_DEFERRED_INTENT)

    companion object {
        private const val EXTRA_DEFERRED_INTENT = "app_lock_deferred_intent"

        fun createIntent(context: Context, deferredIntent: Intent?): Intent =
            Intent(context, AppLockActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (context !is AppCompatActivity) flags = flags or Intent.FLAG_ACTIVITY_NEW_TASK
                deferredIntent?.let { putExtra(EXTRA_DEFERRED_INTENT, it) }
            }

        fun updateDeferredIntent(context: Context, deferredIntent: Intent) {
            val update = createIntent(context, deferredIntent).apply {
                flags = flags or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            context.startActivity(update)
        }
    }
}
