package org.telegram.max

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxWebAppProtocolTest {
    @Test fun openAppOnlyKeyboardAcceptsDecimalContactId() {
        val raw = JSONObject("""{"_type":"INLINE_KEYBOARD","keyboard":{"buttons":[[{"type":"OPEN_APP","text":"Open","contactId":"9007199254740993"}]]}}""")
        val keyboard = requireNotNull(MaxBotKeyboard.parse(raw))
        assertEquals(9007199254740993L, keyboard.rows.single().single().contactId)
    }

    @Test fun startParameterUsesPayloadThenMetadataAndPreservesSpaces() {
        val button = MaxBotKeyboard.Button("OPEN_APP", "Open", contactId = 42,
            webApp = "https://example.org?startapp=a%20b&chat_id=-9")
        assertEquals("a b", MaxWebAppProtocol.startParam(button, -9))
        assertEquals(" value ", MaxWebAppProtocol.startParam(button.copy(payload = " value "), -9))
        assertThrows(IllegalArgumentException::class.java) { MaxWebAppProtocol.startParam(button, 9) }
        assertThrows(IllegalArgumentException::class.java) {
            MaxWebAppProtocol.startParam(button.copy(webApp = "https://example.org?chat_id=-9&chat_id=9"), -9)
        }
    }

    @Test fun launchPayloadOmitsBlankAndReadsOnlyServerUrl() {
        assertFalse(MaxWebAppProtocol.payload(0, 42, " ").has("startParam"))
        val reply = JSONObject().put("url", "https://Example.org:443/open?temporary=1").put("query_id", 21)
        val launch = MaxWebAppProtocol.parseLaunch(reply, 7)
        assertEquals("https://example.org", launch.origin)
        assertEquals("21", launch.queryId)
        assertEquals(7L, launch.epoch)
        assertThrows(IllegalStateException::class.java) { MaxWebAppProtocol.parseLaunch(JSONObject(), 7) }
    }

    @Test fun originRejectsUnsafeOrAmbiguousUrlForms() {
        listOf("http://example.org", "https://example.org@evil.org", "file:///tmp/app", "https://example.org:",
            "https://example.org:0", "https://example.org:65536", "https://example.org%2e", "https://example.org\\@evil.org")
            .forEach { assertNull(it, MaxWebAppProtocol.httpsOrigin(it)) }
        assertEquals("https://example.org:8443", MaxWebAppProtocol.httpsOrigin("https://example.org:8443/page"))
    }
}
