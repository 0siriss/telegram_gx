package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxOutboxJournalTest {
    @Test fun batchEnqueueUsesOneCommitAndRestoresEveryRecord() {
        val store = CountingStore()
        val journal = MaxOutboxJournal(MaxOutboxCore(), store)
        journal.restore()
        store.saves = 0
        val entries = listOf(
            MaxOutboxKey(1, 0, 31) to MaxOutboxIntent("first"),
            MaxOutboxKey(1, 0, 32) to MaxOutboxIntent("second"),
        )
        val created = journal.enqueueBatch(entries)
        assertEquals(1, store.saves)
        assertEquals(entries.map { it.first }, created.map { it.key })
        val reopened = MaxOutboxJournal(MaxOutboxCore(), store)
        reopened.restore()
        assertEquals(created.map { it.key }, reopened.snapshot().map { it.key })
    }

    @Test fun saveThenThrowPoisonsJournalAndPreventsFurtherMutationOrPermit() {
        val store = ThrowAfterSaveStore()
        val core = MaxOutboxCore()
        val journal = MaxOutboxJournal(core, store)
        journal.restore()
        val key = MaxOutboxKey(3, 0, 11)
        journal.enqueue(key, MaxOutboxIntent("hello"))
        val prepared = journal.prepare(key)!!
        store.throwAfterSave = true
        assertThrows(IllegalStateException::class.java) { journal.start(key, prepared.epoch, prepared.attempt) }
        assertTrue(journal.isStorageUnavailable())
        assertFalse(journal.isUsable())
        assertTrue(journal.dispatchable().isEmpty())
        assertThrows(IllegalStateException::class.java) { journal.prepare(key) }
        assertThrows(IllegalStateException::class.java) { journal.retry(key, true) }
        assertThrows(IllegalStateException::class.java) { journal.purgeAccount(3) }
        assertThrows(IllegalStateException::class.java) { journal.restore() }
        store.throwAfterSave = false
        val reopened = MaxOutboxJournal(MaxOutboxCore(), store)
        reopened.restore()
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, reopened.get(key)!!.status)
        assertTrue(reopened.dispatchable().isEmpty())
    }

    @Test fun saveThrowBeforeMutationIsAlsoStickyAndReducerRejectionIsNotStoragePoison() {
        val store = ThrowAfterSaveStore()
        val journal = MaxOutboxJournal(MaxOutboxCore(), store)
        store.throwAfterSave = true
        assertThrows(IllegalStateException::class.java) { journal.restore() }
        assertTrue(journal.isStorageUnavailable())
        assertTrue(journal.dispatchable().isEmpty())
        assertThrows(IllegalStateException::class.java) { journal.restore() }

        val clean = MaxOutboxJournal(MaxOutboxCore(), ThrowAfterSaveStore())
        clean.restore()
        assertNull(clean.prepare(MaxOutboxKey(99, 1, 1)))
        assertFalse(clean.isStorageUnavailable())
    }

    @Test fun freshRestoreConvertsPersistedInFlightToUnknown() {
        val store = ThrowAfterSaveStore()
        val first = MaxOutboxJournal(MaxOutboxCore(), store)
        first.restore()
        val key = MaxOutboxKey(4, -2, 19)
        first.enqueue(key, MaxOutboxIntent("sending"))
        val prep = first.prepare(key)!!
        first.start(key, prep.epoch, prep.attempt)

        val second = MaxOutboxJournal(MaxOutboxCore(), store)
        second.restore()
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, second.get(key)!!.status)
    }

    private class ThrowAfterSaveStore : MaxOutboxSnapshotStore {
        private var disk: List<MaxOutboxRecord> = emptyList()
        var throwAfterSave = false
        override fun load(): List<MaxOutboxRecord> = disk.toList()
        override fun save(records: Collection<MaxOutboxRecord>) {
            disk = records.toList()
            if (throwAfterSave) throw IllegalStateException("simulated uncertain persistence")
        }
    }

    private class CountingStore : MaxOutboxSnapshotStore {
        private var disk: List<MaxOutboxRecord> = emptyList()
        var saves = 0
        override fun load() = disk
        override fun save(records: Collection<MaxOutboxRecord>) {
            saves++
            disk = records.toList()
        }
    }
}
