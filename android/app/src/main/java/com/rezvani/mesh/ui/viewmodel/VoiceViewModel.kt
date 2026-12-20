package com.rezvani.mesh.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rezvani.mesh.MeshServiceConnection
import com.rezvani.mesh.data.DbKeyProvider
import com.rezvani.mesh.data.entities.VoiceBroadcastLogEntity
import com.rezvani.mesh.data.repositories.VoiceBroadcastLogRepository
import com.rezvani.mesh.audio.DirectVoiceCapture
import com.rezvani.mesh.radio.SendResult
import com.rezvani.mesh.radio.failureMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow

class VoiceViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(VoiceUiState())
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()

    private var capture: DirectVoiceCapture? = null

    val logs: Flow<List<VoiceBroadcastLogEntity>> =
        VoiceBroadcastLogRepository(application, DbKeyProvider.getOrCreateKey(application)).getAll()

    fun updateSeverity(level: Int) {
        _uiState.value = _uiState.value.copy(selectedSeverity = level)
    }

    fun startRecording() {
        if (_uiState.value.recording) return
        val next = DirectVoiceCapture(getApplication()) {}
        next.start()
        capture = next
        _uiState.value = _uiState.value.copy(recording = true, recordedClip = null)
    }

    fun stopRecording() {
        if (!_uiState.value.recording) return
        val active = capture
        capture = null
        val bytes = if (active != null && active.finish()) {
            active.draft()?.readBytes()
        } else {
            active?.discard()
            null
        }
        active?.discard()
        _uiState.value = _uiState.value.copy(recording = false, recordedClip = bytes)
    }

    fun sendRecorded() {
        val audio = _uiState.value.recordedClip ?: return
        if (audio.isEmpty()) return
        if (_uiState.value.sendStatus is VoiceSendStatus.Submitting) return
        val severity = _uiState.value.selectedSeverity
        _uiState.value = _uiState.value.copy(sendStatus = VoiceSendStatus.Submitting)
        viewModelScope.launch {
            val result = MeshServiceConnection.activeService
                ?.sendVoiceBroadcast(severity, 1, audio, 1000L)
                ?: SendResult.NotReady
            val status = result.toStatus()
            _uiState.value = _uiState.value.copy(
                sendStatus = status,
                recordedClip = if (status is VoiceSendStatus.Queued) null else _uiState.value.recordedClip
            )
        }
    }

    override fun onCleared() {
        capture?.discard()
        capture = null
        super.onCleared()
    }

    private fun SendResult.toStatus(): VoiceSendStatus = when (this) {
        is SendResult.Queued -> VoiceSendStatus.Queued(
            if (peerCount == 1) "Queued for 1 nearby mesh peer" else "Queued for $peerCount nearby mesh peers"
        )
        is SendResult.Failed -> VoiceSendStatus.Failed(failureMessage())
        else -> VoiceSendStatus.Failed(failureMessage())
    }
}

data class VoiceUiState(
    val selectedSeverity: Int = 1,
    val recording: Boolean = false,
    val recordedClip: ByteArray? = null,
    val sendStatus: VoiceSendStatus = VoiceSendStatus.Idle
)

sealed class VoiceSendStatus {
    data object Idle : VoiceSendStatus()
    data object Submitting : VoiceSendStatus()
    data class Queued(val message: String) : VoiceSendStatus()
    data class Failed(val message: String) : VoiceSendStatus()
}
