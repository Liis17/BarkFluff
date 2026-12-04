package com.barkfluff.client.calls

import android.content.Context
import android.os.SystemClock
import android.util.Log
import barkfluff.calls.CallsApiOuterClass
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.grpc.GrpcClientRegistry
import com.barkfluff.client.grpc.STABLE_STREAM_MS
import com.barkfluff.client.grpc.TokenCoordinator
import com.barkfluff.client.grpc.jitteredBackoff
import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlin.math.min
import kotlin.math.pow

class CallEventsService private constructor(
    private val globalParamFactory: () -> GlobalParam,
    private val context: Context?,
    private val clientRegistry: GrpcClientRegistry?,
    private val callRepository: CallRepository?,
    private val tokenCoordinator: TokenCoordinator?,
) {
    constructor(
        context: Context,
        clientRegistry: GrpcClientRegistry,
        callRepository: CallRepository,
        tokenCoordinator: TokenCoordinator,
    ) : this({ GlobalParam(context) }, context, clientRegistry, callRepository, tokenCoordinator)

    internal constructor() : this({ error("The test constructor cannot start the call stream") }, null, null, null, null)

    enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED }
    enum class Phase { INCOMING, RINGING, CONNECTING, ACTIVE, ENDED }

    data class CallState(
        val callId: String,
        val phase: Phase,
        val mediaType: CallsApiOuterClass.CallMediaType,
        val callerUserId: Long = 0L,
        val chatId: String = "",
        val startedAtMs: Long = 0L,
        val endedReason: CallsApiOuterClass.CallEndReason = CallsApiOuterClass.CallEndReason.CALL_END_REASON_UNKNOWN,
        val durationSeconds: Long = 0L
    ) {
        val isTerminal: Boolean get() = phase == Phase.ENDED
    }

    private val globalParam by lazy { globalParamFactory() }
    private var serviceScope: CoroutineScope? = null
    private var streamJob: Job? = null

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _events = MutableSharedFlow<CallsApiOuterClass.CallEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<CallsApiOuterClass.CallEvent> = _events

    private val _currentCall = MutableStateFlow<CallState?>(null)
    val currentCall: StateFlow<CallState?> = _currentCall

    private val _terminalCallStates = MutableStateFlow<List<CallState>>(emptyList())
    val terminalCallStates: StateFlow<List<CallState>> = _terminalCallStates
    private val terminalCallStatesLock = Any()
    @Volatile private var sessionGeneration = 0L
    private val terminalCallStatesById = LinkedHashMap<String, CallState>()
    private val trackedCallIds = LinkedHashSet<String>()

    fun trackCall(callId: String) {
        if (callId.isBlank()) return
        synchronized(terminalCallStatesLock) {
            trackedCallIds.remove(callId)
            trackedCallIds.add(callId)
            while (trackedCallIds.size > MAX_TRACKED_CALLS) {
                trackedCallIds.remove(trackedCallIds.first())
            }
            trimTerminalCallStates()
            _terminalCallStates.value = terminalCallStatesById.values.toList()
        }
    }

    fun releaseCall(callId: String) {
        synchronized(terminalCallStatesLock) {
            trackedCallIds.remove(callId)
            trimTerminalCallStates()
            _terminalCallStates.value = terminalCallStatesById.values.toList()
        }
    }

    private fun clearSessionState() {
        synchronized(terminalCallStatesLock) {
            sessionGeneration++
            trackedCallIds.clear()
            terminalCallStatesById.clear()
            _terminalCallStates.value = emptyList()
            _currentCall.value = null
        }
    }

    fun resume() {
        val currentScope = serviceScope
        if (currentScope != null && currentScope.isActive) return

        val callsAddress = globalParam.socketCalls
        if (callsAddress.isBlank()) {
            Log.v(TAG, "resume skipped: calls endpoint is empty")
            return
        }

        // Пользователь не вошёл — стрим звонков сразу упадёт с 401
        if (globalParam.refreshToken.isNullOrBlank()) {
            Log.v(TAG, "resume skipped: пользователь не авторизован")
            return
        }

        checkNotNull(clientRegistry).createCallsClient(callsAddress, checkNotNull(context), includeDeviceInfo = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope
        val generation = sessionGeneration
        streamJob = scope.launch { streamWithReconnect(generation) }
    }

    fun pause() {
        _connectionState.value = ConnectionState.DISCONNECTED
        streamJob?.cancel()
        streamJob = null
        serviceScope?.cancel()
        serviceScope = null
    }

    fun shutdown() {
        pause()
        clearSessionState()
    }

    private suspend fun streamWithReconnect(generation: Long) {
        var attempts = 0
        while (coroutineContext.isActive && generation == sessionGeneration) {
            val registry = checkNotNull(clientRegistry)
            val epoch = registry.networkEpoch.value
            val startedAt = SystemClock.elapsedRealtime()
            try {
                _connectionState.value = ConnectionState.CONNECTING
                ensureCallsClient()
                if (!checkNotNull(tokenCoordinator).ensureValid()) {
                    throw IllegalStateException("Access token is not valid")
                }

                _connectionState.value = ConnectionState.CONNECTED
                checkNotNull(callRepository).subscribeCallEvents().collect { event ->
                    attempts = 0
                    dispatchEvent(event, generation)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (SystemClock.elapsedRealtime() - startedAt >= STABLE_STREAM_MS) attempts = 0
                attempts++
                _connectionState.value = ConnectionState.DISCONNECTED
                Log.w(TAG, "Call events stream error (attempt $attempts): ${e.message}")

                if (attempts >= TOKEN_REFRESH_AFTER_ATTEMPTS) {
                    checkNotNull(tokenCoordinator).ensureValid(forceRefresh = true)
                }

                val backoff = jitteredBackoff(
                    min(
                        BASE_BACKOFF_MS * 2.0.pow((attempts - 1).coerceAtMost(10).toDouble()),
                        MAX_BACKOFF_MS.toDouble()
                    ).toLong()
                )
                registry.delayUnlessNetworkChanges(backoff, epoch)
                // После смены сети канал звонков уже пересоздан RealtimeService вместе с остальными.
                ensureCallsClient(force = registry.networkEpoch.value == epoch)
            }
        }
    }

    internal suspend fun dispatchEvent(event: CallsApiOuterClass.CallEvent) {
        dispatchEvent(event, sessionGeneration)
    }

    private suspend fun dispatchEvent(event: CallsApiOuterClass.CallEvent, generation: Long) {
        if (generation != sessionGeneration) return
        _events.emit(event)
        handleEvent(event, generation)
    }

    private suspend fun handleEvent(event: CallsApiOuterClass.CallEvent, generation: Long) {
        when (event.eventCase) {
            CallsApiOuterClass.CallEvent.EventCase.INCOMING -> handleIncoming(event.incoming, generation)
            CallsApiOuterClass.CallEvent.EventCase.ACCEPTED -> updatePhase(event.accepted.callId, Phase.CONNECTING, generation)
            CallsApiOuterClass.CallEvent.EventCase.MEMBER -> handleParticipant(event.member, generation)
            CallsApiOuterClass.CallEvent.EventCase.REJECTED -> finishCall(event.rejected.callId, CallsApiOuterClass.CallEndReason.CALL_END_REJECTED, generation = generation)
            CallsApiOuterClass.CallEvent.EventCase.ENDED -> finishCall(event.ended.callId, event.ended.reason, event.ended.durationSeconds, generation)
            else -> Unit
        }
    }

    private suspend fun handleIncoming(event: CallsApiOuterClass.IncomingCallEvent, generation: Long) {
        val busyCall = synchronized(terminalCallStatesLock) {
            if (generation != sessionGeneration) return
            val activeCall = _currentCall.value
            if (activeCall != null && !activeCall.isTerminal && activeCall.callId != event.callId) {
                activeCall
            } else {
                trackCall(event.callId)
                _currentCall.value = CallState(
                    callId = event.callId,
                    phase = Phase.INCOMING,
                    mediaType = event.mediaType,
                    callerUserId = event.callerUserId,
                    chatId = event.chatId,
                    startedAtMs = event.startedAt.seconds * 1000L
                )
                null
            }
        }
        if (busyCall != null && generation == sessionGeneration) {
            Log.i(TAG, "Rejecting incoming call ${event.callId}: already in ${busyCall.callId}")
            checkNotNull(callRepository).reject(event.callId)
        }
    }

    private fun handleParticipant(event: CallsApiOuterClass.ParticipantEvent, generation: Long) {
        if (event.action == CallsApiOuterClass.ParticipantAction.PARTICIPANT_JOINED) {
            updatePhase(event.callId, Phase.ACTIVE, generation)
        }
    }

    private fun updatePhase(callId: String, phase: Phase, generation: Long) {
        synchronized(terminalCallStatesLock) {
            if (generation != sessionGeneration) return
            val current = _currentCall.value
            if (current?.callId == callId) _currentCall.value = current.copy(phase = phase)
        }
    }

    private fun finishCall(
        callId: String,
        reason: CallsApiOuterClass.CallEndReason,
        durationSeconds: Long = 0L,
        generation: Long,
    ) {
        synchronized(terminalCallStatesLock) {
            if (generation != sessionGeneration) return
            val current = _currentCall.value
            val terminal = if (current?.callId == callId) current.copy(
                phase = Phase.ENDED,
                endedReason = reason,
                durationSeconds = durationSeconds
            ) else CallState(
                callId = callId,
                phase = Phase.ENDED,
                mediaType = CallsApiOuterClass.CallMediaType.CALL_MEDIA_TYPE_UNKNOWN,
                endedReason = reason,
                durationSeconds = durationSeconds
            )
            terminalCallStatesById.remove(callId)
            terminalCallStatesById[callId] = terminal
            trimTerminalCallStates()
            _terminalCallStates.value = terminalCallStatesById.values.toList()
            if (current?.callId == callId) _currentCall.value = terminal
        }
    }

    private fun trimTerminalCallStates() {
        while (terminalCallStatesById.size > MAX_TERMINAL_CALL_STATES) {
            val untracked = terminalCallStatesById.keys.firstOrNull { it !in trackedCallIds }
            val evicted = untracked ?: terminalCallStatesById.keys.first()
            terminalCallStatesById.remove(evicted)
            trackedCallIds.remove(evicted)
        }
    }

    private fun ensureCallsClient(force: Boolean = false) {
        val registry = checkNotNull(clientRegistry)
        if (!force && registry.callsClient != null) return
        val callsAddress = globalParam.socketCalls
        if (callsAddress.isBlank()) throw IllegalStateException("Calls endpoint is empty")
        registry.createCallsClient(callsAddress, checkNotNull(context), includeDeviceInfo = true).getOrThrow()
    }

    companion object {
        private const val TAG = "CallEventsService"
        private const val MAX_TERMINAL_CALL_STATES = 16
        private const val MAX_TRACKED_CALLS = 4
        private const val BASE_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val TOKEN_REFRESH_AFTER_ATTEMPTS = 3
    }
}
