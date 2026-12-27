package org.echolinux.android

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * A sink can leave composition after the PeerConnection has already closed. Disconnect it first,
 * while its track is still owned by WebRTC.
 */
internal class VideoFeed(val context: EglBase.Context, private var track: VideoTrack?) {
    private val sinks = mutableSetOf<VideoSink>()

    fun attach(sink: VideoSink) {
        if (track != null && sinks.add(sink)) track?.addSink(sink)
    }

    fun detach(sink: VideoSink) {
        if (sinks.remove(sink)) track?.removeSink(sink)
    }

    fun close() {
        sinks.toList().forEach(::detach)
        track = null
    }
}

/**
 * Construct only after permission and direct-media consent. Signalling stays on the chat route. One
 * factory, microphone and camera per call, up to seven DTLS-SRTP connections. All native callbacks
 * re-enter the main thread. Closing never waits there for the camera or codecs.
 */
internal class RtcEngine(
    private val ctx: Context,
    private val video: Boolean,
    private val servers: List<IceServerSpec>,
    private val listener: Listener,
    private val captureAudio: Boolean = true,
) : AutoCloseable {
    interface Listener {
        fun description(key: String, sdp: String)

        fun connected(key: String)

        fun remoteVideo(key: String, feed: VideoFeed)

        fun failed(key: String)

        fun mediaError()
    }

    companion object {
        val pool =
            listOf(
                "stun:stun.linphone.org:3478",
                "stun:stun.ippi.fr:3478",
                "stun:stun.voys.nl:3478",
                "stun:stun.1und1.de:3478",
                "stun:stun.t-online.de:3478",
                "stun:stun.easybell.de:3478",
                "stun:stun.nextcloud.com:443",
                "stun:stun.tel.lu:3478",
            )

        fun stunPool(): List<IceServerSpec> = pool.shuffled().take(2).map(::IceServerSpec)

        private var initialized = false
        private val egl by lazy { EglBase.create() }

        /**
         * Shared by all calls: the next one opens the camera only after the previous one has
         * released it. A camera that never answers holds this queue, so connections have their own.
         */
        private val cameraExec = background("echo-camera-queue")
        private val releaseExec = background("echo-rtc-release")

        private fun background(name: String) =
            Executors.newSingleThreadExecutor { task ->
                Thread(task, name).apply { isDaemon = true }
            }

        fun valid(sdp: String, video: Boolean): Boolean {
            if (sdp.length !in 16..30000 || !sdp.startsWith("v=0") || '\u0000' in sdp) return false
            val lines = sdp.lines()
            val media = lines.filter { it.startsWith("m=") }
            return media.size in 1..3 &&
                media.count { it.startsWith("m=audio ") } == 1 &&
                media.count { it.startsWith("m=video ") } == (if (video) 1 else 0) &&
                lines.any { it.startsWith("a=fingerprint:") } &&
                lines.count { it.startsWith("a=candidate:") } <= 256
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val links = mutableMapOf<String, Link>()
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private var oldMode = audio.mode
    @Suppress("DEPRECATION") private val oldSpeaker = audio.isSpeakerphoneOn
    private var factory: PeerConnectionFactory? = null
    private var audioModule: JavaAudioDeviceModule? = null
    private var input: AudioSource? = null
    private var mic: AudioTrack? = null
    private var image: VideoSource? = null
    private var camera: CameraVideoCapturer? = null
    private var texture: SurfaceTextureHelper? = null
    private var cameraTrack: VideoTrack? = null
    // WebRTC limits the opening itself. This covers the wait for the previous call's camera.
    private val cameraTimeout = Runnable { if (!closed && !capturing) listener.mediaError() }
    @Volatile private var capturing = false
    @Volatile private var closed = false
    var preview: VideoFeed? = null
        private set

    val micOn
        get() = mic?.enabled() == true

    val cameraOn
        get() = cameraTrack?.enabled() == true

    private fun audioError() {
        main.post { if (!closed) listener.mediaError() }
    }

    /** Takes the initial state so that a muted mic or a disabled camera is never live. */
    fun start(micOn: Boolean = true, cameraOn: Boolean = video, speakerOn: Boolean = video) {
        check(!closed && factory == null)
        // Pre-Android 10 audio policy rejects a second recording client.
        // Avoid entering native WebRTC's start/retry cycle with a busy mic.
        if (captureAudio && Build.VERSION.SDK_INT < 29) {
            // The previous call may still be giving the mic back.
            runCatching { releaseExec.submit {}.get(1, TimeUnit.SECONDS) }
            check(audio.activeRecordingConfigurations.isEmpty())
        }
        if (!initialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            initialized = true
        }
        audioModule =
            JavaAudioDeviceModule.builder(ctx)
                .setEnableVolumeLogger(false)
                .setAudioRecordErrorCallback(
                    object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                        override fun onWebRtcAudioRecordInitError(message: String) = audioError()

                        override fun onWebRtcAudioRecordStartError(
                            code: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                            message: String,
                        ) = audioError()

                        override fun onWebRtcAudioRecordError(message: String) = audioError()
                    }
                )
                .setAudioTrackErrorCallback(
                    object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                        override fun onWebRtcAudioTrackInitError(message: String) = audioError()

                        override fun onWebRtcAudioTrackStartError(
                            code: JavaAudioDeviceModule.AudioTrackStartErrorCode,
                            message: String,
                        ) = audioError()

                        override fun onWebRtcAudioTrackError(message: String) = audioError()
                    }
                )
                .createAudioDeviceModule()
        val builder = PeerConnectionFactory.builder().setAudioDeviceModule(audioModule)
        if (video) {
            builder
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, false, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
        }
        val f = builder.createPeerConnectionFactory()
        factory = f
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        speaker(speakerOn)
        if (captureAudio) {
            input = f.createAudioSource(MediaConstraints())
            mic = f.createAudioTrack("echo-audio", input)
            microphone(micOn)
        }
        if (!video) return
        val cameras: CameraEnumerator =
            if (Camera2Enumerator.isSupported(ctx)) Camera2Enumerator(ctx)
            else Camera1Enumerator(true)
        val name =
            cameras.deviceNames.firstOrNull(cameras::isFrontFacing) ?: cameras.deviceNames.first()
        val cam =
            checkNotNull(
                cameras.createCapturer(
                    name,
                    object : CameraVideoCapturer.CameraEventsHandler {
                        private fun error() {
                            main.post { if (!closed && capturing) listener.mediaError() }
                        }

                        override fun onCameraError(e: String) = error()

                        override fun onCameraDisconnected() = error()

                        override fun onCameraFreezed(e: String) = error()

                        override fun onCameraOpening(name: String) = Unit

                        override fun onFirstFrameAvailable() = Unit

                        override fun onCameraClosed() = Unit
                    },
                )
            )
        camera = cam
        val frames = f.createVideoSource(false)
        image = frames
        texture = checkNotNull(SurfaceTextureHelper.create("echo-camera", egl.eglBaseContext))
        cam.initialize(texture, ctx, frames.capturerObserver)
        cameraTrack = f.createVideoTrack("echo-video", frames)
        preview = VideoFeed(egl.eglBaseContext, cameraTrack)
        camera(cameraOn)
    }

    fun microphone(enabled: Boolean) {
        if (!closed) mic?.setEnabled(enabled)
    }

    fun camera(enabled: Boolean) {
        val cam = camera ?: return
        if (closed) return
        cameraTrack?.setEnabled(enabled)
        main.removeCallbacks(cameraTimeout)
        if (enabled) main.postDelayed(cameraTimeout, 10000)
        cameraExec.execute {
            if (closed || capturing == enabled) return@execute
            try {
                if (enabled) cam.startCapture(640, 480, 24) else cam.stopCapture()
                capturing = enabled
            } catch (_: Exception) {
                main.post { if (!closed) listener.mediaError() }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun speaker(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (!enabled) audio.clearCommunicationDevice()
            else
                audio.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { audio.setCommunicationDevice(it) }
        } else audio.isSpeakerphoneOn = enabled
    }

    fun connect(key: String, offer: String) {
        drop(key)
        val link = Link(key)
        links[key] = link
        link.begin(offer)
    }

    fun answer(key: String, sdp: String) {
        links[key]?.remote(false, sdp)
    }

    fun drop(key: String) {
        links.remove(key)?.dispose()
    }

    @Suppress("DEPRECATION")
    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        preview?.close()
        mic?.setEnabled(false)
        cameraTrack?.setEnabled(false)
        // Capture and playback are common to all connections. Stop them before the route changes.
        links.values.firstNotNullOfOrNull(Link::pc)?.run {
            setAudioRecording(false)
            setAudioPlayout(false)
        }
        links.keys.toList().forEach(::drop)
        cameraExec.execute(::releaseCamera)
        // After the connections, which are already in this queue, and then after the camera.
        releaseExec.execute { cameraExec.execute(::releaseFactory) }
        if (factory == null) return
        if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice()
        else audio.isSpeakerphoneOn = oldSpeaker
        audio.mode = oldMode
    }

    private fun releaseCamera() {
        // The first call waits for the camera to open, the second one for its thread to close it.
        camera?.dispose()
        texture?.dispose()
    }

    private fun releaseFactory() {
        cameraTrack?.dispose()
        image?.dispose()
        mic?.dispose()
        input?.dispose()
        factory?.dispose()
        audioModule?.release()
    }

    private inner class Link(val key: String) : PeerConnection.Observer {
        var pc: PeerConnection? = null
        var feed: VideoFeed? = null
        var published = false

        // Both change on the signalling thread of WebRTC.
        @Volatile private var found = false
        @Volatile private var gathered = false

        fun dispose() {
            feed?.close()
            pc?.let { releaseExec.execute(it::dispose) }
            pc = null
        }

        private fun post(ms: Long = 0, block: () -> Unit) {
            main.postDelayed(
                {
                    if (!closed && links[key] === this && pc != null)
                        runCatching { block() }.onFailure { listener.failed(key) }
                },
                ms,
            )
        }

        fun begin(offer: String) {
            val config =
                PeerConnection.RTCConfiguration(
                        servers.map { spec ->
                            PeerConnection.IceServer.builder(spec.urls)
                                .apply {
                                    if (spec.username.isNotEmpty()) setUsername(spec.username)
                                    if (spec.credential.isNotEmpty()) setPassword(spec.credential)
                                }
                                .createIceServer()
                        }
                    )
                    .apply {
                        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                        continualGatheringPolicy =
                            PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
                    }
            val connection = checkNotNull(factory?.createPeerConnection(config, this))
            pc = connection
            if (captureAudio) connection.addTrack(checkNotNull(mic), listOf("echo"))
            else {
                connection.setAudioRecording(false)
                connection.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(
                        RtpTransceiver.RtpTransceiverDirection.RECV_ONLY
                    ),
                )
            }
            cameraTrack?.let { connection.addTrack(it, listOf("echo")) }
            if (offer.isEmpty()) create(true) else remote(true, offer)
        }

        private inner class Sdp(
            val created: (SessionDescription) -> Unit = {},
            val set: () -> Unit = {},
        ) : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) = post { created(sdp) }

            override fun onSetSuccess() = post { set() }

            override fun onCreateFailure(e: String) = post { listener.failed(key) }

            override fun onSetFailure(e: String) = post { listener.failed(key) }
        }

        fun remote(offer: Boolean, body: String) {
            require(valid(body, video))
            val kind = if (offer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
            pc?.setRemoteDescription(
                Sdp(set = { if (offer) create(false) }),
                SessionDescription(kind, body),
            )
        }

        private fun create(offer: Boolean) {
            val callback =
                Sdp(
                    created = { local ->
                        pc?.setLocalDescription(
                            Sdp(
                                set = {
                                    if (gathered) publish() else post(4200) { publish() }
                                }
                            ),
                            local,
                        )
                    }
                )
            if (offer) pc?.createOffer(callback, MediaConstraints())
            else pc?.createAnswer(callback, MediaConstraints())
        }

        // Echo transmits one complete SDP per side, no trickle ICE messages.
        private fun publish() {
            if (published) return
            val sdp = checkNotNull(pc?.localDescription).description
            require(valid(sdp, video))
            published = true
            listener.description(key, sdp)
        }

        /**
         * The first connection of a call often starts before WebRTC knows the networks. It then
         * reports the end at once, without a single address, and finds them right after that. Such
         * a description would leave the other side with nobody to call.
         */
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state != PeerConnection.IceGatheringState.COMPLETE || !found) return
            gathered = true
            post { publish() }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = post {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> listener.connected(key)
                PeerConnection.PeerConnectionState.FAILED -> listener.failed(key)
                PeerConnection.PeerConnectionState.DISCONNECTED ->
                    post(9000) {
                        if (
                            pc?.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED
                        )
                            listener.failed(key)
                    }
                else -> Unit
            }
        }

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = post {
            val track = receiver.track() as? VideoTrack ?: return@post
            if (video && feed == null) {
                val added = VideoFeed(egl.eglBaseContext, track)
                feed = added
                listener.remoteVideo(key, added)
            }
        }

        override fun onDataChannel(channel: DataChannel) {
            channel.close()
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceCandidate(candidate: IceCandidate) {
            found = true
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        override fun onRenegotiationNeeded() = Unit
    }
}
