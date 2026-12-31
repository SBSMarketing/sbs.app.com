package com.example.viewer

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.CameraFacing
import com.example.core.DeviceStatus
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteViewerScreen(
    viewModel: RemoteViewerViewModel,
    onNavigateBack: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val device = uiState.device

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("viewer_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = device?.deviceName ?: "Remote Viewer",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "REMOTE VIEWER • WEBRTC",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                },
                actions = {
                    Icon(
                        imageVector = if (uiState.isOnline) Icons.Default.Wifi else Icons.Default.WifiOff,
                        contentDescription = if (uiState.isOnline) "Online" else "Offline",
                        tint = if (uiState.isOnline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(end = 16.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Live WebRTC Video Surface
                item {
                    WebRtcVideoMonitorCard(
                        viewModel = viewModel,
                        connectionState = uiState.connectionState,
                        videoTrack = uiState.remoteVideoTrack,
                        facing = device?.parsedFacing ?: CameraFacing.BACK,
                        statusDetail = uiState.statusDetail,
                    )
                }

                // Error / Feedback banner
                uiState.errorMessage?.let { error ->
                    item {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.errorContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { viewModel.clearFeedback() }) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Dismiss error",
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                            }
                        }
                    }
                }

                uiState.lastCommandFeedback?.let { note ->
                    item {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = note,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { viewModel.clearFeedback() }) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Dismiss feedback",
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }
                        }
                    }
                }

                // Primary Stream Control Bar
                item {
                    val isActive = uiState.connectionState == ViewerConnectionState.LIVE ||
                        uiState.connectionState == ViewerConnectionState.NEGOTIATING ||
                        uiState.connectionState == ViewerConnectionState.WAITING_CAMERA ||
                        uiState.connectionState == ViewerConnectionState.RECONNECTING

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            onClick = {
                                if (isActive) viewModel.stopStream() else viewModel.connectStream()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                contentColor = if (isActive) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                            ),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                                .testTag("viewer_start_stop_button"),
                        ) {
                            Icon(
                                imageVector = if (isActive) Icons.Default.Stop else Icons.Default.PlayArrow,
                                contentDescription = null,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (isActive) {
                                    stringResource(R.string.action_stop_stream)
                                } else {
                                    stringResource(R.string.action_start_stream)
                                },
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }

                        OutlinedButton(
                            onClick = { viewModel.sendSwitchCameraCommand() },
                            enabled = device != null,
                            shape = MaterialTheme.shapes.medium,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier
                                .height(54.dp)
                                .testTag("viewer_switch_camera_button"),
                        ) {
                            Icon(Icons.Default.Cameraswitch, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.action_switch_camera))
                        }
                    }
                }

                // Secondary Actions: Retry / Remote Stop Camera
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.connectStream() },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("viewer_reconnect_button"),
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Reconnect")
                        }
                        OutlinedButton(
                            onClick = { viewModel.sendRemoteStopCameraCommand() },
                            enabled = device?.parsedStatus == DeviceStatus.STREAMING,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("viewer_stop_remote_button"),
                        ) {
                            Icon(Icons.Default.VideocamOff, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop Camera")
                        }
                    }
                }

                // Diagnostics & Security Telemetry Card
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Encrypted Stream Diagnostics",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                            TelemetryRow("Transport", "WebRTC DTLS-SRTP (Unified Plan)")
                            TelemetryRow("Signaling", "Authenticated Firestore (Zero Public URLs)")
                            TelemetryRow("Camera Status", device?.status ?: "UNKNOWN")
                            TelemetryRow("Active Lens", device?.cameraFacing ?: "—")
                            TelemetryRow("Connection", uiState.connectionState.name)
                            TelemetryRow("Network", if (uiState.isOnline) "Connected" else "Offline")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WebRtcVideoMonitorCard(
    viewModel: RemoteViewerViewModel,
    connectionState: ViewerConnectionState,
    videoTrack: VideoTrack?,
    facing: CameraFacing,
    statusDetail: String,
) {
    val isLive = connectionState == ViewerConnectionState.LIVE
    val isBusy = connectionState == ViewerConnectionState.NEGOTIATING ||
        connectionState == ViewerConnectionState.WAITING_CAMERA ||
        connectionState == ViewerConnectionState.RECONNECTING

    val pulseTransition = rememberInfiniteTransition(label = "live_dot")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
        label = "live_dot_alpha",
    )

    var attachedTrack by remember { mutableStateOf<VideoTrack?>(null) }
    var rendererRef by remember { mutableStateOf<SurfaceViewRenderer?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            val renderer = rendererRef
            if (renderer != null) {
                try {
                    attachedTrack?.removeSink(renderer)
                    renderer.release()
                } catch (_: Exception) {
                }
            }
            attachedTrack = null
            rendererRef = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(4f / 3f)
            .clip(MaterialTheme.shapes.large)
            .background(Color.Black)
            .border(
                width = if (isLive) 2.dp else 1.dp,
                color = if (isLive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                shape = MaterialTheme.shapes.large,
            ),
    ) {
        if (videoTrack != null) {
            AndroidView(
                factory = { ctx ->
                    SurfaceViewRenderer(ctx).apply {
                        init(viewModel.eglBaseContext, null)
                        setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                        setEnableHardwareScaler(true)
                        rendererRef = this
                        videoTrack.addSink(this)
                        attachedTrack = videoTrack
                    }
                },
                update = { renderer ->
                    if (attachedTrack != videoTrack) {
                        attachedTrack?.removeSink(renderer)
                        videoTrack.addSink(renderer)
                        attachedTrack = videoTrack
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0xFF0E141A), Color(0xFF080C10)),
                        ),
                    ),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (isBusy) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.secondary)
                } else {
                    Icon(
                        imageVector = Icons.Default.VideocamOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier.size(52.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    text = statusDetail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Top HUD Status Pill
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent),
                    ),
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color.Black.copy(alpha = 0.6f),
                border = BorderStroke(
                    1.dp,
                    when (connectionState) {
                        ViewerConnectionState.LIVE -> MaterialTheme.colorScheme.primary
                        ViewerConnectionState.ERROR -> MaterialTheme.colorScheme.error
                        ViewerConnectionState.RECONNECTING -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.outline
                    },
                ),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.FiberManualRecord,
                        contentDescription = null,
                        tint = when (connectionState) {
                            ViewerConnectionState.LIVE -> MaterialTheme.colorScheme.primary
                            ViewerConnectionState.ERROR -> MaterialTheme.colorScheme.error
                            ViewerConnectionState.RECONNECTING -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .size(10.dp)
                            .alpha(if (isLive || isBusy) pulseAlpha else 1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = when (connectionState) {
                            ViewerConnectionState.LIVE -> stringResource(R.string.viewer_connected)
                            ViewerConnectionState.NEGOTIATING -> stringResource(R.string.viewer_connecting)
                            ViewerConnectionState.WAITING_CAMERA -> stringResource(R.string.viewer_waiting_camera)
                            ViewerConnectionState.RECONNECTING -> stringResource(R.string.viewer_reconnecting)
                            ViewerConnectionState.STOPPED -> stringResource(R.string.viewer_stopped)
                            ViewerConnectionState.ERROR -> "ERROR"
                            ViewerConnectionState.IDLE -> "READY"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color.Black.copy(alpha = 0.6f),
            ) {
                Text(
                    text = "${facing.name} LENS",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                )
            }
        }
    }
}

@Composable
private fun TelemetryRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
