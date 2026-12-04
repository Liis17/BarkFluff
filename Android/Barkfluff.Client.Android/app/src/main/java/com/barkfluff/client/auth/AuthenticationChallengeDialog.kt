package com.barkfluff.client.auth

import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.R
import com.barkfluff.client.domain.auth.AuthenticationChallengeController
import com.barkfluff.client.domain.gateway.AuthenticationChallengeGateway
import com.barkfluff.client.domain.model.AuthenticationChallenge
import com.barkfluff.client.domain.model.AuthenticationChallengeState
import com.barkfluff.client.domain.model.AuthenticationCompletion
import com.barkfluff.client.domain.model.AuthenticationErrorCodes
import com.barkfluff.client.domain.model.AccountRestriction
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.AuthenticationFactor
import com.barkfluff.client.utils.accountRestrictionDetails
import com.barkfluff.client.utils.accountRestrictionTitle
import com.barkfluff.client.utils.configureImeInsets
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** Shared Material confirmation UI for the short-lived Identity challenge protocol. */
class AuthenticationChallengeDialog(
    private val activity: AppCompatActivity,
    private val gateway: AuthenticationChallengeGateway,
    private val controller: AuthenticationChallengeController = AuthenticationChallengeController(gateway),
    private val transientState: AuthenticationChallengeViewModel? = null,
) {
    suspend fun run(
        title: String,
        useRecoveryCode: Boolean = false,
        restartWithFactor: (suspend (AuthenticationFactor) -> Result<AuthenticationChallenge>)? = null,
        begin: suspend () -> Result<AuthenticationChallenge>,
    ): Result<AuthenticationCompletion> {
        // An in-memory challenge survives a configuration change: rejoin it in the dialog.
        if (!controller.hasActiveChallenge) {
            val started = controller.begin { begin() }.getOrElse { return Result.failure(it) }
            if (started.errorCode.isNotBlank()) {
                return Result.failure(AuthenticationChallengeErrorException(started.errorCode, errorMessage(started.errorCode)))
            }
            controller.completeIfApproved(started, useRecoveryCode)?.let { return Result.success(it) }
        }
        return showDialog(title, useRecoveryCode, restartWithFactor, begin)
    }

    private fun errorMessage(errorCode: String): String = when (errorCode) {
        AuthenticationErrorCodes.ACCOUNT_NOT_FOUND -> activity.getString(R.string.login_account_not_found)
        AuthenticationErrorCodes.LOGIN_MODE_DISABLED -> activity.getString(R.string.auth_login_mode_disabled)
        else -> activity.getString(R.string.auth_error)
    }

    private suspend fun showDialog(
        title: String,
        useRecoveryCode: Boolean,
        restartWithFactor: (suspend (AuthenticationFactor) -> Result<AuthenticationChallenge>)?,
        begin: suspend () -> Result<AuthenticationChallenge>,
    ): Result<AuthenticationCompletion> = suspendCancellableCoroutine { continuation ->
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
        }
        val status = TextView(activity).apply {
            setTextAppearance(android.R.style.TextAppearance_Material)
        }
        val error = TextView(activity).apply {
            setTextAppearance(android.R.style.TextAppearance_Material_Small)
            setTextColor(activity.getColor(android.R.color.holo_red_dark))
            visibility = View.GONE
        }
        val codeLayout = TextInputLayout(activity).apply {
            hint = activity.getString(if (useRecoveryCode) R.string.auth_recovery_code else R.string.auth_confirmation_code)
            visibility = View.GONE
        }
        val code = TextInputEditText(activity).apply {
            setSingleLine()
            isSaveEnabled = false
            if (!useRecoveryCode) setAutofillHints("oneTimeCode")
            setText(transientState?.confirmationCode.orEmpty())
            setSelection(text?.length ?: 0)
        }
        code.doAfterTextChanged { transientState?.setConfirmationCode(it?.toString().orEmpty()) }
        codeLayout.addView(code)
        val telegram = MaterialButton(activity).apply {
            text = activity.getString(R.string.auth_open_telegram)
            visibility = View.GONE
        }
        val resend = MaterialButton(activity).apply {
            text = activity.getString(R.string.auth_resend)
            visibility = View.GONE
        }
        val switchFactor = MaterialButton(activity).apply {
            text = activity.getString(R.string.auth_switch_factor)
            visibility = View.GONE
        }
        content.addView(status)
        content.addView(error)
        content.addView(codeLayout)
        content.addView(telegram)
        content.addView(resend, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = (12 * activity.resources.displayMetrics.density).toInt()
        })
        content.addView(switchFactor)

        var completed = false
        var restrictionError: AuthenticationChallengeErrorException? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(content)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_confirm, null)
            .create()
        dialog.configureImeInsets()
        dialog.setOnShowListener { dialog.configureImeInsets() }

        fun finish(result: Result<AuthenticationCompletion>) {
            if (completed) return
            completed = true
            transientState?.clearConfirmationCode()
            dialog.dismiss()
            if (continuation.isActive) continuation.resume(result)
        }

        suspend fun showCompletion() {
            val result = controller.complete(code.text?.toString()?.trim().orEmpty(), useRecoveryCode)
            result.onFailure { error.text = it.message ?: activity.getString(R.string.auth_error); error.visibility = View.VISIBLE }
            result.onSuccess { completion ->
                when {
                    completion.errorCode == AuthenticationErrorCodes.ACCOUNT_BLOCKED ||
                        completion.errorCode == AuthenticationErrorCodes.ACCOUNT_PENDING_DELETION -> {
                        val accountStatus = completion.accountRestriction?.status ?:
                            if (completion.errorCode == AuthenticationErrorCodes.ACCOUNT_PENDING_DELETION) {
                                AccountStatus.PENDING_DELETION
                            } else {
                                AccountStatus.BLOCKED
                            }
                        val restriction = completion.accountRestriction ?: AccountRestriction(accountStatus, "", null)
                        val titleText = activity.accountRestrictionTitle(accountStatus)
                        val details = activity.accountRestrictionDetails(restriction)
                        restrictionError = AuthenticationChallengeErrorException(
                            completion.errorCode,
                            listOf(titleText, details).filter(String::isNotBlank).joinToString("\n\n"),
                        )
                        dialog.setTitle(titleText)
                        status.text = details
                        error.visibility = View.GONE
                        codeLayout.visibility = View.GONE
                        telegram.visibility = View.GONE
                        resend.visibility = View.GONE
                        switchFactor.visibility = View.GONE
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.apply {
                            text = activity.getString(R.string.btn_close)
                            visibility = View.VISIBLE
                        }
                    }
                    completion.errorCode.isNotBlank() -> {
                        error.text = activity.getString(R.string.auth_invalid_code)
                        error.visibility = View.VISIBLE
                    }
                    completion.state == AuthenticationChallengeState.COMPLETED -> finish(Result.success(completion))
                    else -> finish(Result.failure(IllegalStateException(activity.getString(R.string.auth_challenge_expired))))
                }
            }
        }

        fun showTelegram(url: String) {
            telegram.visibility = if (url.isBlank()) View.GONE else View.VISIBLE
            telegram.setOnClickListener {
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    .onFailure { error.text = activity.getString(R.string.auth_telegram_unavailable); error.visibility = View.VISIBLE }
            }
        }

        lateinit var render: suspend (AuthenticationChallenge) -> Boolean
        render = { challenge ->
            if (challenge.errorCode.isNotBlank()) {
                finish(Result.failure(AuthenticationChallengeErrorException(challenge.errorCode, errorMessage(challenge.errorCode))))
                false
            } else {
                status.text = when (challenge.state) {
                    AuthenticationChallengeState.REJECTED -> activity.getString(R.string.auth_challenge_rejected)
                    AuthenticationChallengeState.EXPIRED -> activity.getString(R.string.auth_challenge_expired)
                    AuthenticationChallengeState.CANCELLED -> activity.getString(R.string.auth_challenge_cancelled)
                    AuthenticationChallengeState.APPROVED -> activity.getString(R.string.auth_challenge_approved)
                    else -> if (challenge.needsCode) activity.getString(R.string.auth_enter_code) else activity.getString(R.string.auth_waiting)
                }
                codeLayout.visibility = if (challenge.needsCode) View.VISIBLE else View.GONE
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.visibility =
                    if (challenge.needsCode) View.VISIBLE else View.GONE
                showTelegram(challenge.telegramUrl)
                resend.visibility = if (
                    !useRecoveryCode &&
                    challenge.factor != com.barkfluff.client.domain.model.AuthenticationFactor.AUTHENTICATOR &&
                    challenge.state == AuthenticationChallengeState.WAITING
                ) View.VISIBLE else View.GONE
                val factors = challenge.availableFactors.filter {
                    it != AuthenticationFactor.NONE && it != challenge.factor
                }
                switchFactor.visibility = if (restartWithFactor != null && factors.isNotEmpty()) View.VISIBLE else View.GONE
                switchFactor.setOnClickListener {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.auth_choose_factor)
                        .setItems(factors.map { activity.getString(it.labelRes()) }.toTypedArray()) { picker, index ->
                            picker.dismiss()
                            activity.lifecycleScope.launch {
                                controller.cancel()
                                controller.begin { restartWithFactor?.invoke(factors[index])
                                    ?: Result.failure(IllegalStateException("Factor switching is unavailable")) }
                                    .onSuccess { restarted ->
                                        render(restarted)
                                        controller.poll { update -> render(update) }
                                    }
                                    .onFailure { failure ->
                                        finish(Result.failure(failure))
                                    }
                            }
                        }
                        .show()
                }
                when (challenge.state) {
                    AuthenticationChallengeState.APPROVED -> {
                        showCompletion()
                        !completed && restrictionError == null
                    }
                    AuthenticationChallengeState.REJECTED -> {
                        finish(Result.failure(IllegalStateException(activity.getString(R.string.auth_challenge_rejected))))
                        false
                    }
                    AuthenticationChallengeState.EXPIRED -> {
                        finish(Result.failure(IllegalStateException(activity.getString(R.string.auth_challenge_expired))))
                        false
                    }
                    AuthenticationChallengeState.CANCELLED -> {
                        finish(Result.failure(java.util.concurrent.CancellationException(activity.getString(R.string.auth_challenge_cancelled))))
                        false
                    }
                    else -> true
                }
            }
        }

        dialog.setOnShowListener {
            dialog.configureImeInsets()
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                restrictionError?.let { finish(Result.failure(it)) }
                    ?: activity.lifecycleScope.launch { showCompletion() }
            }
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                restrictionError?.let {
                    finish(Result.failure(it))
                    return@setOnClickListener
                }
                activity.lifecycleScope.launch { controller.cancel() }
                finish(Result.failure(java.util.concurrent.CancellationException("Authentication challenge cancelled")))
            }
            resend.isEnabled = false
            activity.lifecycleScope.launch {
                delay(60_000)
                if (!completed) resend.isEnabled = true
            }
            resend.setOnClickListener {
                it.isEnabled = false
                activity.lifecycleScope.launch {
                    controller.resend().onSuccess { response -> render(response) }
                        .onFailure { failure -> error.text = failure.message ?: activity.getString(R.string.auth_error); error.visibility = View.VISIBLE }
                    delay(60_000)
                    if (!completed) it.isEnabled = true
                }
            }
            activity.lifecycleScope.launch {
                activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    if (!completed) {
                        controller.resumeOrBegin { begin() }
                            .onSuccess { response ->
                                if (render(response)) {
                                    controller.poll { update -> render(update) }
                                }
                            }
                            .onFailure { failure ->
                                error.text = failure.message ?: activity.getString(R.string.auth_error)
                                error.visibility = View.VISIBLE
                            }
                    }
                }
            }
        }
        dialog.setOnCancelListener {
            if (!completed) {
                activity.lifecycleScope.launch { controller.cancel() }
                finish(Result.failure(java.util.concurrent.CancellationException("Authentication challenge cancelled")))
            }
        }
        continuation.invokeOnCancellation {
            if (!activity.isChangingConfigurations) {
                activity.lifecycleScope.launch { controller.cancel() }
            }
        }
        dialog.show()
    }
}

class AuthenticationChallengeErrorException(
    val errorCode: String,
    message: String,
) : IllegalStateException(message)

private fun AuthenticationFactor.labelRes(): Int = when (this) {
    AuthenticationFactor.AUTHENTICATOR -> R.string.auth_factor_authenticator
    AuthenticationFactor.EMAIL -> R.string.auth_factor_email
    AuthenticationFactor.TELEGRAM -> R.string.auth_factor_telegram
    AuthenticationFactor.NONE -> R.string.auth_factor_none
}
