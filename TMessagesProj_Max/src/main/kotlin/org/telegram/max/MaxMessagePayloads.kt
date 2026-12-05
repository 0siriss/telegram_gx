package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject

/** Wire shapes verified against the pinned Komet messages.dart; no transport or retries. */
object MaxMessagePayloads {
    fun message(
        chatId: Long,
        cid: Long,
        text: String,
        elements: JSONArray = JSONArray(),
        attaches: JSONArray = JSONArray(),
        replyId: Long? = null,
        scheduledAt: Long? = null,
    ): JSONObject {
        require(cid != 0L)
        require(scheduledAt == null || scheduledAt > 0L)
        val body = JSONObject().put("cid", cid).put("text", text)
            .put("elements", JSONArray(elements.toString()))
            .put("attaches", JSONArray(attaches.toString()))
        addReply(body, chatId, replyId)
        if (scheduledAt != null) body.put("delayedAttributes", delayed(scheduledAt))
        return JSONObject().put("chatId", chatId).put("message", body).put("notify", true)
    }

    internal fun addReply(body: JSONObject, chatId: Long, replyId: Long?) {
        if (replyId != null && replyId != 0L) {
            body.put("link", JSONObject().put("type", "REPLY")
                .put("chatId", chatId).put("messageId", replyId))
        }
    }

    fun delayedHistory(chatId: Long): JSONObject = JSONObject()
        .put("chatId", chatId).put("forward", 0).put("backwardTime", 0)
        .put("getChat", false).put("from", 1).put("itemType", "DELAYED")
        .put("getMessages", true).put("forwardTime", 0)
        .put("interactive", true).put("backward", 150)

    fun editDelayed(chatId: Long, messageId: Long, text: String, timeToFire: Long): JSONObject {
        require(messageId != 0L && timeToFire > 0L)
        return JSONObject().put("messageId", messageId).put("chatId", chatId)
            .put("elements", JSONArray()).put("text", text)
            .put("delayedAttributes", delayed(timeToFire))
    }

    fun videoUpload(round: Boolean): JSONObject = JSONObject()
        .put("uploaderType", if (round) 1 else 0)
        .put("type", if (round) 1 else 0).put("count", 1)

    fun video(token: String, round: Boolean, durationMs: Long = 0L, wave: JSONArray? = null): JSONObject {
        require(token.isNotBlank())
        require(!round || durationMs > 0L)
        val attach = JSONObject().put("_type", "VIDEO").put("videoType", if (round) 1 else 0).put("token", token)
        if (round) {
            attach.put("duration", durationMs)
            if (wave != null) attach.put("wave", JSONArray(wave.toString()))
        }
        return attach
    }

    private fun delayed(time: Long): JSONObject = JSONObject()
        .put("timeToFire", time).put("notifySender", true)
}
