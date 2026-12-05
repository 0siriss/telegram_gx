package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxMessageFeaturesTest {
    @Test fun keyboardIsPreservedWithoutBecomingMediaPreview() {
        val raw = base().put("attaches", JSONArray().put(JSONObject()
            .put("_type", "INLINE_KEYBOARD").put("callbackId", "callback")
            .put("keyboard", JSONObject().put("buttons", JSONArray()))))
        val message = MaxMessage.parse(raw)!!
        assertEquals("callback", message.inlineKeyboard!!.getString("callbackId"))
        assertTrue(message.attaches.isEmpty())
        assertNull(message.attachLabel)
        assertEquals("text", message.displayText)
    }

    @Test fun entitiesAndScheduleSurviveParsingAndTextCopy() {
        val raw = base().put("elements", JSONArray().put(JSONObject()
            .put("type", "USER_MENTION").put("from", 0).put("length", 4).put("entityId", 7L)))
            .put("delayedAttributes", JSONObject().put("timeToFire", 1_800_000_000_000L))
        val message = MaxMessage.parse(raw)!!
        assertEquals(1_800_000_000_000L, message.scheduledAt)
        val copy = message.withText("edited")
        assertEquals(7L, copy.elements.getJSONObject(0).getLong("entityId"))
        message.elements.getJSONObject(0).put("entityId", 99L)
        assertEquals(7L, copy.elements.getJSONObject(0).getLong("entityId"))
    }

    private fun base() = JSONObject().put("id", 123L).put("cid", -4L)
        .put("sender", 2L).put("time", 12345L).put("text", "text")
}
