package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxAuthOwnershipTest {
    @Test fun migrationIsDurableAndRequiresRealServerIdentity() {
        val disk = FakeDisk().apply { legacy = "old-token" }
        val owner = owner(disk)
        assertEquals(MaxAuthOwnershipPhase.MIGRATED, owner.initialize().phase)
        assertTrue(owner.view().canReconnect)
        assertTrue(owner.reconnectCredentials() is MaxAuthSnapshot.MigratedToken)
        val ticket = owner.beginSession(1)
        assertTrue(owner.confirmMigration(ticket, 1, 12, "rotated"))
        val auth = owner.current() as MaxAuthSnapshot.Active
        assertEquals(12L, auth.accountId)
        assertEquals("ns-1", auth.namespace)
        assertFalse(owner.view().queueEligible)
        assertEquals(auth.accountId, (disk.auth as MaxAuthSnapshot.Active).accountId)
        assertEquals(auth.namespace, (disk.auth as MaxAuthSnapshot.Active).namespace)
    }

    @Test fun firstRunSignedOutAndMigrationCommitFailureAreDurableOrBlocked() {
        val empty = FakeDisk()
        assertEquals(MaxAuthOwnershipPhase.SIGNED_OUT, owner(empty).initialize().phase)
        assertEquals(MaxAuthSnapshot.SignedOut, empty.auth)
        val failing = FakeDisk().apply { legacy = "legacy"; fail = "auth-write" }
        assertEquals(MaxAuthOwnershipPhase.BLOCKED, owner(failing).initialize().phase)
        assertFalse(owner(FakeDisk().apply { authReadError = true; legacy = "no-fallback" }).initialize().canReconnect)
    }

    @Test fun restartRecoveryOnlyBlocksQueueNotReconnectAndRead() {
        val disk = FakeDisk().apply { auth = MaxAuthSnapshot.Active("old", 4, "stable"); marker = true }
        val owner = owner(disk)
        assertEquals(MaxAuthOwnershipPhase.RECOVERY_REQUIRED, owner.initialize().phase)
        assertFalse(owner.view().queueEligible)
        assertEquals(4L, (owner.reconnectCredentials() as MaxAuthSnapshot.Active).accountId)
        val ticket = owner.beginSession(8)
        assertTrue(owner.confirmReconnect(ticket, 8, 4, "new"))
        assertEquals("stable", (owner.current() as MaxAuthSnapshot.Active).namespace)
        assertTrue(owner.view().canReconnect)
        assertFalse(owner.view().queueEligible)
        assertEquals("new", (disk.auth as MaxAuthSnapshot.Active).token)
        assertFalse(owner.accepts(ticket, 8))
    }

    @Test fun onlyConfirmedReconnectCanConfirmRecoveryForCurrentPhysicalSession() {
        val disk = FakeDisk().apply { auth = MaxAuthSnapshot.Active("t", 2, "ns"); marker = true }
        val owner = owner(disk)
        owner.initialize()
        val unconfirmed = owner.beginSession(11)
        assertFalse(owner.confirmRecovery(unconfirmed, 11))
        assertTrue(owner.confirmReconnect(unconfirmed, 11, 2, "t2"))
        assertTrue(owner.confirmRecovery(unconfirmed, 11))
        assertTrue(owner.view().queueEligible)
        assertTrue(disk.marker)
    }

    @Test fun latestPhysicalSessionInvalidatesOldTickets() {
        val owner = owner(FakeDisk())
        owner.initialize()
        val oldTicket = owner.beginSession(1)
        val newTicket = owner.beginSession(2)
        assertFalse(owner.confirmLogin(oldTicket, 1, 3, "old"))
        assertTrue(owner.confirmLogin(newTicket, 2, 3, "new"))
        assertFalse(owner.accepts(oldTicket, 1))
    }

    @Test fun newerAuthExchangeOnSameSocketFencesLateOlderResponseAndKeepsConfirmedProof() {
        val owner = owner(FakeDisk().apply { auth = MaxAuthSnapshot.Active("initial", 6, "stable") })
        owner.initialize()
        val first = owner.beginSession(33)
        val second = owner.beginSession(33)
        assertFalse(owner.confirmReconnect(first, 33, 6, "late-old"))
        assertTrue(owner.confirmReconnect(second, 33, 6, "current"))
        assertEquals("current", (owner.current() as MaxAuthSnapshot.Active).token)
        assertTrue(owner.confirmRecovery(second, 33).not()) // no prior-run recovery marker
        assertTrue(owner.view().canReconnect)
    }

    @Test fun freshLoginArmsQueueAndSameAccountReloginGetsNewNamespace() {
        val disk = FakeDisk()
        val owner = owner(disk)
        owner.initialize()
        assertTrue(owner.confirmLogin(owner.beginSession(1), 1, 5, "a"))
        assertFalse(owner.view().queueEligible)
        assertTrue(owner.armQueue())
        assertTrue(owner.view().queueEligible)
        val oldNamespace = (owner.current() as MaxAuthSnapshot.Active).namespace
        assertTrue(owner.logout())
        assertTrue(owner.confirmLogin(owner.beginSession(2), 2, 5, "b"))
        assertNotEquals(oldNamespace, (owner.current() as MaxAuthSnapshot.Active).namespace)
        assertFalse(owner.view().queueEligible)
        assertTrue(owner.armQueue())
    }

    @Test fun reconnectTokenRotationPreservesQueueEligibilityAndGeneration() {
        val disk = FakeDisk()
        val owner = owner(disk)
        owner.initialize()
        owner.confirmLogin(owner.beginSession(1), 1, 1, "a")
        owner.armQueue()
        val generation = owner.view().authGeneration
        val ticket = owner.beginSession(2)
        assertTrue(owner.confirmReconnect(ticket, 2, 1, "b"))
        assertEquals(generation, owner.view().authGeneration)
        assertTrue(owner.view().queueEligible)
        assertEquals("b", (owner.current() as MaxAuthSnapshot.Active).token)
    }

    @Test fun currentReconnectWithDifferentAccountFailsClosedButStaleTicketDoesNot() {
        val owner = owner(FakeDisk())
        owner.initialize()
        assertTrue(owner.confirmLogin(owner.beginSession(1), 1, 21, "a"))

        val stale = owner.beginSession(2)
        val current = owner.beginSession(2)
        assertFalse(owner.confirmReconnect(stale, 2, 99, "wrong"))
        assertEquals(MaxAuthOwnershipPhase.ACTIVE, owner.view().phase)
        assertTrue(owner.view().canReconnect)

        assertFalse(owner.confirmReconnect(current, 2, 99, "wrong"))
        assertEquals(MaxAuthOwnershipPhase.BLOCKED, owner.view().phase)
        assertFalse(owner.view().canReconnect)
        assertFalse(owner.view().queueEligible)
        assertNull(owner.reconnectCredentials())
        assertTrue(owner.completeRetirement())
        assertEquals(MaxAuthOwnershipPhase.SIGNED_OUT, owner.view().phase)
    }

    @Test fun newPhysicalSessionClosesQueueUntilConfirmedButPreservesConsent() {
        val owner = owner(FakeDisk())
        owner.initialize()
        val loginTicket = owner.beginSession(1)
        assertTrue(owner.confirmLogin(loginTicket, 1, 7, "a"))
        assertTrue(owner.armQueue())
        assertTrue(owner.view().queueEligible)
        val reconnectTicket = owner.beginSession(2)
        assertFalse(owner.view().queueEligible)
        assertTrue(owner.confirmReconnect(reconnectTicket, 2, 7))
        assertTrue(owner.view().queueEligible)
        assertFalse(owner.accepts(loginTicket, 1))
    }

    @Test fun markerFailureBlocksAndUncertainAuthWriteNeverRestoresEligibility() {
        val disk = FakeDisk()
        val owner = owner(disk)
        owner.initialize()
        owner.confirmLogin(owner.beginSession(1), 1, 2, "a")
        disk.fail = "marker-write"
        assertFalse(owner.armQueue())
        assertFalse(owner.view().queueEligible)

        val disk2 = FakeDisk()
        val owner2 = owner(disk2)
        owner2.initialize()
        owner2.confirmLogin(owner2.beginSession(1), 1, 2, "a")
        owner2.armQueue()
        val ticket = owner2.beginSession(2)
        disk2.fail = "auth-write"
        assertFalse(owner2.confirmReconnect(ticket, 2, 2, "rotated"))
        assertFalse(owner2.view().queueEligible)
        assertNull(owner2.reconnectCredentials())

        val disk3 = FakeDisk()
        val owner3 = owner(disk3)
        owner3.initialize()
        owner3.confirmLogin(owner3.beginSession(1), 1, 2, "a")
        owner3.armQueue()
        val ticket3 = owner3.beginSession(2)
        disk3.uncertainWriteAuth = true
        assertFalse(owner3.confirmReconnect(ticket3, 2, 2, "uncertain"))
        assertEquals("uncertain", (disk3.auth as MaxAuthSnapshot.Active).token)
        assertFalse(owner3.view().queueEligible)
        assertNull(owner3.reconnectCredentials())
    }

    @Test fun retirementAlwaysInvalidatesRuntimeAndOnlyExplicitResetReopens() {
        listOf("veto-write", "auth-write", "marker-delete", "veto-delete").forEach { point ->
            val disk = FakeDisk()
            val owner = owner(disk)
            owner.initialize()
            owner.confirmLogin(owner.beginSession(1), 1, 7, "secret")
            owner.armQueue()
            val old = owner.beginSession(2)
            disk.fail = point
        assertFalse(owner.completeRetirement())
            assertFalse(owner.accepts(old, 2))
            assertFalse(owner.view().queueEligible)
        assertFalse(owner.view().canReconnect)
            disk.fail = null
            assertTrue(owner.completeRetirement())
            assertEquals(MaxAuthOwnershipPhase.SIGNED_OUT, owner.view().phase)
            assertTrue(owner.confirmLogin(owner.beginSession(3), 3, 7, "fresh"))
        }
    }

    @Test fun successfulLoginCanArmQueueAndReconnectAfterArmPreservesEligibility() {
        val disk = FakeDisk()
        val owner = owner(disk)
        owner.initialize()
        val ticket = owner.beginSession(20)
        assertTrue(owner.confirmLogin(ticket, 20, 3, "one"))
        assertTrue(owner.armQueue())
        assertTrue(owner.view().queueEligible)
        val generation = owner.view().authGeneration
        val reconnectTicket = owner.beginSession(20)
        assertTrue(owner.confirmReconnect(reconnectTicket, 20, 3, "two"))
        assertTrue(owner.view().queueEligible)
        assertEquals(generation, owner.view().authGeneration)
    }

    @Test fun orphanArtifactsFailNormalStartupButExplicitResetIsAvailable() {
        val disk = FakeDisk().apply { orphan = true }
        val owner = owner(disk)
        assertEquals(MaxAuthOwnershipPhase.BLOCKED, owner.initialize().phase)
        assertNull(owner.reconnectCredentials())
        assertTrue(owner.completeRetirement())
        assertEquals(MaxAuthSnapshot.SignedOut, disk.auth)
        assertFalse(disk.orphan)
    }

    @Test fun snapshotDiagnosticsRedactTokensAndNamespaces() {
        assertFalse(MaxAuthSnapshot.Active("secret-token", 1, "secret-namespace").toString().contains("secret"))
        assertFalse(MaxAuthSnapshot.MigratedToken("secret-token").toString().contains("secret"))
    }

    private fun owner(disk: FakeDisk) = MaxAuthOwnership(disk) { "ns-${disk.namespace++}" }

    private class FakeDisk : MaxAuthOwnershipBackend {
        var auth: MaxAuthSnapshot? = null
        var marker = false
        var veto = false
        var legacy: String? = null
        var fail: String? = null
        var authReadError = false
        var orphan = false
        var writeAuthUncertain = false
        var uncertainWriteAuth = false
        var namespace = 1
        override fun readAuth(): MaxAuthSnapshot? { if (authReadError || orphan) error("auth corrupt/orphan") ; return auth }
        override fun writeAuth(snapshot: MaxAuthSnapshot) { trip("auth-write"); auth = snapshot; if (writeAuthUncertain || uncertainWriteAuth) error("uncertain auth write") }
        override fun readRunMarker() = marker
        override fun writeRunMarker() { trip("marker-write"); marker = true }
        override fun deleteRunMarker() { trip("marker-delete"); marker = false }
        override fun readRetirementVeto() = veto
        override fun writeRetirementVeto() { trip("veto-write"); veto = true }
        override fun deleteRetirementVeto() { trip("veto-delete"); veto = false }
        override fun readLegacyToken() = legacy
        override fun resetToSignedOut() {
            writeRetirementVeto()
            writeAuth(MaxAuthSnapshot.SignedOut)
            orphan = false
            deleteRunMarker()
            deleteRetirementVeto()
        }
        private fun trip(point: String) { if (fail == point) { fail = null; error("injected $point") } }
    }
}
