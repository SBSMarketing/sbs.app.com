package com.example.camera

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.CameraDevice
import com.example.core.CameraFacing
import com.example.core.OfficeCamRepository
import com.example.core.OperatingMode
import com.example.core.PairingRequest
import com.example.core.PreferencesStore
import com.example.core.SecurityEvent
import com.example.core.friendlyMessage
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "CameraDeviceVM"

data class CameraDeviceUiState(
    val isLoading: Boolean = true,
    val device: CameraDevice? = null,
    val pairingRequests: List<PairingRequest> = emptyList(),
    val securityEvents: List<SecurityEvent> = emptyList(),
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val isRotatingCode: Boolean = false,
)

class CameraDeviceViewModel(
    private val repository: OfficeCamRepository,
    private val preferencesStore: PreferencesStore,
    private val currentUserId: String,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CameraDeviceUiState())
    val uiState: StateFlow<CameraDeviceUiState> = _uiState.asStateFlow()

    val runtimeState: StateFlow<CameraRuntimeState> = CameraServiceBridge.state

    private var deviceObserveJob: Job? = null
    private var requestsObserveJob: Job? = null
    private var eventsObserveJob: Job? = null

    init {
        registerAndObserveLocalCamera()
    }

    fun registerAndObserveLocalCamera(desiredName: String? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            preferencesStore.setLastMode(OperatingMode.CAMERA)
            val savedId = preferencesStore.localDeviceIdFlow.firstOrNull()
            val result = repository.ensureLocalCameraDevice(savedId, desiredName)
            result.fold(
                onSuccess = { device ->
                    preferencesStore.setLocalDevice(device.id, device.deviceName)
                    _uiState.update { it.copy(isLoading = false, device = device) }
                    attachObservers(device.id, device.ownerId)
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.friendlyMessage("Unable to register this Camera Device."),
                        )
                    }
                },
            )
        }
    }

    private fun attachObservers(deviceId: String, ownerId: String) {
        deviceObserveJob?.cancel()
        requestsObserveJob?.cancel()
        eventsObserveJob?.cancel()

        deviceObserveJob = viewModelScope.launch {
            repository.observeDevice(deviceId)
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    Log.w(TAG, "Device stream error", fsErr ?: error)
                    _uiState.update {
                        it.copy(errorMessage = (fsErr ?: error).friendlyMessage("Failed to sync camera status."))
                    }
                }
                .collect { device ->
                    if (device != null) {
                        _uiState.update { it.copy(device = device, isLoading = false) }
                    }
                }
        }

        requestsObserveJob = viewModelScope.launch {
            repository.observePairingRequests(deviceId, ownerId)
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    Log.w(TAG, "Pairing request stream error", fsErr ?: error)
                }
                .collect { requests ->
                    _uiState.update { it.copy(pairingRequests = requests) }
                }
        }

        eventsObserveJob = viewModelScope.launch {
            repository.observeSecurityEvents(deviceId, ownerId)
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    Log.w(TAG, "Security events stream error", fsErr ?: error)
                }
                .collect { events ->
                    _uiState.update { it.copy(securityEvents = events) }
                }
        }
    }

    fun startStreaming(context: Context) {
        val device = _uiState.value.device ?: return
        CameraStreamingService.start(
            context = context,
            deviceId = device.id,
            ownerId = device.ownerId,
            facing = runtimeState.value.facing,
        )
    }

    fun stopStreaming(context: Context) {
        CameraStreamingService.stop(context)
    }

    fun switchCameraLens(context: Context) {
        if (runtimeState.value.isStreaming) {
            CameraStreamingService.switchLens(context)
        } else {
            val device = _uiState.value.device ?: return
            val nextFacing = device.parsedFacing.toggled()
            CameraServiceBridge.update { it.copy(facing = nextFacing) }
            viewModelScope.launch {
                repository.updateCameraState(deviceId = device.id, facing = nextFacing)
            }
        }
    }

    fun renameDevice(newName: String) {
        val trimmed = newName.trim().take(60)
        val device = _uiState.value.device ?: return
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            repository.updateCameraState(deviceId = device.id, deviceName = trimmed)
                .onSuccess {
                    preferencesStore.setLocalDevice(device.id, trimmed)
                    _uiState.update { it.copy(statusMessage = "Renamed camera to $trimmed") }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(errorMessage = err.friendlyMessage("Could not rename camera.")) }
                }
        }
    }

    fun rotatePairingCode() {
        val device = _uiState.value.device ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isRotatingCode = true, errorMessage = null) }
            repository.rotatePairingCode(device)
                .onSuccess { code ->
                    _uiState.update {
                        it.copy(
                            isRotatingCode = false,
                            statusMessage = "Pairing code rotated to $code",
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isRotatingCode = false,
                            errorMessage = err.friendlyMessage("Failed to rotate pairing code."),
                        )
                    }
                }
        }
    }

    fun approveRequest(request: PairingRequest) {
        val device = _uiState.value.device ?: return
        viewModelScope.launch {
            repository.approvePairingRequest(device, request)
                .onSuccess {
                    _uiState.update { it.copy(statusMessage = "Approved viewer ${request.viewerName}") }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(errorMessage = err.friendlyMessage("Failed to approve viewer.")) }
                }
        }
    }

    fun denyRequest(request: PairingRequest) {
        val device = _uiState.value.device ?: return
        viewModelScope.launch {
            repository.denyPairingRequest(device.id, request.viewerUid)
                .onFailure { err ->
                    _uiState.update { it.copy(errorMessage = err.friendlyMessage("Failed to deny request.")) }
                }
        }
    }

    fun revokeViewer(viewerUid: String) {
        val device = _uiState.value.device ?: return
        if (viewerUid == currentUserId) return
        viewModelScope.launch {
            repository.revokeViewer(device, viewerUid)
                .onSuccess {
                    _uiState.update { it.copy(statusMessage = "Viewer access revoked.") }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(errorMessage = err.friendlyMessage("Failed to revoke viewer.")) }
                }
        }
    }

    fun clearBanner() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }
}
