package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockDeferredIntentHost

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityUpdateBinding
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.utils.AppVersion
import com.barkfluff.client.utils.ChannelVersionInfo
import com.barkfluff.client.utils.SkeletonPulse
import com.barkfluff.client.utils.UpdateChecker
import dagger.hilt.android.AndroidEntryPoint
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun fullScreenIntentPermissionState(canUseFullScreenIntent: Boolean): Int {
    return if (canUseFullScreenIntent) {
        PackageInstaller.SessionParams.PERMISSION_STATE_GRANTED
    } else {
        PackageInstaller.SessionParams.PERMISSION_STATE_DENIED
    }
}

@AndroidEntryPoint
class UpdateActivity : AppCompatActivity(), AppLockDeferredIntentHost {

    private lateinit var binding: ActivityUpdateBinding
    private val viewModel: UpdateActivityViewModel by viewModels()

    private var currentVersion: AppVersion? = null

    private var pendingDownloadChannel: String? = null
    private val skeletonPulse = SkeletonPulse()

    companion object {
        private const val TAG = "UpdateActivity"

        private const val MIN_APK_SIZE_BYTES = 100_000L
        private const val CHANNEL_RELEASE = "release"
        private const val CHANNEL_DEV = "dev"
        private const val CHANNEL_NIGHTLY = "nightly"
        private const val INSTALL_STATUS_ACTION = "com.barkfluff.client.ACTION_INSTALL_STATUS"
        private const val INSTALL_SESSION_ID_EXTRA = "install_session_id"
        private const val APK_SPLIT_NAME = "base.apk"
        private const val STATE_PENDING_DOWNLOAD_CHANNEL = "update_pending_download_channel"
    }

    private val installPermissionLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) {
        val channel = pendingDownloadChannel
        pendingDownloadChannel = null
        if (packageManager.canRequestPackageInstalls()) {
            channel?.let(::startDownload)
        } else {
            Toast.makeText(this, R.string.update_install_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        pendingDownloadChannel = savedInstanceState?.getString(STATE_PENDING_DOWNLOAD_CHANNEL)
        binding = ActivityUpdateBinding.inflate(layoutInflater)
        setContentView(binding.root)
        revealSetting(binding.root)

        setupToolbar()
        setupCurrentVersion()
        setupChannelCards()
        setupClickListeners()
        observeDownloadState()
        if (!handleInstallStatusIntent(intent)) {
            checkUpdates()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_PENDING_DOWNLOAD_CHANNEL, pendingDownloadChannel)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        skeletonPulse.stop()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        if (AppLockGate.deferNewIntent(this, intent)) return
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallStatusIntent(intent)
    }

    override fun dispatchDeferredAppLockIntent(intent: Intent) = onNewIntent(intent)

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun currentChannel(): String = when (BuildConfig.UPDATE_CHANNEL) {
        CHANNEL_DEV, CHANNEL_NIGHTLY -> BuildConfig.UPDATE_CHANNEL
        else -> CHANNEL_RELEASE
    }

    private fun setupChannelCards() {
        val current = currentChannel()
        binding.cardRelease.visibility = if (current == CHANNEL_RELEASE) View.VISIBLE else View.GONE
        binding.cardDev.visibility = if (current == CHANNEL_DEV) View.VISIBLE else View.GONE
        binding.cardNightly.visibility = if (current == CHANNEL_NIGHTLY) View.VISIBLE else View.GONE
        binding.spaceBeforeDev.visibility = View.GONE
        binding.spaceBeforeNightly.visibility = View.GONE
    }

    private fun setupCurrentVersion() {
        val versionName = GlobalParam.getAppVersion(this)
        currentVersion = AppVersion.parse(versionName)
        binding.textCurrentVersion.text = versionName
        binding.textCurrentChannel.text = getString(
            when (BuildConfig.UPDATE_CHANNEL) {
                CHANNEL_DEV -> R.string.update_current_dev_channel
                CHANNEL_NIGHTLY -> R.string.update_current_nightly_channel
                else -> R.string.update_current_release_channel
            }
        )
    }

    private fun setupClickListeners() {
        binding.buttonCheckUpdates.setOnClickListener {
            checkUpdates()
        }
        binding.buttonUpdateRelease.setOnClickListener {
            requestDownload(CHANNEL_RELEASE)
        }
        binding.buttonUpdateDev.setOnClickListener {
            requestDownload(CHANNEL_DEV)
        }
        binding.buttonUpdateNightly.setOnClickListener {
            requestDownload(CHANNEL_NIGHTLY)
        }
        binding.buttonOpenWebsite.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://barkfluff.com"))
            startActivity(intent)
        }
    }

    private fun checkUpdates() {
        binding.buttonCheckUpdates.isEnabled = false
        binding.buttonCheckUpdates.text = getString(R.string.update_checking)

        // Показываем только канал текущей сборки: APK других каналов имеет другой
        // applicationId и встал бы вторым приложением, а не обновлением.
        val channels = listOf(
            ChannelViews(
                channel = CHANNEL_RELEASE,
                textVersion = binding.textReleaseVersion,
                textDate = binding.textReleaseDate,
                textStatus = binding.textReleaseStatus,
                button = binding.buttonUpdateRelease,
                skeleton = binding.skeletonRelease
            ),
            ChannelViews(
                channel = CHANNEL_DEV,
                textVersion = binding.textDevVersion,
                textDate = binding.textDevDate,
                textStatus = binding.textDevStatus,
                button = binding.buttonUpdateDev,
                skeleton = binding.skeletonDev
            ),
            ChannelViews(
                channel = CHANNEL_NIGHTLY,
                textVersion = binding.textNightlyVersion,
                textDate = binding.textNightlyDate,
                textStatus = binding.textNightlyStatus,
                button = binding.buttonUpdateNightly,
                skeleton = binding.skeletonNightly
            )
        ).filter { it.channel == currentChannel() }

        channels.forEach { views ->
            views.textVersion.visibility = View.GONE
            views.textDate.visibility = View.GONE
            views.textStatus.text = ""
            views.button.visibility = View.GONE
            views.skeleton.visibility = View.VISIBLE
        }
        skeletonPulse.start(channels.map { it.skeleton })

        lifecycleScope.launch {
            channels.forEach { views ->
                val info = UpdateChecker.getVersionInfo(views.channel, applicationContext)
                views.skeleton.visibility = View.GONE
                views.textVersion.visibility = View.VISIBLE
                updateChannelUI(views, info)
            }
            skeletonPulse.stop()

            binding.buttonCheckUpdates.isEnabled = true
            binding.buttonCheckUpdates.text = getString(R.string.update_check)
        }
    }

    private data class ChannelViews(
        val channel: String,
        val textVersion: android.widget.TextView,
        val textDate: android.widget.TextView,
        val textStatus: android.widget.TextView,
        val button: com.google.android.material.button.MaterialButton,
        val skeleton: View
    )

    private fun updateChannelUI(views: ChannelViews, info: ChannelVersionInfo?) {
        val textVersion = views.textVersion
        val textDate = views.textDate
        val textStatus = views.textStatus
        val button = views.button

        if (info == null) {
            textVersion.text = getString(R.string.update_unavailable)
            return
        }

        val version = info.version
        if (version.isNullOrBlank()) {
            textVersion.text = getString(R.string.update_no_data)
            return
        }

        textVersion.text = getString(R.string.update_version, version)

        info.uploadedAt?.let { dateStr ->
            val formatted = formatDate(dateStr)
            if (formatted != null) {
                textDate.text = getString(R.string.update_updated, formatted)
                textDate.visibility = View.VISIBLE
            }
        }

        val remoteVersion = AppVersion.parse(version)
        if (remoteVersion != null && currentVersion != null) {
            when {
                remoteVersion > currentVersion!! -> {
                    button.visibility = View.VISIBLE
                    textStatus.text = getString(R.string.update_available)
                    textStatus.setTextColor(getColor(android.R.color.holo_green_dark))
                }
                remoteVersion == currentVersion -> {
                    textStatus.text = getString(R.string.update_installed)
                }
                else -> {
                    textStatus.text = getString(R.string.update_below_current)
                }
            }
        }
    }

    private fun setChannelButtonsEnabled(enabled: Boolean) {
        binding.buttonUpdateRelease.isEnabled = enabled
        binding.buttonUpdateDev.isEnabled = enabled
        binding.buttonUpdateNightly.isEnabled = enabled
    }

    private fun formatDate(isoDate: String): String? {
        return try {
            val inputFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
            inputFormat.timeZone = TimeZone.getTimeZone("UTC")
            val date = inputFormat.parse(isoDate.substringBefore('.').substringBefore('Z')) ?: return null
            val outputFormat = SimpleDateFormat(
                "d MMMM yyyy, HH:mm",
                resources.configuration.locales[0]
            )
            outputFormat.format(date)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse date: $isoDate", e)
            null
        }
    }

    private fun requestDownload(channel: String) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingDownloadChannel = channel
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            installPermissionLauncher.launch(intent)
            return
        }
        startDownload(channel)
    }

    private fun startDownload(channel: String) {
        if (UpdateChecker.getDownloadUrl(channel).toHttpUrlOrNull() == null) {
            Toast.makeText(this, R.string.update_invalid_url, Toast.LENGTH_SHORT).show()
            return
        }
        viewModel.startDownload(channel)
    }

    private fun observeDownloadState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    when (state) {
                        UpdateDownloadState.Idle -> Unit
                        is UpdateDownloadState.Downloading -> renderDownloadProgress(state)
                        is UpdateDownloadState.Ready -> {
                            binding.cardProgress.visibility = View.VISIBLE
                            binding.textDownloadStatus.setText(R.string.update_download_complete)
                            binding.progressDownload.isIndeterminate = false
                            binding.progressDownload.progress = 100
                            installDownloadedApk(state.file)
                        }
                        is UpdateDownloadState.Failed -> {
                            Log.e(TAG, "Update download failed: ${state.message}")
                            binding.cardProgress.visibility = View.VISIBLE
                            binding.textDownloadStatus.setText(R.string.update_download_error)
                            setChannelButtonsEnabled(true)
                        }
                        UpdateDownloadState.Interrupted -> {
                            binding.cardProgress.visibility = View.VISIBLE
                            binding.textDownloadStatus.setText(R.string.update_download_interrupted)
                            setChannelButtonsEnabled(true)
                        }
                        UpdateDownloadState.Installing -> scheduleInstallErrorHint()
                        UpdateDownloadState.InstallInterrupted -> binding.cardInstallError.visibility = View.VISIBLE
                        UpdateDownloadState.InstallFinished -> binding.cardInstallError.visibility = View.GONE
                        is UpdateDownloadState.InstallFailed -> binding.cardInstallError.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun renderDownloadProgress(state: UpdateDownloadState.Downloading) {
        binding.cardProgress.visibility = View.VISIBLE
        binding.textDownloadStatus.setText(R.string.update_downloading)
        binding.progressDownload.isIndeterminate = state.total <= 0
        if (state.total > 0) {
            val percent = (state.downloaded * 100 / state.total).toInt()
            binding.progressDownload.progress = percent
            binding.textDownloadPercent.text = getString(
                R.string.update_download_progress,
                percent,
                formatSize(state.downloaded),
                formatSize(state.total),
            )
        } else {
            binding.textDownloadPercent.text = getString(R.string.update_downloaded_size, formatSize(state.downloaded))
        }
        setChannelButtonsEnabled(false)
    }

    private fun scheduleInstallErrorHint() {
        lifecycleScope.launch {
            delay(5_000)
            // Если мы здесь — значит процесс не был убит установщиком, скорее всего ошибка
            binding.cardInstallError.visibility = View.VISIBLE
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1_048_576 -> getString(R.string.update_size_megabytes, bytes / 1_048_576.0)
            bytes >= 1024 -> getString(R.string.update_size_kilobytes, bytes / 1024.0)
            else -> getString(R.string.update_size_bytes, bytes)
        }
    }

    private fun installDownloadedApk(destFile: File) {
        if (!viewModel.claimInstall()) return

        try {
            if (!destFile.exists() || destFile.length() < MIN_APK_SIZE_BYTES) {
                Log.e(TAG, "APK invalid: size=${destFile.length()} — возможно сервер вернул не APK")
                Toast.makeText(this, R.string.update_corrupt_file, Toast.LENGTH_SHORT).show()
                viewModel.failInstall()
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                viewModel.installWithPackageInstaller(destFile)
                return
            }

            installDownloadedApkWithFileProvider(destFile)
        } catch (e: Exception) {
            Log.e(TAG, "Error installing APK", e)
            Toast.makeText(this, getString(R.string.update_install_error, e.message.orEmpty()), Toast.LENGTH_SHORT).show()
            viewModel.failInstall(e.message.orEmpty())
        }
    }

    private fun installDownloadedApkWithFileProvider(destFile: File) {
        val contentUri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            destFile
        )

        // Чистить APK после установки не нужно: он лежит в cacheDir, и
        // BarkFluffApplication.cleanupPendingUpdate() удаляет его при следующем старте.

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        // Если установка прошла успешно — процесс будет убит и корутина не выполнится.
        // Если приложение продолжает работать (ошибка установки) — через 5 сек покажем подсказку.
        scheduleInstallErrorHint()
    }

    private fun handleInstallStatusIntent(intent: Intent?): Boolean {
        if (intent?.action != INSTALL_STATUS_ACTION) return false
        setIntent(Intent(this, UpdateActivity::class.java))

        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmationIntent = getInstallConfirmationIntent(intent)
                if (confirmationIntent == null) {
                    abandonInstallSession(intent)
                    showInstallError("Не получено подтверждение установки (status=$status)")
                    return true
                }

                try {
                    startActivity(confirmationIntent)
                } catch (e: Exception) {
                    Log.e(TAG, "Error opening package installation confirmation", e)
                    abandonInstallSession(intent)
                    showInstallError(e.message.orEmpty())
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "APK installation completed")
                viewModel.completeInstall(success = true)
            }

            else -> {
                abandonInstallSession(intent)
                val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                Log.e(TAG, "APK installation failed: status=$status, message=$statusMessage")
                viewModel.completeInstall(success = false, message = statusMessage.ifBlank { "status=$status" })
                showInstallError(statusMessage.ifBlank { "status=$status" })
            }
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun getInstallConfirmationIntent(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
    }

    private fun abandonInstallSession(intent: Intent) {
        val sessionId = intent.getIntExtra(INSTALL_SESSION_ID_EXTRA, -1)
        if (sessionId != -1) runCatching { packageManager.packageInstaller.abandonSession(sessionId) }
    }

    private fun showInstallError(message: String) {
        viewModel.failInstall(message)
        binding.cardInstallError.visibility = View.VISIBLE
        Toast.makeText(
            this,
            getString(R.string.update_install_error, message.ifBlank { getString(R.string.unknown_error) }),
            Toast.LENGTH_LONG
        ).show()
    }

}
