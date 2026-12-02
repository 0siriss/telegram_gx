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

    /**
     * Кеш файлов на диске: после перезапуска аватарки и превью берутся отсюда, а не
     * качаются заново (на вкладке MAX было видно, как они прогружаются). Система сама
     * чистит cacheDir при нехватке места; свыше [DISK_LIMIT] удаляем самые старые.
     */
    private val diskDir: java.io.File? by lazy {
        try {
            java.io.File(org.telegram.messenger.ApplicationLoader.applicationContext.cacheDir, "max_images").apply { mkdirs() }
        } catch (e: Throwable) {
            null
        }
    }
    private const val DISK_LIMIT = 150L * 1024 * 1024

    private fun diskFile(url: String): java.io.File? {
        val dir = diskDir ?: return null
        val digest = java.security.MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        return java.io.File(dir, digest.joinToString("") { "%02x".format(it) })
    }

    private val fetchLocks = Array(32) { Any() }
    private fun fetchBytes(url: String): ByteArray = synchronized(fetchLocks[(url.hashCode() and Int.MAX_VALUE) % fetchLocks.size]) {
        val file = diskFile(url)
        if (file != null && file.length() > 0) {
            try {
                val bytes = file.readBytes()
                file.setLastModified(System.currentTimeMillis())
                return@synchronized bytes
            } catch (ignored: Throwable) {
            }
        }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 15000
        val bytes = try {
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
        if (file != null && bytes.isNotEmpty()) {
            try {
                val tmp = java.io.File(file.path + ".tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(file)
                trimDisk()
            } catch (ignored: Throwable) {
            }
        }
        bytes
    }

    @Volatile
    private var lastTrim = 0L

    private fun trimDisk() {
        val now = System.currentTimeMillis()
        if (now - lastTrim < 60_000) return
        lastTrim = now
        val files = diskDir?.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_LIMIT) return
        for (f in files.sortedBy { it.lastModified() }) {
            total -= f.length()
            f.delete()
            if (total <= DISK_LIMIT * 3 / 4) break
        }
    }

    /** Выход из аккаунта: картинки с диска тоже стираем. */
    fun clearDisk() {
        synchronized(cache) { cache.evictAll() }
        diskDir?.listFiles()?.forEach { it.delete() }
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
        val cached = url?.let { synchronized(cache) { cache.get(it) } }
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageDrawable(placeholder)
        if (url == null || recentlyFailed(url)) return
        val sizePx = AndroidUtilities.dp(sizeDp.toFloat())
        pool.execute {
            val bitmap = download(url, sizePx)
            if (bitmap == null) {
                markFailed(url)
                return@execute
            }
            synchronized(cache) { cache.put(url, bitmap) }
            AndroidUtilities.runOnUIThread {
                if (view.tag == url) view.setImageBitmap(bitmap)
            }
        }
    }

    /**
     * Картинка вложения (фото, превью видео, стикер) в [view]. Пока грузится — заливка
     * цветом [placeholder]. Тег защищает от переиспользованной ячейки.
     */
    fun bindImage(view: BackupImageView, url: String?, maxPx: Int, placeholder: Int) {
        view.setTag(url)
        val key = url?.let { "$it#$maxPx" }
        val cached = key?.let { synchronized(cache) { cache.get(it) } }
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageDrawable(android.graphics.drawable.ColorDrawable(placeholder))
        if (url == null || key == null || recentlyFailed(url)) return
        pool.execute {
            val bitmap = download(url, maxPx)
            if (bitmap == null) {
                markFailed(url)
                return@execute
            }
            synchronized(cache) { cache.put(key, bitmap) }
            AndroidUtilities.runOnUIThread {
                if (view.tag == url) view.setImageBitmap(bitmap)
            }
        }
    }

    /** Забыть закешированные картинки адреса (например, после смены своей аватарки). */
    fun forget(url: String?) {
        if (url == null) return
        synchronized(cache) {
            cache.snapshot().keys.filter { it.startsWith(url) }.forEach { cache.remove(it) }
        }
        synchronized(failed) { failed.remove(url) }
        try {
            diskFile(url)?.delete()
        } catch (ignored: Throwable) {
        }
    }

    /** Картинка целиком для просмотра на весь экран; колбэк на главном потоке. */
    fun loadFull(url: String, maxPx: Int, onDone: (Bitmap?) -> Unit) {
        val key = "$url#$maxPx"
        val cached = synchronized(cache) { cache.get(key) }
        if (cached != null) { onDone(cached); return }
        pool.execute {
            val bitmap = download(url, maxPx)
            if (bitmap != null) synchronized(cache) { cache.put(key, bitmap) }
            AndroidUtilities.runOnUIThread { onDone(bitmap) }
        }
    }

    private fun download(url: String, sizePx: Int): Bitmap? = try {
        val bytes = fetchBytes(url)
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
