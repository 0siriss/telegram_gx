package org.telegram.max

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

/** Owns bounded, finalized input copies beneath one immutable login namespace root. */
class MaxMediaSnapshots internal constructor(
    private val root: File,
    private val maxItemBytes: Long,
    private val maxAccountBytes: Long,
    private val fileOps: AuthDiskFileOps,
) {
    private var rootParentSynced = false
    private var rootSynced = false
    constructor(root: File, maxItemBytes: Long = 200L * 1024 * 1024, maxAccountBytes: Long = 500L * 1024 * 1024) :
        this(root, maxItemBytes, maxAccountBytes, AndroidAuthDiskFileOps)

    init {
        require(maxItemBytes > 0 && maxAccountBytes >= maxItemBytes)
        require(root.isAbsolute && root.canonicalFile == root.absoluteFile) { "Media root must be canonical and absolute" }
        ensureRoot(create = false)
    }

    data class Snapshot(val ref: String, val size: Long)

    @Synchronized fun stage(accountId: Long, input: InputStream, limit: Long = maxItemBytes): Snapshot {
        var inputClosed = false
        try {
            require(accountId != 0L && limit in 1..maxItemBytes)
            val dir = accountDir(accountId, create = true)
            syncRootForStage()
            val names = fileOps.list(dir) ?: error("Cannot inspect media directory")
            val used = names.map { File(dir, it) }.filter { fileOps.kind(it) == AuthDiskFileOps.Kind.REGULAR && isOwnedName(it.name) }
                .sumOf { it.length() }
            require(used < maxAccountBytes) { "Media quota exceeded" }
            val name = UUID.randomUUID().toString().lowercase() + ".media"
            val temp = File(dir, "$name.part")
            val target = File(dir, name)
            check(fileOps.kind(temp) == AuthDiskFileOps.Kind.ABSENT && fileOps.kind(target) == AuthDiskFileOps.Kind.ABSENT)
            var total = 0L
            var renamed = false
            try {
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        require(total <= limit && total <= maxAccountBytes - used) { "Media item too large" }
                        output.write(buffer, 0, count)
                    }
                    require(total > 0L) { "Empty media item" }
                    output.fd.sync()
                }
                inputClosed = true
                input.close()
                require(fileOps.kind(temp) == AuthDiskFileOps.Kind.REGULAR)
                fileOps.rename(temp, target)
                renamed = true
                // A failure here is an uncertain commit: leave the exact final file orphaned.
                fileOps.syncDirectory(dir)
                return Snapshot(name, total)
            } catch (failure: Throwable) {
                if (renamed) throw IllegalStateException("Media snapshot commit uncertain")
                throw failure
            } finally {
                if (fileOps.kind(temp) == AuthDiskFileOps.Kind.REGULAR) fileOps.remove(temp)
            }
        } finally {
            if (!inputClosed) input.close()
        }
    }

    @Synchronized fun resolve(accountId: Long, ref: String): File {
        require(isFinalRef(ref)) { "Invalid media reference" }
        val dir = accountDir(accountId, create = false)
        val target = File(dir, ref)
        require(target.parentFile == dir && fileOps.kind(target) == AuthDiskFileOps.Kind.REGULAR &&
            target.canonicalFile == target.absoluteFile) { "Media item unavailable" }
        require(target.length() in 1..maxItemBytes) { "Invalid media size" }
        return target
    }

    @Synchronized fun discard(accountId: Long, ref: String): Boolean {
        val target = resolve(accountId, ref)
        fileOps.remove(target)
        fileOps.syncDirectory(target.parentFile)
        return true
    }

    @Synchronized fun clearAccount(accountId: Long) {
        val dir = accountDir(accountId, create = false)
        if (fileOps.kind(dir) == AuthDiskFileOps.Kind.ABSENT) return
        val names = fileOps.list(dir) ?: error("Cannot inspect media directory")
        names.forEach { name ->
            if (isOwnedName(name)) {
                val file = File(dir, name)
                require(file.canonicalFile == file.absoluteFile && fileOps.kind(file) == AuthDiskFileOps.Kind.REGULAR) {
                    "Unsafe owned media file"
                }
                fileOps.remove(file)
            }
        }
        fileOps.syncDirectory(dir)
    }

    /** Journal must already be valid; only exact owned UUID filenames are eligible for cleanup. */
    @Synchronized fun sweep(accountId: Long, liveRefs: Set<String>) {
        require(liveRefs.size <= MAX_LIVE_REFS && liveRefs.all(::isFinalRef)) { "Invalid media reference set" }
        val dir = accountDir(accountId, create = false)
        if (fileOps.kind(dir) == AuthDiskFileOps.Kind.ABSENT) return
        val names = fileOps.list(dir) ?: error("Cannot inspect media directory")
        names.forEach { name ->
            if (isOwnedName(name)) {
                val file = File(dir, name)
                require(file.canonicalFile == file.absoluteFile && fileOps.kind(file) == AuthDiskFileOps.Kind.REGULAR) {
                    "Unsafe owned media file"
                }
                if (name.endsWith(".part") || name !in liveRefs) fileOps.remove(file)
            }
        }
        fileOps.syncDirectory(dir)
    }

    private fun ensureRoot(create: Boolean) {
        val kind = fileOps.kind(root)
        when (kind) {
            AuthDiskFileOps.Kind.DIRECTORY -> Unit
            AuthDiskFileOps.Kind.ABSENT -> if (create) {
                val parent = root.parentFile ?: error("Invalid media root")
                require(fileOps.kind(parent) == AuthDiskFileOps.Kind.DIRECTORY && parent.canonicalFile == parent.absoluteFile)
                check(root.mkdir() || fileOps.kind(root) == AuthDiskFileOps.Kind.DIRECTORY)
                fileOps.syncDirectory(parent)
                fileOps.syncDirectory(root)
            } else Unit
            else -> error("Unsafe media root")
        }
        if (fileOps.kind(root) == AuthDiskFileOps.Kind.DIRECTORY)
            require(root.canonicalFile == root.absoluteFile) { "Redirected media root" }
    }

    private fun syncRootForStage() {
        val parent = root.parentFile ?: error("Invalid media root")
        if (!rootParentSynced) {
            fileOps.syncDirectory(parent)
            rootParentSynced = true
        }
        if (!rootSynced) {
            fileOps.syncDirectory(root)
            rootSynced = true
        }
    }

    private fun accountDir(accountId: Long, create: Boolean): File {
        require(accountId != 0L)
        ensureRoot(create)
        val dir = File(root, accountId.toString())
        when (fileOps.kind(dir)) {
            AuthDiskFileOps.Kind.DIRECTORY -> Unit
            AuthDiskFileOps.Kind.ABSENT -> if (create) {
                rootSynced = false
                check(dir.mkdir() || fileOps.kind(dir) == AuthDiskFileOps.Kind.DIRECTORY)
                syncRootForStage()
                fileOps.syncDirectory(dir)
            } else return dir
            else -> error("Unsafe account media directory")
        }
        require(dir.canonicalFile == dir.absoluteFile && dir.parentFile == root) { "Redirected account directory" }
        return dir
    }

    private fun isFinalRef(ref: String): Boolean = FINAL_REF.matches(ref)
    private fun isOwnedName(name: String): Boolean = isFinalRef(name) || PART_REF.matches(name)

    private companion object {
        private const val MAX_LIVE_REFS = 4096
        private val FINAL_REF = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.media")
        private val PART_REF = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.media\\.part")
    }
}
