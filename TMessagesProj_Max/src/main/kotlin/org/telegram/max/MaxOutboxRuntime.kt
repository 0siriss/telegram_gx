package org.telegram.max

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Synchronous transport boundary. `finalAdmission` must be checked immediately before its RPC. */
interface MaxOutboxTransport {
    data class Result(
        val rpcAdmitted: Boolean,
        val serverId: Long? = null,
        val rejectedBeforeDelivery: Boolean = false,
    )
    fun send(record: MaxOutboxRecord, finalAdmission: () -> Boolean): Result
    fun prepare(record: MaxOutboxRecord): (MaxOutboxRecord, () -> Boolean) -> Result = ::send
}

/**
 * Binds a journal to one immutable login namespace and single-send transport.
 * runtimeAdmission must be a non-blocking owner-state read and must not call this runtime.
 */
class MaxOutboxRuntime(
    namespace: String,
    val accountId: Long,
    val accountEpoch: Long,
    private val journal: MaxOutboxJournal,
    private val transport: MaxOutboxTransport,
    private val runtimeAdmission: () -> Boolean,
    private val correlationAdmission: () -> Boolean = runtimeAdmission,
) : AutoCloseable {
    val namespace: String = namespace.also {
        require(UUID.fromString(it).toString() == it) { "Invalid outbox namespace" }
    }

    private val admissionLock = Any()
    @Volatile private var storageBlocked = false
    private var restored = false
    private var closed = false
    private var mutationsInProgress = 0
    private val dispatching = HashSet<MaxOutboxKey>()

    init { require(accountId != 0L && accountEpoch >= 0L) }

    @Synchronized fun restoreOnce(): List<MaxOutboxRecord> {
        check(!restored) { "Outbox runtime restore already attempted" }
        restored = true
        try {
            return guarded {
                journal.restore()
                val all = journal.snapshot()
                check(all.all { it.key.accountId == accountId }) {
                    "Outbox journal owner mismatch"
                }
                all
            }
        } catch (failure: Throwable) {
            poison()
            throw failure
        }
    }

    @Synchronized fun enqueue(key: MaxOutboxKey, intent: MaxOutboxIntent): MaxOutboxRecord =
        enqueueBatch(listOf(key to intent)).single()

    @Synchronized fun enqueueBatch(entries: List<Pair<MaxOutboxKey, MaxOutboxIntent>>): List<MaxOutboxRecord> {
        ensureReady()
        require(entries.isNotEmpty()) { "Outbox batch is empty" }
        val keys = entries.map { it.first }
        require(keys.toSet().size == keys.size) { "Duplicate outbox key" }
        require(keys.all { it.accountId == accountId }) { "Outbox account mismatch" }
        val rows = journal.snapshot()
        val retained = rows.filter { it.status != MaxOutboxStatus.ACKNOWLEDGED }.toMutableList()
        val acknowledged = rows.filter { it.status == MaxOutboxStatus.ACKNOWLEDGED }
        require(keys.none { key -> rows.any { it.key == key } }) { "Duplicate outbox key" }
        val newBytes = entries.sumOf { (_, intent) ->
            estimateBytes(intent).also { require(it <= MAX_INTENT_BYTES) { "Message is too large for the outbox" } }
        }
        require(retained.size + entries.size <= MAX_TOTAL_RECORDS) { "Outbox is full" }
        val pendingBytes = retained.sumOf { estimateBytes(it.intent) } + newBytes
        require(pendingBytes <= MAX_TOTAL_BYTES) { "Outbox is full" }
        val remainingBytes = MAX_TOTAL_BYTES - pendingBytes
        var keepAcknowledged = 0
        var usedAckBytes = 0L
        for (row in acknowledged.asReversed().take(MAX_ACKNOWLEDGED_RECORDS)) {
            val size = estimateBytes(row.intent)
            if (usedAckBytes + size > remainingBytes) break
            usedAckBytes += size
            keepAcknowledged++
        }
        if (acknowledged.size > keepAcknowledged) mutateJournal { journal.pruneAcknowledged(keepAcknowledged) }
        return mutateJournal { journal.enqueueBatch(entries) }
    }

    @Synchronized fun discard(key: MaxOutboxKey): Boolean {
        ensureReady()
        require(key.accountId == accountId) { "Outbox account mismatch" }
        val current = journal.get(key) ?: return false
        if (current.status == MaxOutboxStatus.PREPARING || current.status == MaxOutboxStatus.IN_FLIGHT) return false
        return mutateJournal { journal.discard(key) }
    }

    /** Returns false when absent, not queued, closed, or denied before the transport RPC. */
    fun dispatch(key: MaxOutboxKey): Boolean {
        val preparing: MaxOutboxRecord
        synchronized(this) {
            ensureReady()
            require(key.accountId == accountId) { "Outbox account mismatch" }
            if (!dispatching.add(key)) return false
            try {
                preparing = mutateJournal { journal.prepare(key) } ?: run { dispatching.remove(key); return false }
            } catch (failure: Throwable) {
                dispatching.remove(key)
                throw failure
            }
        }

        try {
            val preparedSend = try {
                transport.prepare(preparing)
            } catch (failure: Throwable) {
                finishPreparationFailure(preparing)
                throw failure
            }

            val flight: MaxOutboxRecord
            synchronized(this) {
                ensureReady()
                if (!preparationAdmissionAllowed()) {
                    finishPreparationFailure(preparing)
                    return false
                }
                flight = mutateJournal { journal.start(key, preparing.epoch, preparing.attempt) }
                    ?: return false
            }

            val admitted = AtomicBoolean(false)
            val permitSealed = AtomicBoolean(false)
            val permit: () -> Boolean = {
                synchronized(admissionLock) {
                    if (closed || storageBlocked || mutationsInProgress != 0 || permitSealed.get() || admitted.get()) false
                    else {
                        val allowed = try { runtimeAdmission() } catch (_: Throwable) { false }
                        if (allowed) admitted.set(true)
                        allowed
                    }
                }
            }
            val result = try { preparedSend(flight, permit) } catch (failure: Throwable) {
                synchronized(admissionLock) { permitSealed.set(true) }
                finishFailure(flight, knownPreSend = !admitted.get())
                throw failure
            }
            synchronized(admissionLock) { permitSealed.set(true) }
            val validRejectedBeforeDelivery = result.rejectedBeforeDelivery &&
                admitted.get() && result.rpcAdmitted && result.serverId == null
            if (result.rejectedBeforeDelivery && !validRejectedBeforeDelivery) {
                poison()
                throw IllegalStateException("Invalid pre-delivery rejection result")
            }
            val validAck = admitted.get() && result.rpcAdmitted && result.serverId != null && result.serverId > 0L
            if (result.serverId != null && !validAck) poison()
            if (validAck) {
                // If ownership was retired during the RPC, leave IN_FLIGHT for recovery
                // as DELIVERY_UNKNOWN. The old callback cannot publish an acknowledgement.
                val acknowledged = mutateOwnedJournal {
                    journal.acknowledge(key, flight.epoch, flight.attempt, result.serverId!!)
                }
                return acknowledged && synchronized(admissionLock) { !closed }
            }
            finishFailure(flight, knownPreSend = !admitted.get() || validRejectedBeforeDelivery)
            return admitted.get()
        } finally {
            synchronized(this) { dispatching.remove(key) }
        }
    }

    @Synchronized fun retryPreSend(key: MaxOutboxKey): Boolean {
        ensureReady()
        require(key.accountId == accountId) { "Outbox account mismatch" }
        return mutateJournal { journal.retry(key, true) }
    }

    @Synchronized fun snapshot(): List<MaxOutboxRecord> {
        ensureReady()
        return guarded { journal.snapshot().also { rows -> check(rows.all { it.key.accountId == accountId }) } }
    }

    @Synchronized fun correlateVerifiedSelf(senderAccountId: Long, chatId: Long, cid: Long, serverId: Long, sourceEpoch: Long): Boolean {
        ensureReady()
        if (senderAccountId != accountId || sourceEpoch != accountEpoch) return false
        return mutateOwnedJournal(correlationAdmission) {
            val record = journal.get(MaxOutboxKey(senderAccountId, chatId, cid)) ?: return@mutateOwnedJournal false
            journal.correlate(senderAccountId, chatId, cid, serverId, record.epoch)
        }
    }

    @Synchronized private fun mutateOwnedJournal(admission: () -> Boolean = runtimeAdmission, block: () -> Boolean): Boolean {
        synchronized(admissionLock) {
            if (closed || storageBlocked || mutationsInProgress != 0) return false
            val allowed = try { admission() } catch (_: Throwable) { false }
            if (!allowed) return false
            mutationsInProgress++
        }
        try {
            return block()
        } catch (failure: Throwable) {
            poison()
            throw failure
        } finally {
            synchronized(admissionLock) { mutationsInProgress-- }
        }
    }

    override fun close() {
        synchronized(admissionLock) { closed = true }
    }

    private fun finishFailure(record: MaxOutboxRecord, knownPreSend: Boolean) {
        mutateJournal { journal.fail(record.key, record.epoch, record.attempt, knownPreSend) }
    }

    private fun finishPreparationFailure(record: MaxOutboxRecord) {
        mutateJournal { journal.failPreparation(record.key, record.epoch, record.attempt) }
    }

    private fun preparationAdmissionAllowed(): Boolean = synchronized(admissionLock) {
        if (closed || storageBlocked || mutationsInProgress != 0) return@synchronized false
        try { runtimeAdmission() } catch (_: Throwable) { false }
    }

    private fun <T> guarded(block: () -> T): T {
        check(!storageBlocked) { "Outbox runtime storage unavailable" }
        return try { block() } catch (failure: Throwable) {
            if (journal.isStorageUnavailable()) poison()
            throw failure
        }
    }

    @Synchronized private fun <T> mutateJournal(block: () -> T): T {
        synchronized(admissionLock) {
            check(!closed && !storageBlocked) { "Outbox runtime unavailable" }
            mutationsInProgress++
        }
        try { return guarded(block) }
        catch (failure: Throwable) { poison(); throw failure }
        finally { synchronized(admissionLock) { mutationsInProgress-- } }
    }

    private fun poison() { synchronized(admissionLock) { storageBlocked = true } }
    private fun ensureReady() {
        check(restored) { "Outbox runtime must be restored first" }
        synchronized(admissionLock) { check(!closed) { "Outbox runtime closed" } }
        check(!storageBlocked && journal.isUsable()) { "Outbox runtime unavailable" }
    }

    private fun estimateBytes(intent: MaxOutboxIntent): Long =
        6L * intent.text.length + 6L * (intent.elementsJson?.length ?: 0) + 512L +
            intent.attachments.sumOf {
                96L + 6L * (it.kind.length.toLong() + it.localRef.length + (it.fileName?.length ?: 0)) +
                    (it.wave?.length?.toLong() ?: 0L) + (it.durationMs?.let { 24L } ?: 0L)
            }

    private companion object {
        const val MAX_INTENT_BYTES = 64L * 1024
        const val MAX_TOTAL_RECORDS = 256
        const val MAX_TOTAL_BYTES = 512L * 1024
        const val MAX_ACKNOWLEDGED_RECORDS = 64
    }
}
