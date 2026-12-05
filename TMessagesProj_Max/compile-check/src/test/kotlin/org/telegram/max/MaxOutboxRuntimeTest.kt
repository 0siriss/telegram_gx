package org.telegram.max

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class MaxOutboxRuntimeTest {
    private class MemoryStore : MaxOutboxSnapshotStore {
        var rows = emptyList<MaxOutboxRecord>()
        var failSave = false
        var beforeFail: (() -> Unit)? = null
        var saves = 0
        @Synchronized override fun load() = rows
        @Synchronized override fun save(records: Collection<MaxOutboxRecord>) {
            saves++
            beforeFail?.invoke()
            if (failSave) throw IllegalStateException("disk failure")
            rows = records.toList()
        }
    }

    private class Harness(
        account: Long = 7,
        epoch: Long = 0,
        store: MemoryStore = MemoryStore(),
        admission: () -> Boolean = { true },
        send: (MaxOutboxRecord, () -> Boolean) -> MaxOutboxTransport.Result,
    ) {
        val store = store
        val journal = MaxOutboxJournal(MaxOutboxCore(), store)
        val runtime = MaxOutboxRuntime(UUID.randomUUID().toString(), account, epoch, journal,
            object : MaxOutboxTransport { override fun send(record: MaxOutboxRecord, finalAdmission: () -> Boolean) = send(record, finalAdmission) }, admission)
        fun start() = runtime.restoreOnce()
        fun enqueue(cid: Long = 10) = runtime.enqueue(MaxOutboxKey(7, 2, cid), MaxOutboxIntent("hello"))
    }

    @Test fun persistsInFlightBeforeTransportAndTimeoutIsUnknownWithoutAutomaticReplay() {
        var sent = 0
        lateinit var harness: Harness
        harness = Harness(send = { _, admit ->
            assertEquals(MaxOutboxStatus.IN_FLIGHT, harness.store.rows.single().status)
            assertTrue(admit())
            sent++
            MaxOutboxTransport.Result(rpcAdmitted = true)
        })
        harness.start(); val row = harness.enqueue()
        assertTrue(harness.runtime.dispatch(row.key))
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, harness.runtime.snapshot().single().status)
        assertFalse(harness.runtime.dispatch(row.key))
        assertEquals(1, sent)
    }

    @Test fun denialBeforeAdmissionIsExplicitlyRetryable() {
        var allow = false
        val harness = Harness(admission = { allow }, send = { _, admit ->
            if (!admit()) MaxOutboxTransport.Result(false) else MaxOutboxTransport.Result(true)
        })
        harness.start(); val row = harness.enqueue()
        assertFalse(harness.runtime.dispatch(row.key))
        assertEquals(MaxOutboxStatus.RETRYABLE, harness.runtime.snapshot().single().status)
        assertTrue(harness.runtime.retryPreSend(row.key))
        allow = true
        assertTrue(harness.runtime.dispatch(row.key))
    }

    @Test fun batchEnqueueValidatesCapacityBeforeSingleDurableCommit() {
        val store = MemoryStore()
        val harness = Harness(store = store, send = { _, _ -> MaxOutboxTransport.Result(false) })
        harness.start()
        store.saves = 0
        val entries = listOf(
            MaxOutboxKey(7, 2, 20) to MaxOutboxIntent("first"),
            MaxOutboxKey(7, 2, 21) to MaxOutboxIntent("second"),
        )
        val records = harness.runtime.enqueueBatch(entries)
        assertEquals(1, store.saves)
        assertEquals(entries.map { it.first }, records.map { it.key })
        assertEquals(2, harness.runtime.snapshot().size)

        store.saves = 0
        assertTrue(runCatching {
            harness.runtime.enqueueBatch(listOf(
                MaxOutboxKey(7, 2, 22) to MaxOutboxIntent("new"),
                entries.first(),
            ))
        }.isFailure)
        assertEquals(0, store.saves)
        assertNull(harness.runtime.snapshot().firstOrNull { it.key.cid == 22L })

        val tooMany = (0..256).map { index ->
            MaxOutboxKey(7, 2, 1000L + index) to MaxOutboxIntent("x")
        }
        assertTrue(runCatching { harness.runtime.enqueueBatch(tooMany) }.isFailure)
        assertEquals(2, harness.runtime.snapshot().size)
    }

    @Test fun explicitServerRejectionCanBeRetriedButMalformedRejectionPoisonsRuntime() {
        val rejected = Harness(send = { _, admit ->
            assertTrue(admit())
            MaxOutboxTransport.Result(rpcAdmitted = true, rejectedBeforeDelivery = true)
        })
        rejected.start()
        val row = rejected.enqueue()
        assertTrue(rejected.runtime.dispatch(row.key))
        assertEquals(MaxOutboxStatus.RETRYABLE, rejected.runtime.snapshot().single().status)
        assertTrue(rejected.runtime.retryPreSend(row.key))

        val malformed = Harness(send = { _, _ ->
            MaxOutboxTransport.Result(rpcAdmitted = false, rejectedBeforeDelivery = true)
        })
        malformed.start()
        val malformedRow = malformed.enqueue()
        assertTrue(runCatching { malformed.runtime.dispatch(malformedRow.key) }.isFailure)
        assertEquals(MaxOutboxStatus.IN_FLIGHT, malformed.store.rows.single().status)
        assertTrue(runCatching { malformed.runtime.enqueue(MaxOutboxKey(7, 2, 11), MaxOutboxIntent("x")) }.isFailure)
    }

    @Test fun consumedPermitWithTransportAdmissionFlagFalseRemainsUnknown() {
        val harness = Harness(send = { _, admit ->
            assertTrue(admit())
            MaxOutboxTransport.Result(rpcAdmitted = false)
        })
        harness.start(); val row = harness.enqueue()
        assertTrue(harness.runtime.dispatch(row.key))
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, harness.runtime.snapshot().single().status)
        assertFalse(harness.runtime.retryPreSend(row.key))
    }

    @Test fun restoreOwnerMismatchPoisonsAdapter() {
        val store = MemoryStore()
        val other = MaxOutboxJournal(MaxOutboxCore(), store)
        other.restore()
        other.enqueue(MaxOutboxKey(8, 2, 10), MaxOutboxIntent("other account"))
        val harness = Harness(store = store, send = { _, admit -> if (admit()) fail("Must not send"); MaxOutboxTransport.Result(false) })
        assertTrue(runCatching { harness.start() }.isFailure)
        assertTrue(runCatching { harness.runtime.enqueue(MaxOutboxKey(7, 2, 11), MaxOutboxIntent("x")) }.isFailure)
    }

    @Test fun failedConcurrentJournalMutationFencesTransportPermit() {
        val store = MemoryStore()
        var rpcCount = 0
        val permitEntered = CountDownLatch(1)
        val releaseTransport = CountDownLatch(1)
        val transport = object : MaxOutboxTransport {
            override fun send(record: MaxOutboxRecord, finalAdmission: () -> Boolean): MaxOutboxTransport.Result {
                permitEntered.countDown()
                check(releaseTransport.await(5, TimeUnit.SECONDS))
                if (finalAdmission()) rpcCount++
                return MaxOutboxTransport.Result(rpcCount > 0)
            }
        }
        val runtime = MaxOutboxRuntime(UUID.randomUUID().toString(), 7, 0, MaxOutboxJournal(MaxOutboxCore(), store), transport, runtimeAdmission = { true })
        runtime.restoreOnce()
        val row = runtime.enqueue(MaxOutboxKey(7, 2, 10), MaxOutboxIntent("hello"))
        val dispatch = Thread { runCatching { runtime.dispatch(row.key) } }.apply { start() }
        assertTrue(permitEntered.await(5, TimeUnit.SECONDS))

        val saveEntered = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        store.beforeFail = { saveEntered.countDown(); check(releaseSave.await(5, TimeUnit.SECONDS)) }
        store.failSave = true
        val mutation = Thread { runCatching { runtime.enqueue(MaxOutboxKey(7, 2, 11), MaxOutboxIntent("other")) } }.apply { start() }
        assertTrue(saveEntered.await(5, TimeUnit.SECONDS))
        releaseSave.countDown()
        mutation.join(5000)
        releaseTransport.countDown()
        dispatch.join(5000)
        assertFalse(dispatch.isAlive)
        assertEquals(0, rpcCount)
    }

    @Test fun acknowledgedResultCannotBeOverwrittenByLateFailure() {
        lateinit var harness: Harness
        harness = Harness(send = { record, admit ->
            assertTrue(admit())
            harness.runtime.correlateVerifiedSelf(7, 2, record.key.cid, 99, 0)
            MaxOutboxTransport.Result(rpcAdmitted = true)
        })
        harness.start(); val row = harness.enqueue()
        assertTrue(harness.runtime.dispatch(row.key))
        assertEquals(MaxOutboxStatus.ACKNOWLEDGED, harness.runtime.snapshot().single().status)
        assertEquals(99L, harness.runtime.snapshot().single().serverId)
    }

    @Test fun closeAndStoragePoisonPreventAdmission() {
        var admitted = 0
        val closeHarness = Harness(send = { _, admit ->
            assertFalse(admit()); MaxOutboxTransport.Result(false)
        })
        closeHarness.start(); val closedRow = closeHarness.enqueue(); closeHarness.runtime.close()
        assertTrue(runCatching { closeHarness.runtime.dispatch(closedRow.key) }.isFailure)

        val store = MemoryStore()
        val poisonHarness = Harness(store = store, send = { _, admit -> if (admit()) admitted++; MaxOutboxTransport.Result(false) })
        poisonHarness.start(); val row = poisonHarness.enqueue()
        store.failSave = true
        assertTrue(runCatching { poisonHarness.runtime.dispatch(row.key) }.isFailure)
        assertEquals(0, admitted)
    }

    @Test fun clientOwnershipEpochIsIndependentOfRestoredJournalEpoch() {
        val store = MemoryStore()
        val first = Harness(store = store, send = { _, _ -> MaxOutboxTransport.Result(false) })
        first.start()
        first.enqueue()
        val reopened = Harness(epoch = 42, store = store, send = { _, admit ->
            assertTrue(admit())
            MaxOutboxTransport.Result(true, 99)
        })
        reopened.start()
        val row = reopened.enqueue(11)
        assertNotEquals(42L, row.epoch)
        assertTrue(reopened.runtime.dispatch(row.key))
        assertEquals(MaxOutboxStatus.ACKNOWLEDGED, reopened.runtime.snapshot().first { it.key == row.key }.status)
    }

    @Test fun ownerIdentityAndCorrelationAreFenced() {
        val harness = Harness(send = { _, _ -> MaxOutboxTransport.Result(false) })
        harness.start(); val row = harness.enqueue()
        assertTrue(runCatching { harness.runtime.enqueue(MaxOutboxKey(8, 2, 11), MaxOutboxIntent("x")) }.isFailure)
        assertFalse(harness.runtime.correlateVerifiedSelf(8, 2, row.key.cid, 99, 0))
        assertFalse(harness.runtime.correlateVerifiedSelf(7, 2, row.key.cid, 99, 1))
    }

    @Test fun ownershipLostDuringRpcDoesNotPersistAcknowledgementOrAllowReplay() {
        var allow = true
        var sent = 0
        val store = MemoryStore()
        val harness = Harness(store = store, admission = { allow }, send = { _, admit ->
            assertTrue(admit())
            sent++
            allow = false
            MaxOutboxTransport.Result(true, 99)
        })
        harness.start(); val row = harness.enqueue()
        assertFalse(harness.runtime.dispatch(row.key))
        assertEquals(MaxOutboxStatus.IN_FLIGHT, store.rows.single().status)
        assertNull(store.rows.single().serverId)
        assertFalse(harness.runtime.correlateVerifiedSelf(7, 2, row.key.cid, 99, 0))
        assertFalse(harness.runtime.dispatch(row.key))
        harness.runtime.close()

        val reopened = Harness(store = store, send = { _, _ -> fail("Unknown delivery must not replay"); MaxOutboxTransport.Result(false) })
        assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, reopened.start().single().status)
        assertFalse(reopened.runtime.dispatch(row.key))
        assertEquals(1, sent)
    }

    @Test fun transportPermitIsSingleUseAndSealedAfterTransportReturns() {
        lateinit var retained: () -> Boolean
        val harness = Harness(send = { _, admit ->
            retained = admit
            assertTrue(admit())
            assertFalse(admit())
            MaxOutboxTransport.Result(true)
        })
        harness.start(); val row = harness.enqueue()
        assertTrue(harness.runtime.dispatch(row.key))
        assertFalse(retained())

        val denied = Harness(send = { _, admit -> retained = admit; MaxOutboxTransport.Result(false) })
        denied.start(); val deniedRow = denied.enqueue()
        assertFalse(denied.runtime.dispatch(deniedRow.key))
        assertFalse(retained())
    }

    @Test fun acknowledgedResponseWaitsForConcurrentEnqueueCommit() {
        val store = MemoryStore()
        val rpcEntered = CountDownLatch(1)
        val returnAck = CountDownLatch(1)
        val saveEntered = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        val harness = Harness(store = store, send = { _, admit ->
            check(admit())
            rpcEntered.countDown()
            check(returnAck.await(5, TimeUnit.SECONDS))
            MaxOutboxTransport.Result(true, 99)
        })
        harness.start(); val row = harness.enqueue()
        val dispatchResult = java.util.concurrent.FutureTask { harness.runtime.dispatch(row.key) }
        val dispatch = Thread(dispatchResult).apply { start() }
        assertTrue(rpcEntered.await(5, TimeUnit.SECONDS))
        store.beforeFail = {
            saveEntered.countDown()
            check(releaseSave.await(5, TimeUnit.SECONDS))
        }
        val enqueueResult = java.util.concurrent.FutureTask { harness.enqueue(11) }
        val enqueue = Thread(enqueueResult).apply { start() }
        try {
            assertTrue(saveEntered.await(5, TimeUnit.SECONDS))
            returnAck.countDown()
        } finally {
            releaseSave.countDown()
        }
        enqueueResult.get(5, TimeUnit.SECONDS)
        assertTrue(dispatchResult.get(5, TimeUnit.SECONDS))
        enqueue.join(5000); dispatch.join(5000)
        assertEquals(MaxOutboxStatus.ACKNOWLEDGED, harness.runtime.snapshot().first { it.key == row.key }.status)
    }

    @Test fun correlationUsesClientEpochIndependentlyOfRestoredJournalEpoch() {
        val store = MemoryStore()
        val first = Harness(store = store, send = { _, _ -> MaxOutboxTransport.Result(false) })
        first.start(); val row = first.enqueue()
        val reopened = Harness(epoch = 42, store = store, send = { _, _ -> MaxOutboxTransport.Result(false) })
        assertNotEquals(42L, reopened.start().single().epoch)
        assertFalse(reopened.runtime.correlateVerifiedSelf(7, 2, row.key.cid, 99, 0))
        assertTrue(reopened.runtime.correlateVerifiedSelf(7, 2, row.key.cid, 99, 42))
        assertEquals(MaxOutboxStatus.ACKNOWLEDGED, reopened.runtime.snapshot().single().status)
    }
}
