package com.example.camera

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.example.MainActivity
import com.example.OfficeCamApplication
import com.example.R
import com.example.core.CameraFacing
import com.example.core.ConnectivityObserver
import com.example.core.DeviceStatus
import com.example.core.OfficeCamRepository
import com.example.core.PeerRole
import com.example.core.RemoteCommand
import com.example.core.SecurityEventType
import com.example.core.SignalingSession
import com.example.core.SignalingStatus
import com.example.core.WebRtcEngine
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val TAG = "CameraStreamingService"

data class CameraRuntimeState(
    val isStreaming: Boolean = false,
    val activeDeviceId: String? = null,
    val facing: CameraFacing = CameraFacing.BACK,
    val activeViewerCount: Int = 0,
    val fps: Int = 0,
    val connectionSummary: String = "Standby",
    val isOnline: Boolean = true,
    val errorMessage: String? = null,
)

/**
 * Shared state bridge between [CameraStreamingService] and Compose UI.
 */
object CameraServiceBridge {
    private val _state = MutableStateFlow(CameraRuntimeState())
    val state: StateFlow<CameraRuntimeState> = _state.asStateFlow()

    @Volatile
    var previewSurfaceProvider: Preview.SurfaceProvider? = null
        set(value) {
            field = value
            onPreviewProviderChanged?.invoke(value)
        }

    internal var onPreviewProviderChanged: ((Preview.SurfaceProvider?) -> Unit)? = null

    internal fun update(transform: (CameraRuntimeState) -> CameraRuntimeState) {
        _state.update(transform)
    }

    internal fun reset() {
        _state.value = CameraRuntimeState()
    }
}

/**
 * Android 14+ compliant Camera Foreground Service using `foregroundServiceType="camera"`.
 * Owns CameraX ([ProcessCameraProvider]) and pushes live YUV frames directly into [WebRtcEngine].
 * Always displays a persistent notification with an explicit Stop action — never covert.
 */
class CameraStreamingService : LifecycleService() {

    private var repository: OfficeCamRepository? = null
    private var webRtcEngine: WebRtcEngine? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var analysisExecutor: ExecutorService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var previewUseCase: Preview? = null

    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val candidateJobs = ConcurrentHashMap<String, Job>()
    private val sessionJobs = ConcurrentHashMap<String, Job>()
    private val handledCandidates = ConcurrentHashMap.newKeySet<String>()
    private val offeredSessions = ConcurrentHashMap.newKeySet<String>()

    private var deviceObserveJob: Job? = null
    private var sessionsObserveJob: Job? = null
    private var connectivityJob: Job? = null
    private var heartbeatJob: Job? = null

    private var activeDeviceId: String? = null
    private var activeOwnerId: String? = null
    private var currentFacing: CameraFacing = CameraFacing.BACK
    private var lastHandledCommandSeq: Long = -1L

    private var frameCount = 0
    private var lastFpsTimestampMs = 0L

    override fun onCreate() {
        super.onCreate()
        repository = OfficeCamRepository(applicationContext)
        analysisExecutor = Executors.newSingleThreadExecutor()
        CameraServiceBridge.onPreviewProviderChanged = { provider ->
            previewUseCase?.surfaceProvider = provider
        }
        connectivityJob = lifecycleScope.launch {
            ConnectivityObserver(applicationContext).observeIsOnline().collect { online ->
                CameraServiceBridge.update { it.copy(isOnline = online) }
                if (online && activeDeviceId != null && CameraServiceBridge.state.value.isStreaming) {
                    peerConnections.values.forEach { pc ->
                        if (pc.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED ||
                            pc.connectionState() == PeerConnection.PeerConnectionState.FAILED
                        ) {
                            pc.restartIce()
                        }
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> {
                val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID)
                val ownerId = intent.getStringExtra(EXTRA_OWNER_ID) ?: Firebase.auth.currentUser?.uid
                val facing = CameraFacing.fromRaw(intent.getStringExtra(EXTRA_FACING))
                if (deviceId.isNullOrBlank() || ownerId.isNullOrBlank()) {
                    Log.w(TAG, "Missing deviceId or ownerId; aborting start.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!hasCameraPermission()) {
                    CameraServiceBridge.update {
                        it.copy(errorMessage = "Camera permission is required before streaming.")
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundStreaming(deviceId, ownerId, facing)
            }
            ACTION_SWITCH_CAMERA -> {
                switchCameraLens()
            }
            ACTION_STOP -> {
                stopStreamingAndSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundStreaming(deviceId: String, ownerId: String, facing: CameraFacing) {
        activeDeviceId = deviceId
        activeOwnerId = ownerId
        currentFacing = facing

        // Start foreground immediately with CAMERA service type
        val notification = buildNotification(facing)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground camera service", e)
            CameraServiceBridge.update {
                it.copy(
                    isStreaming = false,
                    errorMessage = "Could not start camera foreground service: ${e.localizedMessage}",
                )
            }
            stopSelf()
            return
        }

        acquireWakeLock()

        if (webRtcEngine == null) {
            webRtcEngine = WebRtcEngine(applicationContext)
        }
        webRtcEngine?.startLocalVideoTrack()

        CameraServiceBridge.update {
            it.copy(
                isStreaming = true,
                activeDeviceId = deviceId,
                facing = facing,
                connectionSummary = "Broadcasting • Waiting for viewer",
                errorMessage = null,
            )
        }

        bindCameraX(facing)
        observeDeviceCommands(deviceId)
        observeIncomingSessions(deviceId, ownerId)
        startHeartbeatLoop(deviceId)

        lifecycleScope.launch(Dispatchers.IO) {
            repository?.updateCameraState(
                deviceId = deviceId,
                status = DeviceStatus.STREAMING,
                facing = facing,
            )
            repository?.logSecurityEvent(
                deviceId = deviceId,
                ownerId = ownerId,
                type = SecurityEventType.STREAM_STARTED,
                message = "Camera streaming started (${facing.name} lens)",
            )
        }
    }

    private fun bindCameraX(facing: CameraFacing) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val selector = if (facing == CameraFacing.FRONT) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }

                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        ),
                    )
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .build()
                    .also {
                        it.surfaceProvider = CameraServiceBridge.previewSurfaceProvider
                    }
                previewUseCase = preview

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()

                val executor = analysisExecutor ?: Executors.newSingleThreadExecutor().also {
                    analysisExecutor = it
                }
                analysis.setAnalyzer(executor) { imageProxy ->
                    try {
                        webRtcEngine?.pushCameraXFrame(imageProxy)
                        recordFpsTick()
                    } finally {
                        imageProxy.close()
                    }
                }

                provider.bindToLifecycle(this, selector, preview, analysis)
                CameraServiceBridge.update { it.copy(facing = facing, errorMessage = null) }
            } catch (e: Exception) {
                Log.e(TAG, "CameraX bind failed", e)
                CameraServiceBridge.update {
                    it.copy(errorMessage = "Camera initialization failed: ${e.localizedMessage}")
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun recordFpsTick() {
        val now = System.currentTimeMillis()
        if (lastFpsTimestampMs == 0L) lastFpsTimestampMs = now
        frameCount++
        val elapsed = now - lastFpsTimestampMs
        if (elapsed >= 1000L) {
            val fps = ((frameCount * 1000L) / elapsed).toInt()
            frameCount = 0
            lastFpsTimestampMs = now
            CameraServiceBridge.update { it.copy(fps = fps) }
        }
    }

    private fun switchCameraLens() {
        val deviceId = activeDeviceId ?: return
        val ownerId = activeOwnerId ?: return
        currentFacing = currentFacing.toggled()
        bindCameraX(currentFacing)
        updateNotification(currentFacing)
        lifecycleScope.launch(Dispatchers.IO) {
            repository?.updateCameraState(deviceId = deviceId, facing = currentFacing)
            repository?.logSecurityEvent(
                deviceId = deviceId,
                ownerId = ownerId,
                type = SecurityEventType.CAMERA_SWITCHED,
                message = "Switched to ${currentFacing.name} camera",
            )
        }
    }

    private fun observeDeviceCommands(deviceId: String) {
        deviceObserveJob?.cancel()
        deviceObserveJob = lifecycleScope.launch {
            repository?.observeDevice(deviceId)
                ?.catch { error ->
                    Log.w(TAG, "Device command listener error: ${error.message}")
                }
                ?.collect { device ->
                    if (device == null) return@collect
                    if (lastHandledCommandSeq == -1L) {
                        lastHandledCommandSeq = device.commandSeq
                        return@collect
                    }
                    if (device.commandSeq > lastHandledCommandSeq) {
                        lastHandledCommandSeq = device.commandSeq
                        when (device.parsedCommand) {
                            RemoteCommand.SWITCH_CAMERA -> {
                                switchCameraLens()
                                repository?.updateCameraState(deviceId = deviceId, clearCommand = true)
                            }
                            RemoteCommand.STOP -> {
                                repository?.updateCameraState(deviceId = deviceId, clearCommand = true)
                                stopStreamingAndSelf()
                            }
                            RemoteCommand.START, RemoteCommand.NONE -> {
                                repository?.updateCameraState(deviceId = deviceId, clearCommand = true)
                            }
                        }
                    }
                }
        }
    }

    private fun observeIncomingSessions(deviceId: String, ownerId: String) {
        sessionsObserveJob?.cancel()
        sessionsObserveJob = lifecycleScope.launch {
            repository?.observeSessionsForOwner(deviceId, ownerId)
                ?.catch { error ->
                    Log.w(TAG, "Signaling session observer error: ${error.message}")
                }
                ?.collect { sessions ->
                    val activeIds = sessions.map { it.id }.toSet()
                    // Clean up closed sessions
                    peerConnections.keys.filterNot { it in activeIds }.forEach { closedId ->
                        teardownSession(closedId)
                    }
                    sessions.forEach { session ->
                        if (session.offerSdp.isNullOrBlank() && offeredSessions.add(session.id)) {
                            startOfferForViewer(deviceId, session)
                        }
                    }
                }
        }
    }

    private fun startOfferForViewer(deviceId: String, session: SignalingSession) {
        val engine = webRtcEngine ?: return
        val repo = repository ?: return
        val videoTrack = engine.startLocalVideoTrack()

        val pc = engine.createPeerConnection(
            onIceCandidate = { candidate ->
                lifecycleScope.launch(Dispatchers.IO) {
                    repo.addIceCandidate(
                        deviceId = deviceId,
                        sessionId = session.id,
                        ownerId = session.ownerId,
                        viewerUid = session.viewerUid,
                        role = PeerRole.CAMERA,
                        sdpMid = candidate.sdpMid ?: "0",
                        sdpMLineIndex = candidate.sdpMLineIndex,
                        candidate = candidate.sdp,
                    )
                }
            },
            onConnectionStateChange = { state ->
                Log.d(TAG, "Session ${session.id} state: $state")
                val connectedCount = peerConnections.values.count {
                    it.connectionState() == PeerConnection.PeerConnectionState.CONNECTED
                }
                val summary = when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> "Live • $connectedCount viewer(s) connected"
                    PeerConnection.PeerConnectionState.CONNECTING -> "Negotiating WebRTC…"
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.FAILED,
                    -> "Connection interrupted • Reconnecting…"
                    else -> if (connectedCount > 0) "Live • $connectedCount viewer(s)" else "Broadcasting • Waiting for viewer"
                }
                CameraServiceBridge.update {
                    it.copy(activeViewerCount = connectedCount, connectionSummary = summary)
                }
                if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        repo.updateSessionStatus(deviceId, session.id, SignalingStatus.CONNECTED)
                    }
                }
            },
        ) ?: return

        pc.addTrack(videoTrack, listOf("officecam_stream"))
        peerConnections[session.id] = pc

        engine.createOffer(
            pc = pc,
            onSuccess = { offerSdp ->
                lifecycleScope.launch(Dispatchers.IO) {
                    repo.postCameraOffer(deviceId, session.id, offerSdp.description, currentFacing)
                }
            },
            onFailure = { err ->
                Log.e(TAG, "Failed to create WebRTC offer: $err")
                CameraServiceBridge.update { it.copy(errorMessage = "WebRTC offer failed: $err") }
                teardownSession(session.id)
            },
        )

        // Listen for viewer's SDP Answer
        sessionJobs[session.id] = lifecycleScope.launch {
            repo.observeSession(deviceId, session.id)
                .catch { error -> Log.w(TAG, "Session watch error: ${error.message}") }
                .collect { updated ->
                    if (updated == null || updated.parsedStatus == SignalingStatus.CLOSED) {
                        teardownSession(session.id)
                        return@collect
                    }
                    val answer = updated.answerSdp
                    if (!answer.isNullOrBlank() && pc.remoteDescription == null) {
                        pc.setRemoteDescription(
                            NoOpSdpObserver("setRemoteAnswer"),
                            SessionDescription(SessionDescription.Type.ANSWER, answer),
                        )
                    }
                }
        }

        // Listen for viewer's ICE candidates
        candidateJobs[session.id] = lifecycleScope.launch {
            repo.observeIceCandidates(
                deviceId = deviceId,
                sessionId = session.id,
                ownerId = session.ownerId,
                viewerUid = session.viewerUid,
                filterRole = PeerRole.VIEWER,
            )
                .catch { error -> Log.w(TAG, "Candidate watch error: ${error.message}") }
                .collect { candidates ->
                    candidates.forEach { doc ->
                        if (handledCandidates.add("${session.id}:${doc.id}")) {
                            pc.addIceCandidate(
                                IceCandidate(doc.sdpMid, doc.sdpMLineIndex.toInt(), doc.candidate),
                            )
                        }
                    }
                }
        }
    }

    private fun teardownSession(sessionId: String) {
        sessionJobs.remove(sessionId)?.cancel()
        candidateJobs.remove(sessionId)?.cancel()
        offeredSessions.remove(sessionId)
        peerConnections.remove(sessionId)?.let { pc ->
            try {
                pc.close()
                pc.dispose()
            } catch (_: Exception) {
            }
        }
        val count = peerConnections.values.count {
            it.connectionState() == PeerConnection.PeerConnectionState.CONNECTED
        }
        CameraServiceBridge.update {
            it.copy(
                activeViewerCount = count,
                connectionSummary = if (count > 0) "Live • $count viewer(s)" else "Broadcasting • Waiting for viewer",
            )
        }
    }

    private fun startHeartbeatLoop(deviceId: String) {
        heartbeatJob?.cancel()
        heartbeatJob = lifecycleScope.launch(Dispatchers.IO) {
            while (true) {
                delay(20_000L)
                repository?.updateCameraState(deviceId = deviceId, status = DeviceStatus.STREAMING)
            }
        }
    }

    private fun stopStreamingAndSelf() {
        val devId = activeDeviceId
        val ownId = activeOwnerId
        deviceObserveJob?.cancel()
        sessionsObserveJob?.cancel()
        heartbeatJob?.cancel()
        peerConnections.keys.toList().forEach { teardownSession(it) }

        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        webRtcEngine?.releaseLocalTrack()
        releaseWakeLock()

        if (!devId.isNullOrBlank() && !ownId.isNullOrBlank()) {
            lifecycleScope.launch(Dispatchers.IO) {
                repository?.updateCameraState(deviceId = devId, status = DeviceStatus.READY)
                repository?.logSecurityEvent(
                    deviceId = devId,
                    ownerId = ownId,
                    type = SecurityEventType.STREAM_STOPPED,
                    message = "Camera streaming stopped",
                )
            }
        }

        CameraServiceBridge.update {
            it.copy(
                isStreaming = false,
                activeViewerCount = 0,
                fps = 0,
                connectionSummary = "Standby",
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(facing: CameraFacing) = run {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, CameraStreamingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        NotificationCompat.Builder(this, OfficeCamApplication.CHANNEL_CAMERA_STREAM)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.camera_notification_title))
            .setContentText("${facing.name} lens • ${getString(R.string.camera_notification_text)}")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentPendingIntent)
            .addAction(
                0,
                getString(R.string.camera_notification_stop),
                stopPendingIntent,
            )
            .build()
    }

    private fun updateNotification(facing: CameraFacing) {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(facing))
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OfficeCam::CameraStreamWakeLock")
            ?.apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // 4h max safety timeout
            }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        CameraServiceBridge.onPreviewProviderChanged = null
        connectivityJob?.cancel()
        deviceObserveJob?.cancel()
        sessionsObserveJob?.cancel()
        heartbeatJob?.cancel()
        peerConnections.keys.toList().forEach { teardownSession(it) }
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        webRtcEngine?.dispose()
        webRtcEngine = null
        analysisExecutor?.shutdownNow()
        analysisExecutor = null
        releaseWakeLock()
        CameraServiceBridge.update { it.copy(isStreaming = false, activeViewerCount = 0, fps = 0) }
        super.onDestroy()
    }

    private class NoOpSdpObserver(private val label: String) : org.webrtc.SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) {
            Log.w(TAG, "$label create failure: $error")
        }
        override fun onSetFailure(error: String?) {
            Log.w(TAG, "$label set failure: $error")
        }
    }

    companion object {
        const val NOTIFICATION_ID = 4102
        const val ACTION_START = "com.example.officecam.ACTION_START_CAMERA"
        const val ACTION_STOP = "com.example.officecam.ACTION_STOP_CAMERA"
        const val ACTION_SWITCH_CAMERA = "com.example.officecam.ACTION_SWITCH_CAMERA"
        const val EXTRA_DEVICE_ID = "extra_device_id"
        const val EXTRA_OWNER_ID = "extra_owner_id"
        const val EXTRA_FACING = "extra_facing"

        fun start(context: Context, deviceId: String, ownerId: String, facing: CameraFacing) {
            val intent = Intent(context, CameraStreamingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_DEVICE_ID, deviceId)
                putExtra(EXTRA_OWNER_ID, ownerId)
                putExtra(EXTRA_FACING, facing.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CameraStreamingService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun switchLens(context: Context) {
            val intent = Intent(context, CameraStreamingService::class.java).apply {
                action = ACTION_SWITCH_CAMERA
            }
            context.startService(intent)
        }
    }
}
