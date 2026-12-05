package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import org.json.JSONTokener

/** Versioned, bounded JVM file store. Caller supplies its private base directory. */
class MaxOutboxStore internal constructor(
    private val baseDir: File,
    private val maxBytes: Int,
    private val fileOps: AuthDiskFileOps,
) : MaxOutboxSnapshotStore {
    constructor(baseDir: File, maxBytes: Int = DEFAULT_MAX_BYTES) : this(baseDir, maxBytes, AndroidAuthDiskFileOps)

    init { require(maxBytes > 0) }

    private val file = File(baseDir, "max-outbox.json")
    private val backup = File(baseDir, "max-outbox.json.bak")
    private val canonicalBase: String
    private var parentSynced = false

    init {
        require(baseDir.isAbsolute) { "Outbox directory must be absolute" }
        canonicalBase = baseDir.canonicalPath
        require(canonicalBase == baseDir.absoluteFile.path) { "Outbox directory must be canonical" }
    }

    @Synchronized override fun save(records: Collection<MaxOutboxRecord>) {
        require(records.map { it.key }.toSet().size == records.size) { "Duplicate outbox key" }
        records.forEach { record ->
            require(record.key.accountId != 0L && record.key.cid != 0L)
            require(record.epoch >= 0 && record.attempt >= 0)
            require(record.serverId == null || (record.serverId > 0 && record.status == MaxOutboxStatus.ACKNOWLEDGED))
            require(record.status != MaxOutboxStatus.ACKNOWLEDGED || record.serverId != null)
            record.intent.attachments.forEach { validateRef(it.localRef) }
        }
        val root = JSONObject().put("version", VERSION).put("records", JSONArray().also { array ->
            records.forEach { array.put(encode(it)) }
        })
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= maxBytes) { "Outbox exceeds maximum size" }
        ensureDirectory()
        ensureParentSync()
        rejectArtifacts()
        if (fileOps.kind(file) != AuthDiskFileOps.Kind.ABSENT) {
            require(fileOps.kind(file) == AuthDiskFileOps.Kind.REGULAR) { "Invalid outbox primary" }
        }
        val temp = fileOps.createTemp(baseDir, file.name)
        var renamed = false
        try {
            fileOps.writeAndSync(temp, bytes)
            fileOps.rename(temp, file)
            renamed = true
            try { fileOps.syncDirectory(baseDir) } catch (failure: Throwable) {
                throw OutboxCommitUncertainException(failure)
            }
        } finally {
            if (!renamed) fileOps.remove(temp)
        }
    }

    @Synchronized override fun load(): List<MaxOutboxRecord> {
        ensureDirectory()
        rejectArtifacts()
        return when (fileOps.kind(file)) {
            AuthDiskFileOps.Kind.ABSENT -> emptyList()
            AuthDiskFileOps.Kind.REGULAR -> try { decodeBytes(fileOps.read(file, maxBytes)) }
                catch (_: Throwable) { throw IllegalStateException("Invalid outbox snapshot") }
            else -> throw IllegalStateException("Invalid outbox primary")
        }
    }

    private fun decodeBytes(bytes: ByteArray): List<MaxOutboxRecord> {
        require(bytes.isNotEmpty() && bytes.size <= maxBytes) { "Invalid or oversized outbox file" }
        val text = try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { throw IllegalArgumentException("Invalid outbox encoding") }
        require('\u0000' !in text) { "Invalid outbox document" }
        val tokener = JSONTokener(text)
        val root = tokener.nextValue() as? JSONObject ?: throw IllegalArgumentException("Invalid outbox snapshot")
        require(tokener.nextClean() == '\u0000') { "Trailing outbox data" }
        require(exactLong(root, "version") == VERSION.toLong()) { "Unsupported outbox version" }
        val records = root.getJSONArray("records")
        val result = ArrayList<MaxOutboxRecord>(records.length())
        for (i in 0 until records.length()) result += decode(records.getJSONObject(i))
        require(result.map { it.key }.toSet().size == result.size) { "Duplicate outbox key" }
        result.forEach { record ->
            require(record.key.accountId != 0L && record.key.cid != 0L)
            require(record.epoch >= 0 && record.attempt >= 0)
            require(record.serverId == null || (record.serverId > 0 && record.status == MaxOutboxStatus.ACKNOWLEDGED))
            require(record.status != MaxOutboxStatus.ACKNOWLEDGED || record.serverId != null)
            record.intent.attachments.forEach { validateRef(it.localRef) }
        }
        return result
    }

    private fun ensureDirectory() {
        val parent = baseDir.parentFile ?: throw IllegalStateException("Invalid outbox directory")
        require(parent.isAbsolute && parent.canonicalPath == parent.absoluteFile.path && parent.canonicalPath == File(canonicalBase).parent) {
            "Invalid outbox parent"
        }
        when (fileOps.kind(baseDir)) {
            AuthDiskFileOps.Kind.DIRECTORY -> Unit
            AuthDiskFileOps.Kind.ABSENT -> {
                require(fileOps.kind(parent) == AuthDiskFileOps.Kind.DIRECTORY) { "Invalid outbox parent" }
                if (!baseDir.mkdir() && fileOps.kind(baseDir) != AuthDiskFileOps.Kind.DIRECTORY)
                    throw IllegalStateException("Cannot create outbox directory")
            }
            else -> throw IllegalStateException("Invalid outbox directory")
        }
        require(baseDir.canonicalPath == canonicalBase) { "Invalid outbox directory" }
    }

    private fun ensureParentSync() {
        if (parentSynced) return
        try { fileOps.syncDirectory(baseDir.parentFile) }
        catch (_: Throwable) { throw OutboxCommitUncertainException() }
        parentSynced = true
    }

    private fun rejectArtifacts() {
        val names = fileOps.list(baseDir) ?: throw IllegalStateException("Cannot inspect outbox directory")
        if (names.any { it == backup.name || it == "${file.name}.tmp" || (it.startsWith(".${file.name}.") && it.endsWith(".tmp")) })
            throw IllegalStateException("Unexpected outbox artifact")
    }

    class OutboxCommitUncertainException(@Suppress("UNUSED_PARAMETER") cause: Throwable? = null) : IllegalStateException("Outbox commit durability uncertain")

    private fun encode(record: MaxOutboxRecord): JSONObject {
        val key = record.key
        val intent = record.intent
        return JSONObject().put("account", key.accountId).put("chat", key.chatId).put("cid", key.cid)
            .put("text", intent.text).put("elements", intent.elementsJson).put("reply", intent.replyId)
            .put("scheduled", intent.scheduledAt).put("status", record.status.name)
            .put("epoch", record.epoch).put("attempt", record.attempt).put("serverId", record.serverId)
            .put("attachments", JSONArray().also { array -> intent.attachments.forEach { attachment ->
                validateRef(attachment.localRef)
                array.put(JSONObject().put("kind", attachment.kind).put("ref", attachment.localRef)
                    .put("sticker", attachment.stickerId).put("fileName", attachment.fileName)
                    .put("durationMs", attachment.durationMs).put("wave", attachment.wave))
            } })
    }

    private fun decode(json: JSONObject): MaxOutboxRecord {
        val key = MaxOutboxKey(exactLong(json, "account"), exactLong(json, "chat"), exactLong(json, "cid"))
        val attachments = json.getJSONArray("attachments")
        val refs = ArrayList<MaxOutboxAttachment>(attachments.length())
        for (i in 0 until attachments.length()) {
            val item = attachments.getJSONObject(i)
            val ref = exactString(item, "ref")
            validateRef(ref)
            refs += MaxOutboxAttachment(exactString(item, "kind"), ref, nullableLong(item, "sticker"),
                nullableString(item, "fileName"), nullableLong(item, "durationMs"),
                nullableBoundedString(item, "wave", MAX_WAVE_HEX_LENGTH))
        }
        val intent = MaxOutboxIntent(exactString(json, "text"), nullableString(json, "elements"), nullableLong(json, "reply"), refs, nullableLong(json, "scheduled"))
        val status = MaxOutboxStatus.valueOf(exactString(json, "status"))
        val serverId = nullableLong(json, "serverId")
        require(serverId == null || serverId > 0)
        require(status != MaxOutboxStatus.ACKNOWLEDGED || serverId != null) { "Acknowledged record missing server id" }
        val epoch = exactLong(json, "epoch")
        val attempt = exactLong(json, "attempt")
        require(epoch >= 0 && attempt >= 0) { "Negative outbox fence" }
        return MaxOutboxRecord(key, intent, status, epoch, attempt, serverId)
    }

    private fun nullableString(json: JSONObject, key: String): String? = if (!json.has(key) || json.isNull(key)) null else exactString(json, key)
    private fun nullableLong(json: JSONObject, key: String): Long? = if (!json.has(key) || json.isNull(key)) null else exactLong(json, key)
    private fun nullableBoundedString(json: JSONObject, key: String, maxLength: Int): String? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.opt(key) as? String ?: throw IllegalArgumentException("Invalid outbox field")
        require(value.length <= maxLength) { "Invalid attachment waveform" }
        return value
    }

    private fun exactString(json: JSONObject, key: String): String =
        json.opt(key) as? String ?: throw IllegalArgumentException("Invalid outbox field")

    private fun exactLong(json: JSONObject, key: String): Long = when (val value = json.opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw IllegalArgumentException("Invalid outbox integer")
    }

    private fun validateRef(ref: String) {
        require(ref.isNotBlank() && !ref.contains('\u0000')) { "Invalid local reference" }
        require(!ref.contains("://") && !ref.startsWith("content:", true) && !ref.startsWith("file:", true)) { "URI references are not persisted" }
        require(!ref.startsWith('/') && !ref.startsWith('\\') && !Regex("^[A-Za-z]:").containsMatchIn(ref)) { "Absolute paths are not allowed" }
        val parts = ref.replace('\\', '/').split('/')
        require(parts.none { it == ".." || it == "." || it.isEmpty() }) { "Path traversal is not allowed" }
    }

    private companion object {
        const val VERSION = 1
        const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024
        const val MAX_WAVE_HEX_LENGTH = 160
    }
}
