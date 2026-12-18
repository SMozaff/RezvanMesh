// android/app/src/main/java/com/rezvani/mesh/ui/viewmodel/EmergencyViewModel.kt

package com.rezvani.mesh.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rezvani.mesh.MeshServiceConnection
import com.rezvani.mesh.radio.SendResult
import com.rezvani.mesh.radio.failureMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import org.json.JSONArray

class EmergencyViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(EmergencyUiState())
    val uiState: StateFlow<EmergencyUiState> = _uiState.asStateFlow()

    private var receiptJob: Job? = null

    fun updateSeverity(level: Int) {
        _uiState.value = _uiState.value.copy(selectedSeverity = level)
    }

    /**
     * Submits a signed emergency payload to the local mesh transport. The UI
     * never describes this as delivered because the current protocol does not
     * produce a remote acknowledgement on this path.
     */
    fun sendEmergencyAlert() {
        if (_uiState.value.sendStatus is EmergencySendStatus.Submitting) return
        receiptJob?.cancel()
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(sendStatus = EmergencySendStatus.Submitting)
            val messageText = "EMERGENCY LEVEL ${_uiState.value.selectedSeverity}"
            val result = MeshServiceConnection.activeService
                ?.sendBroadcast(messageText.toByteArray())
                ?: SendResult.NotReady
            _uiState.value = _uiState.value.copy(sendStatus = result.toEmergencyStatus())
            if (result is SendResult.Queued) observeReceipts(result)
        }
    }

    private fun observeReceipts(result: SendResult.Queued) {
        receiptJob?.cancel()
        receiptJob = viewModelScope.launch {
            repeat(60) {
                val bytes = MeshServiceConnection.activeService?.emergencyReceiptStatus()
                if (bytes != null) {
                    val statuses = JSONArray(String(bytes, Charsets.UTF_8))
                    val counts = (0 until statuses.length()).map { index ->
                        val item = statuses.getJSONObject(index)
                        val confirmed = item.getInt("confirmed")
                        "${item.getString("id").take(8)}: ${if (confirmed >= 64) "64+ (cap)" else confirmed.toString()} confirmed, ${item.optInt("relayed")} via relay, ${item.optInt("verifiedRelays")} distinct signed relay proofs"
                    }
                    val summary = if (counts.isEmpty()) "No active local alert receipt window."
                        else "Active local alerts (ID prefix): " + counts.joinToString("; ")
                    if (_uiState.value.sendStatus is EmergencySendStatus.Queued) {
                        _uiState.value = _uiState.value.copy(
                            sendStatus = EmergencySendStatus.Queued(
                                "Queued for ${result.peerCount} nearby peers. $summary. Signed peer claims only; total propagation unknown."
                            )
                        )
                    }
                }
                delay(2000)
            }
        }
    }

    private fun SendResult.toEmergencyStatus(): EmergencySendStatus = when (this) {
        is SendResult.Queued -> EmergencySendStatus.Queued(
            if (peerCount == 1) {
                "Alert queued for 1 nearby mesh peer. Waiting for authenticated peer receipts; total propagation unknown."
            } else {
                "Alert queued for $peerCount nearby mesh peers. Delivery is not yet confirmed."
            }
        )
        else -> EmergencySendStatus.Failed(failureMessage())
    }
}

data class EmergencyUiState(
    val selectedSeverity: Int = 1,
    val sendStatus: EmergencySendStatus = EmergencySendStatus.Idle
)

sealed class EmergencySendStatus {
    data object Idle : EmergencySendStatus()
    data object Submitting : EmergencySendStatus()
    data class Queued(val message: String) : EmergencySendStatus()
    data class Failed(val message: String) : EmergencySendStatus()
}
