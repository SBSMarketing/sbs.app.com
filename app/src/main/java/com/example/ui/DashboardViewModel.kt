package com.example.ui

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.CameraDevice
import com.example.core.ConnectivityObserver
import com.example.core.OfficeCamRepository
import com.example.core.UiState
import com.example.core.friendlyMessage
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "DashboardVM"

data class PairDialogState(
    val isOpen: Boolean = false,
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
)

class DashboardViewModel(
    appContext: Context,
    private val repository: OfficeCamRepository,
    val currentUserId: String,
) : ViewModel() {

    val devicesState: StateFlow<UiState<List<CameraDevice>>> =
        repository.observeAuthorizedDevices(currentUserId)
            .map<List<CameraDevice>, UiState<List<CameraDevice>>> { UiState.Success(it) }
            .catch { error ->
                val fsErr = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (fsErr == null && error is CancellationException) throw error
                val root = fsErr ?: error
                Log.w(TAG, "Failed to observe authorized cameras", root)
                emit(UiState.Error(root.friendlyMessage("Unable to load cameras.")))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = UiState.Loading,
            )

    val isOnline: StateFlow<Boolean> = ConnectivityObserver(appContext)
        .observeIsOnline()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = true,
        )

    private val _pairDialogState = MutableStateFlow(PairDialogState())
    val pairDialogState: StateFlow<PairDialogState> = _pairDialogState.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    init {
        viewModelScope.launch {
            repository.upsertUserProfile()
        }
    }

    fun openPairDialog() {
        _pairDialogState.value = PairDialogState(isOpen = true)
    }

    fun closePairDialog() {
        _pairDialogState.value = PairDialogState(isOpen = false)
    }

    fun submitPairingCode(rawCode: String) {
        viewModelScope.launch {
            _pairDialogState.update { it.copy(isSubmitting = true, errorMessage = null) }
            repository.submitPairingRequestByCode(rawCode)
                .onSuccess { message ->
                    _pairDialogState.value = PairDialogState(isOpen = false)
                    _toastMessage.value = message
                }
                .onFailure { err ->
                    _pairDialogState.update {
                        it.copy(
                            isSubmitting = false,
                            errorMessage = err.friendlyMessage("Pairing failed. Verify the 6-character code."),
                        )
                    }
                }
        }
    }

    fun clearToast() {
        _toastMessage.value = null
    }
}
