package org.telegram.max

import android.content.Context
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BackupImageView
import java.lang.ref.WeakReference

/** Локальный просмотр кружочка; адрес видео запрашивается только по нажатию. */
class MaxRoundVideoView(context: Context) : FrameLayout(context) {
    private val preview = BackupImageView(context)
    private val video = TextureView(context)
    private val control = TextView(context)
    private val duration = TextView(context)
    private var resolver: (((String?, Throwable?) -> Unit) -> Unit)? = null
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var loading = false
    private var generation = 0L
    private var epoch = 0L
    private var attached = false

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
        }
        clipToOutline = true
        preview.setAspectFit(false)
        addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        video.visibility = View.INVISIBLE
        addView(video, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        video.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { stop(); return true }
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
        }
        control.apply {
            text = "▶"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
            setTextColor(0xffffffff.toInt())
            background = Theme.createRoundRectDrawable(AndroidUtilities.dp(24f), 0x88000000.toInt())
        }
        addView(control, LayoutParams(AndroidUtilities.dp(48f), AndroidUtilities.dp(48f), Gravity.CENTER))
        duration.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(0xffffffff.toInt())
            setPadding(AndroidUtilities.dp(7f), AndroidUtilities.dp(3f), AndroidUtilities.dp(7f), AndroidUtilities.dp(3f))
            background = Theme.createRoundRectDrawable(AndroidUtilities.dp(10f), 0x88000000.toInt())
        }
        addView(duration, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = AndroidUtilities.dp(12f) })
        isFocusable = true
        setOnClickListener { toggle() }
    }

    fun bind(previewUrl: String?, durationMs: Long, resolveUrl: ((String?, Throwable?) -> Unit) -> Unit) {
        recycle()
        epoch = MaxClient.accountEpoch
        resolver = resolveUrl
        MaxImages.bindImage(preview, previewUrl, AndroidUtilities.dp(220f), Theme.getColor(Theme.key_chat_serviceBackground))
        duration.text = MaxMedia.durationText(durationMs)
        contentDescription = "Видеосообщение, ${duration.text}. Воспроизвести"
    }

    fun recycle() {
        generation++
        stop()
        resolver = null
        preview.setImageDrawable(null)
        duration.text = ""
    }

    private fun valid(token: Long) = attached && generation == token && epoch == MaxClient.accountEpoch && resolver != null

    private fun toggle() {
        if (!attached || resolver == null || epoch != MaxClient.accountEpoch || loading) return
        val current = player
        if (current != null && prepared) {
            try {
                if (current.isPlaying) { current.pause(); control.visibility = View.VISIBLE; contentDescription = "Воспроизвести видеосообщение" }
                else { stopOther(); current.start(); control.visibility = View.INVISIBLE; contentDescription = "Приостановить видеосообщение" }
            } catch (_: Exception) { fail() }
            return
        }
        stopOther()
        active = WeakReference(this)
        loading = true
        control.text = "…"
        contentDescription = "Загружаем видеосообщение"
        val token = ++generation
        resolver?.invoke { url, error -> AndroidUtilities.runOnUIThread {
            if (!valid(token)) return@runOnUIThread
            if (error != null || url.isNullOrBlank()) { fail(); return@runOnUIThread }
            val texture = video.surfaceTexture
            if (texture == null) { fail(); return@runOnUIThread }
            try {
                surface = Surface(texture)
                val instance = MediaPlayer()
                player = instance
                instance.setSurface(surface)
                instance.setDataSource(url)
                instance.setOnPreparedListener {
                    if (!valid(token) || player !== it) return@setOnPreparedListener
                    stopOther()
                    prepared = true; loading = false
                    video.visibility = View.VISIBLE
                    try { it.start(); control.visibility = View.INVISIBLE; contentDescription = "Приостановить видеосообщение" }
                    catch (_: Exception) { fail() }
                }
                instance.setOnCompletionListener { if (valid(token) && player === it) stop() }
                instance.setOnErrorListener { _, _, _ -> if (valid(token)) fail(); true }
                instance.prepareAsync()
            } catch (_: Exception) { fail() }
        } }
    }

    private fun fail() {
        stop()
        contentDescription = "Не удалось воспроизвести видеосообщение. Нажмите, чтобы повторить"
    }

    private fun stop() {
        generation++
        loading = false
        prepared = false
        try { player?.release() } catch (_: Exception) { }
        player = null
        surface?.release(); surface = null
        video.visibility = View.INVISIBLE
        control.text = "▶"
        control.visibility = View.VISIBLE
        if (active?.get() === this) active = null
    }

    private fun stopOther() {
        val other = active?.get()
        if (other != null && other !== this) other.stop()
        active = WeakReference(this)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); attached = true }
    override fun onDetachedFromWindow() { attached = false; stop(); super.onDetachedFromWindow() }

    private companion object { var active: WeakReference<MaxRoundVideoView>? = null }
}
