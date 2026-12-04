package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import barkfluff.users.UsersApiOuterClass
import com.barkfluff.client.databinding.ActivityCreateEncryptedChatBinding
import com.barkfluff.client.auth.TransientSecretViewModel
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.utils.applyImeInsetsToBottomPadding
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

/**
 * Универсальный экран создания E2E-чата: пользователь выбирает тип (PRIVATE / SECRET),
 * вводит peer userId, passphrase (для приватного) или выбирает peerDeviceId (для секретного).
 *
 * MVP: peerId вводится вручную. В дальнейшем заменить на User picker (UserSearchActivity).
 */
@AndroidEntryPoint
class CreateEncryptedChatActivity : AppCompatActivity() {

    private enum class Type { PRIVATE, SECRET }

    private lateinit var binding: ActivityCreateEncryptedChatBinding
    private val transientSecrets: TransientSecretViewModel by viewModels()
    private val creationViewModel: EncryptedChatCreationViewModel by viewModels()
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    private var type: Type = Type.PRIVATE
    private var peerDevices: List<UsersApiOuterClass.PeerDeviceInfo> = emptyList()
    private var restoredPeerDeviceId: String? = null
    private var loadingPeerDevicesFor: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityCreateEncryptedChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyImeInsetsToBottomPadding()
        binding.passphraseEditText.setText(transientSecrets.primary)
        binding.passphraseEditText.doAfterTextChanged {
            transientSecrets.primary = it?.toString().orEmpty()
        }
        binding.initialMessageEditText.isSaveEnabled = false
        binding.initialMessageEditText.setText(transientSecrets.confirmation)
        binding.initialMessageEditText.doAfterTextChanged {
            transientSecrets.confirmation = it?.toString().orEmpty()
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        type = savedInstanceState?.getString(STATE_TYPE)?.let { runCatching { Type.valueOf(it) }.getOrNull() }
            ?: when (intent.getStringExtra(EXTRA_INITIAL_TYPE)) {
                INITIAL_TYPE_SECRET -> Type.SECRET
                else -> Type.PRIVATE
            }
        restoredPeerDeviceId = savedInstanceState?.getString(STATE_PEER_DEVICE_ID)
        binding.chatTypeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            type = if (checkedId == binding.typePrivateButton.id) Type.PRIVATE else Type.SECRET
            applyTypeUi()
        }
        binding.chatTypeToggle.check(
            if (type == Type.PRIVATE) binding.typePrivateButton.id else binding.typeSecretButton.id
        )

        binding.peerIdEditText.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && type == Type.SECRET) loadPeerDevices()
        }
        binding.createButton.setOnClickListener { onCreate() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                creationViewModel.state.collect(::renderCreationState)
            }
        }
        renderCreationState(creationViewModel.state.value)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        if (type == Type.SECRET) loadPeerDevices()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!this::binding.isInitialized) {
            super.onSaveInstanceState(outState)
            return
        }
        outState.putString(STATE_TYPE, type.name)
        outState.putString(
            STATE_PEER_DEVICE_ID,
            peerDevices.getOrNull(binding.peerDeviceSpinner.selectedItemPosition)?.deviceId ?: restoredPeerDeviceId,
        )
        super.onSaveInstanceState(outState)
    }

    private fun applyTypeUi() {
        when (type) {
            Type.PRIVATE -> {
                binding.passphraseLayout.visibility = View.VISIBLE
                binding.initialMessageLayout.visibility = View.GONE
                binding.peerDeviceLabel.visibility = View.GONE
                binding.peerDeviceCard.visibility = View.GONE
                binding.modeIcon.setImageResource(R.drawable.ic_key)
                binding.modeTitle.text = getString(R.string.private_chat_title)
                binding.modeDescription.text = getString(R.string.private_chat_description)
            }
            Type.SECRET -> {
                binding.passphraseLayout.visibility = View.GONE
                binding.initialMessageLayout.visibility = View.VISIBLE
                binding.peerDeviceLabel.visibility = View.VISIBLE
                binding.peerDeviceCard.visibility = View.VISIBLE
                binding.modeIcon.setImageResource(R.drawable.icon_security)
                binding.modeTitle.text = getString(R.string.encrypted_chat_type_secret)
                binding.modeDescription.text = getString(R.string.secret_chat_description)
            }
        }
    }

    private fun loadPeerDevices() {
        val peerId = binding.peerIdEditText.text?.toString()?.toLongOrNull() ?: return
        if (loadingPeerDevicesFor == peerId) return
        loadingPeerDevicesFor = peerId
        lifecycleScope.launch {
            val result = userDirectoryGateway.peerDevices(peerId)
            if (loadingPeerDevicesFor == peerId) loadingPeerDevicesFor = null
            if (binding.peerIdEditText.text?.toString()?.toLongOrNull() != peerId) return@launch
            result.onSuccess { devices ->
                peerDevices = devices.filter { it.hasBundle && it.supportsPqxdh }
                val labels = if (peerDevices.isEmpty()) listOf(getString(R.string.encrypted_devices_empty))
                    else peerDevices.map { "${it.displayName} (${it.deviceId.take(8)})" }
                binding.peerDeviceSpinner.adapter = ArrayAdapter(
                    this@CreateEncryptedChatActivity,
                    android.R.layout.simple_spinner_dropdown_item,
                    labels
                )
                val restoredIndex = peerDevices.indexOfFirst { it.deviceId == restoredPeerDeviceId }
                if (restoredIndex >= 0) binding.peerDeviceSpinner.setSelection(restoredIndex)
                restoredPeerDeviceId = null
            }.onFailure {
                Toast.makeText(
                    this@CreateEncryptedChatActivity,
                    getString(R.string.encrypted_devices_load_failed, it.message.orEmpty()),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun onCreate() {
        val peerId = binding.peerIdEditText.text?.toString()?.toLongOrNull()
        if (peerId == null || peerId <= 0) {
            Toast.makeText(this, R.string.encrypted_peer_id_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        when (type) {
            Type.PRIVATE -> createPrivate(peerId)
            Type.SECRET -> createSecret(peerId)
        }
    }

    private fun createPrivate(peerId: Long) {
        val passphrase = binding.passphraseEditText.text?.toString().orEmpty()
        if (passphrase.length < 6) {
            Toast.makeText(this, R.string.encrypted_passphrase_too_short, Toast.LENGTH_SHORT).show()
            return
        }
        creationViewModel.createPrivate(peerId, passphrase)
    }

    private fun createSecret(peerId: Long) {
        val initialMessage = binding.initialMessageEditText.text?.toString()?.trim().orEmpty()
        if (initialMessage.isEmpty()) {
            Toast.makeText(this, R.string.secret_initial_message_required, Toast.LENGTH_SHORT).show()
            return
        }
        val selectedIndex = binding.peerDeviceSpinner.selectedItemPosition
        if (peerDevices.isEmpty() || selectedIndex < 0 || selectedIndex >= peerDevices.size) {
            Toast.makeText(this, R.string.secret_peer_no_devices, Toast.LENGTH_SHORT).show()
            return
        }
        val peerDeviceId = peerDevices[selectedIndex].deviceId
        transientSecrets.confirmation = initialMessage
        creationViewModel.createSecret(peerId, peerDeviceId, initialMessage)
    }

    private fun renderCreationState(state: EncryptedChatCreationState) {
        val creating = state == EncryptedChatCreationState.Creating
        binding.progressBar.visibility = if (creating) View.VISIBLE else View.GONE
        binding.createButton.isEnabled = !creating && state !is EncryptedChatCreationState.Created
        binding.chatTypeToggle.isEnabled = !creating
        when (state) {
            EncryptedChatCreationState.Idle, EncryptedChatCreationState.Creating -> Unit
            is EncryptedChatCreationState.Created -> {
                val created = creationViewModel.claimCreatedResult() ?: return
                transientSecrets.clear()
                when (created.type) {
                    EncryptedChatCreationType.PRIVATE -> {
                        Toast.makeText(
                            this,
                            getString(if (created.created) R.string.private_chat_created else R.string.private_chat_existing_opened),
                            Toast.LENGTH_LONG,
                        ).show()
                        startActivity(ChatActivity.privateChatIntent(
                            this,
                            chatId = created.chatId,
                            title = created.title.ifBlank { getString(R.string.private_chat_title) },
                        ))
                    }
                    EncryptedChatCreationType.SECRET -> startActivity(ChatActivity.secretChatIntent(this, secretChatId = created.chatId))
                }
                finish()
            }
            is EncryptedChatCreationState.Uncertain -> {
                val uncertain = creationViewModel.claimUncertainNotice() ?: return
                transientSecrets.clear()
                val failureMessage = uncertain.error?.let(::accountRestrictionRpcMessage)
                    ?: getString(R.string.encrypted_chat_create_uncertain)
                lifecycleScope.launch {
                    if (uncertain.error?.let { exitToLoginIfAccountRestricted(it) } == true) return@launch
                    androidx.appcompat.app.AlertDialog.Builder(this@CreateEncryptedChatActivity)
                        .setTitle(R.string.encrypted_chat_create_uncertain_title)
                        .setMessage(failureMessage)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    companion object {
        const val EXTRA_INITIAL_TYPE = "initial_chat_type"
        const val INITIAL_TYPE_SECRET = "secret"
        private const val STATE_TYPE = "create_encrypted_chat_type"
        private const val STATE_PEER_DEVICE_ID = "create_encrypted_chat_peer_device_id"
    }
}
