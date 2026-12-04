package com.barkfluff.client

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.adapter.ServerAdapter
import com.barkfluff.client.bft.BftProxyManager
import com.barkfluff.client.bft.BftProxySessionPolicy
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.ServerDataElement
import com.barkfluff.client.databinding.ActivitySelectServerBinding
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.domain.gateway.ServerDiscoveryGateway
import com.barkfluff.client.domain.model.ServerInfo
import com.barkfluff.client.security.TlsCertificateInfo
import com.barkfluff.client.security.TlsCertificateProbe
import com.barkfluff.client.security.TlsTrustStore
import com.barkfluff.client.utils.TlsEndpointSecurityException
import com.barkfluff.client.utils.TlsServerCertificatePreflight
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.barkfluff.client.utils.applyServerInfo
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.resume

/**
 * Активность выбора сервера
 * Аналог SelectServer.xaml из WPF клиента
 */
@AndroidEntryPoint
class SelectServerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "SelectServerActivity"
        const val EXTRA_TRUST_REVIEW_ADDRESS = "tls_trust_review_address"
        const val EXTRA_RETURN_TO_LOGIN = "return_to_login"
        private const val MEDIUM_WINDOW_MIN_WIDTH_DP = 600
        private const val SERVER_LIST_TIMEOUT_MS = 10_000L
        private const val SERVER_CONNECTION_TIMEOUT_MS = 10_000L
        private const val SERVER_PROBE_TIMEOUT_MS = 3_000L
        private const val PROXY_BEACON_ENDPOINT = "https://bft.internal:443"
        private const val CHEVRON_SPRING_STIFFNESS = 1_400f
        private const val CHEVRON_SPRING_DAMPING = 0.9f
        private const val STATE_PENDING_ADDRESS = "server_pending_address"
        private const val STATE_PENDING_FILES_ENDPOINT = "server_pending_files_endpoint"
        private const val STATE_CUSTOM_PANEL_EXPANDED = "server_custom_panel_expanded"
        private const val STATE_LIST_POSITION = "server_list_position"
        private const val STATE_LIST_OFFSET = "server_list_offset"
    }

    private lateinit var binding: ActivitySelectServerBinding
    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var serverDiscoveryGateway: ServerDiscoveryGateway
    @javax.inject.Inject lateinit var authGateway: AuthGateway
    private lateinit var serverAdapter: ServerAdapter
    private lateinit var tlsTrustStore: TlsTrustStore
    private val certificateProbe = TlsCertificateProbe()
    private lateinit var certificatePreflight: TlsServerCertificatePreflight

    private var isConnecting = false
    private val beaconOperationMutex = Mutex()
    private var customServerChevronAnimation: SpringAnimation? = null
    private var currentServerListState = ServerListState.LOADING
    private var pendingServerAddress: String? = null
    private var pendingFilesEndpoint: String = ""
    private var restoredListPosition: Int? = null
    private var restoredListOffset = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)

        binding = ActivitySelectServerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyImeInsetsToBottomPadding()
        // При открытой клавиатуре плавающая карточка перекрывала бы поле адреса и кнопку подключения.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.infoPanel) { panel, insets ->
            panel.visibility = if (insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())) {
                android.view.View.GONE
            } else {
                android.view.View.VISIBLE
            }
            insets
        }
        applyAdaptiveContentWidth()
        updateCustomServerAccessibility(expanded = false)

        // Инициализация
        globalParam = GlobalParam(this)
        tlsTrustStore = TlsTrustStore(applicationContext)
        certificatePreflight = TlsServerCertificatePreflight(tlsTrustStore, certificateProbe)

        // Загружаем внешний IP-адрес асинхронно
        lifecycleScope.launch {
            GlobalParam.loadIpAddress(globalParam.sharedPreferences)
        }

        setupRecyclerView()
        setupClickListeners()
        setupBackNavigation()
        savedInstanceState?.let { state ->
            restoredListPosition = state.getInt(STATE_LIST_POSITION, -1).takeIf { it >= 0 }
            restoredListOffset = state.getInt(STATE_LIST_OFFSET)
            pendingServerAddress = state.getString(STATE_PENDING_ADDRESS)
            pendingFilesEndpoint = state.getString(STATE_PENDING_FILES_ENDPOINT).orEmpty()
            val expanded = state.getBoolean(STATE_CUSTOM_PANEL_EXPANDED)
            binding.customServerPanel.visibility = if (expanded) View.VISIBLE else View.GONE
            updateCustomServerAccessibility(expanded)
        }
        val proxyEnabled = BftProxyManager.get(applicationContext).isEnabled
        if (proxyEnabled) {
            binding.titleText.setText(R.string.bft_proxy_selecting_node_title)
            binding.subtitleText.setText(R.string.bft_proxy_selecting_node_message)
            binding.publicNodesLabel.visibility = View.GONE
            binding.serverListRecyclerView.visibility = View.GONE
            binding.serverListState.visibility = View.GONE
            binding.customServerRow.visibility = View.GONE
        } else {
            loadServerList()
        }

        val addressToConnect = pendingServerAddress ?: if (proxyEnabled) {
            PROXY_BEACON_ENDPOINT
        } else {
            intent.getStringExtra(EXTRA_TRUST_REVIEW_ADDRESS)
                ?.let(::normalizeServerAddress)
        }
        if (addressToConnect != null) {
            binding.serverAddressEditText.setText(addressToConnect)
            connectToServer(addressToConnect, pendingFilesEndpoint)
        }
        }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_PENDING_ADDRESS, pendingServerAddress.takeIf { isConnecting })
        outState.putString(STATE_PENDING_FILES_ENDPOINT, pendingFilesEndpoint)
        outState.putBoolean(STATE_CUSTOM_PANEL_EXPANDED, binding.customServerPanel.visibility == View.VISIBLE)
        val layoutManager = binding.serverListRecyclerView.layoutManager as? LinearLayoutManager
        val firstPosition = layoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        outState.putInt(STATE_LIST_POSITION, firstPosition)
        outState.putInt(
            STATE_LIST_OFFSET,
            if (firstPosition != RecyclerView.NO_POSITION) layoutManager?.findViewByPosition(firstPosition)?.top ?: 0 else 0,
        )
        super.onSaveInstanceState(outState)
    }
    override fun onStart() {
        super.onStart()
        if (::serverAdapter.isInitialized && !isConnecting && !BftProxyManager.get(applicationContext).isEnabled) {
            serverAdapter.setProbingEnabled(true)
        }
    }

    override fun onStop() {
        if (::serverAdapter.isInitialized) {
            serverAdapter.setProbingEnabled(false)
        }
        super.onStop()
    }

    private fun setupRecyclerView() {
        serverAdapter = ServerAdapter(
            coroutineScope = lifecycleScope,
            measureResponseMs = ::measureServerResponseMs,
            onServerClick = { server -> onServerSelected(server) }
        )

        binding.serverListRecyclerView.apply {
            layoutManager = LinearLayoutManager(this@SelectServerActivity)
            adapter = serverAdapter
        }
    }

    private suspend fun measureServerResponseMs(address: String): Int? = beaconOperationMutex.withLock {
        ServerSelectionPolicy.withTimeout(SERVER_PROBE_TIMEOUT_MS) {
            val start = System.currentTimeMillis()
            if (serverDiscoveryGateway.probe(address).isFailure) return@withTimeout null
            (System.currentTimeMillis() - start).toInt()
        }
    }

    private fun setupClickListeners() {
        binding.serverListRetryButton.setOnClickListener { loadServerList() }
        binding.proxySettingsButton.setOnClickListener {
            startActivity(Intent(this, ProxySettingsActivity::class.java))
        }

        // Шапка «Своей ноды» разворачивает встроенную форму ручного ввода.
        binding.customServerHeader.setOnClickListener { toggleCustomServerPanel() }

        // Кнопка подключения
        binding.serverAddressEditText.doAfterTextChanged {
            binding.serverAddressInputLayout.error = null
        }
        binding.connectButton.setOnClickListener {
            binding.serverAddressInputLayout.error = null
            val address = binding.serverAddressEditText.text.toString().trim()
            val normalized = normalizeServerAddress(address)
            if (normalized == null) {
                binding.serverAddressInputLayout.error = getString(R.string.tls_invalid_endpoint)
                binding.serverAddressEditText.requestFocus()
            } else {
                connectToServer(normalized)
            }
        }
        binding.forgetTrustedCertificateButton.setOnClickListener {
            val address = binding.serverAddressEditText.text.toString().trim()
            val normalized = normalizeServerAddress(address) ?: return@setOnClickListener
            val host = URI(normalized).host ?: return@setOnClickListener
            tlsTrustStore.removePin(host)
            MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.tls_certificate_forgotten, host))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun toggleCustomServerPanel() {
        val expanded = binding.customServerPanel.visibility != View.VISIBLE
        binding.customServerPanel.visibility = if (expanded) View.VISIBLE else View.GONE
        updateCustomServerAccessibility(expanded)
        customServerChevronAnimation?.cancel()
        customServerChevronAnimation = SpringAnimation(
            binding.customServerChevron,
            SpringAnimation.ROTATION,
            if (expanded) 180f else 0f,
        ).apply {
            spring.stiffness = CHEVRON_SPRING_STIFFNESS
            spring.dampingRatio = CHEVRON_SPRING_DAMPING
            start()
        }
    }

    private fun updateCustomServerAccessibility(expanded: Boolean) {
        binding.customServerHeader.stateDescription = getString(
            if (expanded) {
                R.string.server_custom_row_expanded
            } else {
                R.string.server_custom_row_collapsed
            }
        )
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.customServerPanel.visibility == View.VISIBLE) {
                    toggleCustomServerPanel()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    /** На Medium/Expanded ограничиваем потоковый контент шириной 600dp и центрируем его. */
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

    private fun loadServerList() {
        renderServerListState(ServerListState.LOADING)

        lifecycleScope.launch {
            try {
                // Создаем Navigator клиент
                val createResult = serverDiscoveryGateway.createNavigator()
                if (createResult.isFailure) {
                    showServerListError(
                        "Ошибка подключения к каталогу Navigator",
                        createResult.exceptionOrNull(),
                    )
                    return@launch
                }

                // Получаем список серверов. Каталог не должен оставлять экран в вечном loading.
                val result = ServerSelectionPolicy.withTimeout(SERVER_LIST_TIMEOUT_MS) {
                    serverDiscoveryGateway.listServers()
                }
                if (result == null) {
                    showServerListError("Таймаут загрузки списка серверов")
                    return@launch
                }

                val state = ServerSelectionPolicy.listState(result)
                if (state == ServerListState.CONTENT) {
                    val servers = result.getOrNull().orEmpty()
                    serverAdapter.submitList(servers) { restoreServerListPosition() }
                    renderServerListState(state)
                    Log.d(TAG, "Загружено ${servers.size} серверов")
                } else {
                    serverAdapter.submitList(emptyList())
                    renderServerListState(state)
                    if (state == ServerListState.ERROR) {
                        Log.e(
                            TAG,
                            "Ошибка загрузки списка серверов",
                            result.exceptionOrNull(),
                        )
                    }
                }
            } catch (e: Exception) {
                showServerListError("Ошибка загрузки списка серверов", e)
            }
        }
    }

    private fun showServerListError(message: String, error: Throwable? = null) {
        if (isDestroyed || isFinishing) return
        serverAdapter.submitList(emptyList())
        renderServerListState(ServerListState.ERROR)
        if (error == null) {
            Log.e(TAG, message)
        } else {
            Log.e(TAG, message, error)
        }
    }

    private fun onServerSelected(server: ServerDataElement) {
        Log.d(TAG, "Выбран сервер: ${server.title} (${server.ip})")
        normalizeServerAddress(server.ip)?.let { address ->
            connectToServer(address, server.filesMediaEndpoint)
        }
    }

    private fun connectToServer(address: String, navigatorFilesMediaEndpoint: String = "") {
        if (isConnecting) {
            return
        }

        cancelVisibleServerProbes()
        pendingServerAddress = address
        pendingFilesEndpoint = navigatorFilesMediaEndpoint
        isConnecting = true
        binding.connectButton.isEnabled = false
        showLoading(true)

        lifecycleScope.launch {
            beaconOperationMutex.lock()
            try {
                // Создаем Beacon клиент
                val createResult = serverDiscoveryGateway.createBeacon(address)
                if (createResult.isFailure) {
                    showError(
                        createResult.exceptionOrNull()?.message
                            ?: getString(R.string.select_server_connection_failed)
                    )
                    resetConnectionState()
                    return@launch
                }

                // Получаем информацию о сервере. Для self-signed Beacon сперва показываем
                // fingerprint, а адрес сохраняем только после завершения trust flow.
                var infoResult = requestServerInfoWithTimeout()
                if (infoResult == null) {
                    showError(getString(R.string.select_server_connection_timeout))
                    resetConnectionState()
                    return@launch
                }
                if (infoResult.isFailure && approveCertificateIfEligible(address)) {
                    infoResult = requestServerInfoWithTimeout()
                    if (infoResult == null) {
                        showError(getString(R.string.select_server_connection_timeout))
                        resetConnectionState()
                        return@launch
                    }
                }

                if (infoResult.isSuccess) {
                    val serverInfo = infoResult.getOrNull()
                    if (serverInfo != null) {
                        val effectiveServerInfo = if (navigatorFilesMediaEndpoint.isBlank()) {
                            serverInfo
                        } else {
                            serverInfo.copy(filesMediaEndpoint = navigatorFilesMediaEndpoint)
                        }
                        val proxyEnabled = BftProxyManager.get(applicationContext).isEnabled
                        if (!proxyEnabled && !preflightServerCertificates(effectiveServerInfo)) {
                            resetConnectionState()
                            return@launch
                        }

                        val hasSession = BftProxySessionPolicy.hasSession(
                            globalParam.accessToken,
                            globalParam.refreshToken,
                            globalParam.userId
                        )
                        if (!BftProxySessionPolicy.mayApplyServerInfo(proxyEnabled, hasSession)) {
                            // BftProxyManager already verified this tunnel against the saved endpoints.
                            // Never replace an authenticated session's cache/crypto scope from this screen.
                            openMainActivity()
                            return@launch
                        }

                        // Сохраняем информацию о сервере в GlobalParam
                        globalParam.socketBeacon = BftProxySessionPolicy.beaconAddressForSelection(proxyEnabled, address)
                        globalParam.applyServerInfo(effectiveServerInfo)

                        Log.d(TAG, "Успешное подключение к серверу: ${effectiveServerInfo.name}")

                        // Создаем Identity клиент для проверки доступности (без interceptor, так как токена еще нет)
                        val identityResult = authGateway.createIdentity(globalParam.socketIdentity)
                        if (identityResult.isFailure) {
                            Log.e(TAG, "Не удалось создать Identity клиент")
                        }

                        // Переход на главный экран
                        openMainActivity()
                    } else {
                        showError(getString(R.string.select_server_info_failed))
                        resetConnectionState()
                    }
                } else {
                    showError(
                        infoResult.exceptionOrNull()?.message
                            ?: getString(R.string.select_server_info_failed)
                    )
                    Log.e(TAG, "Ошибка получения информации о сервере", infoResult.exceptionOrNull())
                    resetConnectionState()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка подключения к серверу", e)
                showError(getString(R.string.settings_error_detail, e.message.orEmpty()))
                resetConnectionState()
            } finally {
                beaconOperationMutex.unlock()
                if (!isFinishing && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
                    !BftProxyManager.get(applicationContext).isEnabled
                ) {
                    serverAdapter.setProbingEnabled(true)
                }
            }
        }
    }

    private fun resetConnectionState() {
        if (isDestroyed || isFinishing) return
        isConnecting = false
        pendingServerAddress = null
        pendingFilesEndpoint = ""
        binding.connectButton.isEnabled = true
        showLoading(false)
    }

    private fun restoreServerListPosition() {
        val position = restoredListPosition ?: return
        restoredListPosition = null
        (binding.serverListRecyclerView.layoutManager as? LinearLayoutManager)
            ?.scrollToPositionWithOffset(position, restoredListOffset)
    }

    private fun cancelVisibleServerProbes() {
        serverAdapter.setProbingEnabled(false)
    }

    private fun normalizeServerAddress(input: String): String? =
        ServerSelectionPolicy.normalizeEndpoint(input, serverDiscoveryGateway::normalizeEndpoint)

    private suspend fun requestServerInfoWithTimeout(): Result<ServerInfo>? =
        ServerSelectionPolicy.withTimeout(SERVER_CONNECTION_TIMEOUT_MS) {
            serverDiscoveryGateway.serverInfo()
        }

    private suspend fun preflightServerCertificates(serverInfo: ServerInfo): Boolean {
        while (true) {
            val certificate = try {
                withContext(Dispatchers.IO) {
                    certificatePreflight.approvalRequired(serverInfo)
                }
            } catch (error: TlsEndpointSecurityException) {
                showError(getString(R.string.tls_certificate_invalid))
                return false
            } ?: return true
            if (!approveCertificateIfEligible(certificate)) return false
        }
    }

    private suspend fun approveCertificateIfEligible(address: String): Boolean {
        val certificate = withContext(Dispatchers.IO) {
            runCatching { certificateProbe.inspect(address) }.getOrNull()
        } ?: return false
        return approveCertificateIfEligible(certificate)
    }

    private suspend fun approveCertificateIfEligible(certificate: TlsCertificateInfo): Boolean {
        if (isDestroyed || isFinishing) return false
        val existingPin = tlsTrustStore.pinFor(certificate.host)
        if (existingPin?.spkiSha256 == certificate.spkiSha256) return true
        if (existingPin == null && !certificate.isSelfSigned) return false

        return suspendCancellableCoroutine { continuation ->
            val expiry = DateFormat.getDateTimeInstance().format(Date(certificate.expiresAtMillis))
            val message = if (existingPin == null) {
                getString(
                    R.string.tls_self_signed_message,
                    certificate.host,
                    certificate.subject,
                    expiry,
                    certificate.spkiSha256
                )
            } else {
                getString(
                    R.string.tls_changed_pin_message,
                    certificate.host,
                    existingPin.spkiSha256,
                    certificate.spkiSha256,
                    certificate.subject,
                    expiry
                )
            }
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle(
                    if (existingPin == null) R.string.tls_self_signed_title else R.string.tls_changed_pin_title
                )
                .setMessage(message)
                .setNegativeButton(R.string.tls_cancel) { _, _ ->
                    if (continuation.isActive) continuation.resume(false)
                }
                .setPositiveButton(R.string.tls_trust_certificate) { _, _ ->
                    tlsTrustStore.replacePin(certificate.host, certificate.spkiSha256)
                    if (continuation.isActive) continuation.resume(true)
                }
                .create()
            dialog.setOnShowListener {
                dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
            }
            dialog.setOnCancelListener {
                if (continuation.isActive) continuation.resume(false)
            }
            continuation.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }
    }


    private fun renderServerListState(state: ServerListState) {
        currentServerListState = state
        binding.loadingProgressBar.visibility = if (state == ServerListState.LOADING) {
            View.VISIBLE
        } else {
            View.GONE
        }
        binding.serverListRecyclerView.visibility = if (state == ServerListState.CONTENT) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val showMessage = state == ServerListState.EMPTY || state == ServerListState.ERROR
        binding.serverListState.visibility = if (showMessage) View.VISIBLE else View.GONE
        if (showMessage) {
            binding.serverListStateTitle.setText(
                if (state == ServerListState.EMPTY) {
                    R.string.server_list_empty_title
                } else {
                    R.string.server_list_error_title
                }
            )
            binding.serverListStateMessage.setText(
                if (state == ServerListState.EMPTY) {
                    R.string.server_list_empty_message
                } else {
                    R.string.server_list_error_message
                }
            )
        }
    }

    private fun showLoading(isLoading: Boolean) {
        if (isLoading) {
            binding.loadingProgressBar.visibility = View.VISIBLE
            binding.serverListRecyclerView.visibility = View.GONE
            binding.serverListState.visibility = View.GONE
        } else {
            renderServerListState(currentServerListState)
        }
    }

    private fun showError(message: String) {
        if (isDestroyed || isFinishing) return
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.error)
                .setMessage(message)
                .setPositiveButton(R.string.dialog_ok, null)
                .show()
        }
    }

    private fun openMainActivity() {
        if (isDestroyed || isFinishing) return
        pendingServerAddress = null
        pendingFilesEndpoint = ""
        val intent = Intent(this, LoginActivity::class.java).apply {
            if (getBooleanExtra(EXTRA_RETURN_TO_LOGIN, false)) {
                // Пересоздаём Login с адресами уже выбранной ноды, не оставляя старый экран в стеке.
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        startActivity(intent)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()

}
