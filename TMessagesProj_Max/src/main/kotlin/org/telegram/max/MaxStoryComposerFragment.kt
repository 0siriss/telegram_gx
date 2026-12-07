package org.telegram.max

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import java.io.File

/** Owns a private snapshot; only explicit publication hands it to the client worker. */
internal class MaxStoryComposerFragment(private val uri: Uri, private val epoch: Long) : BaseFragment() {
    private data class Media(val file: File, val duration: Long = 0, val bitmap: Bitmap? = null)
    private var media: Media? = null
    private var attempt: MaxStoryPublishAttempt? = null
    @Volatile private var destroyed = false
    private var resumed = false
    private var previewReady = false
    private var lastPosition = 0
    private lateinit var image: ImageView
    private lateinit var video: VideoView
    private lateinit var preview: FrameLayout
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var publish: TextView
    private lateinit var close: TextView
    private lateinit var audience: RadioGroup
    private var audienceValue = 1
    private var errorText: String? = null
    private var retryText: String? = null

    override fun createView(context: Context): View {
        actionBar.setAddToContainer(false)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff141519.toInt())
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(insets.systemWindowInsetLeft, maxOf(insets.systemWindowInsetTop, AndroidUtilities.statusBarHeight),
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
        }
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(16), 0)
        }
        close = label(context, "×", 26f).apply {
            gravity = Gravity.CENTER
            contentDescription = "Закрыть"
            background = pill(0xff292b32.toInt())
            setOnClickListener { closeComposer() }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(48), dp(48)))
        val title = label(context, "Новая история", 19f).apply { typeface = AndroidUtilities.bold() }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        root.addView(header, LinearLayout.LayoutParams(-1, dp(60)))

        preview = FrameLayout(context).apply {
            background = rounded(Color.BLACK, 20)
            clipToOutline = true
        }
        image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        video = VideoView(context).apply { visibility = View.GONE }
        preview.addView(image, FrameLayout.LayoutParams(-1, -1))
        preview.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        video.setOnPreparedListener { player ->
            if (destroyed || epoch != MaxClient.accountEpoch) {
                video.stopPlayback()
            } else {
                player.isLooping = true
                previewReady = true
                if (lastPosition > 0) video.seekTo(lastPosition)
                if (resumed && attempt == null) video.start()
                refresh()
            }
        }
        video.setOnErrorListener { _, _, _ ->
            previewReady = false
            errorText = "Не удалось воспроизвести это видео"
            refresh()
            true
        }
        video.setOnClickListener {
            if (previewReady && attempt == null) {
                if (video.isPlaying) video.pause() else video.start()
            }
        }
        root.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(dp(12), dp(4), dp(12), dp(8)) })

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xff202127.toInt(), 23)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        panel.addView(label(context, "Кто увидит историю", 15f).apply { typeface = AndroidUtilities.bold() })
        audience = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        val accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText)
        for ((value, text) in listOf(1 to "Все", 2 to "Контакты")) {
            val button = RadioButton(context).apply {
                id = View.generateViewId()
                this.text = text
                setTextColor(Color.WHITE)
                buttonTintList = ColorStateList.valueOf(accent)
                minHeight = dp(48)
                setOnClickListener { audienceValue = value }
            }
            audience.addView(button, RadioGroup.LayoutParams(0, -2, 1f))
            if (value == 1) audience.check(button.id)
        }
        panel.addView(audience)
        val feedback = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        progress = ProgressBar(context).apply { indeterminateTintList = ColorStateList.valueOf(accent) }
        feedback.addView(progress, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
        status = label(context, "", 13f).apply {
            setTextColor(0xffd0d1db.toInt())
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        feedback.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(feedback, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        publish = label(context, "Опубликовать", 16f).apply {
            gravity = Gravity.CENTER
            typeface = AndroidUtilities.bold()
            background = pill(0xff3478c8.toInt())
            setOnClickListener { publishStory() }
        }
        panel.addView(publish, LinearLayout.LayoutParams(-1, dp(48)))
        root.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), 0, dp(12), dp(8)) })
        fragmentView = root
        loadMedia(context.applicationContext)
        refresh()
        return root
    }

    private fun loadMedia(context: Context) {
        Thread {
            val result = try { Result.success(stage(context)) } catch (e: Exception) {
                Result.failure(e)
            } catch (_: OutOfMemoryError) {
                Result.failure(IllegalArgumentException("Это фото слишком большое"))
            }
            AndroidUtilities.runOnUIThread {
                val staged = result.getOrNull()
                if (destroyed || epoch != MaxClient.accountEpoch) {
                    staged?.file?.delete()
                    staged?.bitmap?.recycle()
                    if (!destroyed) finishFragment()
                    return@runOnUIThread
                }
                media = staged
                if (staged?.bitmap != null) {
                    image.setImageBitmap(staged.bitmap)
                    previewReady = true
                } else if (staged != null) {
                    video.visibility = View.VISIBLE
                    if (resumed) video.setVideoPath(staged.file.absolutePath)
                } else {
                    errorText = (result.exceptionOrNull() as? InvalidMedia)?.message ?: "Не удалось открыть выбранный файл"
                }
                refresh()
            }
        }.start()
    }

    private class InvalidMedia(message: String) : IllegalArgumentException(message)

    private fun stage(context: Context): Media {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)
        val isVideo = mime?.startsWith("video/") == true
        val isUnknown = mime.isNullOrBlank() || mime == "application/octet-stream"
        if (!isVideo && !isUnknown && mime?.startsWith("image/") != true) throw InvalidMedia("Выберите фото или видео")
        val limit = if (isVideo || isUnknown) 200L * MIB else 32L * MIB
        val input = File.createTempFile("max_story_", if (isVideo) ".mp4" else ".tmp", context.cacheDir)
        var keepInput = false
        try {
            resolver.openInputStream(uri)?.use { source ->
                input.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        check(!destroyed)
                        val count = source.read(buffer)
                        if (count < 0) break
                        size += count
                        if (size > limit) throw InvalidMedia(if (isVideo || isUnknown) "Размер видео — не более 200 МБ" else "Размер фото — не более 32 МБ")
                        out.write(buffer, 0, count)
                    }
                }
            } ?: throw InvalidMedia("Не удалось открыть выбранный файл")
            check(!destroyed)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (!isVideo) BitmapFactory.decodeFile(input.absolutePath, bounds)
            if (isVideo || (isUnknown && bounds.outWidth <= 0)) {
                val retriever = MediaMetadataRetriever()
                val duration = try {
                    retriever.setDataSource(input.absolutePath)
                    if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") null
                    else retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                } finally { retriever.release() }
                if (duration == null || duration <= 0) throw InvalidMedia("Не удалось открыть видео")
                keepInput = true
                return Media(input, duration)
            }
            if (input.length() > 32L * MIB) throw InvalidMedia("Размер фото — не более 32 МБ")
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw InvalidMedia("Не удалось открыть фото")
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2560) sample *= 2
            val raw = BitmapFactory.decodeFile(input.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw InvalidMedia("Не удалось открыть фото")
            val bitmap = orientPhoto(input, raw)
            var jpeg: File? = null
            try {
                val output = File.createTempFile("max_story_", ".jpg", context.cacheDir)
                jpeg = output
                output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 87, it)) }
                return Media(output, bitmap = bitmap)
            } catch (error: Throwable) {
                jpeg?.delete()
                bitmap.recycle()
                throw error
            }
        } finally { if (!keepInput) input.delete() }
    }

    private fun orientPhoto(file: File, raw: Bitmap): Bitmap {
        val orientation = try {
            android.media.ExifInterface(file.absolutePath).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
        } catch (_: Exception) { 1 }
        val matrix = android.graphics.Matrix()
        when (orientation) {
            2 -> matrix.setScale(-1f, 1f)
            3 -> matrix.setRotate(180f)
            4 -> matrix.setScale(1f, -1f)
            5 -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            6 -> matrix.setRotate(90f)
            7 -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
            8 -> matrix.setRotate(-90f)
            else -> return raw
        }
        val transformed = try { Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true) }
        catch (error: Throwable) { raw.recycle(); throw error }
        if (transformed !== raw) raw.recycle()
        return transformed
    }

    private fun publishStory() {
        val selected = media ?: return
        if (!previewReady || attempt != null || destroyed || errorText != null) return
        if (epoch != MaxClient.accountEpoch) { finishFragment(); return }
        retryText = null
        val job = MaxStoryPublishAttempt()
        attempt = job
        if (selected.duration > 0) video.pause()
        refresh()
        AndroidUtilities.runOnUIThread(commitTicker, 150)
        MaxClient.publishStory(selected.file, selected.duration > 0, selected.duration, audienceValue, epoch, job) { error ->
            AndroidUtilities.runOnUIThread {
                if (destroyed || epoch != MaxClient.accountEpoch) {
                    selected.file.delete()
                    attempt = null
                    if (!destroyed) finishFragment()
                    return@runOnUIThread
                }
                attempt = null
                AndroidUtilities.cancelRunOnUIThread(commitTicker)
                if (error == null) {
                    parentActivity?.let { Toast.makeText(it, "История опубликована", Toast.LENGTH_SHORT).show() }
                    finishFragment()
                } else {
                    if (job.isCommitted) errorText = "Проверьте свои истории: не удалось подтвердить публикацию"
                    else retryText = "Не удалось загрузить историю. Попробуйте ещё раз."
                    if (resumed && previewReady && selected.duration > 0) video.start()
                    refresh()
                }
            }
        }
    }

    private val commitTicker = object : Runnable {
        override fun run() {
            if (destroyed || attempt == null) return
            if (epoch != MaxClient.accountEpoch) { attempt?.tryCancel(); finishFragment(); return }
            refresh()
            AndroidUtilities.runOnUIThread(this, 150)
        }
    }

    private fun refresh() {
        val job = attempt
        val loading = !previewReady && errorText == null
        progress.visibility = if (loading || job != null) View.VISIBLE else View.GONE
        status.text = when {
            job?.isCommitted == true -> "Публикуем историю…"
            job != null -> "Загружаем историю…"
            errorText != null -> errorText
            loading -> "Готовим предпросмотр…"
            else -> retryText ?: "История будет видна 24 часа"
        }
        close.isEnabled = job?.isCommitted != true
        close.contentDescription = if (job == null) "Закрыть" else "Отменить загрузку"
        close.alpha = if (close.isEnabled) 1f else 0.45f
        publish.isEnabled = previewReady && job == null && errorText == null
        publish.alpha = if (publish.isEnabled) 1f else 0.45f
        for (i in 0 until audience.childCount) audience.getChildAt(i).isEnabled = job == null
    }

    private fun closeComposer() {
        if (attempt?.tryCancel() != false) finishFragment()
    }

    override fun onBackPressed(invoked: Boolean): Boolean {
        if (attempt == null) return super.onBackPressed(invoked)
        if (invoked) closeComposer()
        return false
    }

    override fun onResume() {
        super.onResume()
        if (epoch != MaxClient.accountEpoch) { finishFragment(); return }
        resumed = true
        media?.takeIf { it.duration > 0 && ::video.isInitialized }?.let { video.setVideoPath(it.file.absolutePath) }
    }

    override fun onPause() {
        resumed = false
        if (::video.isInitialized && media?.duration?.let { it > 0 } == true) {
            if (previewReady) lastPosition = video.currentPosition
            previewReady = false
            video.stopPlayback()
            refresh()
        }
        super.onPause()
    }

    override fun onFragmentDestroy() {
        destroyed = true
        AndroidUtilities.cancelRunOnUIThread(commitTicker)
        if (::video.isInitialized) video.stopPlayback()
        if (::image.isInitialized) image.setImageDrawable(null)
        media?.bitmap?.recycle()
        val job = attempt
        job?.tryCancel()
        if (job == null) media?.file?.delete() // Otherwise the worker callback owns deletion.
        media = null
        super.onFragmentDestroy()
    }

    override fun isLightStatusBar() = false
    private fun dp(value: Int) = AndroidUtilities.dp(value.toFloat())
    private fun label(context: Context, value: String, size: Float) = TextView(context).apply {
        text = value
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, size)
        setTextColor(Color.WHITE)
    }
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun pill(color: Int) = RippleDrawable(ColorStateList.valueOf(0x33ffffff), rounded(color, 24), null)

    private companion object { const val MIB = 1024L * 1024L }
}
