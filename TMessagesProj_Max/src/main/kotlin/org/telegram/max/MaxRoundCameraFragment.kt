package org.telegram.max

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Build
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import java.io.File

/** Камера MAX: файл принадлежит экрану до подтверждённой передачи вызывающему экрану. */
class MaxRoundCameraFragment(private val onSend: (File, Long, Boolean) -> Boolean) : BaseFragment() {
    private lateinit var preview: TextureView
    private lateinit var status: TextView
    private lateinit var primary: TextView
    private var recorder: MaxRoundRecorder? = null
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var output: File? = null
    private var duration = 0L
    private var hasAudio = false
    private var recording = false
    private var finishing = false
    private var handedOff = false
    private var dead = false
    private var permissionPending = false
    private val account = MaxStore.accountId
    private val epoch = MaxClient.accountEpoch
    private val limitRecording = Runnable {
        if (valid() && recording && !finishing) primaryAction()
    }

    private fun valid() = !dead && account == MaxStore.accountId && epoch == MaxClient.accountEpoch
    private fun dp(v: Float) = AndroidUtilities.dp(v)

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setTitle("Видеосообщение")
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) { if (id == -1) finishFragment() }
        })
        val root = FrameLayout(context).apply { setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite)) }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20f), dp(16f), dp(20f), dp(16f))
        }
        root.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        preview = TextureView(context).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
            }
            clipToOutline = true
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) { if (output != null) playPreview() }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { releasePlayer(); return true }
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
            }
        }
        val size = minOf(dp(280f), context.resources.displayMetrics.widthPixels - dp(40f))
        column.addView(preview, LinearLayout.LayoutParams(size, size))
        status = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            text = "Нажмите, чтобы начать запись"
        }
        column.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(64f)))
        val buttons = LinearLayout(context).apply { gravity = Gravity.CENTER }
        val cancel = button(context, "Отмена") { finishFragment() }
        primary = button(context, "Записать") { primaryAction() }
        buttons.addView(cancel, LinearLayout.LayoutParams(dp(120f), dp(48f)))
        buttons.addView(primary, LinearLayout.LayoutParams(dp(140f), dp(48f)))
        column.addView(buttons)
        fragmentView = root
        return root
    }

    private fun button(context: Context, label: String, action: () -> Unit) = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16f)
        setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText2))
        contentDescription = label
        setOnClickListener { action() }
    }

    private fun primaryAction() {
        if (!valid() || finishing) return
        val file = output
        if (file != null) {
            if (onSend(file, duration, hasAudio)) { handedOff = true; output = null; finishFragment() }
            else status.text = "Не удалось подготовить отправку. Попробуйте позже."
        } else if (recording) {
            AndroidUtilities.cancelRunOnUIThread(limitRecording)
            finishing = true
            primary.isEnabled = false
            status.text = "Подготавливаем видео…"
            if (recorder?.finish() != true) fail()
        } else requestOrStart()
    }

    private fun requestOrStart() {
        val activity = parentActivity ?: return
        if (Build.VERSION.SDK_INT >= 23 && (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED || activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)) {
            permissionPending = true
            activity.requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 7109)
            return
        }
        try {
            val instance = MaxRoundRecorder(activity, preview, File(activity.cacheDir, "max_round"), object : MaxRoundRecorder.Listener {
                override fun onResult(file: File, durationMs: Long, audio: Boolean) {
                    AndroidUtilities.runOnUIThread {
                        if (!valid()) { file.delete(); return@runOnUIThread }
                        recorder?.release(); recorder = null
                        output = file; duration = durationMs; hasAudio = audio
                        recording = false; finishing = false; primary.isEnabled = true
                        primary.text = "Отправить"; primary.contentDescription = "Отправить видеосообщение"
                        status.text = "Предпросмотр"
                        playPreview()
                    }
                }
                override fun onError(error: Exception) { AndroidUtilities.runOnUIThread { if (valid()) fail() } }
            })
            recorder = instance
            if (!instance.start()) { fail(); return }
            recording = true
            AndroidUtilities.runOnUIThread(limitRecording, 60_000L)
            primary.text = "Готово"; primary.contentDescription = "Завершить запись"
            status.text = "Идёт запись"
        } catch (_: Exception) { fail() }
    }

    override fun onRequestPermissionsResultFragment(requestCode: Int, permissions: Array<String>?, grantResults: IntArray?) {
        if (requestCode != 7109) return
        permissionPending = false
        if (!valid()) return
        if (grantResults != null && grantResults.size >= 2 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) requestOrStart()
        else status.text = "Для записи нужны доступ к камере и микрофону"
    }

    private fun playPreview() {
        val file = output ?: return
        val texture = preview.surfaceTexture ?: return
        releasePlayer()
        try {
            surface = Surface(texture)
            player = MediaPlayer().apply {
                setSurface(surface)
                setDataSource(file.absolutePath)
                isLooping = true
                setOnPreparedListener { if (valid()) it.start() }
                setOnErrorListener { _, _, _ -> if (valid()) status.text = "Не удалось показать видео"; true }
                prepareAsync()
            }
        } catch (_: Exception) { releasePlayer(); status.text = "Не удалось показать видео" }
    }

    private fun releasePlayer() { player?.release(); player = null; surface?.release(); surface = null }
    private fun fail() {
        AndroidUtilities.cancelRunOnUIThread(limitRecording)
        recorder?.release(); recorder = null
        recording = false; finishing = false; primary.isEnabled = true; primary.text = "Записать"
        status.text = "Не удалось записать видео. Попробуйте ещё раз."
    }

    override fun onPause() {
        super.onPause()
        if (!permissionPending && (recording || finishing)) fail()
        releasePlayer()
    }

    override fun onResume() { super.onResume(); if (::preview.isInitialized && output != null) playPreview() }

    override fun onFragmentDestroy() {
        dead = true
        AndroidUtilities.cancelRunOnUIThread(limitRecording)
        recorder?.release(); recorder = null
        releasePlayer()
        if (!handedOff) output?.delete()
        output = null
        super.onFragmentDestroy()
    }
}
