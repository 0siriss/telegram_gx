package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxOutboxCoreTest {
    private fun key(cid: Long = 10) = MaxOutboxKey(1, 0, cid)

    @Test fun restartMakesInFlightUnknownAndNeverDispatchable() {
        val core = MaxOutboxCore()
        val record = core.enqueue(key(), MaxOutboxIntent("hello"))
        val preparation = core.prepare(record.key)!!
        val flight = core.start(record.key, preparation.epoch, preparation.attempt)!!
        core.recoverAfterRestart()
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, core.get(record.key)!!.status)
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, core.get(record.key)!!.status)
        assertFalse(core.retry(record.key, true))
        assertFalse(core.fail(record.key, flight.epoch, flight.attempt, true))
    }

    @Test fun preparationRestartIsSafeAndPreSendRetryCanBeExplicit() {
        val core = MaxOutboxCore()
        val record = core.enqueue(key(), MaxOutboxIntent("x"))
        val preparing = core.prepare(record.key)!!
        assertTrue(core.fail(record.key, preparing.epoch, preparing.attempt, true))
        assertEquals(MaxOutboxStatus.QUEUED, core.get(record.key)!!.status)
        core.recoverAfterRestart()
        core.recoverAfterRestart()
        core.invalidateAccount(1)
        core.unquarantine(1)
        val next = core.prepare(record.key)!!
        val flight = core.start(record.key, next.epoch, next.attempt)!!
        assertTrue(core.fail(record.key, flight.epoch, flight.attempt, true))
        assertEquals(MaxOutboxStatus.RETRYABLE, core.get(record.key)!!.status)
        assertTrue(core.retry(record.key, true))
        assertEquals(MaxOutboxStatus.QUEUED, core.get(record.key)!!.status)
        assertEquals(3L, next.attempt)
    }

    @Test fun ackIsTerminalAgainstFailureAndConflictingServerId() {
        val core = MaxOutboxCore()
        val record = core.enqueue(key(), MaxOutboxIntent("x"))
        val preparation = core.prepare(record.key)!!
        val flight = core.start(record.key, preparation.epoch, preparation.attempt)!!
        assertTrue(core.acknowledge(record.key, flight.epoch, flight.attempt, 99))
        assertFalse(core.fail(record.key, flight.epoch, flight.attempt, false))
        assertFalse(core.acknowledge(record.key, flight.epoch, flight.attempt, 100))
        assertEquals(99L, core.get(record.key)!!.serverId)
    }

    @Test fun attemptEpochAndReloginFencesRejectStaleResults() {
        val core = MaxOutboxCore()
        val record = core.enqueue(key(), MaxOutboxIntent("x"))
        val preparation = core.prepare(record.key)!!
        val flight = core.start(record.key, preparation.epoch, preparation.attempt)!!
        core.invalidateAccount(1)
        assertFalse(core.acknowledge(record.key, flight.epoch, flight.attempt, 99))
        val fresh = core.get(record.key)!!
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, fresh.status)
        assertFalse(core.fail(record.key, fresh.epoch, flight.attempt, false))
    }

    @Test fun duplicateKeysAndInvalidIdentityAreRejectedAndDiscardIsLocalOnly() {
        assertThrows(IllegalArgumentException::class.java) { MaxOutboxKey(0, 2, 3) }
        assertThrows(IllegalArgumentException::class.java) { MaxOutboxKey(1, 2, 0) }
        val core = MaxOutboxCore()
        core.enqueue(key(), MaxOutboxIntent("x"))
        assertThrows(IllegalArgumentException::class.java) { core.enqueue(key(), MaxOutboxIntent("y")) }
        assertTrue(core.discard(key()))
        assertNull(core.get(key()))
    }

    @Test fun batchEnqueueRejectsDuplicatesWithoutPublishingAnyRecord() {
        val core = MaxOutboxCore()
        val first = key(20)
        val second = key(21)
        val created = core.enqueueBatch(listOf(first to MaxOutboxIntent("one"), second to MaxOutboxIntent("two")))
        assertEquals(listOf(first, second), created.map { it.key })
        val third = key(22)
        assertThrows(IllegalArgumentException::class.java) {
            core.enqueueBatch(listOf(third to MaxOutboxIntent("three"), first to MaxOutboxIntent("duplicate")))
        }
        assertNull(core.get(third))
        assertEquals(listOf(first, second), core.snapshot().map { it.key })
    }

    @Test fun selfAuthoredCorrelationRequiresExactAccountChatAndCid() {
        val core = MaxOutboxCore()
        val record = core.enqueue(key(10), MaxOutboxIntent("x"))
        val preparation = core.prepare(record.key)!!
        val flight = core.start(record.key, preparation.epoch, preparation.attempt)!!
        assertFalse(core.correlate(2, 0, 10, 5, flight.epoch))
        assertFalse(core.correlate(1, 1, 10, 5, flight.epoch))
        assertFalse(core.correlate(1, 0, 11, 5, flight.epoch))
        assertTrue(core.correlate(1, 0, 10, 5, flight.epoch))
    }

    @Test fun nestedListsAreCopiedAndRestoredEpochAdvances() {
        val buttons = mutableListOf(MaxOutboxAttachment("FILE", "safe/file"))
        val intent = MaxOutboxIntent("x", attachments = buttons)
        buttons.clear()
        assertEquals(1, intent.attachments.size)
        val core = MaxOutboxCore()
        val persisted = MaxOutboxRecord(key(), intent, epoch = 4)
        core.restore(listOf(persisted))
        val created = core.enqueue(MaxOutboxKey(1, 1, 11), MaxOutboxIntent("new"))
        assertTrue(created.epoch > 4)
        val exposed = core.snapshot()
        assertThrows(UnsupportedOperationException::class.java) {
            (exposed.first().intent.attachments as MutableList<MaxOutboxAttachment>).clear()
        }
        assertEquals(1, core.get(key())!!.intent.attachments.size)
    }

    @Test fun restoredEpochFourInvalidatesOldCorrelationEvenForSameAccount() {
        val core = MaxOutboxCore()
        val k = key()
        core.restore(listOf(MaxOutboxRecord(k, MaxOutboxIntent("x"), MaxOutboxStatus.DELIVERY_UNKNOWN, epoch = 4, attempt = 1)))
        val newEpoch = core.get(k)!!.epoch
        assertFalse(core.correlate(1, 0, 10, 99, 4))
        assertTrue(core.correlate(1, 0, 10, 99, newEpoch))
    }

    @Test fun restoreUsesAccountMaxEpochForEveryRow() {
        val core = MaxOutboxCore()
        val low = MaxOutboxKey(1, 0, 101)
        val high = MaxOutboxKey(1, 0, 102)
        core.restore(listOf(
            MaxOutboxRecord(low, MaxOutboxIntent("low"), epoch = 0),
            MaxOutboxRecord(high, MaxOutboxIntent("high"), epoch = 4),
        ))
        assertEquals(5L, core.get(low)!!.epoch)
        assertEquals(5L, core.get(high)!!.epoch)
        val prep = core.prepare(low)!!
        assertNotNull(core.start(low, prep.epoch, prep.attempt))
    }

    @Test fun stalePrepareCannotUsePreInvalidationEpoch() {
        val core = MaxOutboxCore()
        val record = core.enqueue(key(), MaxOutboxIntent("x"))
        val stale = core.prepare(record.key)!!
        core.invalidateAccount(1)
        assertNull(core.prepare(record.key))
        core.unquarantine(1)
        val fresh = core.prepare(record.key)!!
        assertNull(core.start(record.key, stale.epoch, stale.attempt))
        assertFalse(core.fail(record.key, stale.epoch, stale.attempt, true))
        assertEquals(MaxOutboxStatus.PREPARING, core.get(record.key)!!.status)
        assertEquals(fresh.attempt, core.get(record.key)!!.attempt)
    }

    @Test fun oldPrepareCannotStartNewAttemptAfterKnownSafeRetry() {
        val core = MaxOutboxCore()
        val key = key()
        core.enqueue(key, MaxOutboxIntent("x"))
        val oldPrepare = core.prepare(key)!!
        val oldFlight = core.start(key, oldPrepare.epoch, oldPrepare.attempt)!!
        assertTrue(core.fail(key, oldFlight.epoch, oldFlight.attempt, true))
        assertTrue(core.retry(key, true))
        val newPrepare = core.prepare(key)!!
        assertNull(core.start(key, oldPrepare.epoch, oldPrepare.attempt))
        assertNotNull(core.start(key, newPrepare.epoch, newPrepare.attempt))
    }
}
