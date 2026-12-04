package com.barkfluff.client

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.data.ClientColors
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.auth.AuthenticationChallengeDialog
import com.barkfluff.client.auth.AuthenticationChallengeErrorException
import com.barkfluff.client.auth.AuthenticationChallengeViewModel
import com.barkfluff.client.auth.TransientSecretViewModel
import com.barkfluff.client.databinding.ActivityLoginBinding
import com.barkfluff.client.domain.gateway.AuthenticationChallengeGateway
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import com.barkfluff.client.domain.model.AuthSession
import com.barkfluff.client.domain.model.AuthenticationFactor
import com.barkfluff.client.domain.model.AuthenticationErrorCodes
import com.barkfluff.client.domain.model.AuthenticationLoginMode
import com.barkfluff.client.domain.model.SignInRequest
import com.barkfluff.client.grpc.GrpcClientRegistry
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.security.AppLockStore
import com.barkfluff.client.utils.applySpringPress
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import com.google.android.material.color.DynamicColors
import dagger.hilt.android.AndroidEntryPoint
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import java.util.regex.Pattern

/**
 * Экран авторизации
 * Аналог Login.xaml из WPF клиента
 */
@AndroidEntryPoint
class LoginActivity : AppCompatActivity() {

    private enum class SignInStage {
        IDENTIFIER,
        PASSWORD,
        TELEGRAM_CHALLENGE,
    }

    companion object {
        private const val TAG = "LoginActivity"
        private val USERNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9._]{3,}$")
        private val EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
        private const val MIN_PASSWORD_LENGTH = 6
        private const val MEDIUM_WINDOW_MIN_WIDTH_DP = 600
        const val EXTRA_ACCOUNT_RESTRICTION_NOTICE = "account_restriction_notice"
        private const val STATE_SIGN_IN_STAGE = "login_sign_in_stage"
        private const val STATE_LOGIN_MODE = "login_mode"
        private const val STATE_LOGIN_IDENTIFIER = "login_identifier"
        private const val STATE_USE_RECOVERY_CODE = "login_use_recovery_code"
        private const val STATE_CHALLENGE_ACTIVE = "login_challenge_active"
        /** Отступы hero-блока; складываются с системными инсетами. */
        private const val LOGIN_TOP_PADDING_DP = 20
        private const val LOGIN_BOTTOM_PADDING_DP = 16
    }

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()

    private lateinit var binding: ActivityLoginBinding
    private lateinit var globalParam: GlobalParam
    private val authenticationChallengeViewModel: AuthenticationChallengeViewModel by viewModels()
    private val transientSecrets: TransientSecretViewModel by viewModels()
    @javax.inject.Inject lateinit var authGateway: AuthGateway
    @javax.inject.Inject lateinit var authenticationChallengeGateway: AuthenticationChallengeGateway
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var userSettingsGateway: UserSettingsGateway
    @javax.inject.Inject lateinit var clientRegistry: GrpcClientRegistry

    private var isLoading = false
    private var identityErrorVisible = false
    private var selectedLoginMode = AuthenticationLoginMode.PASSWORD
    private var signInStage = SignInStage.IDENTIFIER
    private var signInGeneration = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        savedInstanceState?.let { state ->
            selectedLoginMode = state.getString(STATE_LOGIN_MODE)?.let { value ->
                runCatching { AuthenticationLoginMode.valueOf(value) }.getOrDefault(AuthenticationLoginMode.PASSWORD)
            } ?: AuthenticationLoginMode.PASSWORD
            val restoredStage = state.getString(STATE_SIGN_IN_STAGE)?.let { value ->
                runCatching { SignInStage.valueOf(value) }.getOrDefault(SignInStage.IDENTIFIER)
            } ?: SignInStage.IDENTIFIER
            signInStage = if (authenticationChallengeViewModel.wasRestoredAfterProcessDeath) {
                SignInStage.IDENTIFIER
            } else {
                restoredStage
            }
        }

        applyAdaptiveContentWidth()
        globalParam = GlobalParam(this)
        renderNodeSummary()

        // Edge-to-edge: инсеты на contentPanel, а не на корень — иначе декоративный круг
        // обрезается по нижней границе статус-бара вместо того чтобы уходить за край.
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentPanel) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(
                top = systemBars.top + LOGIN_TOP_PADDING_DP.dpToPx(),
                bottom = maxOf(systemBars.bottom, ime.bottom) + LOGIN_BOTTOM_PADDING_DP.dpToPx()
            )
            keepLoginButtonAboveKeyboard()
            insets
        }
        // Шаг пароля появляется уже при открытой клавиатуре: высота формы меняется без новых insets.
        binding.contentPanel.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) keepLoginButtonAboveKeyboard()
        }

        // Загружаем внешний IP-адрес асинхронно
        lifecycleScope.launch {
            GlobalParam.loadIpAddress(globalParam.sharedPreferences)
        }

        initIdentityClient()
        setupClickListeners()
        setupLoginFields()
        if (authenticationChallengeViewModel.wasRestoredAfterProcessDeath) transientSecrets.clear()
        binding.passwordEditText.setText(transientSecrets.primary)
        savedInstanceState?.let { state ->
            binding.usernameEditText.setText(state.getString(STATE_LOGIN_IDENTIFIER).orEmpty())
            binding.recoveryCodeCheckBox.isChecked = state.getBoolean(STATE_USE_RECOVERY_CODE)
        }
        if (savedInstanceState?.getBoolean(STATE_CHALLENGE_ACTIVE) == true &&
            !authenticationChallengeViewModel.wasRestoredAfterProcessDeath &&
            authenticationChallengeViewModel.hasActiveChallenge &&
            signInStage != SignInStage.IDENTIFIER
        ) {
            val login = binding.usernameEditText.text?.toString()?.trim().orEmpty()
            if (login.isNotEmpty()) {
                setLoadingState(true)
                val generation = ++signInGeneration
                lifecycleScope.launch {
                    runSignInChallenge(
                        generation,
                        login,
                        if (selectedLoginMode == AuthenticationLoginMode.TELEGRAM_LOGIN) "" else transientSecrets.primary,
                        selectedLoginMode,
                    )
                }
            }
        }
        intent.getStringExtra(EXTRA_ACCOUNT_RESTRICTION_NOTICE)?.let(::showError)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SIGN_IN_STAGE, signInStage.name)
        outState.putString(STATE_LOGIN_MODE, selectedLoginMode.name)
        outState.putString(STATE_LOGIN_IDENTIFIER, binding.usernameEditText.text?.toString().orEmpty())
        outState.putBoolean(STATE_USE_RECOVERY_CODE, binding.recoveryCodeCheckBox.isChecked)
        outState.putBoolean(STATE_CHALLENGE_ACTIVE, authenticationChallengeViewModel.hasActiveChallenge)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        renderNodeSummary()
    }

    /** На широких окнах ограничиваем форму 600dp и сохраняем читаемую длину строки. */
    private fun applyAdaptiveContentWidth() {
        if (resources.configuration.screenWidthDp < MEDIUM_WINDOW_MIN_WIDTH_DP) return

        val sideMarginPx = resources.getDimensionPixelSize(R.dimen.server_medium_window_margin)
        val maxContentWidthPx = resources.getDimensionPixelSize(R.dimen.server_content_max_width)
        val availableWidthPx = resources.configuration.screenWidthDp.dpToPx()
        val contentWidthPx = minOf(maxContentWidthPx, availableWidthPx - sideMarginPx * 2)
        if (contentWidthPx <= 0) return

        val layoutParams = binding.contentPanel.layoutParams as? FrameLayout.LayoutParams
            ?: return
        layoutParams.width = contentWidthPx
        layoutParams.gravity = Gravity.CENTER_HORIZONTAL
        binding.contentPanel.layoutParams = layoutParams
    }

    private fun renderNodeSummary() {
        val nodeName = globalParam.serverName.trim()
        val nodeAddress = globalParam.socketBeacon.ifBlank { globalParam.socketIdentity }.trim()

        binding.nodeSummaryText.text = nodeName.ifBlank {
            nodeAddress.ifBlank { getString(R.string.login_node_not_selected) }
        }
        if (nodeName.isNotBlank() && nodeAddress.isNotBlank()) {
            binding.nodeSummaryAddress.text = nodeAddress
            binding.nodeSummaryAddress.visibility = View.VISIBLE
        } else {
            binding.nodeSummaryAddress.visibility = View.GONE
        }
    }

    private fun initIdentityClient() {
        val identityAddress = globalParam.socketIdentity
        if (identityAddress.isBlank()) {
            showIdentityError(getString(R.string.login_identity_address_missing))
            return
        }

        // Identity остается анонимным до входа, но reset-password требует метаданные устройства.
        val result = authGateway.createIdentity(identityAddress, includeDeviceInfo = true)
        if (result.isFailure) {
            showIdentityError(getString(R.string.login_identity_connection_failed))
            Log.e(TAG, "Failed to create identity client", result.exceptionOrNull())
        }
    }

    private fun setupClickListeners() {
        binding.loginButton.applySpringPress()
        binding.loginButton.setOnClickListener {
            performLogin()
        }

        binding.changeLoginButton.setOnClickListener { changeLogin() }

        binding.changeServerLink.setOnClickListener {
            navigateToSelectServer()
        }

        binding.retryIdentityButton.setOnClickListener {
            hideError()
            initIdentityClient()
        }

        binding.registerButton.setOnClickListener {
            navigateToRegister()
        }

        binding.forgotPasswordLink.setOnClickListener {
            val intent = Intent(this, ResetPasswordActivity::class.java)
            startActivity(intent)
        }
    }

    private fun setupLoginFields() {
        binding.usernameEditText.apply {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(paddingStart, 0, paddingEnd, 0)
        }
        binding.passwordEditText.apply {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(paddingStart, 0, paddingEnd, 0)
        }

        binding.usernameEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                binding.usernameInputLayout.error = null
                clearErrorIfNotIdentity()
            }
        })

        binding.passwordEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                transientSecrets.primary = s?.toString().orEmpty()
                binding.passwordInputLayout.error = null
                clearErrorIfNotIdentity()
            }
        })

        binding.usernameEditText.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_NEXT ||
                actionId == EditorInfo.IME_ACTION_GO ||
                isEnterKey(event)
            ) {
                if (signInStage == SignInStage.IDENTIFIER) performLogin()
                else binding.passwordEditText.requestFocus()
                true
            } else {
                false
            }
        }

        binding.passwordEditText.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE || isEnterKey(event)) {
                performLogin()
                true
            } else {
                false
            }
        }

        renderSignInStage()
    }

    private fun isEnterKey(event: KeyEvent?): Boolean {
        return event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
    }

    private fun performLogin() {
        if (isLoading) return
        when (signInStage) {
            SignInStage.IDENTIFIER -> resolveSignIn()
            SignInStage.PASSWORD,
            SignInStage.TELEGRAM_CHALLENGE,
            -> beginResolvedSignIn()
        }
    }

    private fun resolveSignIn(preserveMessage: Boolean = false) {
        if (isLoading) return
        if (!preserveMessage) {
            clearErrorIfNotIdentity()
            binding.usernameInputLayout.error = null
        }

        val login = binding.usernameEditText.text.toString().trim()
        if (!validateLogin(login)) {
            focusFirstInvalidField(loginValid = false, passwordValid = true)
            return
        }

        if (binding.usernameEditText.text.toString() != login) binding.usernameEditText.setText(login)
        hideKeyboard()
        val generation = ++signInGeneration
        setLoadingState(true)

        lifecycleScope.launch {
            val result = authenticationChallengeGateway.resolveSignIn(login)
            if (generation != signInGeneration) return@launch

            result.onSuccess { resolution ->
                if (resolution.errorCode == AuthenticationErrorCodes.ACCOUNT_NOT_FOUND) {
                    setLoadingState(false)
                    showAccountNotFound()
                    return@onSuccess
                }
                if (resolution.errorCode.isNotBlank()) {
                    setLoadingState(false)
                    showError(getString(R.string.auth_error))
                    return@onSuccess
                }

                val resolvedMode = resolution.loginMode
                if (resolvedMode == null) {
                    setLoadingState(false)
                    showError(getString(R.string.auth_error))
                    return@onSuccess
                }

                selectedLoginMode = resolvedMode
                if (preserveMessage) {
                    signInStage = SignInStage.IDENTIFIER
                    setLoadingState(false)
                    binding.usernameEditText.requestFocus()
                    return@onSuccess
                }

                binding.passwordEditText.text?.clear()
                binding.recoveryCodeCheckBox.isChecked = false
                if (selectedLoginMode == AuthenticationLoginMode.TELEGRAM_LOGIN) {
                    signInStage = SignInStage.TELEGRAM_CHALLENGE
                    renderSignInStage()
                    runSignInChallenge(generation, login, "", selectedLoginMode)
                } else {
                    signInStage = SignInStage.PASSWORD
                    setLoadingState(false)
                    focusPassword()
                }
            }.onFailure { failure ->
                setLoadingState(false)
                showError(
                    if (failure.isUnimplementedRpc()) getString(R.string.login_server_update_required)
                    else failure.message ?: getString(R.string.auth_error),
                )
            }
        }
    }

    private fun beginResolvedSignIn() {
        if (isLoading) return

        val login = binding.usernameEditText.text.toString().trim()
        val loginValid = validateLogin(login)
        val password = binding.passwordEditText.text.toString()
        val passwordValid = selectedLoginMode == AuthenticationLoginMode.TELEGRAM_LOGIN || validatePassword(password)
        if (!loginValid || !passwordValid) {
            focusFirstInvalidField(loginValid, passwordValid)
            return
        }

        hideKeyboard()
        val generation = ++signInGeneration
        setLoadingState(true)
        lifecycleScope.launch {
            runSignInChallenge(generation, login, password, selectedLoginMode)
        }
    }

    private suspend fun runSignInChallenge(
        generation: Long,
        login: String,
        password: String,
        loginMode: AuthenticationLoginMode,
    ) {
        val useRecoveryCode = loginMode == AuthenticationLoginMode.PASSWORD_SECOND_FACTOR &&
            binding.recoveryCodeCheckBox.isChecked
        val initialFactor = if (loginMode == AuthenticationLoginMode.TELEGRAM_LOGIN) {
            AuthenticationFactor.TELEGRAM
        } else {
            AuthenticationFactor.NONE
        }

        fun request(factor: AuthenticationFactor) = SignInRequest(
            login = login,
            password = password,
            loginMode = loginMode,
            factor = factor,
            useRecoveryCode = useRecoveryCode,
            reportLoginModeMismatch = true,
        )

        val result = AuthenticationChallengeDialog(
            this,
            authenticationChallengeGateway,
            authenticationChallengeViewModel.controller,
            authenticationChallengeViewModel,
        ).run(
            title = getString(R.string.login_2fa_title),
            useRecoveryCode = useRecoveryCode,
            restartWithFactor = { factor -> authenticationChallengeGateway.beginSignIn(request(factor)) },
        ) {
            authenticationChallengeGateway.beginSignIn(request(initialFactor))
        }

        if (generation != signInGeneration) return
        setLoadingState(false)
        result.onSuccess { completion ->
            completion.session?.let(::handleCompletedSession)
                ?: showError(getString(R.string.auth_error))
        }.onFailure { failure ->
            when {
                failure is AuthenticationChallengeErrorException &&
                    failure.errorCode == AuthenticationErrorCodes.ACCOUNT_NOT_FOUND ->
                    showAccountNotFound()
                failure is AuthenticationChallengeErrorException &&
                    failure.errorCode == AuthenticationErrorCodes.LOGIN_MODE_DISABLED ->
                    handleLoginModeMismatch()
                failure is AuthenticationChallengeErrorException &&
                    failure.errorCode in setOf(
                        AuthenticationErrorCodes.ACCOUNT_BLOCKED,
                        AuthenticationErrorCodes.ACCOUNT_PENDING_DELETION,
                    ) -> resetSignInFlow(clearError = true)
                failure is java.util.concurrent.CancellationException -> Unit
                else -> showError(failure.message ?: getString(R.string.auth_error))
            }
        }
    }

    private fun changeLogin() {
        resetSignInFlow(clearError = true)
        binding.usernameEditText.requestFocus()
        showKeyboard(binding.usernameEditText)
    }

    private fun handleLoginModeMismatch() {
        resetSignInFlow(clearError = true)
        showError(getString(R.string.login_mode_changed))
        resolveSignIn(preserveMessage = true)
    }

    private fun showAccountNotFound() {
        resetSignInFlow(clearError = true)
        binding.usernameInputLayout.error = getString(R.string.login_account_not_found)
        binding.usernameEditText.requestFocus()
        showKeyboard(binding.usernameEditText)
    }

    private fun resetSignInFlow(clearError: Boolean) {
        signInGeneration++
        signInStage = SignInStage.IDENTIFIER
        selectedLoginMode = AuthenticationLoginMode.PASSWORD
        binding.passwordEditText.text?.clear()
        transientSecrets.clear()
        binding.passwordInputLayout.error = null
        binding.recoveryCodeCheckBox.isChecked = false
        if (clearError) {
            hideError()
            binding.usernameInputLayout.error = null
        }
        setLoadingState(false)
    }

    private fun renderSignInStage() {
        val identifierStage = signInStage == SignInStage.IDENTIFIER
        val passwordStage = signInStage == SignInStage.PASSWORD
        val canEditLogin = identifierStage && !isLoading

        binding.usernameEditText.isEnabled = !isLoading
        binding.usernameEditText.isFocusable = canEditLogin
        binding.usernameEditText.isFocusableInTouchMode = canEditLogin
        binding.usernameEditText.isClickable = canEditLogin
        binding.usernameEditText.imeOptions = if (identifierStage) EditorInfo.IME_ACTION_GO else EditorInfo.IME_ACTION_NEXT
        binding.changeLoginButton.visibility = if (identifierStage) View.GONE else View.VISIBLE
        binding.changeLoginButton.isEnabled = !isLoading
        binding.passwordLabel.visibility = if (passwordStage) View.VISIBLE else View.GONE
        binding.passwordInputLayout.visibility = if (passwordStage) View.VISIBLE else View.GONE
        binding.passwordEditText.isEnabled = passwordStage && !isLoading
        binding.recoveryCodeCheckBox.visibility = if (
            passwordStage && selectedLoginMode == AuthenticationLoginMode.PASSWORD_SECOND_FACTOR
        ) View.VISIBLE else View.GONE
        binding.recoveryCodeCheckBox.isEnabled = !isLoading
        binding.forgotPasswordLink.visibility = if (passwordStage) View.VISIBLE else View.GONE
        binding.forgotPasswordLink.isEnabled = !isLoading
        binding.loginButton.text = when {
            isLoading -> ""
            passwordStage -> getString(R.string.btn_login)
            else -> getString(R.string.login_flow_continue)
        }
        binding.loginButton.icon = if (isLoading) null else getDrawable(R.drawable.icon_arrow_right)
        binding.loginButton.isEnabled = !isLoading
        if (!passwordStage) binding.passwordInputLayout.error = null
    }

    private fun focusPassword() {
        binding.passwordEditText.requestFocus()
        showKeyboard(binding.passwordEditText)
    }

    /** При открытой клавиатуре прокручивает форму так, чтобы кнопка входа была видна. */
    private fun keepLoginButtonAboveKeyboard() {
        val panel = binding.contentPanel
        panel.post {
            val insets = ViewCompat.getRootWindowInsets(panel) ?: return@post
            if (!insets.isVisible(WindowInsetsCompat.Type.ime())) return@post
            val scroll = panel.parent as? androidx.core.widget.NestedScrollView ?: return@post
            val button = binding.loginButton
            if (!button.isShown) return@post
            val rect = android.graphics.Rect(0, 0, button.width, button.height)
            scroll.offsetDescendantRectToMyCoords(button, rect)
            // rect — в координатах содержимого ScrollView (с учётом текущей прокрутки).
            val visibleBottom = scroll.height - panel.paddingBottom
            val overflow = rect.bottom - visibleBottom
            if (overflow > 0) scroll.smoothScrollBy(0, overflow)
        }
    }

    private fun showKeyboard(target: View) {
        target.post {
            val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            inputMethodManager.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun Throwable.isUnimplementedRpc(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            when (current) {
                is StatusException -> if (current.status.code == Status.Code.UNIMPLEMENTED) return true
                is StatusRuntimeException -> if (current.status.code == Status.Code.UNIMPLEMENTED) return true
            }
            current = current.cause
        }
        return false
    }

    private fun handleCompletedSession(session: AuthSession) {
        lifecycleScope.launch {
                    val mediaActivationAttempt = MediaSessionGate.captureActivationAttempt()
                    var sessionValidated = false
                    // Сохраняем токены
                    AppLockStore(this@LoginActivity).beginNewSession()
                    globalParam.accessToken = session.accessToken
                    globalParam.refreshToken = session.refreshToken
                    globalParam.accessTokenExpiration = session.accessTokenExpiration
                    globalParam.refreshTokenExpiration = session.refreshTokenExpiration

                    // Создаем Users клиент для загрузки данных пользователя
                    val usersAddress = globalParam.socketUsers
                    if (usersAddress.isNotBlank()) {
                        val usersResult = clientRegistry.createUsersClient(usersAddress, this@LoginActivity, includeDeviceInfo = true)
                        if (usersResult.isSuccess) {
                            // Загружаем профиль и синхронизируемые настройки параллельно.
                            val userSettingsDeferred = async { userSettingsGateway.syncedChatBackgrounds() }
                            val userDataResult = userProfileGateway.currentUser()
                            if (userDataResult.isSuccess) {
                                val userData = userDataResult.getOrNull()
                                if (userData != null) {
                                    Log.d(TAG, "Login: userData.userId=${userData.userId}, profilePictureFileId='${userData.profilePictureFileId}', profilePicturePreviewFileId='${userData.profilePicturePreviewFileId}'")

                                    globalParam.userId = userData.userId
                                    globalParam.userName = userData.username
                                    globalParam.firstName = userData.firstName
                                    globalParam.lastName = userData.lastName
                                    globalParam.description = userData.bio
                                    globalParam.pictureUrl = userData.profilePictureUrl
                                    globalParam.pictureId = userData.profilePictureUrl
                                    globalParam.pictureFileId = userData.profilePictureFileId
                                    globalParam.picturePreviewFileId = userData.profilePicturePreviewFileId
                                    globalParam.picturePreviewUrl = userData.profilePicturePreviewUrl
                                    globalParam.profilePictureUrl = userData.profilePictureUrl
                                    globalParam.registrationDate = userData.registrationDate
                                    sessionValidated = true

                                    Log.d(TAG, "Login: Saved to GlobalParam - pictureFileId='${globalParam.pictureFileId}', picturePreviewFileId='${globalParam.picturePreviewFileId}'")
                                }
                            }
                            userSettingsDeferred.await().onSuccess { settings ->
                                globalParam.applyChatBackgroundSettings(
                                    settings.globalChatBackgroundFileId,
                                    settings.chatBackgroundFileIds
                                )
                            }
                        }
                    }

                    // Переходим в чаты. Fresh channels pick up the newly persisted token.
                    clientRegistry.recreateAllClients(globalParam, this@LoginActivity)
                    if (sessionValidated) MediaSessionGate.activateAfterAuthentication(FileCache.currentScopeId(), mediaActivationAttempt)
                    navigateToChats()
        }
    }

    private fun validateLogin(login: String): Boolean {
        if (login.isBlank()) {
            binding.usernameInputLayout.error = getString(R.string.login_empty_login)
            return false
        }

        if (login.contains("@")) {
            if (!EMAIL_PATTERN.matcher(login).matches()) {
                binding.usernameInputLayout.error = getString(R.string.login_invalid_email)
                return false
            }
        } else {
            if (!USERNAME_PATTERN.matcher(login).matches()) {
                binding.usernameInputLayout.error = getString(R.string.login_username_too_short)
                return false
            }
        }

        binding.usernameInputLayout.error = null
        return true
    }

    private fun validatePassword(password: String): Boolean {
        if (password.length < MIN_PASSWORD_LENGTH) {
            binding.passwordInputLayout.error = getString(R.string.login_password_too_short, MIN_PASSWORD_LENGTH)
            return false
        }

        binding.passwordInputLayout.error = null
        return true
    }

    private fun setLoadingState(loading: Boolean) {
        isLoading = loading
        binding.retryIdentityButton.isEnabled = !loading
        binding.loginProgressBar.visibility = if (loading) View.VISIBLE else View.GONE
        renderSignInStage()
    }

    private fun showError(message: String) {
        identityErrorVisible = false
        binding.errorText.visibility = View.VISIBLE
        binding.errorText.text = message
        binding.retryIdentityButton.visibility = View.GONE
    }

    private fun showIdentityError(message: String) {
        showError(message)
        identityErrorVisible = true
        binding.retryIdentityButton.visibility = View.VISIBLE
    }

    private fun hideError() {
        identityErrorVisible = false
        binding.errorText.visibility = View.GONE
        binding.retryIdentityButton.visibility = View.GONE
    }

    private fun clearErrorIfNotIdentity() {
        if (!identityErrorVisible) {
            hideError()
        }
    }

    private fun focusFirstInvalidField(loginValid: Boolean, passwordValid: Boolean) {
        val target = when {
            !loginValid -> binding.usernameEditText
            !passwordValid -> binding.passwordEditText
            else -> return
        }
        target.requestFocus()
        target.post {
            val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            inputMethodManager.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        currentFocus?.windowToken?.let { token ->
            val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            inputMethodManager.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun navigateToChats() {
        val intent = Intent(this, MainActivity::class.java)
        if (this.intent.hasExtra(NotificationHelper.EXTRA_KIND)) {
            intent.action = this.intent.action
            intent.data = this.intent.data
            this.intent.extras?.let(intent::putExtras)
        }
        startActivity(intent)
        finish()
    }

    private fun navigateToSelectServer() {
        val intent = Intent(this, SelectServerActivity::class.java).apply {
            putExtra(SelectServerActivity.EXTRA_RETURN_TO_LOGIN, true)
        }
        startActivity(intent)
    }

    private fun navigateToRegister() {
        val intent = Intent(this, RegisterActivity::class.java)
        startActivity(intent)
    }

}
