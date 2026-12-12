package org.telegram.max

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxCallIncomingGateTest {
    @Test fun resolvesConnectionAndJoinedDeviceWithoutAssumingZero() {
        assertEquals(7, MaxCallIncomingGate.device(JSONObject("""{"responderDeviceIdxs":[7,2]}""")))
        assertEquals(4, MaxCallIncomingGate.device(JSONObject("""{"deviceIdx":4}""")))
        assertEquals(0, MaxCallIncomingGate.device(JSONObject()))
        assertEquals(0, MaxCallIncomingGate.device(JSONObject("""{"deviceIdx":-1}""")))
    }

    @Test fun earlyDescriptionSurvivesUntilMediaThenIsConsumedOnce() {
        val gate = MaxCallIncomingGate()
        gate.install(Any())
        gate.remember("offer", "remote-sdp")
        assertEquals("offer" to "remote-sdp", gate.takeDescription())
        assertNull(gate.takeDescription())
    }

    @Test fun normalAndSilentPathsShareSingleReadyAdmission() {
        val gate = MaxCallIncomingGate()
        val socket = Any()
        gate.install(socket)
        assertFalse(gate.admit(socket, false))
        assertTrue(gate.admit(socket, true))
        assertFalse(gate.admit(socket, true))
        gate.close(socket)
        assertFalse(gate.owns(socket))
        assertFalse(gate.admit(socket, true))
    }

    @Test fun staleSocketCannotAcceptOrCloseReplacement() {
        val gate = MaxCallIncomingGate()
        val old = Any()
        val current = Any()
        gate.install(old)
        gate.install(current)
        gate.close(old)
        assertFalse(gate.admit(old, true))
        assertTrue(gate.admit(current, true))
        gate.remember("offer", "old")
        gate.close(current)
        assertNull(gate.takeDescription())
    }

    @Test fun blindFallbackThenNormalReadinessDoesNotAcceptTwice() {
        val gate = MaxCallIncomingGate()
        val socket = Any()
        gate.install(socket)
        // Fallback deliberately admits without constructing media with unknown ICE.
        assertTrue(gate.admit(socket, true))
        assertFalse(gate.admit(socket, true))
        gate.close(socket)
        val replacement = Any()
        gate.install(replacement)
        assertFalse(gate.admit(replacement, false))
        assertTrue(gate.admit(replacement, true))
    }

    @Test fun replacingOwnerDropsPreviousOwnersEarlyDescription() {
        val gate = MaxCallIncomingGate()
        gate.install(Any())
        gate.remember("offer", "previous-owner-sdp")
        gate.install(Any())
        assertNull(gate.takeDescription())
    }

    @Test fun routeUpdatesPreserveKnownDeviceWhenAbsentOrInvalid() {
        assertEquals(9, MaxCallIncomingGate.updatedDevice(JSONObject(), 9))
        assertEquals(9, MaxCallIncomingGate.updatedDevice(JSONObject("""{"deviceIdx":-1}"""), 9))
        assertEquals(9, MaxCallIncomingGate.updatedDevice(JSONObject("""{"deviceIdx":"4"}"""), 9))
        assertEquals(9, MaxCallIncomingGate.updatedDevice(JSONObject("""{"responderDeviceIdxs":[]}"""), 9))
        assertEquals(4, MaxCallIncomingGate.updatedDevice(JSONObject("""{"deviceIdx":4}"""), 9))
        assertEquals(7, MaxCallIncomingGate.updatedDevice(JSONObject("""{"responderDeviceIdxs":[7]}"""), 9))
    }
}
