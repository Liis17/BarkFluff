package com.barkfluff.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.bft.BftProxyManager
import com.barkfluff.client.bft.BftProxySessionPolicy
import com.barkfluff.client.bft.BftProxyStatus
import com.barkfluff.client.bft.BftProxyViewState
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityProxySettingsBinding
import com.barkfluff.client.databinding.ItemProxyBinding
import com.barkfluff.client.security.AppLockGate
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class ProxySettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityProxySettingsBinding
    private val proxy by lazy { BftProxyManager.get(applicationContext) }
    private val probes = Dispatchers.IO.limitedParallelism(4)

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityProxySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.buttonPaste.setOnClickListener { pasteLink() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val checks = mutableMapOf<Pair<String, Int>, Deferred<Long?>>()
                proxy.state.collect { state ->
                    val profiles = proxy.profiles()
                    binding.emptyState.isVisible = profiles.isEmpty()
                    binding.profiles.removeAllViews()
                    for (profile in profiles) {
                        val card = ItemProxyBinding.inflate(layoutInflater, binding.profiles, true)
                        bindCard(card, profile, state)
                        val check = checks.getOrPut(profile.host to profile.port) {
                            async(probes) { measurePing(profile) }
                        }
                        launch {
                            val millis = check.await()
                            card.ping.text = if (millis == null) getString(R.string.proxy_unreachable)
                                else getString(R.string.proxy_ping, millis)
                        }
                    }
                }
            }
        }
    }

    private fun measurePing(profile: BftProxyManager.Profile): Long? = runCatching {
        if (profile.host.isBlank()) return null
        val endpoint = InetSocketAddress(profile.host, profile.port)
        Socket().use { socket ->
            val start = SystemClock.elapsedRealtime()
            socket.connect(endpoint, 3000)
            SystemClock.elapsedRealtime() - start
        }
    }.getOrNull()

    private fun bindCard(card: ItemProxyBinding, profile: BftProxyManager.Profile, state: BftProxyViewState) {
        val name = profile.name ?: getString(R.string.bft_proxy_name_unknown)
        val host = if (':' in profile.host) "[${profile.host}]" else profile.host
        val address = "$host:${profile.port}"
        card.textName.text = name
        card.textAddress.text = address
        card.switchEnabled.isVisible = profile.selected
        card.switchEnabled.isChecked = profile.selected && state.enabled
        card.switchEnabled.setText(
            when (state.status) {
                BftProxyStatus.DISABLED -> R.string.bft_proxy_status_disabled
                BftProxyStatus.CONNECTING -> R.string.bft_proxy_status_connecting
                BftProxyStatus.CONNECTED -> R.string.bft_proxy_status_connected
                BftProxyStatus.NO_CONNECTION -> R.string.bft_proxy_status_no_connection
                BftProxyStatus.KEY_REJECTED -> R.string.bft_proxy_status_key_rejected
                BftProxyStatus.SERVER_MISMATCH -> R.string.bft_proxy_status_server_mismatch
            }
        )
        card.switchEnabled.setOnCheckedChangeListener { _, enabled ->
            if (enabled) activate(profile, name, address) else disable()
        }
        card.buttonSelect.isVisible = !profile.selected
        card.buttonSelect.setOnClickListener { activate(profile, name, address) }
        card.buttonRetry.isVisible = profile.selected && state.enabled && state.status in setOf(
            BftProxyStatus.KEY_REJECTED, BftProxyStatus.NO_CONNECTION, BftProxyStatus.SERVER_MISMATCH
        )
        card.buttonRetry.setOnClickListener { proxy.retryConnection() }
        card.buttonDelete.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.bft_proxy_delete_title)
                .setMessage(getString(R.string.bft_proxy_import_details, name, address) +
                    "\n\n" + getString(R.string.bft_proxy_delete_message))
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.bft_proxy_delete) { _, _ ->
                    proxy.remove(profile)
                    if (!profile.selected) binding.profiles.removeView(card.root)
                    else if (state.enabled) checkDirectRoute()
                }.show()
        }
    }

    private fun activate(profile: BftProxyManager.Profile, name: String, address: String) {
        val dialog = BftProxyConnectionDialog.show(this, name, address)
        lifecycleScope.launch {
            val activeSession = GlobalParam(applicationContext).let {
                BftProxySessionPolicy.hasSession(it.accessToken, it.refreshToken, it.userId)
            }
            withContext(Dispatchers.IO) { runCatching { proxy.select(profile, activeSession) } }
                .onFailure { error ->
                    dialog?.showError(BftProxyLinkImporter.proxyErrorMessage(this@ProxySettingsActivity, error)
                        ?: getString(R.string.bft_proxy_enable_requires_configuration))
                }.onSuccess {
                    dialog?.dismiss()
                    if (!activeSession) BftProxyLinkImporter.restartAtNodeSelection(this@ProxySettingsActivity)
                }
        }
    }

    private fun disable() {
        runCatching { proxy.setEnabled(false) }
            .onSuccess { checkDirectRoute() }
            .onFailure {
                Toast.makeText(this, R.string.bft_proxy_enable_requires_configuration, Toast.LENGTH_LONG).show()
            }
    }

    private fun checkDirectRoute() {
        val globalParam = GlobalParam(applicationContext)
        if (BftProxySessionPolicy.needsServerSelectionAfterProxyDisabled(
                globalParam.socketBeacon,
                globalParam.socketIdentity,
                BftProxySessionPolicy.hasSession(globalParam.accessToken, globalParam.refreshToken, globalParam.userId)
            )
        ) {
            Toast.makeText(this, R.string.bft_proxy_no_direct_beacon, Toast.LENGTH_LONG).show()
            BftProxyLinkImporter.restartAtNodeSelection(this)
        }
    }

    private fun pasteLink() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip: ClipData? = clipboard.primaryClip
        val value = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (value.isNullOrBlank()) {
            Toast.makeText(this, R.string.bft_proxy_clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        BftProxyLinkImporter.confirm(
            this,
            value,
            onImported = { activeSession ->
                if (!activeSession) BftProxyLinkImporter.restartAtNodeSelection(this)
            }
        )
    }
}
