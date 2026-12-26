package com.barkfluff.client.audio

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

internal val SPEAKER_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()

private val EARPIECE_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(C.USAGE_VOICE_COMMUNICATION).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()

private const val ENTER_REWIND_MS = 500L

private val EXTERNAL_OUTPUTS = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_ACCESSORY,
    AudioDeviceInfo.TYPE_BLE_BROADCAST,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    AudioDeviceInfo.TYPE_HEARING_AID,
)

/**
 * Переключает плеер между разговорным динамиком и обычным маршрутом.
 * Media3 не умеет управлять фокусом для USAGE_VOICE_COMMUNICATION, поэтому у уха фокус держит вызывающий код.
 */
internal fun ExoPlayer.setEarpieceRoute(earpiece: Boolean, restorePositionMs: Long? = null) {
    val position = currentPosition
    if (earpiece) setAudioAttributes(EARPIECE_AUDIO_ATTRIBUTES, false)
    else setAudioAttributes(SPEAKER_AUDIO_ATTRIBUTES, true)
    if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) return
    // Смена атрибутов сбрасывает буфер AudioTrack: без перемотки хвост пропадёт, а конец трека наступит раньше.
    // Перемотку на текущую миллисекунду ExoPlayer пропускает, поэтому цель всегда отличается от позиции.
    val rewind = if (earpiece) ENTER_REWIND_MS else 1L
    seekTo(restorePositionMs ?: if (position == 0L) 1L else (position - rewind).coerceAtLeast(0L))
}

/** Ведёт голосовое в разговорный динамик, пока телефон у уха. Создавать и вызывать на главном потоке. */
internal class VoiceEarpieceController(private val context: Context, private val player: ExoPlayer) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val proximity: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        ?.takeIf { powerManager.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
    private val gravity: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val screenLock = powerManager
        .newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "BarkFluff:VoiceEarpiece")
        .apply { setReferenceCounted(false) }
    private val handler = Handler(Looper.getMainLooper())
    private val lifecycle = ProcessLifecycleOwner.get().lifecycle

    private var gate: EarpieceGate? = null
    private var focusRequest: AudioFocusRequest? = null
    private var active = false
    private var released = false

    private val checkGate = Runnable(::evaluateGate)

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val gate = gate ?: return
            if (event.sensor.type == Sensor.TYPE_PROXIMITY) {
                val delay = gate.onProximity(event.values[0], SystemClock.uptimeMillis()) ?: return
                handler.removeCallbacks(checkGate)
                handler.postDelayed(checkGate, delay)
            } else {
                gate.onGravity(event.values[2])
                evaluateGate()
            }
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = update()
        override fun onIsPlayingChanged(isPlaying: Boolean) = update()
        override fun onPlaybackStateChanged(playbackState: Int) = update()
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = update()
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = update()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = update()
    }

    private val modeListener = AudioManager.OnModeChangedListener { update() }
    private val routeListener = AudioManager.OnCommunicationDeviceChangedListener { update() }

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = update()
        override fun onStop(owner: LifecycleOwner) {
            update()
            if (pauseVoiceInBackground(PlaybackPreferences(context).pauseVoice, conditions().voiceItem, active)) {
                player.pause()
            }
        }
    }

    init {
        player.addListener(playerListener)
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        audioManager.addOnModeChangedListener(context.mainExecutor, modeListener)
        audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, routeListener)
        lifecycle.addObserver(lifecycleObserver)
    }

    fun release() {
        released = true
        active = false
        player.removeListener(playerListener)
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        audioManager.removeOnModeChangedListener(modeListener)
        audioManager.removeOnCommunicationDeviceChangedListener(routeListener)
        lifecycle.removeObserver(lifecycleObserver)
        stopListening()
        abandonFocus()
        releaseScreen()
    }

    private fun conditions(): EarpieceConditions {
        val state = player.playbackState
        return EarpieceConditions(
            voiceItem = player.currentMediaItem?.mediaMetadata?.extras?.getBoolean("is_voice") == true,
            playing = player.playWhenReady && (state == Player.STATE_READY || state == Player.STATE_BUFFERING),
            ended = state == Player.STATE_ENDED,
            failed = player.playerError != null,
            externalOutput = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in EXTERNAL_OUTPUTS },
            earpieceSelected = audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            normalMode = audioManager.mode == AudioManager.MODE_NORMAL,
        )
    }

    private fun update() {
        if (released || proximity == null) return
        if (active) {
            // Погашение экрана у уха может вызвать onStop. В активном режиме это допустимо.
            conditions().exitReason()?.let(::exit)
        } else if (canEnter()) {
            startListening(proximity)
        } else {
            stopListening()
        }
    }

    private fun canEnter(): Boolean = player.isPlaying && powerManager.isInteractive &&
        conditions().canListen(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))

    private fun startListening(proximity: Sensor) {
        if (gate != null) return
        gate = EarpieceGate(proximity.maximumRange, gravity != null)
        sensorManager.registerListener(sensorListener, proximity, SensorManager.SENSOR_DELAY_NORMAL)
        gravity?.let { sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    private fun stopListening() {
        if (gate == null) return
        gate = null
        handler.removeCallbacks(checkGate)
        sensorManager.unregisterListener(sensorListener)
    }

    private fun evaluateGate() {
        val gate = gate ?: return
        val now = SystemClock.uptimeMillis()
        if (active) {
            if (gate.shouldExit(now)) exit(EarpieceExit.PAUSE)
        } else if (gate.shouldEnter(now) && canEnter() &&
            // ProcessLifecycleOwner сообщает об уходе в фон с задержкой.
            WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() }
        ) enter(::requestFocus)
    }

    internal fun enter(requestFocus: () -> Boolean) {
        val originalPosition = player.currentPosition
        // Слушатели плеера вызываются синхронно, поэтому флаг меняется до обращений к плееру.
        active = true
        player.setEarpieceRoute(true)
        if (!active) return
        if (!requestFocus()) {
            exit(EarpieceExit.PAUSE, originalPosition)
            return
        }
        screenLock.acquire()
    }

    private fun exit(reason: EarpieceExit, restorePositionMs: Long? = null) {
        active = false
        stopListening()
        // Пауза раньше маршрута: иначе остаток буфера прозвучит вслух.
        if (reason == EarpieceExit.PAUSE) player.pause()
        abandonFocus()
        player.setEarpieceRoute(false, restorePositionMs)
        releaseScreen()
        update()
    }

    private fun requestFocus(): Boolean {
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                // Колбэк отпущенного запроса может прийти уже после выхода или нового входа.
                if (change < 0 && focusRequest === request) exit(EarpieceExit.PAUSE)
            }, handler)
            .build()
        focusRequest = request
        return audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focusRequest?.let(audioManager::abandonAudioFocusRequest)
        focusRequest = null
    }

    private fun releaseScreen() {
        if (screenLock.isHeld) screenLock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
    }
}
