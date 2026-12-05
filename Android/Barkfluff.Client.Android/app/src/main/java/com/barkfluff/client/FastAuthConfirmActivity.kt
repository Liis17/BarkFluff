package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.databinding.ActivityFastAuthConfirmBinding
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

@AndroidEntryPoint
class FastAuthConfirmActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFastAuthConfirmBinding
    private val actionViewModel: FastAuthConfirmViewModel by viewModels()

    private lateinit var fastAuthId: String

    companion object {
        private const val TAG = "FastAuthConfirmActivity"
        const val EXTRA_FAST_AUTH_ID = "fast_auth_id"
        const val EXTRA_CONFIRMATION_CODE = "confirmation_code"
        const val EXTRA_DEVICE_NAME = "device_name"
        const val EXTRA_OS = "os"
        const val EXTRA_APP_NAME = "app_name"
        const val EXTRA_APP_VERSION = "app_version"
        const val EXTRA_IP = "ip"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityFastAuthConfirmBinding.inflate(layoutInflater)
        setContentView(binding.root)

        fastAuthId = intent.getStringExtra(EXTRA_FAST_AUTH_ID) ?: run {
            finish()
            return
        }
        val initialConfirmationCode = intent.getStringExtra(EXTRA_CONFIRMATION_CODE).orEmpty()
        if (!actionViewModel.wasRestoredAfterProcessDeath) {
            if (initialConfirmationCode.isNotBlank()) {
                actionViewModel.setConfirmationCode(initialConfirmationCode)
                intent.removeExtra(EXTRA_CONFIRMATION_CODE)
            }
            if (actionViewModel.state.value == FastAuthActionState.Idle && !actionViewModel.hasConfirmationCode()) {
                finish()
                return
            }
        } else if (actionViewModel.state.value == FastAuthActionState.Idle) {
            Toast.makeText(this, R.string.fast_auth_qr_expired, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.textDeviceName.text = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: getString(R.string.fast_auth_unknown)
        binding.textOs.text = intent.getStringExtra(EXTRA_OS) ?: getString(R.string.fast_auth_unknown)
        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: ""
        val appVersion = intent.getStringExtra(EXTRA_APP_VERSION) ?: ""
        binding.textApp.text = if (appVersion.isNotBlank()) {
            getString(R.string.fast_auth_app_info, appName, appVersion)
        } else appName
        binding.textIp.text = intent.getStringExtra(EXTRA_IP)?.takeIf { it.isNotBlank() }
            ?: getString(R.string.fast_auth_unknown)

        binding.buttonAccept.setOnClickListener { onAccept() }
        binding.buttonReject.setOnClickListener { onReject() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                actionViewModel.state.collect { state ->
                    val busy = state == FastAuthActionState.Accepting || state == FastAuthActionState.Rejecting
                    val uncertain = state is FastAuthActionState.Uncertain
                    setButtonsEnabled(!busy && !uncertain)
                    binding.progressLoading.visibility = if (busy) View.VISIBLE else View.GONE
                    when (state) {
                        FastAuthActionState.Accepted, FastAuthActionState.Rejected -> if (actionViewModel.claimResult()) {
                            setResult(RESULT_OK)
                            finish()
                        }
                        is FastAuthActionState.Uncertain -> actionViewModel.claimUncertainNotice()?.let { uncertain ->
                            val error = uncertain.error
                            if (error != null && exitToLoginIfAccountRestricted(error)) return@collect
                            Log.e(TAG, "Fast Auth action result is uncertain: ${uncertain.message}")
                            val message = when {
                                error == null -> getString(R.string.fast_auth_result_uncertain)
                                accountRestrictionRpcMessage(error) != null -> accountRestrictionRpcMessage(error)!!
                                else -> getString(R.string.fast_auth_error, uncertain.message)
                            }
                            Toast.makeText(
                                this@FastAuthConfirmActivity,
                                message,
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun onAccept() {
        actionViewModel.accept(fastAuthId)
    }

    private fun onReject() {
        actionViewModel.reject(fastAuthId)
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.buttonAccept.isEnabled = enabled
        binding.buttonReject.isEnabled = enabled
    }
}
