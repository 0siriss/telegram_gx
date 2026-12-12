package org.telegram.max

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxComplaintTest {
    @Test fun userContractOmitsParent() {
        val payload = MaxComplaint.Target(6, 42).payload(7)
        assertEquals(6, payload.getInt("typeId"))
        assertEquals(42L, payload.getJSONArray("ids").getLong(0))
        assertEquals(7, payload.getInt("reasonId"))
        assertFalse(payload.has("parentId"))
    }

    @Test fun messageContractsIncludeChatEvenSavedIdZero() {
        for (type in 3..5) {
            val payload = MaxComplaint.Target(type, 123, 0).payload(7)
            assertEquals(type, payload.getInt("typeId"))
            assertEquals(0L, payload.getLong("parentId"))
        }
    }

    @Test fun reasonsAreTargetSpecificAndValidated() {
        val raw = JSONObject("""{"complains":[{"typeId":6,"reasons":[{"reasonId":8,"reasonTitle":"Spam"},{"reasonId":0,"reasonTitle":"Invalid"},{"reasonId":9,"reasonTitle":" "}]}]}""")
        assertEquals(listOf(MaxComplaint.Reason(8, "Spam")), MaxComplaint.reasons(raw, 6))
        assertTrue(MaxComplaint.reasons(raw, 3).isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun localMessageRejected() { MaxComplaint.Target(3, -1, 42) }

    @Test(expected = IllegalArgumentException::class)
    fun messageRequiresParent() { MaxComplaint.Target(3, 42) }

    @Test(expected = IllegalArgumentException::class)
    fun userMustNotHaveParent() { MaxComplaint.Target(6, 42, 123) }

    @Test(expected = IllegalArgumentException::class)
    fun zeroReasonRejected() { MaxComplaint.Target(6, 42).payload(0) }

    @Test(expected = IllegalArgumentException::class)
    fun unconfirmedTargetTypeRejected() { MaxComplaint.Target(7, 42) }

    @Test(expected = IllegalArgumentException::class)
    fun zeroUserRejected() { MaxComplaint.Target(6, 0) }
}
