package com.barkfluff.client.auth

import android.content.Intent
import android.net.Uri
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.R
import com.barkfluff.client.databinding.DialogAuthenticationChallengeBinding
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
        val binding = DialogAuthenticationChallengeBinding.inflate(activity.layoutInflater)
        val status = binding.challengeStatus
        val error = binding.challengeError
        val codeLayout = binding.challengeCodeLayout
        val code = binding.challengeCode
        val primary = binding.challengePrimary
        val telegram = binding.challengeTelegram
        val resend = binding.challengeResend
        val switchFactor = binding.challengeSwitchFactor
        binding.challengeTitle.text = title
        status.setText(R.string.auth_waiting)
        code.hint = activity.getString(
            if (useRecoveryCode) R.string.auth_recovery_code else R.string.auth_confirmation_code,
        )
        if (useRecoveryCode) code.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        code.setText(transientState?.confirmationCode.orEmpty())
        code.setSelection(code.text?.length ?: 0)
        code.doAfterTextChanged { transientState?.setConfirmationCode(it?.toString().orEmpty()) }

        var completed = false
        var restrictionError: AuthenticationChallengeErrorException? = null
        var telegramUrl = ""
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .create()
        dialog.configureImeInsets()

        fun showError(message: String) {
            error.text = message
            error.visibility = View.VISIBLE
        }

        fun openTelegram() {
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(telegramUrl))) }
                .onFailure { showError(activity.getString(R.string.auth_telegram_unavailable)) }
        }

        /** Code entry leads with "Confirm"; a Telegram-only approval leads with "Open Telegram". */
        fun showActions(needsCode: Boolean) {
            val telegramFirst = !needsCode && telegramUrl.isNotBlank()
            primary.visibility = if (needsCode || telegramFirst) View.VISIBLE else View.GONE
            if (telegramFirst) {
                primary.setText(R.string.auth_open_telegram)
                primary.setIconResource(R.drawable.icon_telegram)
            } else {
                primary.setText(R.string.btn_confirm)
                primary.icon = null
            }
            telegram.visibility = if (needsCode && telegramUrl.isNotBlank()) View.VISIBLE else View.GONE
        }

        fun finish(result: Result<AuthenticationCompletion>) {
            if (completed) return
            completed = true
            transientState?.clearConfirmationCode()
            dialog.dismiss()
            if (continuation.isActive) continuation.resume(result)
        }

        suspend fun showCompletion() {
            val result = controller.complete(code.text?.toString()?.trim().orEmpty(), useRecoveryCode)
            result.onFailure { showError(it.message ?: activity.getString(R.string.auth_error)) }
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
                        binding.challengeTitle.text = titleText
                        status.text = details
                        error.visibility = View.GONE
                        codeLayout.visibility = View.GONE
                        telegram.visibility = View.GONE
                        resend.visibility = View.GONE
                        switchFactor.visibility = View.GONE
                        binding.challengeCancel.visibility = View.GONE
                        primary.apply {
                            setText(R.string.btn_close)
                            icon = null
                            visibility = View.VISIBLE
                        }
                    }
                    completion.errorCode.isNotBlank() -> showError(activity.getString(R.string.auth_invalid_code))
                    completion.state == AuthenticationChallengeState.COMPLETED -> finish(Result.success(completion))
                    else -> finish(Result.failure(IllegalStateException(activity.getString(R.string.auth_challenge_expired))))
                }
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
                binding.challengeIcon.setImageResource(challenge.factor.iconRes())
                codeLayout.visibility = if (challenge.needsCode) View.VISIBLE else View.GONE
                telegramUrl = challenge.telegramUrl
                showActions(challenge.needsCode)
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
            primary.setOnClickListener {
                when {
                    restrictionError != null -> finish(Result.failure(restrictionError!!))
                    codeLayout.visibility != View.VISIBLE -> openTelegram()
                    else -> activity.lifecycleScope.launch { showCompletion() }
                }
            }
            telegram.setOnClickListener { openTelegram() }
            binding.challengeCancel.setOnClickListener {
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
                        .onFailure { failure -> showError(failure.message ?: activity.getString(R.string.auth_error)) }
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
                            .onFailure { failure -> showError(failure.message ?: activity.getString(R.string.auth_error)) }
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

private fun AuthenticationFactor.iconRes(): Int = when (this) {
    AuthenticationFactor.EMAIL -> R.drawable.icon_mail
    AuthenticationFactor.TELEGRAM -> R.drawable.icon_telegram
    AuthenticationFactor.AUTHENTICATOR, AuthenticationFactor.NONE -> R.drawable.icon_two_factor
}

private fun AuthenticationFactor.labelRes(): Int = when (this) {
    AuthenticationFactor.AUTHENTICATOR -> R.string.auth_factor_authenticator
    AuthenticationFactor.EMAIL -> R.string.auth_factor_email
    AuthenticationFactor.TELEGRAM -> R.string.auth_factor_telegram
    AuthenticationFactor.NONE -> R.string.auth_factor_none
}
