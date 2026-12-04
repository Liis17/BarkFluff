package com.barkfluff.client.security

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.os.Build
import androidx.annotation.RequiresApi
import com.barkfluff.client.R

internal class PlatformDeviceAuthenticator {
    interface Callback {
        fun onSuccess()
        fun onAttemptFailed()
        fun onError(message: CharSequence, requiresDeviceSecuritySettings: Boolean)
    }

    fun isAvailable(activity: Activity): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            activity.getSystemService(BiometricManager::class.java)
                ?.canAuthenticate(ALLOWED_AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS

    @RequiresApi(Build.VERSION_CODES.R)
    fun authenticate(activity: Activity, callback: Callback): CancellationSignal? {
        val manager = activity.getSystemService(BiometricManager::class.java)
        if (manager?.canAuthenticate(ALLOWED_AUTHENTICATORS) != BiometricManager.BIOMETRIC_SUCCESS) {
            callback.onError(activity.getString(R.string.app_lock_auth_unavailable), true)
            return null
        }

        val signal = CancellationSignal()
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.app_lock_auth_title))
            .setSubtitle(activity.getString(R.string.app_lock_auth_subtitle))
            .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
            .build()
        runCatching {
            prompt.authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    callback.onSuccess()
                }

                override fun onAuthenticationFailed() {
                    callback.onAttemptFailed()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val settingsRequired = errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED
                    callback.onError(errString, settingsRequired)
                }
            })
        }.onFailure {
            callback.onError(activity.getString(R.string.app_lock_auth_unavailable), true)
        }
        return signal
    }

    companion object {
        private val ALLOWED_AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
    }
}
