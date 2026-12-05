package org.telegram.max

import android.content.Context
import android.view.TextureView
import android.os.Looper
import org.telegram.utils.camera.roundvideo.RoundVideoSession
import java.io.File

/** MAX-owned adapter around Telegram's local round-video camera/codec session. */
class MaxRoundRecorder(
    context: Context,
    private val preview: TextureView,
    outputDirectory: File,
    private val listener: Listener,
    initialFacing: RoundVideoSession.CameraFacing = RoundVideoSession.CameraFacing.FRONT,
    outputResolution: RoundVideoSession.OutputResolution = RoundVideoSession.OutputResolution.P480,
    videoBitrate: Int = DEFAULT_VIDEO_BITRATE,
    cameraResolution: RoundVideoSession.CameraResolution = RoundVideoSession.CameraResolution.MEDIUM,
    frameRate: RoundVideoSession.FrameRate = RoundVideoSession.FrameRate.FPS_30,
) {
    interface Listener {
        fun onResult(file: File, durationMs: Long, hasAudio: Boolean)
        fun onError(error: Exception)
    }

    private enum class Lifecycle { READY, STARTED, FINISHING, DONE, RELEASED }

    private var lifecycle = Lifecycle.READY
    private var completed: RoundVideoSession.Result? = null
    private var errorDelivered = false
    private val directory = outputDirectory.canonicalFile
    private val session: RoundVideoSession

    init {
        require(directory.isDirectory || directory.mkdirs()) { "Cannot create recording output directory" }
        session = RoundVideoSession.Builder(context, preview)
            .setOutputDirectory(directory)
            .setInitialFacing(initialFacing)
            .setOutputResolution(outputResolution)
            .setVideoBitrate(videoBitrate)
            .setCameraResolution(cameraResolution)
            .setFrameRate(frameRate)
            .setCompositionEnabled(false)
            .setListener(object : RoundVideoSession.Listener {
                override fun onCompleted(result: RoundVideoSession.Result) {
                    if (lifecycle == Lifecycle.RELEASED || lifecycle == Lifecycle.DONE) return
                    lifecycle = Lifecycle.DONE
                    completed = result
                    listener.onResult(result.file, result.durationMs, result.hasAudio())
                }

                override fun onError(error: Exception) {
                    if (lifecycle == Lifecycle.RELEASED || errorDelivered) return
                    lifecycle = Lifecycle.DONE
                    errorDelivered = true
                    listener.onError(error)
                }
            })
            .setOutputListener(object : RoundVideoSession.OutputListener {
                // MAX has no streaming upload consumer. Deliberately ignore all growing-file events.
            })
            .build()
    }

    /** Starts recording. Host must grant CAMERA and RECORD_AUDIO before constructing this adapter. */
    fun start(): Boolean {
        requireMainThread()
        if (lifecycle != Lifecycle.READY) return false
        if (!session.start()) return false
        lifecycle = Lifecycle.STARTED
        return true
    }

    /** Finalizes to a local MP4 result; no Telegram upload or media-controller path is involved. */
    fun finish(includeAudio: Boolean = true): Boolean {
        requireMainThread()
        if (lifecycle != Lifecycle.STARTED) return false
        if (!session.finish(includeAudio)) return false
        lifecycle = Lifecycle.FINISHING
        return true
    }

    /** Cancels and deletes the active session's temporary media. */
    fun cancel(): Boolean {
        requireMainThread()
        if (lifecycle == Lifecycle.RELEASED || lifecycle == Lifecycle.DONE) return false
        val cancelled = session.cancel()
        if (cancelled) lifecycle = Lifecycle.RELEASED
        return cancelled
    }

    /** Idempotently releases resources; active, unfinished recordings are cancelled. */
    fun release() {
        requireMainThread()
        if (lifecycle == Lifecycle.RELEASED) return
        if (lifecycle != Lifecycle.DONE) session.cancel()
        session.release()
        lifecycle = Lifecycle.RELEASED
    }

    fun result(): RoundVideoSession.Result? = completed

    private fun requireMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Round recorder methods must run on the main thread" }
    }

    private companion object {
        const val DEFAULT_VIDEO_BITRATE = 1_200_000
    }
}
