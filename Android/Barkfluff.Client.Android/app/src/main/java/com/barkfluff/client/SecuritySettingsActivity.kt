package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.auth.AuthenticationChallengeDialog
import com.barkfluff.client.auth.AuthenticationChallengeViewModel
import com.barkfluff.client.auth.PendingSecurityAction
import com.barkfluff.client.databinding.ActivitySecuritySettingsBinding
import com.barkfluff.client.domain.auth.AuthenticationSecurityPolicy
import com.barkfluff.client.domain.gateway.AuthenticationChallengeGateway
import com.barkfluff.client.domain.model.AuthenticationChallengeReference
import com.barkfluff.client.domain.model.AuthenticationFactor
import com.barkfluff.client.domain.model.AuthenticationLoginMode
import com.barkfluff.client.domain.model.OtpEnrollment
import com.barkfluff.client.domain.model.SecuritySettings
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.barkfluff.client.utils.showImeAware
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class SecuritySettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySecuritySettingsBinding
    private val authenticationChallengeViewModel: AuthenticationChallengeViewModel by viewModels()
    @javax.inject.Inject lateinit var authenticationChallengeGateway: AuthenticationChallengeGateway

    private var isUpdatingSwitch = false
    private var securitySettings: SecuritySettings? = null
    private var securityFlowRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivitySecuritySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        setupClickListeners()
        if (authenticationChallengeViewModel.wasRestoredAfterProcessDeath) {
            val hadPendingAction = authenticationChallengeViewModel.pendingSecurityAction != null ||
                authenticationChallengeViewModel.securityFlowStage != null
            authenticationChallengeViewModel.clearPendingSecurityAction()
            if (hadPendingAction) {
                Toast.makeText(this, R.string.security_action_result_unknown, Toast.LENGTH_LONG).show()
            }
        } else if (savedInstanceState?.getBoolean(STATE_SECURITY_ACTION) == true) {
            when {
                authenticationChallengeViewModel.securityFlowStage == STAGE_OTP_ENROLLMENT -> restoreOtpEnrollment()
                authenticationChallengeViewModel.securityFlowStage == STAGE_RECOVERY_CODES ->
                    authenticationChallengeViewModel.pendingRecoveryCodes?.let(::showRecoveryCodes)
                        ?: showUnknownSecurityAction()
                authenticationChallengeViewModel.securityFlowStage == STAGE_DISPATCHING ||
                    authenticationChallengeViewModel.securityFlowStage == STAGE_OTP_CONFIRM_DISPATCHING -> showUnknownSecurityAction()
                savedInstanceState.getBoolean(STATE_CHALLENGE_ACTIVE) && authenticationChallengeViewModel.hasActiveChallenge ->
                    lifecycleScope.launch { resumeSecurityAction() }
                authenticationChallengeViewModel.pendingSecurityAction != null -> showReauthenticationPrompt()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        loadSecuritySettings()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(
            STATE_SECURITY_ACTION,
            authenticationChallengeViewModel.pendingSecurityAction != null ||
                authenticationChallengeViewModel.securityFlowStage != null,
        )
        outState.putBoolean(STATE_CHALLENGE_ACTIVE, authenticationChallengeViewModel.hasActiveChallenge)
        super.onSaveInstanceState(outState)
    }

    private fun setupClickListeners() {
        // Password recovery has its own challenge-based screen.
        binding.itemChangePassword.setOnClickListener {
            startActivity(Intent(this, ResetPasswordActivity::class.java))
        }
        binding.switchTwoFactorApp.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSwitch) changeOtpFactor(AuthenticationFactor.AUTHENTICATOR, checked)
        }
        binding.switchTwoFactorEmail.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSwitch) changeOtpFactor(AuthenticationFactor.EMAIL, checked)
        }
        binding.switchTwoFactorTelegram.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSwitch) updateTelegramFactor(checked)
        }
        binding.itemTelegramBinding.setOnClickListener { changeTelegramBinding() }
        binding.itemEmailBinding.setOnClickListener { showBindEmailDialog() }
        binding.itemLoginPolicy.setOnClickListener { showLoginPolicyPicker() }
        binding.itemRecoveryCodes.setOnClickListener { regenerateRecoveryCodes() }
    }

    private fun loadSecuritySettings() {
        lifecycleScope.launch {
            authenticationChallengeGateway.securitySettings()
                .onSuccess(::renderSecuritySettings)
                .onFailure(::showFailure)
        }
    }

    private fun renderSecuritySettings(settings: SecuritySettings) {
        securitySettings = settings
        isUpdatingSwitch = true
        binding.switchTwoFactorApp.isChecked = settings.authenticatorEnabled
        binding.switchTwoFactorEmail.isChecked = settings.emailEnabled
        binding.switchTwoFactorTelegram.isChecked = settings.telegramOtpEnabled
        isUpdatingSwitch = false

        val twoFactorEnabled = settings.authenticatorEnabled || settings.emailEnabled || settings.telegramOtpEnabled
        binding.textSecurityHeroTitle.setText(
            if (twoFactorEnabled) R.string.security_hero_title else R.string.security_hero_title_unprotected,
        )
        binding.textSecurityHeroSubtitle.setText(
            if (twoFactorEnabled) R.string.security_2fa_enabled else R.string.security_hero_subtitle,
        )

        binding.itemTwoFactorTelegram.visibility = if (settings.telegramLinked) View.VISIBLE else View.GONE
        binding.textTelegramBinding.setText(
            if (settings.telegramLinked) R.string.security_unlink_telegram else R.string.security_link_telegram,
        )
        val emailBound = settings.verifiedEmail.isNotBlank()
        binding.textEmailBinding.setText(if (emailBound) R.string.security_email_title else R.string.security_bind_email)
        binding.textEmailBindingValue.text = settings.verifiedEmail
        binding.textEmailBindingValue.visibility = if (emailBound) View.VISIBLE else View.GONE
        binding.textLoginPolicyValue.setText(loginModeLabel(settings.loginMode))
        binding.textRecoveryCodesValue.text = settings.remainingRecoveryCodes.toString()
    }

    private fun changeOtpFactor(factor: AuthenticationFactor, enabled: Boolean) {
        withSecurityProof(PendingSecurityAction(ACTION_OTP_FACTOR, factor.name, enabled))
    }

    private fun updateTelegramFactor(enabled: Boolean) {
        withSecurityProof(PendingSecurityAction(ACTION_TELEGRAM_OTP, flag = enabled))
    }

    private fun showAuthenticatorEnrollment(enrollment: OtpEnrollment, proof: AuthenticationChallengeReference) {
        authenticationChallengeViewModel.securityFlowStage = STAGE_OTP_ENROLLMENT
        authenticationChallengeViewModel.pendingOtpEnrollment = enrollment
        authenticationChallengeViewModel.pendingOtpFactor = AuthenticationFactor.AUTHENTICATOR
        authenticationChallengeViewModel.securityProof = proof
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(16), dp(24), 0)
        }
        runCatching {
            val bytes = Base64.decode(enrollment.qrBase64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { bitmap ->
                container.addView(ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(200), dp(200))
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                })
            }
        }
        container.addView(TextView(this).apply {
            text = getString(R.string.security_manual_code, enrollment.manualCode)
            gravity = Gravity.CENTER
        })
        val codeInput = confirmationCodeInput()
        container.addView(codeInput.first)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.security_2fa_setup_title)
            .setView(container)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                confirmOtpEnrollment(codeInput.second, proof, AuthenticationFactor.AUTHENTICATOR)
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> abandonSecurityAction() }
            .setOnCancelListener { abandonSecurityAction() }
            .showImeAware()
    }

    private fun showEmailEnrollment(proof: AuthenticationChallengeReference) {
        authenticationChallengeViewModel.securityFlowStage = STAGE_OTP_ENROLLMENT
        authenticationChallengeViewModel.pendingOtpEnrollment = null
        authenticationChallengeViewModel.pendingOtpFactor = AuthenticationFactor.EMAIL
        authenticationChallengeViewModel.securityProof = proof
        val codeInput = confirmationCodeInput()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.security_2fa_email_title)
            .setMessage(R.string.security_2fa_email_message)
            .setView(codeInput.first)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                confirmOtpEnrollment(codeInput.second, proof, AuthenticationFactor.EMAIL)
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> abandonSecurityAction() }
            .setOnCancelListener { abandonSecurityAction() }
            .showImeAware()
    }

    private fun confirmationCodeInput(): Pair<TextInputLayout, TextInputEditText> {
        val layout = TextInputLayout(this).apply { hint = getString(R.string.auth_confirmation_code) }
        return layout to TextInputEditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            isSaveEnabled = false
            setText(authenticationChallengeViewModel.confirmationCode)
            doAfterTextChanged { authenticationChallengeViewModel.setConfirmationCode(it?.toString().orEmpty()) }
            layout.addView(this)
        }
    }

    private fun confirmOtpEnrollment(
        input: TextInputEditText,
        proof: AuthenticationChallengeReference,
        factor: AuthenticationFactor,
    ) {
        authenticationChallengeViewModel.securityFlowStage = STAGE_OTP_CONFIRM_DISPATCHING
        authenticationChallengeViewModel.clearConfirmationCode()
        lifecycleScope.launch {
            authenticationChallengeGateway.confirmOtpVerification(input.text?.toString().orEmpty(), proof)
                .onSuccess { codes ->
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    loadSecuritySettings()
                    if (codes.isNotEmpty()) showRecoveryCodes(codes)
                }
                .onFailure {
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    restoreSwitch(factor, false)
                    showFailure(it)
                }
        }
    }

    private fun changeTelegramBinding() {
        withSecurityProof(PendingSecurityAction(ACTION_TELEGRAM_BINDING))
    }

    private fun showBindEmailDialog() {
        val input = TextInputEditText(this).apply { inputType = android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
        val layout = TextInputLayout(this).apply {
            hint = getString(R.string.hint_email_required)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.security_bind_email)
            .setView(layout)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val email = input.text?.toString()?.trim().orEmpty()
                if (email.isBlank()) return@setPositiveButton
                withSecurityProof(PendingSecurityAction(ACTION_EMAIL_BINDING, email))
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .showImeAware()
    }

    private fun showLoginPolicyPicker() {
        val settings = securitySettings ?: return
        val modes = buildList {
            add(AuthenticationLoginMode.PASSWORD)
            if (settings.telegramLinked) add(AuthenticationLoginMode.TELEGRAM_LOGIN)
            add(AuthenticationLoginMode.PASSWORD_SECOND_FACTOR)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.security_login_policy)
            .setSingleChoiceItems(
                modes.map { getString(loginModeLabel(it)) }.toTypedArray(),
                modes.indexOf(settings.loginMode),
            ) { dialog, position ->
                dialog.dismiss()
                val mode = modes[position]
                if (mode == settings.loginMode) return@setSingleChoiceItems
                if (mode == AuthenticationLoginMode.PASSWORD_SECOND_FACTOR &&
                    AuthenticationSecurityPolicy.secondFactor(settings) == null
                ) {
                    Toast.makeText(this, R.string.security_second_factor_required, Toast.LENGTH_LONG).show()
                    return@setSingleChoiceItems
                }
                withSecurityProof(PendingSecurityAction(ACTION_LOGIN_POLICY, mode.name))
            }
            .show()
    }

    private fun regenerateRecoveryCodes() {
        withSecurityProof(PendingSecurityAction(ACTION_RECOVERY_CODES))
    }

    private fun withSecurityProof(action: PendingSecurityAction) {
        authenticationChallengeViewModel.pendingSecurityAction = action
        authenticationChallengeViewModel.securityFlowStage = STAGE_REAUTH_PROMPT
        showReauthenticationPrompt()
    }

    private fun showReauthenticationPrompt() {
        val password = TextInputEditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            setText(authenticationChallengeViewModel.reauthenticationPassword)
        }
        password.doAfterTextChanged { authenticationChallengeViewModel.reauthenticationPassword = it?.toString().orEmpty() }
        val layout = TextInputLayout(this).apply {
            hint = getString(R.string.security_reauthenticate_password)
            addView(password)
        }
        val recovery = MaterialCheckBox(this).apply {
            text = getString(R.string.login_use_recovery_code)
            isChecked = authenticationChallengeViewModel.useRecoveryCode
            setOnCheckedChangeListener { _, checked -> authenticationChallengeViewModel.useRecoveryCode = checked }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
            addView(layout)
            addView(recovery)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.security_reauthenticate)
            .setMessage(R.string.security_reauthenticate_message)
            .setView(content)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                authenticationChallengeViewModel.reauthenticationPassword = password.text?.toString().orEmpty()
                authenticationChallengeViewModel.useRecoveryCode = recovery.isChecked
                authenticationChallengeViewModel.securityFlowStage = STAGE_REAUTH
                lifecycleScope.launch {
                    resumeSecurityAction()
                }
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> abandonSecurityAction() }
            .setOnCancelListener { abandonSecurityAction() }
            .showImeAware()
    }

    private suspend fun resumeSecurityAction() {
        if (securityFlowRunning) return
        securityFlowRunning = true
        try {
            val action = authenticationChallengeViewModel.pendingSecurityAction ?: return
            val stage = authenticationChallengeViewModel.securityFlowStage
            when (stage) {
                STAGE_OTP_ENROLLMENT -> restoreOtpEnrollment()
                STAGE_RECOVERY_CODES -> authenticationChallengeViewModel.pendingRecoveryCodes?.let(::showRecoveryCodes)
                    ?: showUnknownSecurityAction()
                STAGE_DISPATCHING, STAGE_OTP_CONFIRM_DISPATCHING -> showUnknownSecurityAction()
                STAGE_TELEGRAM_BINDING, STAGE_EMAIL_BINDING -> {
                    val proof = authenticationChallengeViewModel.securityProof ?: return showUnknownSecurityAction()
                    runBindingChallenge(action, proof)
                }
                else -> {
                    val settings = securitySettings ?: authenticationChallengeGateway.securitySettings()
                        .getOrElse { showFailure(it); return }
                    securitySettings = settings
                    val password = authenticationChallengeViewModel.reauthenticationPassword
                    val recovery = authenticationChallengeViewModel.useRecoveryCode
                    AuthenticationChallengeDialog(
                        this,
                        authenticationChallengeGateway,
                        authenticationChallengeViewModel.controller,
                        authenticationChallengeViewModel,
                    ).run(
                        title = getString(R.string.security_reauthenticate),
                        useRecoveryCode = recovery,
                        restartWithFactor = { factor ->
                            authenticationChallengeGateway.beginReauthentication(password, factor, recovery)
                        },
                    ) {
                        authenticationChallengeGateway.beginReauthentication(
                            password,
                            settings.preferredFactor,
                            recovery,
                        )
                    }.onSuccess { completion ->
                        val proof = completion.securityProof
                        if (proof == null) {
                            authenticationChallengeViewModel.clearPendingSecurityAction()
                            renderCachedSettings()
                            showFailure(IllegalStateException(getString(R.string.auth_error)))
                        } else {
                            authenticationChallengeViewModel.securityProof = proof
                            performSecurityAction(action, proof, settings)
                        }
                    }.onFailure {
                        if (it is java.util.concurrent.CancellationException) {
                            abandonSecurityAction()
                        } else {
                            authenticationChallengeViewModel.clearPendingSecurityAction()
                            renderCachedSettings()
                            showFailure(it)
                        }
                    }
                }
            }
        } finally {
            securityFlowRunning = false
        }
    }

    private suspend fun performSecurityAction(
        action: PendingSecurityAction,
        proof: AuthenticationChallengeReference,
        settings: SecuritySettings,
    ) {
        when (action.kind) {
            ACTION_OTP_FACTOR -> {
                val factor = runCatching { AuthenticationFactor.valueOf(action.argument) }.getOrNull()
                if (factor == null) return clearAndReportUnknown()
                if (action.flag) {
                    authenticationChallengeViewModel.securityFlowStage = STAGE_DISPATCHING
                    authenticationChallengeGateway.enableOtpVerification(factor, proof)
                        .onSuccess { enrollment ->
                            if (factor == AuthenticationFactor.AUTHENTICATOR) showAuthenticatorEnrollment(enrollment, proof)
                            else showEmailEnrollment(proof)
                        }
                        .onFailure {
                            authenticationChallengeViewModel.clearPendingSecurityAction()
                            restoreSwitch(factor, false)
                            showFailure(it)
                        }
                } else {
                    authenticationChallengeViewModel.securityFlowStage = STAGE_DISPATCHING
                    authenticationChallengeGateway.disableOtpVerification(factor, proof)
                        .onSuccess {
                            authenticationChallengeViewModel.clearPendingSecurityAction()
                            loadSecuritySettings()
                        }
                        .onFailure {
                            authenticationChallengeViewModel.clearPendingSecurityAction()
                            restoreSwitch(factor, true)
                            showFailure(it)
                        }
                }
            }
            ACTION_TELEGRAM_OTP -> {
                authenticationChallengeViewModel.securityFlowStage = STAGE_DISPATCHING
                authenticationChallengeGateway.updateSecuritySettings(
                    proof,
                    AuthenticationSecurityPolicy.telegramOtp(settings, action.flag),
                ).onSuccess {
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    renderSecuritySettings(it)
                }.onFailure {
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    restoreSwitch(AuthenticationFactor.TELEGRAM, !action.flag)
                    showFailure(it)
                }
            }
            ACTION_TELEGRAM_BINDING -> if (settings.telegramLinked) {
                authenticationChallengeViewModel.securityFlowStage = STAGE_DISPATCHING
                authenticationChallengeGateway.unlinkTelegram(
                    proof,
                    AuthenticationSecurityPolicy.update(settings, telegramEnabled = false, telegramOtpEnabled = false),
                ).onSuccess {
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    renderSecuritySettings(it)
                }.onFailure {
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    showFailure(it)
                }
            } else {
                authenticationChallengeViewModel.securityFlowStage = STAGE_TELEGRAM_BINDING
                runBindingChallenge(action, proof)
            }
            ACTION_EMAIL_BINDING -> {
                authenticationChallengeViewModel.securityFlowStage = STAGE_EMAIL_BINDING
                runBindingChallenge(action, proof)
            }
            ACTION_LOGIN_POLICY -> {
                val mode = runCatching { AuthenticationLoginMode.valueOf(action.argument) }.getOrNull()
                    ?: return clearAndReportUnknown()
                val factor = when (mode) {
                    AuthenticationLoginMode.TELEGRAM_LOGIN -> AuthenticationFactor.TELEGRAM
                    AuthenticationLoginMode.PASSWORD_SECOND_FACTOR -> AuthenticationSecurityPolicy.secondFactor(settings)
                        ?: return clearAndReportSecondFactorMissing()
                    AuthenticationLoginMode.PASSWORD -> settings.preferredFactor
                }
                authenticationChallengeViewModel.securityFlowStage = STAGE_DISPATCHING
                authenticationChallengeGateway.updateSecuritySettings(
                    proof,
                    AuthenticationSecurityPolicy.update(settings, loginMode = mode, preferredFactor = factor),
                ).onSuccess {
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    renderSecuritySettings(it)
                }.onFailure {
                    authenticationChallengeViewModel.clearPendingSecurityAction()
                    showFailure(it)
                }
            }
            ACTION_RECOVERY_CODES -> {
                authenticationChallengeViewModel.securityFlowStage = STAGE_DISPATCHING
                authenticationChallengeGateway.generateRecoveryCodes(proof)
                    .onSuccess {
                        authenticationChallengeViewModel.pendingRecoveryCodes = it
                        authenticationChallengeViewModel.securityFlowStage = STAGE_RECOVERY_CODES
                        showRecoveryCodes(it)
                    }
                    .onFailure {
                        authenticationChallengeViewModel.clearPendingSecurityAction()
                        showFailure(it)
                    }
            }
            else -> clearAndReportUnknown()
        }
    }

    private suspend fun runBindingChallenge(action: PendingSecurityAction, proof: AuthenticationChallengeReference) {
        val isTelegram = action.kind == ACTION_TELEGRAM_BINDING
        AuthenticationChallengeDialog(
            this,
            authenticationChallengeGateway,
            authenticationChallengeViewModel.controller,
            authenticationChallengeViewModel,
        ).run(
            title = getString(if (isTelegram) R.string.security_link_telegram else R.string.security_bind_email),
        ) {
            if (isTelegram) authenticationChallengeGateway.beginTelegramBinding(proof)
            else authenticationChallengeGateway.beginEmailBinding(proof, action.argument)
        }.onSuccess {
            authenticationChallengeViewModel.clearPendingSecurityAction()
            loadSecuritySettings()
        }.onFailure {
            if (it is java.util.concurrent.CancellationException) {
                if (!isChangingConfigurations) authenticationChallengeViewModel.clearPendingSecurityAction()
            } else {
                authenticationChallengeViewModel.clearPendingSecurityAction()
                showFailure(it)
            }
        }
    }

    private fun restoreOtpEnrollment() {
        val proof = authenticationChallengeViewModel.securityProof ?: return showUnknownSecurityAction()
        when (authenticationChallengeViewModel.pendingOtpFactor) {
            AuthenticationFactor.AUTHENTICATOR -> authenticationChallengeViewModel.pendingOtpEnrollment
                ?.let { showAuthenticatorEnrollment(it, proof) } ?: showUnknownSecurityAction()
            AuthenticationFactor.EMAIL -> showEmailEnrollment(proof)
            else -> showUnknownSecurityAction()
        }
    }

    private fun showUnknownSecurityAction() {
        authenticationChallengeViewModel.clearPendingSecurityAction()
        Toast.makeText(this, R.string.security_action_result_unknown, Toast.LENGTH_LONG).show()
        loadSecuritySettings()
    }

    private fun clearAndReportUnknown() = showUnknownSecurityAction()

    private fun clearAndReportSecondFactorMissing() {
        authenticationChallengeViewModel.clearPendingSecurityAction()
        Toast.makeText(this, R.string.security_second_factor_required, Toast.LENGTH_LONG).show()
    }

    /** User backed out of a security step: drop it and put toggles back to the server state. */
    private fun abandonSecurityAction() {
        if (isChangingConfigurations) return
        authenticationChallengeViewModel.clearPendingSecurityAction()
        renderCachedSettings()
    }

    private fun renderCachedSettings() {
        securitySettings?.let(::renderSecuritySettings)
    }

    private fun restoreSwitch(factor: AuthenticationFactor, value: Boolean) {
        isUpdatingSwitch = true
        when (factor) {
            AuthenticationFactor.AUTHENTICATOR -> binding.switchTwoFactorApp.isChecked = value
            AuthenticationFactor.EMAIL -> binding.switchTwoFactorEmail.isChecked = value
            AuthenticationFactor.TELEGRAM -> binding.switchTwoFactorTelegram.isChecked = value
            AuthenticationFactor.NONE -> Unit
        }
        isUpdatingSwitch = false
    }

    private fun showRecoveryCodes(codes: List<String>) {
        authenticationChallengeViewModel.pendingRecoveryCodes = codes
        authenticationChallengeViewModel.securityFlowStage = STAGE_RECOVERY_CODES
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.security_recovery_codes_title)
            .setMessage(codes.joinToString("\n"))
            .setPositiveButton(android.R.string.ok, null)
            .create()
            .apply {
                setOnDismissListener {
                    if (!isChangingConfigurations) authenticationChallengeViewModel.clearPendingSecurityAction()
                }
                show()
            }
    }

    private fun loginModeLabel(mode: AuthenticationLoginMode): Int = when (mode) {
        AuthenticationLoginMode.PASSWORD -> R.string.login_mode_password
        AuthenticationLoginMode.TELEGRAM_LOGIN -> R.string.login_mode_telegram
        AuthenticationLoginMode.PASSWORD_SECOND_FACTOR -> R.string.login_mode_password_factor
    }

    private fun showFailure(error: Throwable) {
        Toast.makeText(this, error.message ?: getString(R.string.auth_error), Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val STATE_SECURITY_ACTION = "security_action_pending"
        const val STATE_CHALLENGE_ACTIVE = "security_challenge_active"
        const val ACTION_OTP_FACTOR = "otp_factor"
        const val ACTION_TELEGRAM_OTP = "telegram_otp"
        const val ACTION_TELEGRAM_BINDING = "telegram_binding"
        const val ACTION_EMAIL_BINDING = "email_binding"
        const val ACTION_LOGIN_POLICY = "login_policy"
        const val ACTION_RECOVERY_CODES = "recovery_codes"
        const val STAGE_REAUTH_PROMPT = "reauth_prompt"
        const val STAGE_REAUTH = "reauth"
        const val STAGE_DISPATCHING = "dispatching"
        const val STAGE_TELEGRAM_BINDING = "telegram_binding"
        const val STAGE_EMAIL_BINDING = "email_binding"
        const val STAGE_OTP_ENROLLMENT = "otp_enrollment"
        const val STAGE_OTP_CONFIRM_DISPATCHING = "otp_confirm_dispatching"
        const val STAGE_RECOVERY_CODES = "recovery_codes"
    }
}
