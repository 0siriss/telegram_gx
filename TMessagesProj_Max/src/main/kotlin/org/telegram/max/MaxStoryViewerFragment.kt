package org.telegram.max

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.view.Surface
import android.view.TextureView
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.LayoutHelper

/**
 * Просмотр историй, как в Telegram и Komet: полоски прогресса сверху, автор и время,
 * нажатие справа — дальше, слева — назад, фото идёт 6 секунд, видео — до конца.
 * Закончились истории владельца — переходим к следующему кольцу ленты.
 */
class MaxStoryViewerFragment(private var preview: MaxStoryPreview) : BaseFragment() {

    private lateinit var image: ImageView
    private lateinit var video: TextureView
    private var player: MediaPlayer? = null

    /**
     * Плеер подготовлен. До этого нельзя звать duration/currentPosition/start/pause:
     * MediaPlayer отвечает ошибкой -38 через onError, и поверх идущего видео появлялась
     * надпись «Видео не воспроизводится».
     */
    private var playerReady = false
    private var surface: Surface? = null
    private var pendingVideo: String? = null
    private var loadToken = 0
    private lateinit var bars: LinearLayout
    private lateinit var avatar: BackupImageView
    private lateinit var title: TextView
    private lateinit var time: TextView
    private lateinit var status: TextView

    private var stories: List<MaxStory> = emptyList()
    private var index = 0
    private var startedAt = 0L
    private var pausedAt = 0L
    private var paused = true
    private var resumed = false
    private var destroyed = false
    private val epoch = MaxClient.accountEpoch
    private val openedOwners = HashSet<MaxStoryOwner>()
    private var refreshedMedia = false
    private var ownerLoad = 0

    private fun active() = !destroyed && epoch == MaxClient.accountEpoch

    override fun createView(context: Context): View {
        actionBar.setAddToContainer(false)
        val root = object : FrameLayout(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> pause(true)
                    MotionEvent.ACTION_UP -> {
                        pause(false)
                        if (event.eventTime - event.downTime < 300) {
                            if (event.x < width / 3f) step(-1) else step(1)
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> pause(false)
                }
                return true
            }
        }
        root.setBackgroundColor(Color.BLACK)

        // Обычный ImageView во весь экран и видео на TextureView: SurfaceView видеоплеера
        // прорезал окно, и поверх видео оставался чёрный квадрат или полосы.
        image = ImageView(context)
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        root.addView(image, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat(), Gravity.CENTER, 0f, 0f, 0f, 0f))
        video = TextureView(context)
        video.visibility = View.GONE
        video.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                surface = Surface(texture)
                pendingVideo?.let { playVideo(it) }
            }
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                val replay = stories.getOrNull(index)?.takeIf { it.isVideo && video.visibility == View.VISIBLE }?.url
                releasePlayer()
                if (active()) pendingVideo = replay
                surface?.release()
                surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
        }
        root.addView(video, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat(), Gravity.CENTER, 0f, 0f, 0f, 0f))

        val shade = View(context)
        shade.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x88000000.toInt(), 0))
        root.addView(shade, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 140f, Gravity.TOP, 0f, 0f, 0f, 0f))

        val top = LinearLayout(context)
        top.orientation = LinearLayout.VERTICAL
        top.setPadding(AndroidUtilities.dp(8f), AndroidUtilities.statusBarHeight + AndroidUtilities.dp(8f), AndroidUtilities.dp(8f), 0)
        bars = LinearLayout(context)
        bars.orientation = LinearLayout.HORIZONTAL
        top.addView(bars, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 2))
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        avatar = BackupImageView(context)
        avatar.setRoundRadius(AndroidUtilities.dp(16f))
        row.addView(avatar, LayoutHelper.createLinear(32, 32))
        val texts = LinearLayout(context)
        texts.orientation = LinearLayout.VERTICAL
        title = TextView(context)
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
        title.typeface = AndroidUtilities.bold()
        title.setTextColor(Color.WHITE)
        title.isSingleLine = true
        texts.addView(title)
        time = TextView(context)
        time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
        time.setTextColor(0xccffffff.toInt())
        texts.addView(time)
        row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 10, 0, 0, 0))
        val close = ImageView(context)
        close.setImageResource(org.telegram.messenger.R.drawable.ic_close_white)
        close.scaleType = ImageView.ScaleType.CENTER
        close.contentDescription = "Закрыть истории"
        close.setOnClickListener { finishFragment() }
        row.addView(close, LayoutHelper.createLinear(40, 40))
        top.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 10f, 0f, 0f))
        root.addView(top, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.TOP, 0f, 0f, 0f, 0f))

        status = TextView(context)
        status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
        status.setTextColor(0xccffffff.toInt())
        status.gravity = Gravity.CENTER
        root.addView(status, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER, 0f, 0f, 0f, 0f))


        fragmentView = root
        loadOwner()
        return root
    }

    override fun isLightStatusBar(): Boolean = false

    private fun loadOwner() {
        title.text = preview.title
        MaxImages.bindAvatar(avatar, preview.owner.id, preview.title, preview.avatarUrl, 32)
        if (!active()) return
        val owner = preview.owner
        val request = ++ownerLoad
        val cached = MaxStoriesStore.stories[owner]
        if (!cached.isNullOrEmpty()) {
            start(cached)
            return
        }
        status.text = "Загружаем…"
        status.visibility = View.VISIBLE
        MaxClient.storiesOf(owner, epoch) { list, error ->
            AndroidUtilities.runOnUIThread {
                if (!active() || request != ownerLoad) return@runOnUIThread
                if (list.isNullOrEmpty()) {
                    status.text = if (error != null) "Не удалось загрузить: " + MaxLog.describe(error) else "Историй нет"
                    return@runOnUIThread
                }
                start(list)
            }
        }
    }

    private fun start(list: List<MaxStory>) {
        stories = list
        index = if (openedOwners.add(preview.owner)) MaxClient.storyResumeIndex(preview.owner, list).coerceIn(list.indices)
        else preview.read.coerceIn(list.indices)
        rebuildBars()
        show()
    }

    private fun rebuildBars() {
        val list = stories
        bars.removeAllViews()
        for (i in list.indices) {
            val bar = View(context ?: return)
            bars.addView(bar, LayoutHelper.createLinear(0, 2, 1f, if (i == 0) 0 else 3, 0, 0, 0))
        }
    }

    private fun show(retrying: Boolean = false) {
        if (!active()) { finishFragment(); return }
        if (!retrying) refreshedMedia = false
        val story = stories.getOrNull(index) ?: return
        status.visibility = View.GONE
        time.text = MaxText.lastSeenTime(story.time)
        for (i in 0 until bars.childCount) {
            bars.getChildAt(i).setBackgroundColor(if (i < index) Color.WHITE else 0x55ffffff)
        }
        startedAt = android.os.SystemClock.elapsedRealtime()
        if (paused) pausedAt = startedAt
        releasePlayer()
        image.setImageDrawable(null)
        val token = ++loadToken
        val still = if (story.isVideo) story.thumbnail else story.url
        AndroidUtilities.cancelRunOnUIThread(ticker)
        if (still != null) {
            MaxImages.loadFull(still, AndroidUtilities.displaySize.y) { bitmap ->
                if (!active() || token != loadToken) return@loadFull
                if (bitmap != null) {
                    image.setImageBitmap(bitmap)
                    if (!story.isVideo) {
                        startedAt = android.os.SystemClock.elapsedRealtime()
                        if (paused) pausedAt = startedAt
                        AndroidUtilities.runOnUIThread(ticker, 50)
                    }
                } else if (!story.isVideo) refreshMedia(story, token)
            }
        }
        image.visibility = View.VISIBLE
        if (story.isVideo && story.url != null) {
            video.visibility = View.VISIBLE
            if (surface != null) playVideo(story.url) else pendingVideo = story.url
        } else {
            video.visibility = View.GONE
        }
        if (!retrying) {
            MaxClient.saveStoryProgress(preview.owner, story.id, epoch)
            MaxClient.markStory(story, epoch)
        }
        if ((!story.isVideo && still == null) || (story.isVideo && story.url == null)) refreshMedia(story, token)
        else if (story.isVideo && token == loadToken && status.visibility != View.VISIBLE) AndroidUtilities.runOnUIThread(ticker, 50)
    }

    /** Refresh expired URLs once, keeping the same story ID and owner. */
    private fun refreshMedia(story: MaxStory, token: Int) {
        if (!active() || token != loadToken) return
        AndroidUtilities.cancelRunOnUIThread(ticker)
        if (refreshedMedia) {
            status.text = "История недоступна"
            status.visibility = View.VISIBLE
            return
        }
        refreshedMedia = true
        status.text = "Обновляем историю…"
        status.visibility = View.VISIBLE
        val owner = preview.owner
        MaxClient.storiesOf(owner, epoch) { updated, _ ->
            AndroidUtilities.runOnUIThread {
                if (!active() || token != loadToken || preview.owner != owner) return@runOnUIThread
                val newIndex = updated?.indexOfFirst { it.id == story.id } ?: -1
                if (updated != null && newIndex >= 0) {
                    stories = updated
                    index = newIndex
                    rebuildBars()
                    show(retrying = true)
                } else {
                    status.text = "История недоступна"
                    status.visibility = View.VISIBLE
                }
            }
        }
    }

    /** Полоска текущей истории заполняется; фото листается само через 6 секунд. */
    private val ticker = object : Runnable {
        override fun run() {
            if (!active()) { if (!destroyed) finishFragment(); return }
            val story = stories.getOrNull(index) ?: return
            if (!paused) {
                val mp = player
                val playing = story.isVideo && mp != null && playerReady
                val duration = if (story.isVideo) (if (playing && safeDuration(mp!!) > 0) safeDuration(mp).toLong() else story.durationMs.coerceAtLeast(1L)) else PHOTO_MS
                val elapsed = if (story.isVideo) (if (playing) safePosition(mp!!).toLong() else 0L) else android.os.SystemClock.elapsedRealtime() - startedAt
                val progress = (elapsed.toFloat() / duration).coerceIn(0f, 1f)
                bars.getChildAt(index)?.let { bar ->
                    bar.background = progressDrawable(progress)
                }
                if (!story.isVideo && elapsed >= PHOTO_MS) {
                    step(1)
                    return
                }
            }
            AndroidUtilities.runOnUIThread(this, 50)
        }
    }

    private fun safeDuration(mp: MediaPlayer): Int = try { mp.duration } catch (e: Throwable) { 0 }
    private fun safePosition(mp: MediaPlayer): Int = try { mp.currentPosition } catch (e: Throwable) { 0 }

    private fun progressDrawable(progress: Float): android.graphics.drawable.Drawable {
        val done = GradientDrawable()
        done.setColor(Color.WHITE)
        val rest = GradientDrawable()
        rest.setColor(0x55ffffff)
        val layers = android.graphics.drawable.LayerDrawable(arrayOf(rest, android.graphics.drawable.ClipDrawable(done, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)))
        layers.getDrawable(1).level = (progress * 10_000).toInt()
        return layers
    }

    private fun playVideo(url: String) {
        pendingVideo = null
        val target = surface ?: return
        releasePlayer()
        val mp = MediaPlayer()
        val token = loadToken
        player = mp
        try {
            mp.setSurface(target)
            mp.setDataSource(url)
            mp.setOnPreparedListener {
                if (player !== it || !active()) return@setOnPreparedListener
                playerReady = true
                status.visibility = View.GONE
                fitVideo(it.videoWidth, it.videoHeight)
                if (!paused) it.start()
            }
            mp.setOnInfoListener { current, what, _ ->
                if (player === current && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) image.visibility = View.INVISIBLE
                false
            }
            mp.setOnCompletionListener { if (player === it && active()) step(1) }
            mp.setOnErrorListener { failed, what, extra ->
                MaxLog.e("видео истории: ошибка $what/$extra", null)
                if (player === failed && active()) videoUnavailable(token)
                true
            }
            mp.prepareAsync()
        } catch (e: Throwable) {
            MaxLog.e("видео истории не запустилось", e)
            videoUnavailable(token)
        }
    }

    private fun videoUnavailable(token: Int) {
        releasePlayer()
        video.visibility = View.GONE
        image.visibility = View.VISIBLE
        stories.getOrNull(index)?.let { refreshMedia(it, token) }
    }

    /** Видео по ширине экрана с сохранением пропорций (как FIT_CENTER у картинки). */
    private fun fitVideo(w: Int, h: Int) {
        val parent = video.parent as? View ?: return
        if (w <= 0 || h <= 0 || parent.width <= 0) return
        val scale = minOf(parent.width.toFloat() / w, parent.height.toFloat() / h)
        val lp = video.layoutParams
        lp.width = (w * scale).toInt()
        lp.height = (h * scale).toInt()
        video.layoutParams = lp
    }

    private fun releasePlayer() {
        pendingVideo = null
        val mp = player ?: return
        player = null
        val wasReady = playerReady
        playerReady = false
        try {
            if (wasReady) mp.stop()
        } catch (ignored: Throwable) {
        }
        mp.release()
    }

    private fun pause(value: Boolean) {
        val newPaused = value || !resumed
        if (newPaused == paused) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (newPaused) pausedAt = now else startedAt += now - pausedAt
        paused = newPaused
        val mp = player ?: return
        if (!playerReady) return
        try {
            if (paused) mp.pause() else mp.start()
        } catch (ignored: Throwable) {
        }
    }

    private fun step(delta: Int) {
        if (stories.isEmpty() || !active()) return
        val next = index + delta
        when {
            next < 0 -> show()
            next < stories.size -> {
                index = next
                show()
            }
            else -> nextOwner()
        }
    }

    /** Следующее кольцо с непросмотренным, иначе закрываемся. */
    private fun nextOwner() {
        val all = MaxStoriesStore.previews
        MaxClient.saveStoryProgress(preview.owner, null, epoch)
        val pos = all.indexOfFirst { it.owner == preview.owner }
        val next = all.drop(pos + 1).firstOrNull { it.hasUnread }
        if (next == null) {
            finishFragment()
            return
        }
        preview = next
        stories = emptyList()
        ++loadToken
        releasePlayer()
        video.visibility = View.GONE
        image.setImageDrawable(null)
        bars.removeAllViews()
        time.text = ""
        loadOwner()
    }

    override fun onResume() {
        super.onResume()
        if (!active()) { finishFragment(); return }
        resumed = true
        pause(false)
    }

    override fun onPause() {
        resumed = false
        super.onPause()
        pause(true)
    }

    override fun onFragmentDestroy() {
        destroyed = true
        ++loadToken
        AndroidUtilities.cancelRunOnUIThread(ticker)
        releasePlayer()
        super.onFragmentDestroy()
    }

    companion object {
        private const val PHOTO_MS = 6_000L
    }
}
