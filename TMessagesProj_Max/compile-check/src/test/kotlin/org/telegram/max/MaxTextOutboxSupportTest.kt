package org.telegram.max

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxTextOutboxSupportTest {
    @Test fun scheduledReplyKeepsTimeAndRejectsConflictingSchedule() {
        val key = MaxOutboxKey(7, 42, -100)
        val row = MaxOutboxRecord(key, MaxOutboxIntent("later", replyId = 90, scheduledAt = 2000))
        val ack = JSONObject().put("id", "101")
        val message = MaxTextOutboxSupport.normalizeRpcAck(ack, row, 7, 1000)!!
        assertEquals(2000L, message.scheduledAt)
        assertEquals(90L, message.reply!!.messageId)
        assertNull(MaxTextOutboxSupport.normalizeRpcAck(JSONObject(ack.toString())
            .put("delayedAttributes", JSONObject().put("timeToFire", 2200)), row, 7, 1000))
        assertNull(MaxTextOutboxSupport.normalizeRpcAck(JSONObject(ack.toString())
            .put("delayedAttributes", JSONObject.NULL), row, 7, 1000))
        val ordinary = MaxOutboxRecord(key, MaxOutboxIntent("now"))
        assertNull(MaxTextOutboxSupport.normalizeRpcAck(JSONObject(ack.toString())
            .put("delayedAttributes", JSONObject().put("timeToFire", 2000)), ordinary, 7, 1000))
    }

    @Test fun directReplyAcceptsIdOnlyButRejectsConflictingIdentity() {
        val row = MaxOutboxRecord(MaxOutboxKey(7, 42, -100), MaxOutboxIntent("hello", replyId = 90))
        val ack = JSONObject().put("id", "101")
        val message = MaxTextOutboxSupport.normalizeRpcAck(ack, row, 7, 1000)!!
        assertEquals(101L, message.id)
        assertEquals(7L, message.senderId)
        assertEquals(-100L, message.cid)
        assertEquals(90L, message.reply!!.messageId)
        for ((key, value) in listOf("sender" to 8, "chatId" to 43, "cid" to -99)) {
            assertNull(MaxTextOutboxSupport.normalizeRpcAck(JSONObject(ack.toString()).put(key, value), row, 7, 1000))
        }
    }
}
