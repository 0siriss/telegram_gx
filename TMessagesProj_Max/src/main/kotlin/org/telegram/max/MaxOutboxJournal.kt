package org.telegram.max

/** Serializes reducer mutations and durable commits; failed writes never publish or permit sends. */
class MaxOutboxJournal(
    private val core: MaxOutboxCore,
    private val store: MaxOutboxSnapshotStore,
    private val expectedAccountId: Long? = null,
) {
    private var initialized = false
    private var restoreAttempted = false
    private var poisoned = false
    private var epochs = emptyMap<Long, Long>()

    @Synchronized fun restore() {
        check(!restoreAttempted) { "Outbox restore already attempted" }
        restoreAttempted = true
        if (poisoned) throw IllegalStateException("Outbox storage unavailable")
        val before = core.snapshot()
        val beforeEpochs = core.epochSnapshot()
        val beforeInitialized = initialized
        val beforeQuarantined = before.map { it.key.accountId }.filter(core::isQuarantined)
        try {
            val loaded = store.load()
            if (expectedAccountId != null) {
                check(expectedAccountId != 0L && loaded.all { it.key.accountId == expectedAccountId }) {
                    "Outbox journal owner mismatch"
                }
            }
            core.restore(loaded)
            core.recoverAfterRestart()
            epochs = core.epochSnapshot()
            commitCurrent()
            initialized = true
        } catch (error: Throwable) {
            core.journalCommit(before, beforeEpochs)
            beforeQuarantined.forEach(core::quarantine)
            initialized = beforeInitialized
            poisoned = true
            throw error
        }
    }

    @Synchronized fun enqueue(key: MaxOutboxKey, intent: MaxOutboxIntent): MaxOutboxRecord =
        enqueueBatch(listOf(key to intent)).single()

    @Synchronized fun enqueueBatch(entries: List<Pair<MaxOutboxKey, MaxOutboxIntent>>): List<MaxOutboxRecord> =
        mutate { core.enqueueBatch(entries) }

    /** Persists PREPARING and its reserved attempt before returning a preparation permit. */
    @Synchronized fun prepare(key: MaxOutboxKey): MaxOutboxRecord? = mutateNullable { core.prepare(key) }

    /** Persists IN_FLIGHT before returning the sole send permit. */
    @Synchronized fun start(key: MaxOutboxKey, epoch: Long, attempt: Long): MaxOutboxRecord? = mutateNullable { core.start(key, epoch, attempt) }
    @Synchronized fun fail(key: MaxOutboxKey, epoch: Long, attempt: Long, knownPreSend: Boolean): Boolean = mutate { core.fail(key, epoch, attempt, knownPreSend) }
    @Synchronized fun failPreparation(key: MaxOutboxKey, epoch: Long, attempt: Long): Boolean = mutate { core.failPreparation(key, epoch, attempt) }
    @Synchronized fun retry(key: MaxOutboxKey, knownPreSendSafety: Boolean): Boolean = mutate { core.retry(key, knownPreSendSafety) }
    @Synchronized fun acknowledge(key: MaxOutboxKey, epoch: Long, attempt: Long, serverId: Long): Boolean = mutate {
        val acknowledged = core.acknowledge(key, epoch, attempt, serverId)
        if (acknowledged) core.pruneAcknowledged(MAX_ACKNOWLEDGED_RECORDS)
        acknowledged
    }
    @Synchronized fun discard(key: MaxOutboxKey): Boolean = mutate { core.discard(key) }
    @Synchronized fun pruneAcknowledged(keep: Int): Int = mutate { core.pruneAcknowledged(keep) }

    @Synchronized fun invalidateAccount(accountId: Long): Long {
        ensureUsable()
        core.quarantine(accountId)
        return try { mutate { core.invalidateAccount(accountId) } }
        catch (error: Throwable) { core.quarantine(accountId); throw error }
    }

    /** Explicit, durably committed local purge is the sole way to reuse this account identity. */
    @Synchronized fun purgeAccount(accountId: Long) {
        ensureUsable()
        val before = core.snapshot()
        val beforeEpochs = core.epochSnapshot()
        core.purgeAccount(accountId)
        try {
            commitCurrent()
            epochs = core.epochSnapshot()
            core.unquarantine(accountId)
        } catch (error: Throwable) {
            core.journalCommit(before, beforeEpochs)
            core.quarantine(accountId)
            throw error
        }
    }

    /** Verified self-authored update; its source epoch is captured by the update subscriber. */
    @Synchronized fun correlate(verifiedSenderAccountId: Long, chatId: Long, cid: Long, serverId: Long, sourceEpoch: Long): Boolean = mutate {
        val acknowledged = core.correlate(verifiedSenderAccountId, chatId, cid, serverId, sourceEpoch)
        if (acknowledged) core.pruneAcknowledged(MAX_ACKNOWLEDGED_RECORDS)
        acknowledged
    }

    @Synchronized fun dispatchable(): List<MaxOutboxRecord> {
        if (poisoned || !initialized) return emptyList()
        return core.snapshot().filter { !core.isQuarantined(it.key.accountId) && it.status == MaxOutboxStatus.QUEUED && it.epoch == (epochs[it.key.accountId] ?: it.epoch) }
    }

    @Synchronized fun get(key: MaxOutboxKey): MaxOutboxRecord? { ensureInitialized(); return core.get(key) }
    @Synchronized fun snapshot(): List<MaxOutboxRecord> { ensureInitialized(); return core.snapshot() }
    @Synchronized fun isStorageUnavailable(): Boolean = poisoned
    @Synchronized fun isUsable(): Boolean = initialized && !poisoned

    private fun <T> mutate(block: () -> T): T {
        ensureUsable()
        val before = core.snapshot()
        val beforeEpochs = epochs
        val result: T
        try {
            result = block()
            commitCurrent()
            epochs = core.epochSnapshot()
            return result
        } catch (error: Throwable) {
            core.journalCommit(before, beforeEpochs)
            throw error
        }
    }

    private fun <T : Any> mutateNullable(block: () -> T?): T? = mutate(block)

    private fun commitCurrent() {
        try { store.save(core.snapshot()) }
        catch (error: Throwable) {
            poisoned = true
            throw StorageCommitFailure()
        }
    }
    private fun ensureInitialized() { check(initialized) { "Outbox journal must be restored before use" } }
    private fun ensureUsable() {
        ensureInitialized()
        check(!poisoned) { "Outbox storage unavailable" }
    }

    private class StorageCommitFailure : IllegalStateException("Outbox storage unavailable")

    private companion object { const val MAX_ACKNOWLEDGED_RECORDS = 64 }
}

/** Narrow injectable durable boundary; production adapter is MaxOutboxStore. */
interface MaxOutboxSnapshotStore {
    fun load(): List<MaxOutboxRecord>
    fun save(records: Collection<MaxOutboxRecord>)
}
