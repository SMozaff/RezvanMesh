package com.rezvani.mesh.ui.viewmodel

import android.content.Context
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import com.rezvani.mesh.backup.IdentityBackupHelper
import com.rezvani.mesh.ui.screens.OnboardingStep
import com.rezvani.mesh.ui.screens.OnboardingUiState

class OnboardingViewModel : ViewModel() {

    private val _uiState = mutableStateOf(OnboardingUiState())
    val uiState: State<OnboardingUiState> = _uiState

    fun enterMesh(context: Context) {
        _uiState.value = _uiState.value.copy(isLoading = true, errorMessage = null)

        try {
            val existingSeed = IdentityBackupHelper.loadSeed(context)
            if (existingSeed != null) {
                existingSeed.fill(0)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    step = OnboardingStep.DONE
                )
                return
            }

            error("Identity setup must be completed before entering the mesh.")
        } catch (e: Exception) {
            _uiState.value = _uiState.value.copy(
                isLoading = false,
                errorMessage = e.message ?: "Failed to create identity"
            )
        }
    }
}
