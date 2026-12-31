package com.example.core

import android.content.Context
import android.util.Log
import androidx.camera.core.ImageProxy
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

private const val TAG = "WebRtcEngine"

/**
 * Shared WebRTC engine powered by stream-webrtc-android (org.webrtc).
 * Receives live YUV_420_888 frames directly from CameraX ImageAnalysis so CameraX
 * remains the sole camera owner (eliminating CameraAccessException contention).
 */
class WebRtcEngine(context: Context) {

    private val appContext = context.applicationContext
    val eglBase: EglBase = EglBase.create()

    private val factory: PeerConnectionFactory
    private var localVideoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null

    init {
        val initOptions = PeerConnectionFactory.InitializationOptions.builder(appContext)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val encoderFactory = DefaultVideoEncoderFactory(
            eglBase.eglBaseContext,
            true,
            true,
        )
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    fun startLocalVideoTrack(): VideoTrack {
        localVideoTrack?.let { return it }
        val source = factory.createVideoSource(false)
        val track = factory.createVideoTrack(LOCAL_VIDEO_TRACK_ID, source)
        track.setEnabled(true)
        localVideoSource = source
        localVideoTrack = track
        return track
    }

    /**
     * Converts a CameraX YUV_420_888 [ImageProxy] into a WebRTC [JavaI420Buffer] frame
     * and pushes it directly to the active [VideoSource] capturerObserver.
     */
    fun pushCameraXFrame(image: ImageProxy) {
        val source = localVideoSource ?: return
        val width = image.width
        val height = image.height
        if (image.planes.size < 3 || width <= 0 || height <= 0) return

        val i420Buffer = JavaI420Buffer.allocate(width, height)
        try {
            copyPlane(
                src = image.planes[0].buffer,
                srcRowStride = image.planes[0].rowStride,
                srcPixelStride = image.planes[0].pixelStride,
                dst = i420Buffer.dataY,
                dstRowStride = i420Buffer.strideY,
                width = width,
                height = height,
            )
            val chromaWidth = (width + 1) / 2
            val chromaHeight = (height + 1) / 2
            copyPlane(
                src = image.planes[1].buffer,
                srcRowStride = image.planes[1].rowStride,
                srcPixelStride = image.planes[1].pixelStride,
                dst = i420Buffer.dataU,
                dstRowStride = i420Buffer.strideU,
                width = chromaWidth,
                height = chromaHeight,
            )
            copyPlane(
                src = image.planes[2].buffer,
                srcRowStride = image.planes[2].rowStride,
                srcPixelStride = image.planes[2].pixelStride,
                dst = i420Buffer.dataV,
                dstRowStride = i420Buffer.strideV,
                width = chromaWidth,
                height = chromaHeight,
            )

            val timestampNs = TimeUnit.MICROSECONDS.toNanos(
                if (image.imageInfo.timestamp > 0L) image.imageInfo.timestamp / 1000L
                else System.nanoTime() / 1000L,
            )
            val rotation = image.imageInfo.rotationDegrees
            val frame = VideoFrame(i420Buffer, rotation, timestampNs)
            source.capturerObserver.onFrameCaptured(frame)
            frame.release()
        } catch (e: Exception) {
            Log.w(TAG, "Frame conversion failed: ${e.message}")
            i420Buffer.release()
        }
    }

    private fun copyPlane(
        src: ByteBuffer,
        srcRowStride: Int,
        srcPixelStride: Int,
        dst: ByteBuffer,
        dstRowStride: Int,
        width: Int,
        height: Int,
    ) {
        src.rewind()
        dst.rewind()
        if (srcPixelStride == 1 && srcRowStride == dstRowStride) {
            val bytes = minOf(src.remaining(), dst.remaining(), height * dstRowStride)
            val oldLimit = src.limit()
            src.limit(src.position() + bytes)
            dst.put(src)
            src.limit(oldLimit)
            return
        }
        val rowBytes = ByteArray(width)
        for (row in 0 until height) {
            val srcRowStart = row * srcRowStride
            if (srcPixelStride == 1) {
                if (srcRowStart + width <= src.limit()) {
                    src.position(srcRowStart)
                    src.get(rowBytes, 0, width)
                }
            } else {
                for (col in 0 until width) {
                    val idx = srcRowStart + col * srcPixelStride
                    rowBytes[col] = if (idx < src.limit()) src.get(idx) else 0
                }
            }
            val dstRowStart = row * dstRowStride
            if (dstRowStart + width <= dst.limit()) {
                dst.position(dstRowStart)
                dst.put(rowBytes, 0, width)
            }
        }
    }

    fun createPeerConnection(
        onIceCandidate: (IceCandidate) -> Unit,
        onConnectionStateChange: (PeerConnection.PeerConnectionState) -> Unit,
        onRemoteVideoTrack: (VideoTrack) -> Unit = {},
    ): PeerConnection? {
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }

        return factory.createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
                override fun onIceCandidate(candidate: IceCandidate) = onIceCandidate(candidate)
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
                override fun onAddStream(stream: MediaStream) {
                    stream.videoTracks.firstOrNull()?.let(onRemoteVideoTrack)
                }
                override fun onRemoveStream(stream: MediaStream) = Unit
                override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
                    val track = receiver.track()
                    if (track is VideoTrack) {
                        track.setEnabled(true)
                        onRemoteVideoTrack(track)
                    }
                }
                override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {
                    val track = transceiver.receiver.track()
                    if (track is VideoTrack && track.kind() == MediaStreamTrack.VIDEO_TRACK_KIND) {
                        track.setEnabled(true)
                        onRemoteVideoTrack(track)
                    }
                }
                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                    onConnectionStateChange(newState)
                }
            },
        )
    }

    fun createOffer(
        pc: PeerConnection,
        onSuccess: (SessionDescription) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }
        pc.createOffer(
            SimpleSdpObserver(
                onCreate = { sdp ->
                    pc.setLocalDescription(
                        SimpleSdpObserver(
                            onSet = { onSuccess(sdp) },
                            onFail = onFailure,
                        ),
                        sdp,
                    )
                },
                onFail = onFailure,
            ),
            constraints,
        )
    }

    fun createAnswer(
        pc: PeerConnection,
        onSuccess: (SessionDescription) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }
        pc.createAnswer(
            SimpleSdpObserver(
                onCreate = { sdp ->
                    pc.setLocalDescription(
                        SimpleSdpObserver(
                            onSet = { onSuccess(sdp) },
                            onFail = onFailure,
                        ),
                        sdp,
                    )
                },
                onFail = onFailure,
            ),
            constraints,
        )
    }

    fun releaseLocalTrack() {
        try {
            localVideoTrack?.setEnabled(false)
            localVideoTrack?.dispose()
            localVideoSource?.dispose()
        } catch (_: Exception) {
        } finally {
            localVideoTrack = null
            localVideoSource = null
        }
    }

    fun dispose() {
        releaseLocalTrack()
        try {
            factory.dispose()
            eglBase.release()
        } catch (_: Exception) {
        }
    }

    private class SimpleSdpObserver(
        private val onCreate: (SessionDescription) -> Unit = {},
        private val onSet: () -> Unit = {},
        private val onFail: (String) -> Unit = {},
    ) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = onCreate(sdp)
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(error: String?) = onFail(error ?: "SDP create failed")
        override fun onSetFailure(error: String?) = onFail(error ?: "SDP set failed")
    }

    companion object {
        const val LOCAL_VIDEO_TRACK_ID = "officecam_video_0"
    }
}
