package com.barkfluff.client

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.Context
import android.os.Build
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.security.TlsTransportFactory
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.utils.UpdateChecker
import com.barkfluff.client.utils.UpdateServerTls
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.annotation.RequiresApi
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState
    data class Downloading(val downloaded: Long, val total: Long) : UpdateDownloadState
    data class Ready(val file: File) : UpdateDownloadState
    data class Failed(val message: String) : UpdateDownloadState
    data object Interrupted : UpdateDownloadState
    data object Installing : UpdateDownloadState
    data object InstallInterrupted : UpdateDownloadState
    data object InstallFinished : UpdateDownloadState
    data class InstallFailed(val message: String) : UpdateDownloadState
}

@HiltViewModel
class UpdateActivityViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val interruptedDownload = savedStateHandle.get<Boolean>(KEY_DOWNLOADING) == true
    private val interruptedInstall = savedStateHandle.get<Boolean>(KEY_INSTALL_STARTED) == true
    private val _state = MutableStateFlow<UpdateDownloadState>(
        when {
            interruptedInstall -> UpdateDownloadState.InstallInterrupted
            interruptedDownload -> UpdateDownloadState.Interrupted
            else -> UpdateDownloadState.Idle
        },
    )
    val state: StateFlow<UpdateDownloadState> = _state.asStateFlow()

    init {
        savedStateHandle[KEY_DOWNLOADING] = false
    }

    fun startDownload(channel: String) {
        if (_state.value is UpdateDownloadState.Downloading) return
        val url = UpdateChecker.getDownloadUrl(channel).toHttpUrlOrNull()
        if (url == null) {
            _state.value = UpdateDownloadState.Failed("")
            return
        }

        savedStateHandle[KEY_DOWNLOADING] = true
        savedStateHandle[KEY_INSTALL_STARTED] = false
        _state.value = UpdateDownloadState.Downloading(0L, -1L)
        viewModelScope.launch {
            val destination = File(context.cacheDir, UPDATE_FILE_NAME)
            try {
                downloadApk(url, destination)
                savedStateHandle[KEY_DOWNLOADING] = false
                _state.value = UpdateDownloadState.Ready(destination)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                destination.delete()
                savedStateHandle[KEY_DOWNLOADING] = false
                _state.value = UpdateDownloadState.Failed(error.message.orEmpty())
            }
        }
    }

    fun claimInstall(): Boolean {
        if (_state.value !is UpdateDownloadState.Ready || savedStateHandle.get<Boolean>(KEY_INSTALL_STARTED) == true) return false
        savedStateHandle[KEY_INSTALL_STARTED] = true
        _state.value = UpdateDownloadState.Installing
        return true
    }

    fun completeInstall(success: Boolean, message: String = "") {
        savedStateHandle[KEY_INSTALL_STARTED] = false
        _state.value = if (success) UpdateDownloadState.InstallFinished else UpdateDownloadState.InstallFailed(message)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun installWithPackageInstaller(file: File) {
        if (_state.value != UpdateDownloadState.Installing) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { installWithPackageInstallerBlocking(file) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.value = UpdateDownloadState.InstallFailed(error.message.orEmpty())
            }
        }
    }

    fun failInstall(message: String = "") {
        savedStateHandle[KEY_INSTALL_STARTED] = false
        _state.value = UpdateDownloadState.InstallFailed(message)
    }

    private suspend fun downloadApk(url: HttpUrl, destFile: File) = withContext(Dispatchers.IO) {
        val transport = TlsTransportFactory(context)
        if (transport.proxyEnabled) {
            downloadApkOnce(url, destFile, embeddedTrust = null, transport = transport)
        } else {
            UpdateServerTls.withFallback { trust ->
                downloadApkOnce(url, destFile, trust, transport)
            }
        }
    }

    private suspend fun downloadApkOnce(
        url: HttpUrl,
        destFile: File,
        embeddedTrust: UpdateServerTls.Trust?,
        transport: TlsTransportFactory,
    ) {
        val client = transport.createOkHttpClientForService(url, STORAGE_SERVICE_ID) {
            connectTimeout(30, TimeUnit.SECONDS)
            readTimeout(60, TimeUnit.SECONDS)
            callTimeout(0, TimeUnit.MILLISECONDS)
            embeddedTrust?.let { sslSocketFactory(it.socketFactory, it.trustManager) }
        }
        val request = Request.Builder().url(url).get().build()
        val expectedGeneration = transport.transportGeneration
        val call = client.newCall(request)
        val generationListener = transport.addTransportGenerationListener { generation ->
            if (generation != expectedGeneration) call.cancel()
        }
        try {
            if (transport.transportGeneration != expectedGeneration) throw IOException("Transport configuration changed")
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("Update server returned HTTP ${response.code}")
                val body = response.body ?: throw IOException("Empty update response")
                val total = body.contentLength()
                withContext(Dispatchers.Main) { reportProgress(0L, total) }
                body.byteStream().use { input ->
                    destFile.outputStream().use { output -> copyWithProgress(input, output, total) }
                }
            }
        } finally {
            generationListener?.close()
        }
    }

    private suspend fun copyWithProgress(input: InputStream, output: OutputStream, total: Long) {
        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        var downloaded = 0L
        var lastReportAt = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            downloaded += read
            val now = System.currentTimeMillis()
            if (now - lastReportAt >= PROGRESS_INTERVAL_MS) {
                lastReportAt = now
                withContext(Dispatchers.Main) { reportProgress(downloaded, total) }
            }
        }
        withContext(Dispatchers.Main) { reportProgress(downloaded, total) }
    }

    private fun reportProgress(downloaded: Long, total: Long) {
        _state.value = UpdateDownloadState.Downloading(downloaded, total)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun installWithPackageInstallerBlocking(file: File) {
        val fullScreenIntentState = if (NotificationHelper.canUseFullScreenIntent(context)) {
            PackageInstaller.SessionParams.PERMISSION_STATE_GRANTED
        } else {
            PackageInstaller.SessionParams.PERMISSION_STATE_DENIED
        }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            setPermissionState(Manifest.permission.USE_FULL_SCREEN_INTENT, fullScreenIntentState)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }

        val installer = context.packageManager.packageInstaller
        var sessionId = -1
        try {
            sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite(APK_SPLIT_NAME, 0, file.length()).use { output ->
                    file.inputStream().use { input -> input.copyTo(output, DOWNLOAD_BUFFER_BYTES) }
                    session.fsync(output)
                }
                session.commit(createInstallStatusIntentSender(sessionId))
            }
        } catch (error: Exception) {
            if (sessionId != -1) runCatching { installer.abandonSession(sessionId) }
            throw error
        }
    }

    private fun createInstallStatusIntentSender(sessionId: Int): IntentSender {
        val statusIntent = Intent(context, UpdateActivity::class.java).apply {
            action = INSTALL_STATUS_ACTION
            putExtra(INSTALL_SESSION_ID_EXTRA, sessionId)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            context,
            sessionId,
            statusIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        ).intentSender
    }

    private companion object {
        const val UPDATE_FILE_NAME = "update_pending.apk"
        const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
        const val STORAGE_SERVICE_ID = 12
        const val PROGRESS_INTERVAL_MS = 100L
        const val APK_SPLIT_NAME = "base.apk"
        const val INSTALL_STATUS_ACTION = "com.barkfluff.client.ACTION_INSTALL_STATUS"
        const val INSTALL_SESSION_ID_EXTRA = "install_session_id"
        const val KEY_DOWNLOADING = "update_download_in_progress"
        const val KEY_INSTALL_STARTED = "update_install_started"
    }
}
