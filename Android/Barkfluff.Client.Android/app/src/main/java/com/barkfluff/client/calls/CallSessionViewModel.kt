package com.barkfluff.client.calls

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.domain.gateway.CallGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Owns the LiveKit room and call state across Activity configuration changes. */
@HiltViewModel
class CallSessionViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authGateway: AuthGateway,
    private val callGateway: CallGateway,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val wasRestoredAfterProcessDeath: Boolean = savedStateHandle.get<Boolean>(STATE_ACTIVITY_CREATED) == true

    val engine = LiveKitCallEngine(context.applicationContext, viewModelScope)

    var callId: String = ""
        private set
    var livekitUrl: String = ""
        private set
    var accessToken: String = ""
        private set
    var mediaType: String = ""
        private set
    var callTitle: String = ""
        private set

    var callEnded = false
    var connectionStarted = false
        private set
    var reconnectAttempt = 0
    var callStartedAtMs = 0L
    var focusedKey: String? = null
    var roomConnected = false
    var desiredMicEnabled = true
    var desiredCameraEnabled = false
    var desiredScreenShareEnabled = false
    var batteryOptimizationPromptedForSession = false
    var permissionRequestInFlight = false
    var pendingCameraToggleAfterPermission = false

    private var reconnectJob: Job? = null

    init {
        // SavedStateHandle stores only a restoration marker. Call credentials and media state stay in memory.
        savedStateHandle[STATE_ACTIVITY_CREATED] = true
    }

    fun attach(listener: LiveKitCallEngine.Listener) {
        engine.listener = listener
    }

    fun detach(listener: LiveKitCallEngine.Listener) {
        if (engine.listener === listener) engine.listener = null
    }

    fun configure(
        callId: String,
        livekitUrl: String,
        accessToken: String,
        mediaType: String,
        callTitle: String,
    ) {
        if (this.callId.isNotBlank()) return
        this.callId = callId
        this.livekitUrl = livekitUrl
        this.accessToken = accessToken
        this.mediaType = mediaType
        this.callTitle = callTitle
        desiredCameraEnabled = mediaType.equals("video", ignoreCase = true)
    }

    fun connectIfNeeded() {
        if (callEnded || connectionStarted || engine.isConnected) return
        connectionStarted = true
        viewModelScope.launch {
            val result = engine.connect(
                livekitUrl = livekitUrl,
                accessToken = accessToken,
                cameraOnStart = desiredCameraEnabled && hasPermission(Manifest.permission.CAMERA),
            )
            result.onSuccess {
                if (!desiredMicEnabled) engine.setMicrophoneEnabled(false)
                reconnectAttempt = 0
            }.onFailure {
                connectionStarted = false
                engine.listener?.onError()
            }
        }
    }

    fun reconnect(reason: String) {
        if (callEnded || reconnectJob?.isActive == true) return
        reconnectJob = viewModelScope.launch {
            engine.disconnect()
            roomConnected = false
            desiredScreenShareEnabled = false
            engine.listener?.onReconnecting()

            while (!callEnded && reconnectAttempt < MAX_RECONNECT_ATTEMPTS) {
                reconnectAttempt++
                engine.listener?.onRetrying(reason, reconnectAttempt, MAX_RECONNECT_ATTEMPTS)
                delay(reconnectDelayMs(reconnectAttempt))
                if (!authGateway.ensureValid()) continue
                val credentials = callGateway.join(callId).getOrNull() ?: continue
                livekitUrl = credentials.livekitUrl.ifBlank {
                    livekitUrl.ifBlank { GlobalParam(context).livekitUrl }
                }
                accessToken = credentials.accessToken
                connectionStarted = true
                val result = engine.connect(
                    livekitUrl = livekitUrl,
                    accessToken = accessToken,
                    cameraOnStart = desiredCameraEnabled && hasPermission(Manifest.permission.CAMERA),
                )
                if (result.isSuccess) {
                    if (!desiredMicEnabled) engine.setMicrophoneEnabled(false)
                    reconnectAttempt = 0
                    return@launch
                }
            }

            connectionStarted = false
            engine.listener?.onReconnectFailed(reason)
        }
    }

    fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    fun markEnded() {
        callEnded = true
        cancelReconnect()
        accessToken = ""
    }

    override fun onCleared() {
        cancelReconnect()
        engine.disconnect()
        accessToken = ""
        super.onCleared()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun reconnectDelayMs(attempt: Int): Long = when (attempt) {
        1 -> 2_000L
        2 -> 4_000L
        3 -> 8_000L
        4 -> 15_000L
        else -> 30_000L
    }

    private companion object {
        const val STATE_ACTIVITY_CREATED = "call_activity_created"
        const val MAX_RECONNECT_ATTEMPTS = 8
    }
}
