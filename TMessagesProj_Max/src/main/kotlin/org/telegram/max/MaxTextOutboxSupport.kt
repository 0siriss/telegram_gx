package org.telegram.max

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID
import java.nio.charset.StandardCharsets

/** Small protocol and disk seams for the persisted text queue. */
internal object MaxTextOutboxSupport {
    interface DirectoryOps {
        fun kind(path: File): Kind
        fun mkdir(path: File)
        fun sync(path: File)
    }

    enum class Kind { ABSENT, DIRECTORY, OTHER }

    object AndroidDirectoryOps : DirectoryOps {
        override fun kind(path: File): Kind = try {
            val mode = Os.lstat(path.absolutePath).st_mode
            when {
                OsConstants.S_ISDIR(mode) -> Kind.DIRECTORY
                else -> Kind.OTHER
            }
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT) Kind.ABSENT else throw error
        }

        override fun mkdir(path: File) { Os.mkdir(path.absolutePath, 448) }
        override fun sync(path: File) {
            val fd = Os.open(path.absolutePath, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
        }
    }

    fun directory(noBackupRoot: File, namespace: String, ops: DirectoryOps = AndroidDirectoryOps): File {
        require(UUID.fromString(namespace).toString() == namespace) { "Invalid outbox namespace" }
        require(noBackupRoot.isAbsolute && noBackupRoot.canonicalFile == noBackupRoot.absoluteFile)
        val parent = noBackupRoot.canonicalFile
        require(ops.kind(parent) == Kind.DIRECTORY) { "Private outbox parent is unavailable" }
        val root = File(parent, "max_outbox")
        ensureDirectory(root, parent, ops)
        val accountDir = File(root, namespace)
        ensureDirectory(accountDir, root, ops)
        return accountDir.canonicalFile
    }

    private fun ensureDirectory(path: File, parent: File, ops: DirectoryOps) {
        require(path.parentFile == parent && parent.canonicalFile == parent.absoluteFile)
        when (ops.kind(path)) {
            Kind.DIRECTORY -> require(path.canonicalFile == path.absoluteFile).also { ops.sync(parent) }
            Kind.OTHER -> error("Unsafe outbox directory")
            Kind.ABSENT -> {
                require(ops.kind(parent) == Kind.DIRECTORY) { "Outbox parent is unavailable" }
                ops.mkdir(path)
                require(ops.kind(path) == Kind.DIRECTORY && path.canonicalFile == path.absoluteFile)
                ops.sync(parent)
            }
        }
    }

    fun reserveCid(directory: File, records: Collection<MaxOutboxRecord>, nowMillis: Long,
                   fileOps: AuthDiskFileOps = AndroidAuthDiskFileOps): Long {
        require(nowMillis > 0L)
        val target = File(directory, "text-cid")
        val names = fileOps.list(directory) ?: throw IllegalStateException("Cannot inspect outbox directory")
        check(names.none { it.startsWith(".text-cid.") && it.endsWith(".tmp") }) { "Outbox id state requires recovery" }
        val stored = when (fileOps.kind(target)) {
            AuthDiskFileOps.Kind.ABSENT -> {
                check(records.isEmpty()) { "Outbox id state is missing" }
                0L
            }
            AuthDiskFileOps.Kind.REGULAR -> {
                val bytes = fileOps.read(target, 20)
                val value = String(bytes, StandardCharsets.US_ASCII)
                check(value.matches(Regex("[1-9][0-9]{0,18}"))) { "Invalid outbox id state" }
                value.toLongOrNull()?.takeIf { it > 0L } ?: error("Invalid outbox id state")
            }
            else -> error("Invalid outbox id state")
        }
        var maxExisting = 0L
        for (row in records) {
            val cid = row.key.cid
            check(cid < 0L && cid != Long.MIN_VALUE) { "Invalid queued message id" }
            maxExisting = maxOf(maxExisting, -cid)
        }
        val floor = maxOf(stored, maxExisting)
        check(floor < Long.MAX_VALUE) { "Outbox id space exhausted" }
        val next = maxOf(nowMillis, floor + 1L)
        val bytes = next.toString().toByteArray(StandardCharsets.US_ASCII)
        val temp = fileOps.createTemp(directory, target.name)
        var renamed = false
        try {
            fileOps.writeAndSync(temp, bytes)
            fileOps.rename(temp, target)
            renamed = true
            fileOps.syncDirectory(directory)
        } finally {
            if (!renamed) runCatching { fileOps.remove(temp) }
        }
        return -next
    }

    /** A direct RPC response is correlated by the captured request; explicit conflicts fail closed. */
    fun normalizeRpcAck(
        raw: JSONObject?,
        record: MaxOutboxRecord,
        accountId: Long,
        nowMillis: Long,
    ): MaxMessage? {
        if (raw == null || accountId == 0L || record.key.cid == 0L) return null
        val id = raw.optString("id", "").toLongOrNull() ?: raw.optLong("id", 0L)
        if (id <= 0L) return null
        if (raw.has("cid") && !raw.isNull("cid") && raw.optLong("cid", Long.MIN_VALUE) != record.key.cid) return null
        if (raw.has("sender") && !raw.isNull("sender") && raw.optLong("sender", Long.MIN_VALUE) != accountId) return null
        if (raw.has("chatId") && !raw.isNull("chatId") && raw.optLong("chatId", Long.MIN_VALUE) != record.key.chatId) return null
        val expectedSchedule = record.intent.scheduledAt
        val echoedSchedule = raw.optJSONObject("delayedAttributes")?.optLong("timeToFire")?.takeIf { it > 0L }
        if (raw.has("delayedAttributes") && echoedSchedule != expectedSchedule) return null
        val normalized = JSONObject(raw.toString())
            .put("id", id)
            .put("cid", record.key.cid)
            .put("sender", accountId)
            .put("chatId", record.key.chatId)
        if (normalized.optString("text", "").isEmpty()) normalized.put("text", record.intent.text)
        if (!normalized.has("elements")) normalized.put("elements", record.intent.elementsJson?.let(::JSONArray) ?: JSONArray())
        if (!normalized.has("time") || normalized.optLong("time", 0L) <= 0L) normalized.put("time", nowMillis)
        if (expectedSchedule != null && !normalized.has("delayedAttributes")) {
            normalized.put("delayedAttributes", JSONObject().put("timeToFire", expectedSchedule))
        }
        if (!normalized.has("link") && record.intent.replyId != null) {
            normalized.put("link", JSONObject().put("type", "REPLY").put("chatId", record.key.chatId).put("messageId", record.intent.replyId))
        }
        return MaxMessage.parse(normalized)?.takeIf {
            it.id == id && it.cid == record.key.cid && it.senderId == accountId && it.scheduledAt == expectedSchedule
        }
    }
}
