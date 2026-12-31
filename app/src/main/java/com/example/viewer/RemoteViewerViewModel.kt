package com.example.viewer

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.CameraDevice
import com.example.core.CameraFacing
import com.example.core.ConnectivityObserver
import com.example.core.DeviceStatus
import com.example.core.OfficeCamRepository
import com.example.core.OperatingMode
import com.example.core.PeerRole
import com.example.core.PreferencesStore
import com.example.core.RemoteCommand
import com.example.core.SignalingStatus
import com.example.core.WebRtcEngine
import com.example.core.friendlyMessage
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "RemoteViewerVM"

enum class ViewerConnectionState {
    IDLE,
    WAITING_CAMERA,
    NEGOTIATING,
    LIVE,
    RECONNECTING,
    STOPPED,
    ERROR,
}

data class RemoteViewerUiState(
    val device: CameraDevice? = null,
    val connectionState: ViewerConnectionState = ViewerConnectionState.IDLE,
    val remoteVideoTrack: VideoTrack? = null,
    val isOnline: Boolean = true,
    val reconnectAttempt: Int = 0,
    val statusDetail: String = "Tap Start to connect to live feed",
    val errorMessage: String? = null,
    val lastCommandFeedback: String? = null,
)

class RemoteViewerViewModel(
    appContext: Context,
    private val repository: OfficeCamRepository,
    private val preferencesStore: PreferencesStore,
    private val deviceId: String,
    private val currentUserId: String,
) : ViewModel() {

    private val _uiState = MutableStateFlow(RemoteViewerUiState())
    val uiState: StateFlow<RemoteViewerUiState> = _uiState.asStateFlow()

    private val webRtcEngine = WebRtcEngine(appContext)
    val eglBaseContext: EglBase.Context get() = webRtcEngine.eglBase.eglBaseContext

    private var deviceObserveJob: Job? = null
    private var sessionObserveJob: Job? = null
    private var candidateObserveJob: Job? = null
    private var connectivityJob: Job? = null
    private var reconnectJob: Job? = null

    private var peerConnection: PeerConnection? = null
    private var activeSessionId: String? = null
    private val handledCandidates = ConcurrentHashMap.newKeySet<String>()
    private var userRequestedStop = false

    init {
        viewModelScope.launch {
            preferencesStore.setLastMode(OperatingMode.VIEWER)
        }
        connectivityJob = viewModelScope.launch {
            ConnectivityObserver(appContext).observeIsOnline().collect { online ->
                _uiState.update { it.copy(isOnline = online) }
                if (online && _uiState.value.connectionState == ViewerConnectionState.RECONNECTING && !userRequestedStop) {
                    connectStream()
                }
            }
        }
        observeTargetDevice()
    }

    private fun observeTargetDevice() {
        deviceObserveJob?.cancel()
        deviceObserveJob = viewModelScope.launch {
            repository.observeDevice(deviceId)
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    Log.w(TAG, "Observe device failed", fsErr ?: error)
                    _uiState.update {
                        it.copy(
                            connectionState = ViewerConnectionState.ERROR,
                            errorMessage = (fsErr ?: error).friendlyMessage("Unable to access camera device."),
                        )
                    }
                }
                .collect { device ->
                    if (device == null) {
                        _uiState.update {
                            it.copy(
                                device = null,
                                connectionState = ViewerConnectionState.ERROR,
                                errorMessage = "Camera device no longer exists or access was revoked.",
                            )
                        }
                        return@collect
                    }
                    _uiState.update { it.copy(device = device) }
                    if (_uiState.value.connectionState == ViewerConnectionState.IDLE) {
                        if (device.parsedStatus == DeviceStatus.STREAMING) {
                            _uiState.update {
                                it.copy(statusDetail = "Camera is live • Ready to connect")
                            }
                        } else {
                            _uiState.update {
                                it.copy(statusDetail = "Camera is in standby (${device.parsedStatus.name})")
                            }
                        }
                    }
                }
        }
    }

    fun connectStream() {
        val device = _uiState.value.device ?: run {
            _uiState.update { it.copy(errorMessage = "Camera record not loaded yet. Please retry.") }
            return
        }
        userRequestedStop = false
        reconnectJob?.cancel()
        cleanupSessionOnly()

        _uiState.update {
            it.copy(
                connectionState = if (device.parsedStatus == DeviceStatus.STREAMING) {
                    ViewerConnectionState.NEGOTIATING
                } else {
                    ViewerConnectionState.WAITING_CAMERA
                },
                statusDetail = if (device.parsedStatus == DeviceStatus.STREAMING) {
                    "Creating encrypted WebRTC session…"
                } else {
                    "Waiting for camera device to broadcast…"
                },
                errorMessage = null,
            )
        }

        viewModelScope.launch {
            if (device.parsedStatus != DeviceStatus.STREAMING) {
                repository.sendRemoteCommand(device.id, RemoteCommand.START, device.commandSeq)
            }
            val result = repository.createViewerJoinSession(device)
            result.fold(
                onSuccess = { sessionId ->
                    activeSessionId = sessionId
                    startNegotiation(device, sessionId)
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            connectionState = ViewerConnectionState.ERROR,
                            errorMessage = err.friendlyMessage("Could not open signaling session."),
                        )
                    }
                },
            )
        }
    }

    private fun startNegotiation(device: CameraDevice, sessionId: String) {
        val pc = webRtcEngine.createPeerConnection(
            onIceCandidate = { candidate ->
                viewModelScope.launch(Dispatchers.IO) {
                    repository.addIceCandidate(
                        deviceId = device.id,
                        sessionId = sessionId,
                        ownerId = device.ownerId,
                        viewerUid = currentUserId,
                        role = PeerRole.VIEWER,
                        sdpMid = candidate.sdpMid ?: "0",
                        sdpMLineIndex = candidate.sdpMLineIndex,
                        candidate = candidate.sdp,
                    )
                }
            },
            onConnectionStateChange = { state ->
                Log.d(TAG, "Viewer PeerConnection state: $state")
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        _uiState.update {
                            it.copy(
                                connectionState = ViewerConnectionState.LIVE,
                                reconnectAttempt = 0,
                                statusDetail = "Live • DTLS-SRTP encrypted peer stream",
                                errorMessage = null,
                            )
                        }
                    }
                    PeerConnection.PeerConnectionState.CONNECTING -> {
                        _uiState.update {
                            it.copy(
                                connectionState = ViewerConnectionState.NEGOTIATING,
                                statusDetail = "Establishing peer connection…",
                            )
                        }
                    }
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.FAILED,
                    -> {
                        if (!userRequestedStop) {
                            scheduleReconnect()
                        }
                    }
                    PeerConnection.PeerConnectionState.CLOSED -> {
                        if (userRequestedStop) {
                            _uiState.update {
                                it.copy(
                                    connectionState = ViewerConnectionState.STOPPED,
                                    statusDetail = "Stream stopped by user",
                                )
                            }
                        }
                    }
                    else -> Unit
                }
            },
            onRemoteVideoTrack = { track ->
                _uiState.update { it.copy(remoteVideoTrack = track) }
            },
        ) ?: run {
            _uiState.update {
                it.copy(
                    connectionState = ViewerConnectionState.ERROR,
                    errorMessage = "WebRTC initialization failed on this device.",
                )
            }
            return
        }

        peerConnection = pc

        // Observe SDP Offer from camera
        sessionObserveJob?.cancel()
        sessionObserveJob = viewModelScope.launch {
            repository.observeSession(device.id, sessionId)
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    Log.w(TAG, "Session observe error", fsErr ?: error)
                }
                .collect { session ->
                    if (session == null || session.parsedStatus == SignalingStatus.CLOSED) {
                        if (!userRequestedStop) {
                            scheduleReconnect()
                        }
                        return@collect
                    }
                    val offerSdp = session.offerSdp
                    if (!offerSdp.isNullOrBlank() && pc.remoteDescription == null) {
                        _uiState.update {
                            it.copy(
                                connectionState = ViewerConnectionState.NEGOTIATING,
                                statusDetail = "Offer received • Sending answer…",
                            )
                        }
                        pc.setRemoteDescription(
                            object : org.webrtc.SdpObserver {
                                override fun onCreateSuccess(sdp: SessionDescription) = Unit
                                override fun onCreateFailure(err: String?) = Unit
                                override fun onSetFailure(err: String?) {
                                    _uiState.update {
                                        it.copy(
                                            connectionState = ViewerConnectionState.ERROR,
                                            errorMessage = "SDP offer error: $err",
                                        )
                                    }
                                }
                                override fun onSetSuccess() {
                                    webRtcEngine.createAnswer(
                                        pc = pc,
                                        onSuccess = { answer ->
                                            viewModelScope.launch(Dispatchers.IO) {
                                                repository.postViewerAnswer(
                                                    deviceId = device.id,
                                                    sessionId = sessionId,
                                                    sdp = answer.description,
                                                )
                                            }
                                        },
                                        onFailure = { err ->
                                            _uiState.update {
                                                it.copy(
                                                    connectionState = ViewerConnectionState.ERROR,
                                                    errorMessage = "SDP answer error: $err",
                                                )
                                            }
                                        },
                                    )
                                }
                            },
                            SessionDescription(SessionDescription.Type.OFFER, offerSdp),
                        )
                    }
                }
        }

        // Observe ICE candidates from Camera
        candidateObserveJob?.cancel()
        candidateObserveJob = viewModelScope.launch {
            repository.observeIceCandidates(
                deviceId = device.id,
                sessionId = sessionId,
                ownerId = device.ownerId,
                viewerUid = currentUserId,
                filterRole = PeerRole.CAMERA,
            )
                .catch { error ->
                    Log.w(TAG, "ICE observe error: ${error.message}")
                }
                .collect { candidates ->
                    candidates.forEach { doc ->
                        if (handledCandidates.add("${sessionId}:${doc.id}")) {
                            pc.addIceCandidate(
                                IceCandidate(doc.sdpMid, doc.sdpMLineIndex.toInt(), doc.candidate),
                            )
                        }
                    }
                }
        }
    }

    private fun scheduleReconnect() {
        val nextAttempt = _uiState.value.reconnectAttempt + 1
        if (nextAttempt > MAX_RECONNECT_ATTEMPTS) {
            _uiState.update {
                it.copy(
                    connectionState = ViewerConnectionState.ERROR,
                    statusDetail = "Connection lost",
                    errorMessage = "Unable to reach camera after $MAX_RECONNECT_ATTEMPTS attempts. Tap Retry.",
                )
            }
            return
        }
        reconnectJob?.cancel()
        reconnectJob = viewModelScope.launch {
            val backoffMs = 2000L * nextAttempt
            _uiState.update {
                it.copy(
                    connectionState = ViewerConnectionState.RECONNECTING,
                    reconnectAttempt = nextAttempt,
                    statusDetail = "Reconnecting ($nextAttempt/$MAX_RECONNECT_ATTEMPTS)…",
                )
            }
            delay(backoffMs)
            if (!userRequestedStop) {
                connectStream()
            }
        }
    }

    fun stopStream() {
        userRequestedStop = true
        reconnectJob?.cancel()
        cleanupSessionOnly()
        _uiState.update {
            it.copy(
                connectionState = ViewerConnectionState.STOPPED,
                remoteVideoTrack = null,
                reconnectAttempt = 0,
                statusDetail = "Stream stopped",
            )
        }
    }

    fun sendSwitchCameraCommand() {
        val device = _uiState.value.device ?: return
        val nextLens = if (device.parsedFacing == CameraFacing.BACK) "Front" else "Rear"
        viewModelScope.launch {
            repository.sendRemoteCommand(device.id, RemoteCommand.SWITCH_CAMERA, device.commandSeq)
                .onSuccess {
                    _uiState.update {
                        it.copy(lastCommandFeedback = "Switching camera to $nextLens lens…")
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(errorMessage = err.friendlyMessage("Could not switch remote camera."))
                    }
                }
        }
    }

    fun sendRemoteStopCameraCommand() {
        val device = _uiState.value.device ?: return
        viewModelScope.launch {
            repository.sendRemoteCommand(device.id, RemoteCommand.STOP, device.commandSeq)
                .onSuccess {
                    stopStream()
                    _uiState.update { it.copy(lastCommandFeedback = "Sent stop signal to camera unit.") }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(errorMessage = err.friendlyMessage("Could not stop remote camera."))
                    }
                }
        }
    }

    fun clearFeedback() {
        _uiState.update { it.copy(errorMessage = null, lastCommandFeedback = null) }
    }

    private fun cleanupSessionOnly() {
        val oldSession = activeSessionId
        activeSessionId = null
        sessionObserveJob?.cancel()
        candidateObserveJob?.cancel()
        handledCandidates.clear()

        peerConnection?.let { pc ->
            try {
                pc.close()
                pc.dispose()
            } catch (_: Exception) {
            }
        }
        peerConnection = null
        _uiState.update { it.copy(remoteVideoTrack = null) }

        if (!oldSession.isNullOrBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                repository.updateSessionStatus(deviceId, oldSession, SignalingStatus.CLOSED)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        userRequestedStop = true
        reconnectJob?.cancel()
        connectivityJob?.cancel()
        deviceObserveJob?.cancel()
        cleanupSessionOnly()
        webRtcEngine.dispose()
    }

    private companion object {
        const val MAX_RECONNECT_ATTEMPTS = 3
    }
}
