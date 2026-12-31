package com.example.core

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class OperatingMode {
    UNSET,
    CAMERA,
    VIEWER;

    companion object {
        fun fromRaw(raw: String?): OperatingMode =
            entries.firstOrNull { it.name == raw } ?: UNSET
    }
}

enum class CameraFacing {
    BACK,
    FRONT;

    fun toggled(): CameraFacing = if (this == BACK) FRONT else BACK

    companion object {
        fun fromRaw(raw: String?): CameraFacing =
            entries.firstOrNull { it.name == raw } ?: BACK
    }
}

enum class DeviceStatus {
    OFFLINE,
    READY,
    STREAMING;

    companion object {
        fun fromRaw(raw: String?): DeviceStatus =
            entries.firstOrNull { it.name == raw } ?: OFFLINE
    }
}

enum class RemoteCommand {
    NONE,
    START,
    STOP,
    SWITCH_CAMERA;

    companion object {
        fun fromRaw(raw: String?): RemoteCommand =
            entries.firstOrNull { it.name == raw } ?: NONE
    }
}

enum class PairingRequestStatus {
    PENDING,
    APPROVED,
    DENIED;

    companion object {
        fun fromRaw(raw: String?): PairingRequestStatus =
            entries.firstOrNull { it.name == raw } ?: PENDING
    }
}

enum class SignalingStatus {
    OFFERED,
    ANSWERED,
    CONNECTED,
    CLOSED;

    companion object {
        fun fromRaw(raw: String?): SignalingStatus =
            entries.firstOrNull { it.name == raw } ?: OFFERED
    }
}

enum class PeerRole {
    CAMERA,
    VIEWER;

    companion object {
        fun fromRaw(raw: String?): PeerRole =
            entries.firstOrNull { it.name == raw } ?: VIEWER
    }
}

enum class SecurityEventType {
    STREAM_STARTED,
    STREAM_STOPPED,
    CAMERA_SWITCHED,
    VIEWER_PAIRED,
    VIEWER_REVOKED,
    PAIR_REQUESTED,
    CONNECTION_ERROR;

    companion object {
        fun fromRaw(raw: String?): SecurityEventType =
            entries.firstOrNull { it.name == raw } ?: CONNECTION_ERROR
    }
}

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val photoUrl: String? = null,
    val preferredMode: String = OperatingMode.UNSET.name,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class CameraDevice(
    @DocumentId val id: String = "",
    val ownerId: String = "",
    val deviceName: String = "",
    val platform: String = "android",
    val cameraFacing: String = CameraFacing.BACK.name,
    val status: String = DeviceStatus.OFFLINE.name,
    val pairingCode: String = "",
    val authorizedViewerUids: List<String> = emptyList(),
    val pendingCommand: String = RemoteCommand.NONE.name,
    val commandSeq: Long = 0L,
    val fcmTokenReady: Boolean = false,
    val appVersion: String = "1.0",
    @ServerTimestamp val lastHeartbeat: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val parsedStatus: DeviceStatus get() = DeviceStatus.fromRaw(status)
    val parsedFacing: CameraFacing get() = CameraFacing.fromRaw(cameraFacing)
    val parsedCommand: RemoteCommand get() = RemoteCommand.fromRaw(pendingCommand)
}

@Keep
@IgnoreExtraProperties
data class PairingCodeDoc(
    @DocumentId val code: String = "",
    val deviceId: String = "",
    val ownerId: String = "",
    val deviceName: String = "",
    val active: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class PairingRequest(
    @DocumentId val id: String = "",
    val deviceId: String = "",
    val ownerId: String = "",
    val viewerUid: String = "",
    val viewerName: String = "",
    val pairingCode: String = "",
    val status: String = PairingRequestStatus.PENDING.name,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val parsedStatus: PairingRequestStatus get() = PairingRequestStatus.fromRaw(status)
}

@Keep
@IgnoreExtraProperties
data class SignalingSession(
    @DocumentId val id: String = "",
    val deviceId: String = "",
    val ownerId: String = "",
    val viewerUid: String = "",
    val status: String = SignalingStatus.OFFERED.name,
    val offerSdp: String? = null,
    val offerType: String? = null,
    val answerSdp: String? = null,
    val answerType: String? = null,
    val cameraFacing: String = CameraFacing.BACK.name,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val parsedStatus: SignalingStatus get() = SignalingStatus.fromRaw(status)
    val parsedFacing: CameraFacing get() = CameraFacing.fromRaw(cameraFacing)
}

@Keep
@IgnoreExtraProperties
data class IceCandidateDoc(
    @DocumentId val id: String = "",
    val ownerId: String = "",
    val viewerUid: String = "",
    val senderUid: String = "",
    val role: String = PeerRole.VIEWER.name,
    val sdpMid: String = "",
    val sdpMLineIndex: Long = 0L,
    val candidate: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
) {
    val parsedRole: PeerRole get() = PeerRole.fromRaw(role)
}

@Keep
@IgnoreExtraProperties
data class SecurityEvent(
    @DocumentId val id: String = "",
    val deviceId: String = "",
    val ownerId: String = "",
    val actorUid: String = "",
    val eventType: String = SecurityEventType.CONNECTION_ERROR.name,
    val message: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
) {
    val parsedType: SecurityEventType get() = SecurityEventType.fromRaw(eventType)
}

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}
