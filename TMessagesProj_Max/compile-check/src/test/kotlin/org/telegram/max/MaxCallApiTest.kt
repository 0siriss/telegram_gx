package org.telegram.max

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxCallApiTest {
    @Test fun incomingNeedsConversationCallerAndCredentials() {
        assertNull(MaxCallApi.parseIncomingCall(JSONObject("""{"conversationId":"c","callerId":42}""")))
        val incoming = MaxCallApi.parseIncomingCall(JSONObject("""{"conversationId":"c","callerId":42,"vcp":"sample"}"""))
        assertEquals(42L, incoming?.callerId)
        assertEquals("c", incoming?.conversationId)
    }

    @Test fun callLinkMustBelongToMax() {
        assertEquals("joincall/abc-12", MaxCallApi.linkInfo("https://max.ru/joincall/abc-12").getString("link"))
        assertNull(MaxCallApi.normalizeJoinToken("https://max.ru.example.org/joincall/abc-12"))
        assertNull(MaxCallApi.normalizeJoinToken("https://user@max.ru/joincall/abc-12"))
    }

    @Test fun requestUsesWireFieldsWithoutLosingLargeIds() {
        val peer = 9_007_199_254_740_999L
        val request = MaxCallApi.startPersonal("call", peer, MaxCallApi.internalParams("device"), true)
        assertEquals(peer, request.getJSONArray("calleeIds").getLong(0))
        assertTrue(request.getBoolean("isVideo"))
        assertEquals("ANDROID", JSONObject(request.getString("internalParams")).getString("platform"))
    }

    @Test fun sfuUsesBinarySnapshotForOneVisibleTrack() {
        assertArrayEquals(byteArrayOf(0, 0, 1, 0xc3.toByte(), 0xc0.toByte(), 0xc0.toByte()), MaxCallSfuLayout.encode(1, emptyList()))
        val packet = MaxCallSfuLayout.encode(1, listOf("u42:sCAMERA"))
        assertEquals(0x92, packet[4].toInt() and 0xff)
        assertEquals("u42:sCAMERA", packet.copyOfRange(6, 17).toString(Charsets.UTF_8))
        assertEquals(0xc0, packet.last().toInt() and 0xff)
        val conference = MaxCallSfuLayout.encode(1, listOf("u42:sCAMERA", "u18:sSCREEN"))
        assertEquals(0x94, conference[4].toInt() and 0xff)
    }

    @Test fun sfuLabelsScreenTrackAndPreservesSdpLineEndings() {
        val original = "a=msid:max max-video\r\na=ssrc:17 label:max-video\r\na=ssrc:18 msid:max max-audio\r\n"
        val expected = "a=msid:max u42:sSCREEN\r\na=ssrc:17 label:u42:sSCREEN\r\na=ssrc:18 msid:max max-audio\r\n"
        assertEquals(expected, MaxCallSfuLayout.labelOutgoingVideo(original, 42, true))
    }
}
