package com.barkfluff.client

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.auth.AuthenticationChallengeDialog
import com.barkfluff.client.auth.AuthenticationChallengeViewModel
import com.barkfluff.client.auth.TransientSecretViewModel
import com.barkfluff.client.databinding.ActivityResetPasswordBinding
import com.barkfluff.client.domain.gateway.AuthenticationChallengeGateway
import com.google.android.material.color.MaterialColors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Экран восстановления/сброса пароля
 * Challenge confirmation → новый пароль → успех.
 */
@AndroidEntryPoint
class ResetPasswordActivity : AppCompatActivity() {

    private lateinit var binding: ActivityResetPasswordBinding
    private val authenticationChallengeViewModel: AuthenticationChallengeViewModel by viewModels()
    private val transientSecrets: TransientSecretViewModel by viewModels()
    @javax.inject.Inject lateinit var authenticationChallengeGateway: AuthenticationChallengeGateway

    private var currentStep = 1
    private var isLoading = false

    companion object {
        private const val TAG = "ResetPasswordActivity"
        private const val CONTENT_TOP_PADDING_DP = 16
        private const val FOOTER_BOTTOM_PADDING_DP = 18
        private const val STATE_LOGIN = "reset_login"
        private const val STATE_CHALLENGE_ACTIVE = "reset_challenge_active"
    }

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()

    private data class StrengthTier(
        val labelRes: Int,
        val containerColor: Int,
        val contentColor: Int,
        val litSegmentColor: Int
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityResetPasswordBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Edge-to-edge: инсеты на contentPanel, а не на корень — иначе декоративный круг
        // обрезается по нижней границе статус-бара вместо того чтобы уходить за край.
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentPanel) { v, insets ->
            v.updatePadding(
                top = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
                    + CONTENT_TOP_PADDING_DP.dpToPx()
            )
            insets
        }

        // Нижние инсеты — на подвале с CTA: он прижат к низу и первым упирается
        // в жестовый бар и клавиатуру.
        ViewCompat.setOnApplyWindowInsetsListener(binding.footer) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(
                bottom = maxOf(systemBars.bottom, ime.bottom) + FOOTER_BOTTOM_PADDING_DP.dpToPx()
            )
            insets
        }

        setupClickListeners()
        setupInputFields()
        setupPasswordWatchers()
        if (authenticationChallengeViewModel.wasRestoredAfterProcessDeath) transientSecrets.clear()
        binding.newPasswordEditText.setText(transientSecrets.primary)
        binding.confirmPasswordEditText.setText(transientSecrets.confirmation)
        savedInstanceState?.getString(STATE_LOGIN)?.let(binding.emailEditText::setText)
        if (authenticationChallengeViewModel.recoveryProof == null) {
            updateProgressUi(1)
            val login = binding.emailEditText.text?.toString()?.trim().orEmpty()
            if (savedInstanceState?.getBoolean(STATE_CHALLENGE_ACTIVE) == true &&
                authenticationChallengeViewModel.hasActiveChallenge && login.isNotEmpty()
            ) {
                beginPasswordRecovery(login)
            }
        } else {
            goToStep(2)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_LOGIN, binding.emailEditText.text?.toString().orEmpty())
        outState.putBoolean(STATE_CHALLENGE_ACTIVE, authenticationChallengeViewModel.hasActiveChallenge)
        super.onSaveInstanceState(outState)
    }

    private fun setupClickListeners() {
        // Шаг 1: Запуск challenge восстановления
        binding.sendCodeButton.setOnClickListener {
            val input = binding.emailEditText.text?.toString()?.trim() ?: ""
            if (input.isEmpty()) {
                showError(getString(R.string.reset_error_empty_login))
                return@setOnClickListener
            }

            beginPasswordRecovery(input)
        }

        binding.backToLoginLink.setOnClickListener { navigateToLogin() }

        // Шаг 2: Сохранение нового пароля
        binding.savePasswordButton.setOnClickListener {
            val newPassword = binding.newPasswordEditText.text?.toString() ?: ""
            val confirmPassword = binding.confirmPasswordEditText.text?.toString() ?: ""

            if (newPassword.isEmpty()) {
                showError(getString(R.string.reset_error_password_empty))
                return@setOnClickListener
            }

            if (newPassword.length < 8) {
                showError(getString(R.string.reset_error_password_too_short))
                return@setOnClickListener
            }

            if (newPassword != confirmPassword) {
                showError(getString(R.string.reset_error_password_mismatch))
                return@setOnClickListener
            }

            saveNewPassword(newPassword)
        }

        // Кнопка назад к входу (экран успеха)
        binding.backToLoginButton.setOnClickListener { navigateToLogin() }
    }

    private fun navigateToLogin() {
        val intent = Intent(this, LoginActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        startActivity(intent)
        finish()
    }

    private fun setupInputFields() {
        listOf(
            binding.emailEditText,
            binding.newPasswordEditText,
            binding.confirmPasswordEditText
        ).forEach { field ->
            field.gravity = Gravity.CENTER_VERTICAL
            field.setPaddingRelative(field.paddingStart, 0, field.paddingEnd, 0)
        }

        binding.emailEditText.doAfterTextChanged { input ->
            binding.sendCodeButton.isEnabled = !isLoading && !input.isNullOrBlank()
        }
        binding.sendCodeButton.isEnabled =
            !isLoading && !binding.emailEditText.text.isNullOrBlank()
    }

    private fun setupPasswordWatchers() {
        binding.newPasswordEditText.doAfterTextChanged {
            transientSecrets.primary = it?.toString().orEmpty()
            updatePasswordStrengthUi(it?.toString() ?: "")
            updateConfirmPasswordMatchUi()
        }
        binding.confirmPasswordEditText.doAfterTextChanged {
            transientSecrets.confirmation = it?.toString().orEmpty()
            updateConfirmPasswordMatchUi()
        }
        // Custom endIcon у TextInputLayout виден по умолчанию, а XML-атрибута видимости нет —
        // гасим галочку «пароли совпали» до первого ввода.
        updateConfirmPasswordMatchUi()
    }

    /**
     * Чистый подсчёт очков силы пароля — по образцу RegisterActivity.updatePasswordStrength()
     * (RegisterActivity.kt:650), но тиры/цвета сознательно не переиспользуются:
     * там hardcoded android.R.color.holo_*, здесь — dynamic color + success-роли.
     */
    private fun computeStrengthScore(pwd: String): Int {
        var score = 0
        if (pwd.length >= 8) score += 20
        if (pwd.any { it.isUpperCase() }) score += 20
        if (pwd.any { it.isLowerCase() }) score += 20
        if (pwd.any { it.isDigit() }) score += 20
        if (pwd.any { !it.isLetterOrDigit() }) score += 20
        return score
    }

    private fun updatePasswordStrengthUi(pwd: String) {
        if (pwd.isEmpty()) {
            binding.strengthContainer.visibility = View.GONE
            return
        }
        binding.strengthContainer.visibility = View.VISIBLE

        val score = computeStrengthScore(pwd)
        val litSegments = ((score * 4) / 100).coerceIn(1, 4)

        val tier = when {
            score < 40 -> StrengthTier(
                R.string.reset_strength_weak,
                MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorErrorContainer),
                MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnErrorContainer),
                MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorError)
            )
            score < 60 -> StrengthTier(
                R.string.reset_strength_medium,
                MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHighest),
                MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface),
                MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
            )
            score < 80 -> StrengthTier(
                R.string.reset_strength_good,
                MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHighest),
                MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface),
                MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
            )
            else -> StrengthTier(
                R.string.reset_strength_strong,
                getColor(R.color.success_container),
                getColor(R.color.on_success_container),
                getColor(R.color.success)
            )
        }

        binding.strengthContainer.backgroundTintList = ColorStateList.valueOf(tier.containerColor)
        binding.strengthIcon.imageTintList = ColorStateList.valueOf(tier.contentColor)
        binding.strengthLabel.setTextColor(tier.contentColor)
        binding.strengthLabel.text = getString(tier.labelRes)

        val trackColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val segments = listOf(
            binding.strengthSegment1, binding.strengthSegment2,
            binding.strengthSegment3, binding.strengthSegment4
        )
        segments.forEachIndexed { i, segment ->
            segment.backgroundTintList = ColorStateList.valueOf(if (i < litSegments) tier.litSegmentColor else trackColor)
        }
    }

    private fun updateConfirmPasswordMatchUi() {
        val newPassword = binding.newPasswordEditText.text?.toString() ?: ""
        val confirmPassword = binding.confirmPasswordEditText.text?.toString() ?: ""
        binding.confirmPasswordInputLayout.isEndIconVisible =
            confirmPassword.isNotEmpty() && confirmPassword == newPassword
    }

    private fun beginPasswordRecovery(login: String) {
        hideError()
        setLoading(true)

        lifecycleScope.launch {
            val result = AuthenticationChallengeDialog(
                this@ResetPasswordActivity,
                authenticationChallengeGateway,
                authenticationChallengeViewModel.controller,
                authenticationChallengeViewModel,
            ).run(title = getString(R.string.reset_password_title)) {
                authenticationChallengeGateway.beginPasswordRecovery(login)
            }
            setLoading(false)

            result.onSuccess { completion ->
                authenticationChallengeViewModel.recoveryProof = completion.securityProof
                if (authenticationChallengeViewModel.recoveryProof == null) {
                    showError(getString(R.string.auth_error))
                } else {
                    goToStep(2)
                }
            }.onFailure { failure ->
                if (failure !is java.util.concurrent.CancellationException) {
                    showError(failure.message ?: getString(R.string.auth_error))
                }
            }
        }
    }

    private fun saveNewPassword(newPassword: String) {
        val proof = authenticationChallengeViewModel.recoveryProof ?: run {
            showError(getString(R.string.auth_challenge_expired))
            return
        }
        hideError()
        setLoading(true)

        lifecycleScope.launch {
            val result = authenticationChallengeGateway.setRecoveredPassword(proof, newPassword)
            setLoading(false)

            if (result.isSuccess) {
                transientSecrets.clear()
                authenticationChallengeViewModel.recoveryProof = null
                goToStep(3) // Экран успеха
            } else {
                showError(getString(R.string.reset_error_generic, result.exceptionOrNull()?.message))
            }
        }
    }

    private fun goToStep(step: Int) {
        currentStep = step

        binding.step1Card.visibility = if (step == 1) View.VISIBLE else View.GONE
        binding.step3Card.visibility = if (step == 2) View.VISIBLE else View.GONE
        binding.successContainer.visibility = if (step == 3) View.VISIBLE else View.GONE

        binding.footerStep1.visibility = if (step == 1) View.VISIBLE else View.GONE
        binding.savePasswordButton.visibility = if (step == 2) View.VISIBLE else View.GONE
        binding.backToLoginButton.visibility = if (step == 3) View.VISIBLE else View.GONE

        when (step) {
            1 -> {
                binding.subtitleText.text = getString(R.string.reset_password_subtitle)
            }
            2 -> {
                binding.subtitleText.visibility = View.GONE
            }
            3 -> {
                binding.headerIconCard.visibility = View.GONE
                binding.progressContainer.visibility = View.GONE
                binding.segmentBarRow.visibility = View.GONE
                binding.titleText.visibility = View.GONE
                binding.subtitleText.visibility = View.GONE
            }
        }

        if (step in 1..2) {
            updateProgressUi(step)
        }
    }

    private fun updateProgressUi(step: Int) {
        binding.stepNumberText.text = String.format("%02d", step)
        binding.headerIcon.setImageResource(
            when (step) {
                1 -> R.drawable.icon_lock
                else -> R.drawable.icon_password
            }
        )
        binding.headerIcon.imageTintList = ColorStateList.valueOf(
            MaterialColors.getColor(
                binding.headerIconCard,
                com.google.android.material.R.attr.colorOnPrimary
            )
        )

        val activeColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val trackColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val segments = listOf(binding.segment1, binding.segment2)
        segments.forEachIndexed { i, segment ->
            segment.backgroundTintList = ColorStateList.valueOf(if (i < step) activeColor else trackColor)
        }
    }

    private fun setLoading(loading: Boolean) {
        isLoading = loading
        binding.loadingProgress.visibility = if (loading) View.VISIBLE else View.GONE
        binding.sendCodeButton.isEnabled =
            !loading && !binding.emailEditText.text.isNullOrBlank()
        binding.savePasswordButton.isEnabled = !loading
    }

    private fun showError(message: String) {
        binding.errorText.text = message
        binding.errorText.visibility = View.VISIBLE
    }

    private fun hideError() {
        binding.errorText.visibility = View.GONE
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }
}
