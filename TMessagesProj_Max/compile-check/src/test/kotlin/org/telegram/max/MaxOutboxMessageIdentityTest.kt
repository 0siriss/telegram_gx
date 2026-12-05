package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxOutboxMessageIdentityTest {
    private fun message(id: Long, cid: Long, sender: Long) =
        MaxMessage(id, cid, sender, "text", 1L, null, false)

    @Test fun ownServerMessageMatchesPendingButOtherAuthorDoesNot() {
        val pending = message(0, -123, 7)
        assertTrue(pending.sameAs(message(10, -123, 7)))
        assertTrue(message(10, -123, 7).sameAs(pending))
        assertFalse(pending.sameAs(message(11, -123, 8)))
        assertFalse(pending.sameAs(message(12, -123, 0)))
    }

    @Test fun differentServerIdsDoNotCollapseEvenIfClientIdsMatch() {
        assertFalse(message(10, -123, 7).sameAs(message(11, -123, 7)))
        assertTrue(message(10, -123, 7).sameAs(message(10, 0, 7)))
    }
}
