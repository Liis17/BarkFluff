package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityNotificationSettingsBinding
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class NotificationSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNotificationSettingsBinding
    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject lateinit var userSettingsGateway: UserSettingsGateway

    private var isUpdatingFromServer = false

    companion object {
        private const val TAG = "NotificationSettings"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        binding = ActivityNotificationSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)

        globalParam = GlobalParam(this)

        binding.toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        binding.switchNotifications.isChecked = globalParam.notificationsEnabled
        binding.switchNotifications.isEnabled = false

        loadNotificationsState()

        binding.switchNotifications.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingFromServer) return@setOnCheckedChangeListener
            updateNotificationsState(isChecked)
        }
    }

    private fun loadNotificationsState() {
        lifecycleScope.launch {
            val result = userSettingsGateway.notificationsEnabled()

            if (result.isSuccess) {
                val enabled = result.getOrDefault(true)
                isUpdatingFromServer = true
                binding.switchNotifications.isChecked = enabled
                globalParam.notificationsEnabled = enabled
                isUpdatingFromServer = false
            } else {
                Log.e(TAG, "Ошибка загрузки статуса уведомлений", result.exceptionOrNull())
            }

            binding.switchNotifications.isEnabled = true
        }
    }

    private fun updateNotificationsState(enabled: Boolean) {
        binding.switchNotifications.isEnabled = false

        lifecycleScope.launch {
            val result = userSettingsGateway.setNotificationsEnabled(enabled)

            if (result.isSuccess) {
                globalParam.notificationsEnabled = enabled
            } else {
                Log.e(TAG, "Ошибка обновления статуса уведомлений", result.exceptionOrNull())
                Toast.makeText(
                    this@NotificationSettingsActivity,
                    R.string.notification_update_error,
                    Toast.LENGTH_SHORT
                ).show()

                isUpdatingFromServer = true
                binding.switchNotifications.isChecked = !enabled
                isUpdatingFromServer = false
            }

            binding.switchNotifications.isEnabled = true
        }
    }
}
