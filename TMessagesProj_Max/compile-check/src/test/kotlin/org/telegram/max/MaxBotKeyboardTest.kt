package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxBotKeyboardTest {
    @Test fun parsesInlineButtonsAndKeepsTypesAndStringPayload() {
        val raw = JSONObject().put("_type", "INLINE_KEYBOARD").put("callbackId", "cb-1")
            .put("keyboard", JSONObject().put("buttons", JSONArray().put(JSONArray()
                .put(JSONObject().put("type", "CALLBACK").put("text", "Go").put("payload", "p"))
                .put(JSONObject().put("type", "LINK").put("text", "Site").put("url", "https://example.org"))
                .put(JSONObject().put("type", "WEB_APP").put("text", "App").put("webApp", "https://example.org/app"))
                .put(JSONObject().put("type", "REQUEST_CONTACT").put("text", "Contact").put("contactId", 12)))))
        val parsed = MaxBotKeyboard.parse(raw)!!
        assertEquals("cb-1", parsed.callbackId)
        assertEquals(4, parsed.rows.single().size)
        assertEquals("CALLBACK", parsed.rows[0][0].type)
        assertEquals("p", parsed.rows[0][0].payload)
        assertEquals("LINK", parsed.rows[0][1].type)
        assertEquals("WEB_APP", parsed.rows[0][2].type)
        assertEquals(12L, parsed.rows[0][3].contactId)
    }

    @Test fun rejectsMalformedStructuresAndMissingLabels() {
        assertNull(MaxBotKeyboard.parse(null))
        assertNull(MaxBotKeyboard.parse(JSONObject("{}")))
        assertNull(MaxBotKeyboard.parse(JSONObject("""{"_type":"OTHER","callbackId":"x"}""")))
        assertNull(parseButtons("""[[{"type":"CALLBACK"}]]"""))
        assertNull(parseButtons("""[[{"type":"CALLBACK","text":" "}]]"""))
        assertNull(parseButtons("""[[{"type":"CALLBACK","text":"x","payload":{"bad":1}}]]"""))
        assertNull(parseButtons("""[[{"type":"CALLBACK","text":"x","url":42}]]"""))
    }

    @Test fun clipboardOnlyKeyboardNeedsNoCallbackId() {
        val raw = JSONObject("""{"_type":"INLINE_KEYBOARD","keyboard":{"buttons":[[{"type":"CLIPBOARD","text":"Copy","payload":"value"}]]}}""")
        val keyboard = MaxBotKeyboard.parse(raw)!!
        assertEquals("", keyboard.callbackId)
        assertEquals("value", keyboard.rows.single().single().payload)
    }

    @Test fun enforcesRowButtonAndLabelLimits() {
        val nine = (1..9).joinToString(",") { "{\"type\":\"CALLBACK\",\"text\":\"x\"}" }
        assertNull(parseButtons("[[$nine]]"))
        val twentyOneRows = (1..21).joinToString(",") { "[]" }
        assertNull(parseButtons("[$twentyOneRows]"))
        assertNull(parseButtons("""[[{"type":"CALLBACK","text":"${"x".repeat(257)}"}]]"""))
        assertNotNull(parseButtons("""[[{"type":"CALLBACK","text":"${"x".repeat(256)}"}]]"""))
    }

    @Test fun callbackBodyHasRequiredShapeAndValidatesIdentity() {
        val body = MaxBotKeyboard.callbackPayload(0, 77, "cb", "ok")
        assertEquals(0L, body.getLong("chatId"))
        assertEquals(77L, body.getLong("messageId"))
        assertEquals("cb", body.getString("callbackId"))
        assertEquals("ok", body.getString("payload"))
        assertThrows(IllegalArgumentException::class.java) { MaxBotKeyboard.callbackPayload(1, 0, "cb", null) }
        assertThrows(IllegalArgumentException::class.java) { MaxBotKeyboard.callbackPayload(1, 1, " ", null) }
    }

    @Test fun safeUrlAllowsOnlyHttpAndHttpsAbsoluteHosts() {
        assertEquals("https://example.org/a", MaxBotKeyboard.safeUrl("https://example.org/a"))
        assertEquals("http://example.org", MaxBotKeyboard.safeUrl("http://example.org"))
        listOf("javascript:alert(1)", "file:///etc/passwd", "content://provider/item", "https:///missing", "https://user:pass@example.org", "https://example.org/\n").forEach {
            assertNull(MaxBotKeyboard.safeUrl(it))
        }
    }

    private fun parseButtons(json: String): MaxBotKeyboard? = MaxBotKeyboard.parse(
        JSONObject().put("_type", "INLINE_KEYBOARD").put("callbackId", "c")
            .put("keyboard", JSONObject().put("buttons", JSONArray(json)))
    )
}
