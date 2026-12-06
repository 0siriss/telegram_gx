package org.telegram.max

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
import org.telegram.ui.Components.RLottieDrawable
import org.telegram.ui.Components.RLottieImageView
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** Animated MAX sticker backed by Telegram's native Lottie renderer. */
class MaxAnimatedSticker(context: Context) : FrameLayout(context) {
    private val fallback = org.telegram.ui.Components.BackupImageView(context).apply { setAspectFit(true) }
    private val animation = RLottieImageView(context)
    private var boundStatic: String? = null
    private var boundLottie: String? = null
    private var generation = 0L
    private var bindAccountEpoch = MaxClient.accountEpoch
    private var drawable: RLottieDrawable? = null
    private var attached = false
    private var playbackVisible = true

    fun setPlaybackVisible(visible: Boolean) {
        if (playbackVisible == visible) return
        playbackVisible = visible
        if (drawable == null) return
        if (visible) animation.playAnimation() else animation.stopAnimation()
    }

    init {
        addView(fallback, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(animation, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        animation.visibility = View.GONE
    }

    fun bind(staticUrl: String?, lottieUrl: String?) {
        generation++
        bindAccountEpoch = MaxClient.accountEpoch
        boundStatic = staticUrl
        boundLottie = lottieUrl
        releaseAnimation()
        animation.visibility = View.GONE
        if (staticUrl != null) MaxImages.bindImage(fallback, staticUrl, 512, android.graphics.Color.TRANSPARENT)
        else fallback.setImageDrawable(null)
        val token = generation
        val url = lottieUrl ?: return
        if (!attached) return
        downloads.execute {
            val parsed = loadValidated(context, url) ?: return@execute
            post {
                if (!attached || generation != token || boundLottie != url || MaxClient.accountEpoch != bindAccountEpoch) return@post
                try {
                    val renderSize = minOf(256, maxOf(1, (96f * resources.displayMetrics.density).toInt()))
                    val d = RLottieDrawable(parsed.file, parsed.json, renderSize, renderSize, null, true, null, 0, false)
                    // Constructor metadata stays zero if native parsing fails (and RLottie
                    // deletes the backing file); dimensions alone are not a success signal.
                    val duration = d.duration
                    if (d.framesCount <= 0 || duration !in 1L..120_000L || !parsed.file.isFile) {
                        d.recycle(false)
                        return@post
                    }
                    drawable = d
                    animation.setAnimation(d)
                    animation.visibility = View.VISIBLE
                    if (playbackVisible) animation.playAnimation()
                } catch (_: Throwable) {
                    releaseAnimation()
                    animation.visibility = View.GONE
                }
            }
        }
    }

    fun recycle() {
        generation++
        bindAccountEpoch = MaxClient.accountEpoch
        boundStatic = null
        boundLottie = null
        releaseAnimation()
        animation.visibility = View.GONE
        fallback.setImageDrawable(null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        val static = boundStatic
        val lottie = boundLottie
        if (static != null || lottie != null) bind(static, lottie)
    }

    override fun onDetachedFromWindow() {
        attached = false
        generation++
        releaseAnimation()
        animation.visibility = View.GONE
        super.onDetachedFromWindow()
    }

    private fun releaseAnimation() {
        try { animation.clearAnimationDrawable() } catch (_: Throwable) { }
        drawable?.let { try { it.recycle(false) } catch (_: Throwable) { } }
        drawable = null
    }

        private data class Payload(val file: File, val json: String?)

    companion object {
        private const val MAX_BYTES = 2 * 1024 * 1024
        private const val MAX_CACHE_BYTES = 50L * 1024 * 1024
        private val downloads = ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            ArrayBlockingQueue(32), { r -> Thread(r, "max-sticker").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy())
        private fun loadValidated(context: Context, rawUrl: String): Payload? {
            val account = MaxClient.accountEpoch
            return try {
                val url = URL(rawUrl)
                require(url.protocol.equals("https", true))
                val dir = File(context.cacheDir, "max_animated_stickers").apply { mkdirs() }
                val key = MessageDigest.getInstance("SHA-256").digest(rawUrl.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                val target = File(dir, "$key.json")
                var bytes = if (target.isFile && target.length() <= MAX_BYTES) boundedRead(target.inputStream()) else fetch(url)
                val json: String?
                if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                    bytes = GZIPInputStream(ByteArrayInputStream(bytes)).use { boundedRead(it) }
                    json = String(bytes, Charsets.UTF_8)
                } else {
                    json = null
                }
                val text = if (json != null) json else String(bytes, Charsets.UTF_8)
                validate(text)
                if (MaxClient.accountEpoch != account) return null
                if (!target.exists()) {
                    val tmp = File(dir, "$key.${UUID.randomUUID()}.tmp")
                    try {
                        FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                        if (!target.exists() && !tmp.renameTo(target)) tmp.delete()
                    } finally { if (tmp.exists()) tmp.delete() }
                    trim(dir)
                }
                Payload(target, json)
            } catch (_: Throwable) { null }
        }

        private fun fetch(initial: URL): ByteArray {
            var url = initial
            repeat(4) {
                require(url.protocol.equals("https", true))
                val c = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8000; readTimeout = 10000
                    setRequestProperty("Accept-Encoding", "identity")
                }
                try {
                    val code = c.responseCode
                    if (code in 300..399) {
                        val location = c.getHeaderField("Location") ?: error("redirect")
                        url = URL(url, location)
                        require(url.protocol.equals("https", true))
                        return@repeat
                    }
                    require(code in 200..299)
                    require(c.contentLength <= MAX_BYTES || c.contentLength < 0)
                    return boundedRead(c.inputStream)
                } finally { c.disconnect() }
            }
            error("too many redirects")
        }

        private fun boundedRead(input: java.io.InputStream): ByteArray {
            input.use {
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = it.read(buffer)
                    if (n < 0) break
                    require(out.size() + n <= MAX_BYTES)
                    out.write(buffer, 0, n)
                }
                return out.toByteArray()
            }
        }

        private fun validate(text: String) {
            require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
            val root = JSONObject(text)
            require(root.has("layers"))
            val width = root.optInt("w", 0); val height = root.optInt("h", 0)
            require(width in 1..4096 && height in 1..4096)
            val layers = root.optJSONArray("layers") ?: error("layers")
            require(layers.length() <= 500)
            val fr = root.optDouble("fr", Double.NaN)
            val ip = root.optDouble("ip", Double.NaN)
            val op = root.optDouble("op", Double.NaN)
            require(fr.isFinite() && fr in 1.0..120.0)
            require(ip.isFinite() && op.isFinite() && op > ip && op - ip <= 14_400.0)
            require((op - ip) / fr * 1000.0 <= 120_000.0)
            val assets = root.optJSONArray("assets")
            if (assets != null) for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: error("asset")
                require(asset.optString("u").isEmpty() && asset.optString("p").isEmpty())
            }
        }

        private fun trim(dir: File) {
            val files = dir.listFiles()?.filter { it.isFile && it.extension == "json" }?.sortedBy { it.lastModified() } ?: return
            var total = files.sumOf { it.length() }
            for (file in files) {
                if (total <= MAX_CACHE_BYTES) break
                total -= file.length(); file.delete()
            }
        }
    }
}
