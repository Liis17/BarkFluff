package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import barkfluff.users.UsersApiOuterClass
import com.barkfluff.client.databinding.ActivityPrivacySettingsBinding
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Запрос UpdatePrivacySettings. Optional-права попадают в запрос только если изменились относительно [base]:
 * иначе устаревший клиент перезаписал бы значение, которое уже поменяло другое устройство.
 */
internal fun privacyUpdateRequest(
    base: UsersApiOuterClass.PrivacySettings,
    updated: UsersApiOuterClass.PrivacySettings,
): UsersApiOuterClass.PrivacySettings = updated.toBuilder().apply {
    if (updated.groupInvitePermission == base.groupInvitePermission) clearGroupInvitePermission()
    if (updated.privateChatPermission == base.privateChatPermission) clearPrivateChatPermission()
    if (updated.secretChatPermission == base.secretChatPermission) clearSecretChatPermission()
}.build()

@AndroidEntryPoint
class PrivacySettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPrivacySettingsBinding
    @javax.inject.Inject lateinit var userSettingsGateway: UserSettingsGateway

    private var isUpdatingSwitch = false
    private var currentSettings: UsersApiOuterClass.PrivacySettings? = null

    companion object {
        private const val TAG = "PrivacySettings"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityPrivacySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)

        binding.toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        binding.itemAppLock.setOnClickListener {
            startActivity(android.content.Intent(this, AppLockSettingsActivity::class.java))
        }

        setupClickListeners()
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        loadPrivacySettings()
    }

    private fun loadPrivacySettings() {
        lifecycleScope.launch {
            val result = userSettingsGateway.privacySettings()
            if (result.isSuccess) {
                currentSettings = result.getOrNull()
                applySettingsToUi(currentSettings!!)
            } else {
                Log.e(TAG, "Ошибка загрузки настроек приватности", result.exceptionOrNull())
                Toast.makeText(
                    this@PrivacySettingsActivity,
                    R.string.privacy_load_error,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun applySettingsToUi(settings: UsersApiOuterClass.PrivacySettings) {
        isUpdatingSwitch = true

        binding.switchProfileOnSite.isChecked = settings.profileVisibleOnSite
        binding.switchSearchVisible.isChecked = settings.searchVisible

        binding.tvAvatarVisibilityValue.text = visibilityLabel(settings.avatarVisibility)
        binding.tvBioVisibilityValue.text = visibilityLabel(settings.bioVisibility)
        binding.tvEmailVisibilityValue.text = visibilityLabel(settings.emailVisibility)
        binding.tvOnlineVisibilityValue.text = visibilityLabel(settings.onlineVisibility)
        binding.tvGroupInvitePermissionValue.text = visibilityLabel(settings.groupInvitePermission)
        binding.tvPrivateChatPermissionValue.text = visibilityLabel(settings.privateChatPermission)
        binding.tvSecretChatPermissionValue.text = visibilityLabel(settings.secretChatPermission)

        isUpdatingSwitch = false
    }

    private fun setupClickListeners() {
        binding.switchProfileOnSite.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitch) return@setOnCheckedChangeListener
            saveSettings { it.toBuilder().setProfileVisibleOnSite(isChecked).build() }
        }

        binding.switchSearchVisible.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitch) return@setOnCheckedChangeListener
            saveSettings { it.toBuilder().setSearchVisible(isChecked).build() }
        }

        binding.itemAvatarVisibility.setOnClickListener {
            showVisibilityDialog(getString(R.string.privacy_avatar_visibility), currentSettings?.avatarVisibility) { selected ->
                binding.tvAvatarVisibilityValue.text = visibilityLabel(selected)
                saveSettings { it.toBuilder().setAvatarVisibility(selected).build() }
            }
        }

        binding.itemBioVisibility.setOnClickListener {
            showVisibilityDialog(getString(R.string.privacy_description_visibility), currentSettings?.bioVisibility) { selected ->
                binding.tvBioVisibilityValue.text = visibilityLabel(selected)
                saveSettings { it.toBuilder().setBioVisibility(selected).build() }
            }
        }

        binding.itemEmailVisibility.setOnClickListener {
            showVisibilityDialog(getString(R.string.privacy_email_visibility), currentSettings?.emailVisibility) { selected ->
                binding.tvEmailVisibilityValue.text = visibilityLabel(selected)
                saveSettings { it.toBuilder().setEmailVisibility(selected).build() }
            }
        }

        binding.itemOnlineVisibility.setOnClickListener {
            showVisibilityDialog(getString(R.string.privacy_online_visibility), currentSettings?.onlineVisibility) { selected ->
                binding.tvOnlineVisibilityValue.text = visibilityLabel(selected)
                saveSettings { it.toBuilder().setOnlineVisibility(selected).build() }
            }
        }

        binding.itemGroupInvitePermission.setOnClickListener {
            showVisibilityDialog(getString(R.string.privacy_group_invite_permission), currentSettings?.groupInvitePermission) { selected ->
                binding.tvGroupInvitePermissionValue.text = visibilityLabel(selected)
                saveSettings { it.toBuilder().setGroupInvitePermission(selected).build() }
            }
        }

        binding.itemPrivateChatPermission.setOnClickListener {
            showVisibilityDialog(getString(R.string.privacy_private_chat_permission), currentSettings?.privateChatPermission) { selected ->
                binding.tvPrivateChatPermissionValue.text = visibilityLabel(selected)
                saveSettings { it.toBuilder().setPrivateChatPermission(selected).build() }
            }
        }

        binding.itemSecretChatPermission.setOnClickListener {
            showVisibilityDialog(getString(R.string.privacy_secret_chat_permission), currentSettings?.secretChatPermission) { selected ->
                binding.tvSecretChatPermissionValue.text = visibilityLabel(selected)
                saveSettings { it.toBuilder().setSecretChatPermission(selected).build() }
            }
        }
    }

    private fun showVisibilityDialog(
        title: String,
        current: UsersApiOuterClass.ProfileFieldVisibility?,
        onSelected: (UsersApiOuterClass.ProfileFieldVisibility) -> Unit
    ) {
        val currentIdx = current?.number ?: 0
        val labels = arrayOf(
            getString(R.string.privacy_visibility_all),
            getString(R.string.privacy_visibility_friends),
            getString(R.string.privacy_visibility_none)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val selected = UsersApiOuterClass.ProfileFieldVisibility.forNumber(which)
                    ?: UsersApiOuterClass.ProfileFieldVisibility.ALL
                onSelected(selected)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun saveSettings(transform: (UsersApiOuterClass.PrivacySettings) -> UsersApiOuterClass.PrivacySettings) {
        val base = currentSettings ?: return
        val updated = transform(base)
        currentSettings = updated

        lifecycleScope.launch {
            val result = userSettingsGateway.updatePrivacySettings(privacyUpdateRequest(base, updated))
            if (result.isFailure) {
                Log.e(TAG, "Ошибка сохранения настроек приватности", result.exceptionOrNull())
                Toast.makeText(
                    this@PrivacySettingsActivity,
                    R.string.privacy_save_error,
                    Toast.LENGTH_SHORT
                ).show()
                loadPrivacySettings()
            }
        }
    }

    private fun visibilityLabel(visibility: UsersApiOuterClass.ProfileFieldVisibility?): String {
        return when (visibility) {
            UsersApiOuterClass.ProfileFieldVisibility.ALL -> getString(R.string.privacy_visibility_all)
            UsersApiOuterClass.ProfileFieldVisibility.FRIENDS -> getString(R.string.privacy_visibility_friends)
            UsersApiOuterClass.ProfileFieldVisibility.NONE -> getString(R.string.privacy_visibility_none)
            else -> getString(R.string.privacy_visibility_all)
        }
    }
}
