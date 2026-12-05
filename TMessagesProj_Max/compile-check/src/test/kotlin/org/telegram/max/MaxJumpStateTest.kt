package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxJumpStateTest {
    @Test fun newerRequestMakesOlderCallbacksStale() {
        val state = MaxJumpState()
        val first = state.begin(10)
        val second = state.begin(20)
        assertTrue(second > first)
        assertFalse(state.isCurrent(first))
        assertTrue(state.isCurrent(second))
        state.complete(first)
        assertEquals(20L, state.targetId)
        state.complete(second)
        assertNull(state.targetId)
    }

    @Test fun cancelInvalidatesOutstandingCallbacks() {
        val state = MaxJumpState()
        val token = state.begin(77)
        state.cancel()
        assertNull(state.targetId)
        assertFalse(state.isCurrent(token))
        state.complete(token)
        assertNull(state.targetId)
    }

    @Test fun completingStaleCallbackDoesNotClearNewTarget() {
        val state = MaxJumpState()
        val stale = state.begin(1)
        val current = state.begin(2)
        state.complete(stale)
        assertTrue(state.isCurrent(current))
        assertEquals(2L, state.targetId)
    }
}
