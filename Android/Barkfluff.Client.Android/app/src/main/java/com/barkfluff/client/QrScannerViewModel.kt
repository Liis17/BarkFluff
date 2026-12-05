package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import barkfluff.fast.auth.FastAuthApiOuterClass
import com.barkfluff.client.domain.gateway.FastAuthGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface QrScanState {
    data object Idle : QrScanState
    data object Scanning : QrScanState
    data class Scanned(val fastAuthId: String, val response: FastAuthApiOuterClass.ScanFastAuthResponse) : QrScanState
    data class Failed(val error: Throwable?) : QrScanState
    data object Interrupted : QrScanState
}

@HiltViewModel
class QrScannerViewModel @Inject constructor(
    private val fastAuthGateway: FastAuthGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val wasRestoredAfterProcessDeath =
        savedStateHandle.get<Boolean>(KEY_SCAN_PENDING) == true ||
            savedStateHandle.get<Boolean>(KEY_SCAN_COMPLETED) == true
    private val _state = MutableStateFlow<QrScanState>(
        if (wasRestoredAfterProcessDeath) QrScanState.Interrupted else QrScanState.Idle,
    )
    val state: StateFlow<QrScanState> = _state.asStateFlow()
    private var resultClaimed = false

    fun scan(fastAuthId: String) {
        if (_state.value != QrScanState.Idle) return
        savedStateHandle[KEY_SCAN_PENDING] = true
        _state.value = QrScanState.Scanning
        viewModelScope.launch {
            val result = try {
                fastAuthGateway.scan(fastAuthId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            savedStateHandle[KEY_SCAN_PENDING] = false
            savedStateHandle[KEY_SCAN_COMPLETED] = true
            _state.value = result.fold(
                onSuccess = { QrScanState.Scanned(fastAuthId, it) },
                onFailure = { QrScanState.Failed(it) },
            )
        }
    }

    fun claimResult(): Boolean {
        if (_state.value !is QrScanState.Scanned || resultClaimed) return false
        resultClaimed = true
        return true
    }

    private companion object {
        const val KEY_SCAN_PENDING = "qr_scan_pending"
        const val KEY_SCAN_COMPLETED = "qr_scan_completed"
    }
}
