package org.telegram.max

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.BackupImageView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Аватарки MAX. Свой маленький загрузчик: ImageLoader Telegram завязан на файлы MTProto,
 * а у MAX это обычные HTTPS-ссылки (baseUrl). Кеш в памяти, загрузка в фоне.
 */
object MaxImages {

    /** Восьмая часть памяти процесса: 12 МБ хватало на сотню аватарок, фото их вытесняли. */
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt().coerceAtLeast(16 * 1024 * 1024)) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val files by lazy {
        MaxMediaCacheFiles(org.telegram.messenger.ApplicationLoader.applicationContext.cacheDir) { file ->
            try {
                android.system.OsConstants.S_ISLNK(android.system.Os.lstat(file.absolutePath).st_mode)
            } catch (e: android.system.ErrnoException) { e.errno != android.system.OsConstants.ENOENT }
        }
    }
    private class Ticket(val owner: String)
    private val tickets = HashMap<String, Ticket>()
    private fun capture() = synchronized(cache) {
        MaxAuthRuntime.namespace?.let { tickets.getOrPut(it) { Ticket(it) } }
    }
    private fun valid(t: Ticket) = synchronized(cache) { tickets[t.owner] === t && MaxAuthRuntime.namespace == t.owner }
    private val fetchLocks = Array(32) { Any() }
    private fun fetchBytes(t: Ticket, url: String): ByteArray = synchronized(fetchLocks[(url.hashCode() and Int.MAX_VALUE) % fetchLocks.size]) {
        if (!valid(t)) throw java.io.IOException("Image request expired")
        val existing = try { files.read(t.owner, url) } catch (_: Exception) { null }
        if (existing != null && existing.isNotEmpty()) return@synchronized existing
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 15000
        val bytes = try { conn.inputStream.use { it.readBytes() } } finally { conn.disconnect() }
        if (bytes.isNotEmpty()) try { files.write(t.owner, url, bytes) { valid(t) } } catch (_: Exception) { }
        bytes
    }

    private fun invalidate(owner: String) {
        synchronized(cache) {
            tickets.remove(owner)
            cache.snapshot().keys.filter { it.startsWith("$owner|") }.forEach { cache.remove(it) }
        }
        synchronized(failed) { failed.keys.removeAll { it.startsWith("$owner|") } }
    }

    fun clearDisk(namespace: String? = MaxAuthRuntime.namespace) {
        if (namespace == null) return
        invalidate(namespace)
        try { files.clear(namespace) } catch (_: Exception) { }
    }

    private val storageWorker = Executors.newSingleThreadExecutor()
    fun inspectStorage(owner: String, clear: Boolean, done: (Long?) -> Unit) {
        storageWorker.execute {
            val bytes = try {
                if (owner != MaxAuthRuntime.namespace) null else {
                    if (clear) { invalidate(owner); files.clear(owner) }
                    files.size(owner)
                }
            } catch (_: Exception) { null }
            AndroidUtilities.runOnUIThread { done(bytes) }
        }
    }
    private val failed = HashMap<String, Long>()
    private fun recentlyFailed(url: String): Boolean = synchronized(failed) {
        val until = failed[url] ?: return@synchronized false
        if (System.currentTimeMillis() < until) true else { failed.remove(url); false }
    }
    private fun markFailed(url: String) { synchronized(failed) { failed[url] = System.currentTimeMillis() + 15_000 } }
    private val pool = Executors.newFixedThreadPool(3)

    /**
     * Ставит в [view] аватарку: сразу заглушку с инициалами в цветах Telegram, потом
     * картинку, если есть ссылка. Тег вида защищает от переиспользованной ячейки.
     */
    fun bindAvatar(view: BackupImageView, key: Long, name: String, url: String?, sizeDp: Int) {
        val placeholder = AvatarDrawable()
        val parts = name.trim().split(" ", limit = 2)
        placeholder.setInfo(key, parts.getOrNull(0) ?: "", parts.getOrNull(1) ?: "")
        view.setTag(url)
        val ticket = capture()
        val cacheKey = url?.let { "${ticket?.owner}|$it" }
        val cached = cacheKey?.let { synchronized(cache) { if (ticket != null && valid(ticket)) cache.get(it) else null } }
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageDrawable(placeholder)
        if (url == null || cacheKey == null || ticket == null || recentlyFailed(cacheKey)) return
        val sizePx = AndroidUtilities.dp(sizeDp.toFloat())
        pool.execute {
            val bitmap = download(ticket, url, sizePx)
            if (bitmap == null) {
                if (valid(ticket)) markFailed(cacheKey)
                return@execute
            }
            synchronized(cache) { if (valid(ticket)) cache.put(cacheKey, bitmap) }
            AndroidUtilities.runOnUIThread {
                if (valid(ticket) && view.tag == url) view.setImageBitmap(bitmap)
            }
        }
    }

    /**
     * Картинка вложения (фото, превью видео, стикер) в [view]. Пока грузится — заливка
     * цветом [placeholder]. Тег защищает от переиспользованной ячейки.
     */
    fun bindImage(view: BackupImageView, url: String?, maxPx: Int, placeholder: Int) {
        view.setTag(url)
        val ticket = capture()
        val key = url?.let { "${ticket?.owner}|$it#$maxPx" }
        val cached = key?.let { synchronized(cache) { if (ticket != null && valid(ticket)) cache.get(it) else null } }
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageDrawable(android.graphics.drawable.ColorDrawable(placeholder))
        if (url == null || key == null || ticket == null || recentlyFailed(key)) return
        pool.execute {
            val bitmap = download(ticket, url, maxPx)
            if (bitmap == null) {
                if (valid(ticket)) markFailed(key)
                return@execute
            }
            synchronized(cache) { if (valid(ticket)) cache.put(key, bitmap) }
            AndroidUtilities.runOnUIThread {
                if (valid(ticket) && view.tag == url) view.setImageBitmap(bitmap)
            }
        }
    }

    /** Забыть закешированные картинки адреса (например, после смены своей аватарки). */
    fun forget(url: String?) {
        if (url == null) return
        val ticket = capture() ?: return
        val key = "${ticket.owner}|$url"
        synchronized(cache) {
            cache.snapshot().keys.filter { it == key || it.startsWith("$key#") }.forEach { cache.remove(it) }
        }
        synchronized(failed) { failed.keys.removeAll { it == key || it.startsWith("$key#") } }
        try {
            files.forget(ticket.owner, url)
        } catch (ignored: Throwable) {
        }
    }

    /** Картинка целиком для просмотра на весь экран; колбэк на главном потоке. */
    fun loadFull(url: String, maxPx: Int, onDone: (Bitmap?) -> Unit) {
        val ticket = capture() ?: run { onDone(null); return }
        val key = "${ticket.owner}|$url#$maxPx"
        val cached = synchronized(cache) { if (valid(ticket)) cache.get(key) else null }
        if (cached != null) { onDone(cached); return }
        pool.execute {
            val bitmap = download(ticket, url, maxPx)
            if (bitmap != null) synchronized(cache) { if (valid(ticket)) cache.put(key, bitmap) }
            AndroidUtilities.runOnUIThread { onDone(if (valid(ticket)) bitmap else null) }
        }
    }

    private fun download(ticket: Ticket, url: String, sizePx: Int): Bitmap? = try {
        val bytes = fetchBytes(ticket, url)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= sizePx && bounds.outHeight / (sample * 2) >= sizePx) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Throwable) {
        MaxLog.e("аватарка не загрузилась", e)
        null
    }
}
