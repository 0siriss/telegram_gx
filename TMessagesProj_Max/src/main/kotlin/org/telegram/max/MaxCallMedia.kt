package org.telegram.max

import android.Manifest
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import org.telegram.messenger.NativeLoader
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.VideoSink
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Owns WebRTC resources for one MAX call. Signaling and call state remain with the call controller. */
class MaxCallMedia(
    context: Context,
    iceServers: List<IceServer>,
    videoEnabled: Boolean,
    private val listener: Listener,
    cameraInitiallyEnabled: Boolean = videoEnabled,
) : AutoCloseable {
    data class IceServer(val urls: List<String>, val username: String = "", val password: String = "")

    interface Listener {
        fun onLocalDescription(type: String, sdp: String)
        fun onLocalCandidate(mid: String?, lineIndex: Int, candidate: String)
        fun onIceState(state: String)
        fun onIceGatheringComplete() {}
        fun onRemoteVideoTrack(mid: String?, trackId: String, track: VideoTrack)
        fun onRemoteVideoTrackRemoved(mid: String?) {}
        fun onRemoteDataChannel(label: String, channel: org.webrtc.DataChannel) {}
        fun onRenegotiationNeeded() {}
        fun onVideoReady() {}
        fun onReady() {}
        fun onFailure(error: String)
    }

    private val appContext = context.applicationContext
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "max-webrtc").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    @Volatile private var egl: EglBase? = null
    private var peer: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var factory: PeerConnectionFactory? = null
    private var cameraCapturer: CameraVideoCapturer? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var cameraCapturing = false
    private var screenCaptureGeneration = 0L
    private var screenStopped: (() -> Unit)? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private val pendingCandidates = ArrayList<IceCandidate>()
    private var remoteDescriptionSet = false
    private var microphoneEnabled = true
    private var cameraEnabled = videoEnabled && cameraInitiallyEnabled
    private var frontCamera = true
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val previousAudioMode = audioManager.mode
    private val previousSpeakerState = audioManager.isSpeakerphoneOn
    private val previousCommunicationDevice: AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audioManager.communicationDevice else null
    private var localRenderer: VideoSink? = null
    private val remoteRenderers = linkedMapOf<String?, VideoSink>()
    private val remoteVideoTracks = linkedMapOf<String?, VideoTrack>()
    private val remoteVideoMidsByTrackId = hashMapOf<String, String?>()
    @Volatile private var localSdp: String? = null
    @Volatile private var iceComplete = false
    private val dataChannels = linkedMapOf<String, org.webrtc.DataChannel>()
    // SDP operations (including asynchronous completion) belong to the media executor.
    private val negotiations = java.util.ArrayDeque<() -> Unit>()
    private var negotiating = false
    private var negotiationFailed = false
    private var lastRemoteOffer: String? = null
    private var lastRemoteAnswer: String? = null

    init {
        executor.execute {
            try {
                checkPermission(Manifest.permission.RECORD_AUDIO, "Microphone permission is required")
                if (cameraEnabled) checkPermission(Manifest.permission.CAMERA, "Camera permission is required")
                createPeer(iceServers, videoEnabled)
                if (!closed.get()) listener.onReady()
            } catch (error: Exception) {
                fail(error)
            } catch (_: LinkageError) {
                fail(IllegalStateException("Движок звонков недоступен в этой сборке"))
            }
        }
    }

    /** Create and install local offer before forwarding it to the remote peer. */
    fun createOffer() = negotiate {
        val connection = peer ?: return@negotiate negotiationDone()
        if (connection.signalingState() != PeerConnection.SignalingState.STABLE) return@negotiate negotiationDone()
        connection.createOffer(negotiationObserver { description ->
            connection.setLocalDescription(negotiationObserver {
                publishDescription(connection, description)
                negotiationDone()
            }, description)
        }, MediaConstraints())
    }

    /** Install a remote offer, then create and install the answer. */
    fun createAnswer(remoteSdp: String) = negotiate {
        val connection = peer ?: return@negotiate negotiationDone()
        if (remoteSdp == lastRemoteOffer) return@negotiate negotiationDone()
        val accept = {
            setRemote(connection, SessionDescription(SessionDescription.Type.OFFER, remoteSdp)) {
                lastRemoteOffer = remoteSdp
                connection.createAnswer(negotiationObserver { description ->
                    connection.setLocalDescription(negotiationObserver {
                        publishDescription(connection, description)
                        negotiationDone()
                    }, description)
                }, MediaConstraints())
            }
        }
        when (connection.signalingState()) {
            PeerConnection.SignalingState.STABLE -> accept()
            else -> negotiationDone() // Colliding offer in a non-STABLE state; not necessarily stale.
        }
    }

    fun setRemoteAnswer(sdp: String) = negotiate {
        val connection = peer ?: return@negotiate negotiationDone()
        if (sdp == lastRemoteAnswer || connection.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
            return@negotiate negotiationDone()
        }
        setRemote(connection, SessionDescription(SessionDescription.Type.ANSWER, sdp)) {
            lastRemoteAnswer = sdp
            negotiationDone()
        }
    }

    fun addRemoteCandidate(mid: String?, lineIndex: Int, candidate: String) = executor.execute {
        if (closed.get() || candidate.isBlank() || lineIndex < 0) return@execute
        val ice = IceCandidate(mid, lineIndex, candidate)
        val connection = peer
        if (connection == null || !remoteDescriptionSet) pendingCandidates.add(ice)
        else if (!connection.addIceCandidate(ice)) fail(IllegalStateException("Could not add remote ICE candidate"))
    }

    fun localDescription(): String? = localSdp

    fun iceGatheringComplete(): Boolean = iceComplete

    fun eglContext(): EglBase.Context? = egl?.eglBaseContext

    /** Komet SFU offers use these ordered channels. Create before making the local offer. */
    fun createSfuDataChannels() = executor.execute {
        val connection = peer ?: return@execute fail(IllegalStateException("Call media is unavailable"))
        for (label in listOf("producerCommand", "producerNotification")) {
            if (dataChannels.containsKey(label)) continue
            val channel = connection.createDataChannel(label, org.webrtc.DataChannel.Init().apply { ordered = true })
            if (channel == null) {
                fail(IllegalStateException("Could not create $label data channel"))
            } else {
                synchronized(dataChannels) { dataChannels[label] = channel }
            }
        }
    }

    fun dataChannel(label: String): org.webrtc.DataChannel? = synchronized(dataChannels) { dataChannels[label] }

    fun sendSfuLayout(payload: ByteArray, result: (Boolean) -> Unit) = executor.execute {
        if (closed.get()) return@execute
        val channel = dataChannel("producerCommand")
        val sent = channel?.state() == org.webrtc.DataChannel.State.OPEN &&
            channel.send(org.webrtc.DataChannel.Buffer(java.nio.ByteBuffer.wrap(payload), true))
        post { result(sent) }
    }

    fun setMicrophoneEnabled(enabled: Boolean) = executor.execute {
        microphoneEnabled = enabled
        audioTrack?.setEnabled(enabled)
    }

    fun setCameraEnabled(enabled: Boolean) = submit {
        try {
            if (enabled && appContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                fail(SecurityException("Camera permission is required"))
                return@submit
            }
            cameraEnabled = enabled
            if (screenCapturer != null) return@submit
            if (enabled && videoTrack == null) {
                ensureEgl()
                createVideoTrack(checkNotNull(factory) { "Call media is unavailable" })
            }
            videoTrack?.setEnabled(enabled)
            if (enabled) {
                if (cameraCapturer == null && videoSource != null) initializeCamera()
                else if (!cameraCapturing) startCamera()
            } else if (cameraCapturing) {
                try { cameraCapturer?.stopCapture() } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                cameraCapturing = false
            }
        } catch (error: Exception) {
            cameraEnabled = false
            videoTrack?.setEnabled(false)
            fail(error)
        }
    }

    fun switchCamera() = executor.execute {
        val active = cameraCapturer ?: return@execute
        if (screenCapturer != null) return@execute
        active.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFrontCamera: Boolean) { frontCamera = isFrontCamera }
            override fun onCameraSwitchError(errorDescription: String) { fail(IllegalStateException(errorDescription)) }
        })
    }

    fun attachLocalRenderer(renderer: VideoSink) = submit {
        localRenderer?.let { videoTrack?.removeSink(it) }
        localRenderer = renderer
        videoTrack?.addSink(renderer)
    }

    fun detachLocalRenderer(renderer: VideoSink) = submit {
        videoTrack?.removeSink(renderer)
        if (localRenderer === renderer) localRenderer = null
    }

    fun attachRemoteRenderer(mid: String?, renderer: VideoSink) = submit {
        remoteRenderers[mid]?.let { remoteVideoTracks[mid]?.removeSink(it) }
        remoteRenderers[mid] = renderer
        remoteVideoTracks[mid]?.addSink(renderer)
    }

    fun detachRemoteRenderer(mid: String?, renderer: VideoSink) = submit {
        remoteVideoTracks[mid]?.removeSink(renderer)
        if (remoteRenderers[mid] === renderer) remoteRenderers.remove(mid)
    }

    fun restartIce() = executor.execute { peer?.restartIce() }

    /**
     * Start screen video after the activity received MediaProjection consent and the call service
     * entered foreground with mediaProjection type. Foreground-service setup is owned by caller.
     */
    fun startScreenCapture(resultData: Intent, onStopped: () -> Unit) = executor.execute {
        try {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) { "Screen sharing needs Android 5.0 or newer" }
            check(!closed.get()) { "Call media is closed" }
            check(screenCapturer == null) { "Screen sharing is already active" }
            check(resultData.hasExtra("android.media.projection.extra.EXTRA_MEDIA_PROJECTION") ||
                resultData.extras?.isEmpty == false) { "MediaProjection consent result is empty" }
            val activePeer = checkNotNull(peer) { "Call media is unavailable" }
            val rtcFactory = factory ?: Factory.instance(appContext).also { factory = it }
            ensureEgl()
            if (videoSource == null) videoSource = rtcFactory.createVideoSource(false)
            if (videoTrack == null) {
                videoTrack = rtcFactory.createVideoTrack("max-video", videoSource).also {
                    it.setEnabled(true)
                    activePeer.addTrack(it, listOf("max"))
                }
            }
            if (cameraCapturing) {
                try { cameraCapturer?.stopCapture() } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                cameraCapturing = false
            }
            val generation = ++screenCaptureGeneration
            val capturer = ScreenCapturerAndroid(resultData, object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post {
                        if (!closed.get() && generation == screenCaptureGeneration && screenCapturer != null) {
                            executor.execute { stopScreenCaptureInternal() }
                        }
                    }
                }
            })
            screenCapturer = capturer
            screenStopped = onStopped
            val helper = textureHelper ?: SurfaceTextureHelper.create(
                "max-video", checkNotNull(egl).eglBaseContext, true
            ) ?: error("Could not initialize screen capture")
            textureHelper = helper
            capturer.initialize(helper, appContext, checkNotNull(videoSource).capturerObserver)
            val dimensions = screenDimensions()
            capturer.startCapture(dimensions.first, dimensions.second, VIDEO_FPS)
            videoTrack?.setEnabled(true)
        } catch (error: Exception) {
            if (screenCapturer != null) stopScreenCaptureInternal()
            else if (cameraEnabled && !cameraCapturing) runCatching { startCamera() }
            fail(error)
        }
    }

    fun stopScreenCapture() = executor.execute { stopScreenCaptureInternal() }

    /** Route call output to the handset speaker. Bluetooth and wired routing stay under Android policy. */
    fun setSpeakerEnabled(enabled: Boolean) = executor.execute {
        if (closed.get()) return@execute
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!enabled) {
                audioManager.clearCommunicationDevice()
            } else {
                val speaker = audioManager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) audioManager.setCommunicationDevice(speaker)
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = enabled
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        executor.execute {
            synchronized(dataChannels) {
                dataChannels.values.forEach { channel ->
                    try { channel.close() } catch (_: Exception) { }
                    try { channel.dispose() } catch (_: Exception) { }
                }
                dataChannels.clear()
            }
            try { screenCapturer?.stopCapture() } catch (_: InterruptedException) { Thread.currentThread().interrupt() } catch (_: Exception) { }
            try { screenCapturer?.dispose() } catch (_: Exception) { }
            screenCapturer = null
            try { cameraCapturer?.stopCapture() } catch (_: InterruptedException) { Thread.currentThread().interrupt() } catch (_: Exception) { }
            try { cameraCapturer?.dispose() } catch (_: Exception) { }
            cameraCapturer = null
            try { videoTrack?.dispose() } catch (_: Exception) { }
            try { audioTrack?.dispose() } catch (_: Exception) { }
            try { videoSource?.dispose() } catch (_: Exception) { }
            try { audioSource?.dispose() } catch (_: Exception) { }
            try { peer?.close() } catch (_: Exception) { }
            try { peer?.dispose() } catch (_: Exception) { }
            try { textureHelper?.dispose() } catch (_: Exception) { }
            try { egl?.release() } catch (_: Exception) { }
            peer = null
            videoTrack = null
            audioTrack = null
            videoSource = null
            audioSource = null
            textureHelper = null
            remoteRenderers.clear()
            remoteVideoTracks.clear()
            remoteVideoMidsByTrackId.clear()
            pendingCandidates.clear()
            restoreAudioRouting()
            executor.shutdown()
        }
    }

    private fun createPeer(servers: List<IceServer>, videoEnabled: Boolean) {
        check(!closed.get())
        val factory = Factory.instance(appContext)
        this.factory = factory
        if (videoEnabled) ensureEgl()
        val ice = servers.flatMap { server -> server.urls.map { url ->
            val builder = PeerConnection.IceServer.builder(url)
            if (server.username.isNotEmpty()) builder.setUsername(server.username)
            if (server.password.isNotEmpty()) builder.setPassword(server.password)
            builder.createIceServer()
        } }
        val config = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        peer = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                post { listener.onIceState(state.name) }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                submit {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) {
                        localSdp = peer?.localDescription?.description ?: localSdp
                        iceComplete = true
                        post { listener.onIceGatheringComplete() }
                    } else iceComplete = false
                }
            }
            override fun onIceCandidate(candidate: IceCandidate) {
                post {
                    listener.onLocalCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp)
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) = Unit
            override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
            override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
            override fun onDataChannel(channel: org.webrtc.DataChannel) {
                post { listener.onRemoteDataChannel(channel.label(), channel) }
            }
            override fun onRenegotiationNeeded() {
                submit {
                    // Initial tracks/channels are covered by the explicit initial offer/answer.
                    if (!negotiating && localSdp != null && remoteDescriptionSet &&
                        peer?.signalingState() == PeerConnection.SignalingState.STABLE) {
                        post { listener.onRenegotiationNeeded() }
                    }
                }
            }
            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<org.webrtc.MediaStream>) = Unit
            override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {
                val track = transceiver.receiver.track() as? VideoTrack ?: return
                val mid = transceiver.mid
                val trackId = track.id()
                submit {
                    try { ensureEgl() } catch (error: Exception) {
                        fail(error)
                        return@submit
                    }
                    remoteVideoTracks[mid]?.let { previous ->
                        if (previous.id() == trackId) return@submit
                        remoteRenderers[mid]?.let(previous::removeSink)
                        remoteVideoMidsByTrackId.remove(previous.id())
                    }
                    remoteVideoTracks[mid] = track
                    remoteVideoMidsByTrackId[trackId] = mid
                    remoteRenderers[mid]?.let(track::addSink)
                    post { listener.onRemoteVideoTrack(mid, trackId, track) }
                }
            }
            override fun onRemoveTrack(receiver: RtpReceiver) {
                val trackId = receiver.track()?.id() ?: return
                submit {
                    if (!remoteVideoMidsByTrackId.containsKey(trackId)) return@submit
                    val mid = remoteVideoMidsByTrackId.remove(trackId)
                    val removed = remoteVideoTracks.remove(mid) ?: return@submit
                    remoteRenderers[mid]?.let(removed::removeSink)
                    post { listener.onRemoteVideoTrackRemoved(mid) }
                }
            }
        }) ?: throw IllegalStateException("Could not create MAX WebRTC peer connection")
        createAudioTrack(factory)
        if (videoEnabled) createVideoTrack(factory)
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    private fun createAudioTrack(factory: PeerConnectionFactory) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
        }
        audioSource = factory.createAudioSource(constraints)
        audioTrack = factory.createAudioTrack("max-audio", audioSource).apply {
            setEnabled(microphoneEnabled)
            peer?.addTrack(this, listOf("max"))
        }
    }

    private fun createVideoTrack(factory: PeerConnectionFactory) {
        videoSource = factory.createVideoSource(false)
        videoTrack = factory.createVideoTrack("max-video", videoSource).apply {
            setEnabled(cameraEnabled)
            peer?.addTrack(this, listOf("max"))
            localRenderer?.let(::addSink)
        }
        if (cameraEnabled) initializeCamera()
    }

    private fun ensureEgl() {
        if (egl == null) {
            egl = EglBase.create(Factory.eglContext(appContext), EglBase.CONFIG_PLAIN)
            post { listener.onVideoReady() }
        }
    }

    private fun initializeCamera() {
        checkPermission(Manifest.permission.CAMERA, "Camera permission is required")
        if (cameraCapturer != null) return
        val camera = Camera2Enumerator(appContext)
        val names = camera.deviceNames
        val selected = names.firstOrNull { camera.isFrontFacing(it) } ?: names.firstOrNull { camera.isBackFacing(it) }
            ?: throw IllegalStateException("No camera is available")
        frontCamera = camera.isFrontFacing(selected)
        cameraCapturer = camera.createCapturer(selected, null) ?: throw IllegalStateException("Could not open camera")
        textureHelper = SurfaceTextureHelper.create("max-video", checkNotNull(egl).eglBaseContext, true)
            ?: throw IllegalStateException("Could not initialize camera renderer")
        cameraCapturer?.initialize(textureHelper, appContext, videoSource?.capturerObserver)
        startCamera()
    }

    private fun startCamera() {
        val camera = cameraCapturer ?: return
        try {
            camera.startCapture(VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_FPS)
            cameraCapturing = true
        }
        catch (error: Exception) {
            cameraEnabled = false
            videoTrack?.setEnabled(false)
            fail(error)
        }
    }

    private fun stopScreenCaptureInternal() {
        val capturer = screenCapturer ?: return
        screenCapturer = null
        screenCaptureGeneration++
        try { capturer.stopCapture() } catch (_: InterruptedException) { Thread.currentThread().interrupt() } catch (error: Exception) { fail(error) }
        try { capturer.dispose() } catch (_: Exception) { }
        if (cameraEnabled && cameraCapturer != null && !closed.get()) {
            try {
                cameraCapturer?.startCapture(VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_FPS)
                cameraCapturing = true
            } catch (error: Exception) {
                fail(error)
            }
        } else {
            videoTrack?.setEnabled(false)
        }
        val callback = screenStopped
        screenStopped = null
        callback?.let { post(it) }
    }

    private fun screenDimensions(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        val manager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealMetrics(metrics)
        val scale = minOf(1f, MAX_SCREEN_EDGE.toFloat() / maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1))
        val width = ((metrics.widthPixels * scale).toInt().coerceAtLeast(2) / 2) * 2
        val height = ((metrics.heightPixels * scale).toInt().coerceAtLeast(2) / 2) * 2
        return width to height
    }

    private fun setRemote(connection: PeerConnection, description: SessionDescription, onSuccess: () -> Unit) {
        connection.setRemoteDescription(negotiationObserver {
            remoteDescriptionSet = true
            val waiting = pendingCandidates.toList()
            pendingCandidates.clear()
            waiting.forEach { if (!connection.addIceCandidate(it)) fail(IllegalStateException("Could not add queued ICE candidate")) }
            onSuccess()
        }, description)
    }

    private fun negotiate(action: () -> Unit) = submit {
        if (negotiationFailed) return@submit
        negotiations.addLast(action)
        if (!negotiating) runNextNegotiation()
    }

    private fun runNextNegotiation() {
        if (closed.get() || negotiationFailed) return
        val next = negotiations.pollFirst() ?: return
        negotiating = true
        next()
    }

    private fun negotiationDone() {
        negotiating = false
        runNextNegotiation()
    }

    private fun negotiationObserver(onSuccess: (SessionDescription) -> Unit): SdpObserver = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) { submit { onSuccess(description) } }
        override fun onSetSuccess() { submit { onSuccess(SessionDescription(SessionDescription.Type.OFFER, "")) } }
        override fun onCreateFailure(error: String) { submit { negotiationFailure(error) } }
        override fun onSetFailure(error: String) { submit { negotiationFailure(error) } }
    }

    private fun negotiationFailure(error: String) {
        negotiationFailed = true
        negotiations.clear()
        negotiating = false
        fail(IllegalStateException(error))
    }

    private fun publishDescription(connection: PeerConnection, description: SessionDescription) {
        val actual = connection.localDescription ?: description
        localSdp = actual.description
        post { listener.onLocalDescription(actual.type.canonicalForm(), actual.description) }
    }

    private fun checkPermission(permission: String, error: String) {
        check(appContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) { error }
    }

    private fun restoreAudioRouting() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
            previousCommunicationDevice?.let(audioManager::setCommunicationDevice)
        } else {
            @Suppress("DEPRECATION")
            run { audioManager.isSpeakerphoneOn = previousSpeakerState }
        }
        audioManager.mode = previousAudioMode
    }

    private fun fail(error: Throwable) {
        if (closed.get()) return
        post { listener.onFailure(error.message ?: "MAX call media failed") }
    }

    private fun post(action: () -> Unit) = main.post { if (!closed.get()) action() }

    private fun submit(action: () -> Unit) {
        if (closed.get()) return
        try {
            executor.execute { if (!closed.get()) action() }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // The call ended while the renderer or RTC callback was being dispatched.
        }
    }

    private object Factory {
        @Volatile private var instance: PeerConnectionFactory? = null
        private var sharedEgl: EglBase? = null
        @Synchronized fun eglContext(context: Context): EglBase.Context {
            instance(context)
            return checkNotNull(sharedEgl).eglBaseContext
        }
        @Synchronized fun instance(context: Context): PeerConnectionFactory {
            this.instance?.let { return it }
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context)
                .setNativeLibraryLoader {
                    NativeLoader.initNativeLibs(context)
                    check(NativeLoader.loaded()) { "Нативная библиотека приложения недоступна" }
                    true
                }.createInitializationOptions())
            val audioModule = org.webrtc.audio.JavaAudioDeviceModule.builder(context).createAudioDeviceModule()
            val egl = EglBase.create()
            sharedEgl = egl
            return PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioModule)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()
                .also { instance = it }
        }
    }

    private companion object {
        const val VIDEO_WIDTH = 640
        const val VIDEO_HEIGHT = 480
        const val VIDEO_FPS = 30
        const val MAX_SCREEN_EDGE = 1280
    }
}
