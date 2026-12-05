package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxMessagePayloadsTest {
    @Test fun scheduledReplyKeepsChatZeroAndMilliseconds() {
        val time = 1_800_000_000_123L
        val payload = MaxMessagePayloads.message(0L, -12L, "later", replyId = 77L, scheduledAt = time)
        assertEquals(0L, payload.getLong("chatId"))
        val message = payload.getJSONObject("message")
        assertEquals(-12L, message.getLong("cid"))
        assertEquals(77L, message.getJSONObject("link").getLong("messageId"))
        assertEquals(time, message.getJSONObject("delayedAttributes").getLong("timeToFire"))
        assertTrue(message.getJSONObject("delayedAttributes").getBoolean("notifySender"))
    }

    @Test fun payloadOwnsEntityAndAttachmentSnapshots() {
        val entity = JSONObject().put("type", "USER_MENTION").put("entityId", 4L)
        val attach = JSONObject().put("_type", "PHOTO").put("photoToken", "token")
        val body = MaxMessagePayloads.message(5L, -7L, "text", JSONArray().put(entity), JSONArray().put(attach))
            .getJSONObject("message")
        entity.put("entityId", 99L)
        attach.put("photoToken", "changed")
        assertEquals(4L, body.getJSONArray("elements").getJSONObject(0).getLong("entityId"))
        assertEquals("token", body.getJSONArray("attaches").getJSONObject(0).getString("photoToken"))
        assertFalse(body.has("delayedAttributes"))
        assertFalse(body.has("link"))
    }

    @Test fun delayedHistoryCannotBeConfusedWithRegularTimeline() {
        val payload = MaxMessagePayloads.delayedHistory(21L)
        assertEquals("DELAYED", payload.getString("itemType"))
        assertEquals(150, payload.getInt("backward"))
        assertFalse(payload.getBoolean("getChat"))
        assertTrue(payload.getBoolean("getMessages"))
    }

    @Test fun roundVideoUsesDistinctUploadAndAttachTypes() {
        val upload = MaxMessagePayloads.videoUpload(true)
        assertEquals(1, upload.getInt("type"))
        assertEquals(1, upload.getInt("uploaderType"))
        val attach = MaxMessagePayloads.video("prepared-token", true, 1250L, JSONArray().put(12))
        assertEquals(1, attach.getInt("videoType"))
        assertEquals(1250L, attach.getLong("duration"))
        assertEquals(12, attach.getJSONArray("wave").getInt(0))
        val normal = MaxMessagePayloads.video("prepared-token", false)
        assertEquals(0, normal.getInt("videoType"))
        assertFalse(normal.has("duration"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroCidRejected() { MaxMessagePayloads.message(0L, 0L, "text") }

    @Test(expected = IllegalArgumentException::class)
    fun invalidRoundDurationRejected() { MaxMessagePayloads.video("token", true) }
}
