package org.telegram.max

/** Stable identity for one locally-created send intent. */
data class MaxOutboxKey(val accountId: Long, val chatId: Long, val cid: Long) {
    init { require(accountId != 0L && cid != 0L) }
}

/** Local references only: never put credentials, signed URLs, or provider URIs here. */
data class MaxOutboxAttachment(
    val kind: String,
    val localRef: String,
    val stickerId: Long? = null,
    val fileName: String? = null,
    val durationMs: Long? = null,
    val wave: String? = null,
) {
    init {
        require(kind.isNotBlank() && localRef.isNotBlank())
        require(!localRef.contains("://") && !localRef.startsWith("content:", ignoreCase = true) && !localRef.startsWith("file:", ignoreCase = true))
        require(!localRef.startsWith('/') && !localRef.startsWith('\\') && !Regex("^[A-Za-z]:").containsMatchIn(localRef))
        require(localRef.replace('\\', '/').split('/').none { it == ".." || it == "." || it.isEmpty() })
        require(fileName == null || (fileName.isNotBlank() && fileName.length <= 255 &&
            fileName != "." && fileName != ".." && fileName.none { it == '/' || it == '\\' || it.isISOControl() })) {
            "Invalid attachment filename"
        }
        when (kind) {
            "AUDIO" -> if (durationMs != null || wave != null) {
                require(durationMs != null && durationMs > 0L && wave != null && validWave(wave)) {
                    "Invalid audio metadata"
                }
            }
            "ROUND_VIDEO" -> require(durationMs != null && durationMs in 1L..60_000L && wave == null) {
                "Invalid round video metadata"
            }
            else -> require(durationMs == null && wave == null) { "Unexpected attachment metadata" }
        }
    }

    private fun validWave(value: String): Boolean =
        value.length == WAVE_HEX_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' } &&
            value.chunked(2).all { it.toInt(16) <= MAX_WAVE_VALUE }

    private companion object {
        const val WAVE_HEX_LENGTH = 160
        const val MAX_WAVE_VALUE = 120
    }
}

class MaxOutboxIntent(
    val text: String,
    val elementsJson: String? = null,
    val replyId: Long? = null,
    attachments: List<MaxOutboxAttachment> = emptyList(),
    val scheduledAt: Long? = null,
) {
    val attachments: List<MaxOutboxAttachment> = java.util.Collections.unmodifiableList(ArrayList(attachments))
}

enum class MaxOutboxStatus { QUEUED, PREPARING, IN_FLIGHT, RETRYABLE, FAILED, DELIVERY_UNKNOWN, ACKNOWLEDGED }

data class MaxOutboxRecord(
    val key: MaxOutboxKey,
    val intent: MaxOutboxIntent,
    val status: MaxOutboxStatus = MaxOutboxStatus.QUEUED,
    val epoch: Long = 0,
    val attempt: Long = 0,
    val serverId: Long? = null,
)

/** Synchronized state reducer. Journal owns durable commits and exposes dispatch permits. */
class MaxOutboxCore {
    private val records = LinkedHashMap<MaxOutboxKey, MaxOutboxRecord>()
    private val epochs = HashMap<Long, Long>()
    private val quarantinedAccounts = HashSet<Long>()

    @Synchronized fun snapshot(): List<MaxOutboxRecord> = records.values.map(::freeze)
    @Synchronized fun get(key: MaxOutboxKey): MaxOutboxRecord? = records[key]?.let(::freeze)

    @Synchronized fun enqueue(key: MaxOutboxKey, intent: MaxOutboxIntent): MaxOutboxRecord =
        enqueueBatch(listOf(key to intent)).single()

    @Synchronized fun enqueueBatch(entries: List<Pair<MaxOutboxKey, MaxOutboxIntent>>): List<MaxOutboxRecord> {
        require(entries.isNotEmpty()) { "Outbox batch is empty" }
        val keys = entries.map { it.first }
        require(keys.toSet().size == keys.size && keys.none { it in records }) { "Duplicate outbox key" }
        val created = entries.map { (key, intent) ->
            freeze(MaxOutboxRecord(key, freezeIntent(intent), epoch = epochs[key.accountId] ?: 0L))
        }
        created.forEach { records[it.key] = it }
        return created.map(::freeze)
    }

    @Synchronized fun prepare(key: MaxOutboxKey): MaxOutboxRecord? {
        val old = records[key] ?: return null
        if (key.accountId in quarantinedAccounts) return null
        if (old.status != MaxOutboxStatus.QUEUED || old.epoch != (epochs[key.accountId] ?: old.epoch)) return null
        return old.copy(status = MaxOutboxStatus.PREPARING, attempt = old.attempt + 1).also { records[key] = it }.let(::freeze)
    }
    @Synchronized fun start(key: MaxOutboxKey, epoch: Long, attempt: Long): MaxOutboxRecord? {
        val old = records[key] ?: return null
        if (key.accountId in quarantinedAccounts) return null
        if (old.status != MaxOutboxStatus.PREPARING || old.epoch != epoch || old.attempt != attempt || old.epoch != (epochs[key.accountId] ?: old.epoch)) return null
        return old.copy(status = MaxOutboxStatus.IN_FLIGHT).also { records[key] = it }.let(::freeze)
    }

    @Synchronized fun fail(key: MaxOutboxKey, epoch: Long, attempt: Long, knownPreSend: Boolean): Boolean {
        val old = fenced(key, epoch, attempt) ?: return false
        if (old.status == MaxOutboxStatus.ACKNOWLEDGED) return false
        if (old.epoch != (epochs[key.accountId] ?: old.epoch)) return false
        val next = when {
            old.status == MaxOutboxStatus.PREPARING -> MaxOutboxStatus.QUEUED
            old.status != MaxOutboxStatus.IN_FLIGHT -> return false
            knownPreSend -> MaxOutboxStatus.RETRYABLE
            else -> MaxOutboxStatus.DELIVERY_UNKNOWN
        }
        records[key] = old.copy(status = next)
        return true
    }

    @Synchronized fun failPreparation(key: MaxOutboxKey, epoch: Long, attempt: Long): Boolean {
        val old = fenced(key, epoch, attempt) ?: return false
        if (old.status != MaxOutboxStatus.PREPARING || old.epoch != (epochs[key.accountId] ?: old.epoch)) return false
        records[key] = old.copy(status = MaxOutboxStatus.RETRYABLE)
        return true
    }

    @Synchronized fun retry(key: MaxOutboxKey, knownPreSendSafety: Boolean): Boolean {
        val old = records[key] ?: return false
        if (old.key.accountId in quarantinedAccounts) return false
        if (!knownPreSendSafety || old.status != MaxOutboxStatus.RETRYABLE) return false
        records[key] = old.copy(status = MaxOutboxStatus.QUEUED, epoch = epochs[key.accountId] ?: 0L)
        return true
    }

    @Synchronized fun acknowledge(key: MaxOutboxKey, epoch: Long, attempt: Long, serverId: Long): Boolean {
        if (serverId <= 0) return false
        val old = fenced(key, epoch, attempt) ?: return false
        if (old.status != MaxOutboxStatus.ACKNOWLEDGED && old.epoch != (epochs[key.accountId] ?: old.epoch)) return false
        if (old.status == MaxOutboxStatus.ACKNOWLEDGED) return old.serverId == serverId
        if (old.status !in setOf(MaxOutboxStatus.QUEUED, MaxOutboxStatus.PREPARING, MaxOutboxStatus.IN_FLIGHT, MaxOutboxStatus.DELIVERY_UNKNOWN, MaxOutboxStatus.FAILED, MaxOutboxStatus.RETRYABLE)) return false
        if (old.serverId != null && old.serverId != serverId) return false
        records[key] = old.copy(status = MaxOutboxStatus.ACKNOWLEDGED, serverId = serverId)
        return true
    }

    /** Correlation may use an explicit key or a self-authored message carrying the original cid. */
    @Synchronized fun correlate(accountId: Long, chatId: Long, cid: Long, serverId: Long, sourceEpoch: Long): Boolean {
        val key = MaxOutboxKey(accountId, chatId, cid)
        val old = records[key] ?: return false
        if ((epochs[accountId] ?: old.epoch) != sourceEpoch) return false
        return acknowledge(key, old.epoch, old.attempt, serverId)
    }

    @Synchronized fun discard(key: MaxOutboxKey): Boolean {
        val old = records[key] ?: return false
        if (old.status == MaxOutboxStatus.PREPARING || old.status == MaxOutboxStatus.IN_FLIGHT) return false
        records.remove(key)
        return true
    }

    @Synchronized fun pruneAcknowledged(keep: Int): Int {
        require(keep >= 0)
        val acknowledged = records.values.filter { it.status == MaxOutboxStatus.ACKNOWLEDGED }
        val remove = acknowledged.dropLast(keep)
        remove.forEach { records.remove(it.key) }
        return remove.size
    }

    /** Invalidate outstanding callbacks and prevent an old login's operations from applying. */
    @Synchronized fun invalidateAccount(accountId: Long): Long {
        require(accountId != 0L)
        quarantinedAccounts.add(accountId)
        val next = (epochs[accountId] ?: 0L) + 1
        epochs[accountId] = next
        records.entries.filter { it.key.accountId == accountId }.forEach { (key, value) ->
            val status = when (value.status) {
                MaxOutboxStatus.PREPARING -> MaxOutboxStatus.QUEUED
                MaxOutboxStatus.IN_FLIGHT -> MaxOutboxStatus.DELIVERY_UNKNOWN
                else -> value.status
            }
            records[key] = value.copy(epoch = next, attempt = value.attempt + 1, status = status)
        }
        return next
    }

    /** Process restart: a possibly-sent request stays ambiguous; preparation is safe to redo. */
    @Synchronized fun recoverAfterRestart() {
        records.entries.toList().forEach { (key, value) ->
            when (value.status) {
                MaxOutboxStatus.IN_FLIGHT -> records[key] = value.copy(status = MaxOutboxStatus.DELIVERY_UNKNOWN)
                MaxOutboxStatus.PREPARING -> records[key] = value.copy(status = MaxOutboxStatus.QUEUED)
                else -> Unit
            }
        }
    }

    @Synchronized fun restore(snapshot: Collection<MaxOutboxRecord>) {
        require(snapshot.map { it.key }.toSet().size == snapshot.size) { "Duplicate outbox key" }
        snapshot.forEach { validateRecord(it) }
        val freshEpochs = snapshot.groupBy { it.key.accountId }.mapValues { (_, rows) -> rows.maxOf { it.epoch } + 1 }
        records.clear()
        epochs.clear()
        snapshot.forEach { record ->
            validateRecord(record)
            val recovered = when (record.status) {
                MaxOutboxStatus.IN_FLIGHT -> record.copy(status = MaxOutboxStatus.DELIVERY_UNKNOWN)
                MaxOutboxStatus.PREPARING -> record.copy(status = MaxOutboxStatus.QUEUED)
                else -> record
            }
            val epoch = freshEpochs.getValue(record.key.accountId)
            records[record.key] = freeze(recovered.copy(epoch = epoch, attempt = record.attempt + 1))
            epochs[record.key.accountId] = epoch
        }
    }

    private fun transition(key: MaxOutboxKey, from: MaxOutboxStatus, to: MaxOutboxStatus): MaxOutboxRecord? {
        val old = records[key] ?: return null
        if (old.status != from) return null
        return old.copy(status = to).also { records[key] = it }
    }

    private fun fenced(key: MaxOutboxKey, epoch: Long, attempt: Long): MaxOutboxRecord? = records[key]?.takeIf { it.epoch == epoch && it.attempt == attempt }

    @Synchronized internal fun journalCommit(snapshot: Collection<MaxOutboxRecord>, epochSnapshot: Map<Long, Long>) {
        require(snapshot.map { it.key }.toSet().size == snapshot.size)
        snapshot.forEach(::validateRecord)
        records.clear()
        snapshot.forEach { records[it.key] = freeze(it) }
        epochs.clear()
        epochs.putAll(epochSnapshot)
    }

    @Synchronized internal fun epochSnapshot(): Map<Long, Long> = epochs.toMap()
    @Synchronized internal fun quarantine(accountId: Long) {
        quarantinedAccounts.add(accountId)
    }
    @Synchronized internal fun unquarantine(accountId: Long) { quarantinedAccounts.remove(accountId) }
    @Synchronized internal fun isQuarantined(accountId: Long): Boolean = accountId in quarantinedAccounts
    @Synchronized internal fun purgeAccount(accountId: Long) {
        require(accountId != 0L)
        records.keys.filter { it.accountId == accountId }.forEach(records::remove)
        epochs[accountId] = (epochs[accountId] ?: 0L) + 1
        quarantinedAccounts.add(accountId)
    }
    private fun freezeIntent(intent: MaxOutboxIntent) = MaxOutboxIntent(intent.text, intent.elementsJson, intent.replyId, intent.attachments.toList(), intent.scheduledAt)
    private fun freeze(record: MaxOutboxRecord) = record.copy(intent = freezeIntent(record.intent))
    private fun validateRecord(record: MaxOutboxRecord) {
        require(record.key.accountId != 0L && record.key.cid != 0L && record.epoch >= 0 && record.attempt >= 0)
        require(record.serverId == null || (record.serverId > 0 && record.status == MaxOutboxStatus.ACKNOWLEDGED))
        require(record.status != MaxOutboxStatus.ACKNOWLEDGED || (record.serverId != null && record.serverId > 0))
    }
}
