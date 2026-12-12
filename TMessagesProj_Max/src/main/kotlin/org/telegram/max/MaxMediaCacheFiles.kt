package org.telegram.max

import java.io.File
import java.io.IOException
import java.util.UUID
import java.security.MessageDigest

/** Only flat, hash-named regular files under our own per-login directory are managed. */
internal class MaxMediaCacheFiles(private val cacheDir: File, private val isLink: (File) -> Boolean) {
    private val digestName = Regex("[a-f0-9]{64}(\\.tmp)?")
    private val lastTrim = HashMap<String, Long>()

    private fun directory(owner: String, create: Boolean): File? {
        require(UUID.fromString(owner).toString() == owner)
        var parent = cacheDir.canonicalFile
        for (name in listOf("max_image_cache_v2", owner)) {
            val child = File(parent, name)
            if (isLink(child) || child.canonicalFile != child) throw IOException("Invalid cache path")
            if (!child.exists() && !create) return null
            if (!child.isDirectory && !(create && child.mkdir())) throw IOException("Cache unavailable")
            parent = child
        }
        return parent
    }

    private fun name(url: String) = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun regular(file: File) = !isLink(file) && file.canonicalFile == file && file.isFile
    private fun entries(owner: String): List<File> {
        val dir = directory(owner, false) ?: return emptyList()
        return (dir.listFiles() ?: throw IOException("Cache unavailable")).filter { digestName.matches(it.name) && regular(it) }
    }

    @Synchronized fun size(owner: String): Long = entries(owner).sumOf { it.length() }

    @Synchronized fun clear(owner: String) {
        var ok = true
        entries(owner).forEach { if (!it.delete()) ok = false }
        lastTrim.remove(owner)
        if (!ok) throw IOException("Cache not fully cleared")
    }

    @Synchronized fun read(owner: String, url: String): ByteArray? {
        val f = File(directory(owner, false) ?: return null, name(url))
        if (!regular(f)) return null
        return f.readBytes().also { f.setLastModified(System.currentTimeMillis()) }
    }

    @Synchronized fun forget(owner: String, url: String) {
        val f = File(directory(owner, false) ?: return, name(url))
        if (regular(f)) f.delete()
    }

    @Synchronized fun write(owner: String, url: String, data: ByteArray, valid: () -> Boolean) {
        // Checked under the same lock as clear(): an old download cannot undo a clear.
        if (!valid()) return
        val f = File(directory(owner, true) ?: return, name(url))
        val tmp = File(f.parentFile, f.name + ".tmp")
        if (regular(tmp)) tmp.delete()
        if (!tmp.createNewFile()) return
        try {
            tmp.writeBytes(data)
            if (!isLink(f) && (!f.exists() || regular(f))) tmp.renameTo(f)
        } finally { tmp.delete() }
        val now = System.currentTimeMillis()
        if (now - (lastTrim[owner] ?: 0L) < 60_000L) return
        lastTrim[owner] = now
        val files = entries(owner)
        var total = files.sumOf { it.length() }
        val limit = 150L * 1024 * 1024
        if (total > limit) for (file in files.sortedBy { it.lastModified() }) {
            val length = file.length()
            if (file.delete()) total -= length
            if (total <= limit * 3 / 4) break
        }
    }
}
