package com.example.core

import android.content.Context
import android.os.Build
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.UUID

class OfficeCamRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id),
        ),
    )

    private fun requireUserId(): String {
        val uid = auth.currentUser?.uid
        check(!uid.isNullOrBlank()) { "User must be signed in with Google before accessing OfficeCam data." }
        return uid
    }

    private fun defaultDeviceName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
        val model = Build.MODEL.orEmpty()
        return "$manufacturer $model".trim().ifBlank { "OfficeCam Unit" }.take(60)
    }

    // --- USER PROFILE ---

    suspend fun upsertUserProfile(preferredMode: OperatingMode = OperatingMode.UNSET): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.failure(IllegalStateException("Not signed in"))
        val docRef = db.collection("users").document(uid)
        return try {
            val snapshot = docRef.get().await()
            val displayName = (auth.currentUser?.displayName?.takeIf { it.isNotBlank() }
                ?: auth.currentUser?.email?.substringBefore("@")
                ?: "OfficeCam Operator").take(80)
            val photoUrl = auth.currentUser?.photoUrl?.toString()?.take(500)

            if (!snapshot.exists()) {
                val payload = buildMap<String, Any> {
                    put("userId", uid)
                    put("displayName", displayName)
                    if (!photoUrl.isNullOrBlank()) put("photoUrl", photoUrl)
                    put("preferredMode", preferredMode.name)
                    put("createdAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                docRef.set(payload).await()
            } else {
                val updates = buildMap<String, Any> {
                    put("displayName", displayName)
                    if (!photoUrl.isNullOrBlank()) put("photoUrl", photoUrl)
                    if (preferredMode != OperatingMode.UNSET) {
                        put("preferredMode", preferredMode.name)
                    }
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                docRef.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docRef.path)
            Result.failure(e)
        }
    }

    // --- CAMERA DEVICES ---

    fun observeAuthorizedDevices(userId: String): Flow<List<CameraDevice>> = flow {
        require(userId.isNotBlank()) { "userId must not be blank" }
        val path = "devices"
        emitAll(
            db.collection(path)
                .whereArrayContains("authorizedViewerUids", userId)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(CameraDevice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.status == DeviceStatus.STREAMING.name }
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    val toLog = fsErr ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }

    fun observeDevice(deviceId: String): Flow<CameraDevice?> = flow {
        val uid = requireUserId()
        val docRef = db.collection("devices").document(deviceId)
        emitAll(
            docRef.snapshots()
                .map { snapshot ->
                    if (!snapshot.exists()) null
                    else snapshot.toObject(CameraDevice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    val toLog = fsErr ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.GET, docRef.path)
                    }
                    throw error
                },
        )
    }

    suspend fun ensureLocalCameraDevice(
        existingDeviceId: String?,
        desiredName: String? = null,
    ): Result<CameraDevice> {
        var path = "devices"
        return try {
            val uid = requireUserId()
            val safeName = (desiredName?.trim()?.takeIf { it.isNotBlank() } ?: defaultDeviceName()).take(60)
            val targetId = existingDeviceId?.takeIf { it.isNotBlank() }
            if (targetId != null) {
                val docRef = db.collection("devices").document(targetId)
                path = docRef.path
                val snap = docRef.get().await()
                if (snap.exists() && snap.getString("ownerId") == uid) {
                    val existing = snap.toObject(
                        CameraDevice::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                    )
                    if (existing != null) {
                        ensurePairingCodeDocument(existing.id, uid, existing.deviceName, existing.pairingCode)
                        return Result.success(existing)
                    }
                }
            }

            val newId = "cam_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            val pairingCode = PairingUtils.generatePairingCode()
            val deviceRef = db.collection("devices").document(newId)
            val codeRef = db.collection("pairing_codes").document(pairingCode)
            path = deviceRef.path

            val devicePayload = mapOf(
                "ownerId" to uid,
                "deviceName" to safeName,
                "platform" to "android",
                "cameraFacing" to CameraFacing.BACK.name,
                "status" to DeviceStatus.READY.name,
                "pairingCode" to pairingCode,
                "authorizedViewerUids" to listOf(uid),
                "pendingCommand" to RemoteCommand.NONE.name,
                "commandSeq" to 0L,
                "fcmTokenReady" to false,
                "appVersion" to "1.0",
                "lastHeartbeat" to FieldValue.serverTimestamp(),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            deviceRef.set(devicePayload).await()

            val codePayload = mapOf(
                "deviceId" to newId,
                "ownerId" to uid,
                "deviceName" to safeName,
                "active" to true,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            codeRef.set(codePayload).await()

            val created = deviceRef.get().await()
                .toObject(CameraDevice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                ?: CameraDevice(
                    id = newId,
                    ownerId = uid,
                    deviceName = safeName,
                    pairingCode = pairingCode,
                    authorizedViewerUids = listOf(uid),
                    status = DeviceStatus.READY.name,
                )
            Result.success(created)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    private suspend fun ensurePairingCodeDocument(
        deviceId: String,
        ownerId: String,
        deviceName: String,
        pairingCode: String,
    ) {
        if (!PairingUtils.isValidCode(pairingCode)) return
        val codeRef = db.collection("pairing_codes").document(pairingCode)
        val snap = codeRef.get().await()
        if (!snap.exists()) {
            codeRef.set(
                mapOf(
                    "deviceId" to deviceId,
                    "ownerId" to ownerId,
                    "deviceName" to deviceName.take(60),
                    "active" to true,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
        }
    }

    suspend fun updateCameraState(
        deviceId: String,
        status: DeviceStatus? = null,
        facing: CameraFacing? = null,
        deviceName: String? = null,
        clearCommand: Boolean = false,
    ): Result<Unit> {
        val docRef = db.collection("devices").document(deviceId)
        return try {
            requireUserId()
            val updates = buildMap<String, Any> {
                status?.let { put("status", it.name) }
                facing?.let { put("cameraFacing", it.name) }
                deviceName?.trim()?.takeIf { it.isNotBlank() }?.let { put("deviceName", it.take(60)) }
                if (clearCommand) put("pendingCommand", RemoteCommand.NONE.name)
                put("lastHeartbeat", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }
            docRef.update(updates).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun rotatePairingCode(device: CameraDevice): Result<String> {
        val deviceRef = db.collection("devices").document(device.id)
        return try {
            val uid = requireUserId()
            check(device.ownerId == uid) { "Only the camera owner can rotate pairing codes." }
            val newCode = PairingUtils.generatePairingCode()
            val batch = db.batch()
            if (PairingUtils.isValidCode(device.pairingCode)) {
                batch.delete(db.collection("pairing_codes").document(device.pairingCode))
            }
            batch.set(
                db.collection("pairing_codes").document(newCode),
                mapOf(
                    "deviceId" to device.id,
                    "ownerId" to uid,
                    "deviceName" to device.deviceName.take(60),
                    "active" to true,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.update(
                deviceRef,
                mapOf(
                    "pairingCode" to newCode,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.commit().await()
            Result.success(newCode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, deviceRef.path)
            Result.failure(e)
        }
    }

    suspend fun sendRemoteCommand(
        deviceId: String,
        command: RemoteCommand,
        currentSeq: Long,
    ): Result<Unit> {
        val docRef = db.collection("devices").document(deviceId)
        return try {
            requireUserId()
            docRef.update(
                mapOf(
                    "pendingCommand" to command.name,
                    "commandSeq" to currentSeq + 1L,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docRef.path)
            Result.failure(e)
        }
    }

    // --- PAIRING FLOW ---

    suspend fun submitPairingRequestByCode(rawCode: String): Result<String> {
        val normalized = PairingUtils.normalizeCode(rawCode)
        if (!PairingUtils.isValidCode(normalized)) {
            return Result.failure(IllegalArgumentException("Enter a valid 6-character pairing code."))
        }
        var path = "pairing_codes/$normalized"
        return try {
            val uid = requireUserId()
            val codeSnap = db.collection("pairing_codes").document(normalized).get().await()
            if (!codeSnap.exists() || codeSnap.getBoolean("active") != true) {
                return Result.failure(IllegalArgumentException("Pairing code is invalid or expired."))
            }
            val deviceId = codeSnap.getString("deviceId").orEmpty()
            val ownerId = codeSnap.getString("ownerId").orEmpty()
            val deviceName = codeSnap.getString("deviceName").orEmpty().ifBlank { "Camera Device" }
            if (deviceId.isBlank() || ownerId.isBlank()) {
                return Result.failure(IllegalStateException("Malformed pairing code record."))
            }
            if (ownerId == uid) {
                return Result.success("This camera ($deviceName) is already registered to your account.")
            }

            val reqRef = db.collection("devices").document(deviceId)
                .collection("pairing_requests").document(uid)
            path = reqRef.path
            val viewerName = (auth.currentUser?.displayName?.takeIf { it.isNotBlank() }
                ?: auth.currentUser?.email?.substringBefore("@")
                ?: "Remote Viewer").take(80)

            reqRef.set(
                mapOf(
                    "deviceId" to deviceId,
                    "ownerId" to ownerId,
                    "viewerUid" to uid,
                    "viewerName" to viewerName,
                    "pairingCode" to normalized,
                    "status" to PairingRequestStatus.PENDING.name,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success("Pairing request sent to $deviceName. Approve it on the Camera Device.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    fun observePairingRequests(deviceId: String, ownerId: String): Flow<List<PairingRequest>> = flow {
        val uid = requireUserId()
        if (uid != ownerId) {
            emit(emptyList())
            return@flow
        }
        val path = "devices/$deviceId/pairing_requests"
        emitAll(
            db.collection("devices").document(deviceId)
                .collection("pairing_requests")
                .whereEqualTo("ownerId", ownerId)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(PairingRequest::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .filter { it.parsedStatus == PairingRequestStatus.PENDING }
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    val toLog = fsErr ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }

    suspend fun approvePairingRequest(device: CameraDevice, request: PairingRequest): Result<Unit> {
        val deviceRef = db.collection("devices").document(device.id)
        val reqRef = deviceRef.collection("pairing_requests").document(request.viewerUid)
        return try {
            val uid = requireUserId()
            check(device.ownerId == uid) { "Only the owner can approve viewers." }
            val updatedList = (device.authorizedViewerUids + request.viewerUid).distinct().take(10)
            val batch = db.batch()
            batch.update(
                deviceRef,
                mapOf(
                    "authorizedViewerUids" to updatedList,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.update(
                reqRef,
                mapOf(
                    "status" to PairingRequestStatus.APPROVED.name,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.commit().await()
            logSecurityEvent(device.id, uid, SecurityEventType.VIEWER_PAIRED, "Approved viewer ${request.viewerName}")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, deviceRef.path)
            Result.failure(e)
        }
    }

    suspend fun denyPairingRequest(deviceId: String, viewerUid: String): Result<Unit> {
        val reqRef = db.collection("devices").document(deviceId)
            .collection("pairing_requests").document(viewerUid)
        return try {
            requireUserId()
            reqRef.update(
                mapOf(
                    "status" to PairingRequestStatus.DENIED.name,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, reqRef.path)
            Result.failure(e)
        }
    }

    suspend fun revokeViewer(device: CameraDevice, viewerUid: String): Result<Unit> {
        val deviceRef = db.collection("devices").document(device.id)
        return try {
            val uid = requireUserId()
            check(device.ownerId == uid && viewerUid != uid) { "Cannot revoke camera owner." }
            val updatedList = device.authorizedViewerUids.filterNot { it == viewerUid }
            deviceRef.update(
                mapOf(
                    "authorizedViewerUids" to updatedList,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            logSecurityEvent(device.id, uid, SecurityEventType.VIEWER_REVOKED, "Revoked viewer access")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, deviceRef.path)
            Result.failure(e)
        }
    }

    // --- WEBRTC SIGNALING ---

    fun observeSessionsForOwner(deviceId: String, ownerId: String): Flow<List<SignalingSession>> = flow {
        val uid = requireUserId()
        val path = "devices/$deviceId/sessions"
        emitAll(
            db.collection("devices").document(deviceId)
                .collection("sessions")
                .whereEqualTo("ownerId", ownerId)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(SignalingSession::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .filter { it.parsedStatus != SignalingStatus.CLOSED }
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    val toLog = fsErr ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }

    fun observeSession(deviceId: String, sessionId: String): Flow<SignalingSession?> = flow {
        val uid = requireUserId()
        val docRef = db.collection("devices").document(deviceId)
            .collection("sessions").document(sessionId)
        emitAll(
            docRef.snapshots()
                .map { snap ->
                    if (!snap.exists()) null
                    else snap.toObject(SignalingSession::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    val toLog = fsErr ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.GET, docRef.path)
                    }
                    throw error
                },
        )
    }

    suspend fun createOrUpdateOfferSession(
        device: CameraDevice,
        viewerUid: String,
        sdp: String,
        facing: CameraFacing,
    ): Result<String> {
        val sessionId = "ses_${viewerUid.take(12)}_${System.currentTimeMillis()}"
        val docRef = db.collection("devices").document(device.id)
            .collection("sessions").document(sessionId)
        return try {
            requireUserId()
            docRef.set(
                mapOf(
                    "deviceId" to device.id,
                    "ownerId" to device.ownerId,
                    "viewerUid" to viewerUid,
                    "status" to SignalingStatus.OFFERED.name,
                    "offerSdp" to sdp.take(60000),
                    "offerType" to "offer",
                    "cameraFacing" to facing.name,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun createViewerJoinSession(
        device: CameraDevice,
    ): Result<String> {
        val uid = requireUserId()
        val sessionId = "ses_${uid.take(10)}_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        val docRef = db.collection("devices").document(device.id)
            .collection("sessions").document(sessionId)
        return try {
            docRef.set(
                mapOf(
                    "deviceId" to device.id,
                    "ownerId" to device.ownerId,
                    "viewerUid" to uid,
                    "status" to SignalingStatus.OFFERED.name,
                    "cameraFacing" to device.cameraFacing,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun postCameraOffer(
        deviceId: String,
        sessionId: String,
        sdp: String,
        facing: CameraFacing,
    ): Result<Unit> {
        val docRef = db.collection("devices").document(deviceId)
            .collection("sessions").document(sessionId)
        return try {
            requireUserId()
            docRef.update(
                mapOf(
                    "status" to SignalingStatus.OFFERED.name,
                    "offerSdp" to sdp.take(60000),
                    "offerType" to "offer",
                    "cameraFacing" to facing.name,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun postViewerAnswer(
        deviceId: String,
        sessionId: String,
        sdp: String,
    ): Result<Unit> {
        val docRef = db.collection("devices").document(deviceId)
            .collection("sessions").document(sessionId)
        return try {
            requireUserId()
            docRef.update(
                mapOf(
                    "status" to SignalingStatus.ANSWERED.name,
                    "answerSdp" to sdp.take(60000),
                    "answerType" to "answer",
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun updateSessionStatus(
        deviceId: String,
        sessionId: String,
        status: SignalingStatus,
    ): Result<Unit> {
        val docRef = db.collection("devices").document(deviceId)
            .collection("sessions").document(sessionId)
        return try {
            requireUserId()
            docRef.update(
                mapOf(
                    "status" to status.name,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun addIceCandidate(
        deviceId: String,
        sessionId: String,
        ownerId: String,
        viewerUid: String,
        role: PeerRole,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String,
    ): Result<Unit> {
        val uid = requireUserId()
        val colRef = db.collection("devices").document(deviceId)
            .collection("sessions").document(sessionId)
            .collection("candidates")
        val candRef = colRef.document()
        return try {
            candRef.set(
                mapOf(
                    "ownerId" to ownerId,
                    "viewerUid" to viewerUid,
                    "senderUid" to uid,
                    "role" to role.name,
                    "sdpMid" to sdpMid.take(64),
                    "sdpMLineIndex" to sdpMLineIndex.coerceIn(0, 32).toLong(),
                    "candidate" to candidate.take(2048),
                    "createdAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, candRef.path)
            Result.failure(e)
        }
    }

    fun observeIceCandidates(
        deviceId: String,
        sessionId: String,
        ownerId: String,
        viewerUid: String,
        filterRole: PeerRole,
    ): Flow<List<IceCandidateDoc>> = flow {
        val uid = requireUserId()
        val path = "devices/$deviceId/sessions/$sessionId/candidates"
        val queryField = if (uid == ownerId) "ownerId" else "viewerUid"
        val queryValue = if (uid == ownerId) ownerId else viewerUid
        emitAll(
            db.collection("devices").document(deviceId)
                .collection("sessions").document(sessionId)
                .collection("candidates")
                .whereEqualTo(queryField, queryValue)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(IceCandidateDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .filter { it.parsedRole == filterRole }
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    val toLog = fsErr ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }

    // --- AUDIT LOGS ---

    suspend fun logSecurityEvent(
        deviceId: String,
        ownerId: String,
        type: SecurityEventType,
        message: String,
    ): Result<Unit> {
        val colRef = db.collection("devices").document(deviceId).collection("events")
        val docRef = colRef.document()
        return try {
            val uid = requireUserId()
            docRef.set(
                mapOf(
                    "deviceId" to deviceId,
                    "ownerId" to ownerId,
                    "actorUid" to uid,
                    "eventType" to type.name,
                    "message" to message.take(240).ifBlank { type.name },
                    "createdAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docRef.path)
            Result.failure(e)
        }
    }

    fun observeSecurityEvents(deviceId: String, ownerId: String): Flow<List<SecurityEvent>> = flow {
        val uid = requireUserId()
        if (uid != ownerId) {
            emit(emptyList())
            return@flow
        }
        val path = "devices/$deviceId/events"
        emitAll(
            db.collection("devices").document(deviceId)
                .collection("events")
                .whereEqualTo("ownerId", ownerId)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(SecurityEvent::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.createdAt?.seconds ?: 0L }
                        .take(30)
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    val toLog = fsErr ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }
}
