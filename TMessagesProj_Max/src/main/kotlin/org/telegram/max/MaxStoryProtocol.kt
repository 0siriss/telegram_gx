package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** Cancellation wins only before the single publication RPC is admitted. */
class MaxStoryPublishAttempt {
    private val state = AtomicInteger(0)
    fun tryCancel(): Boolean = state.compareAndSet(0, 1)
    val isCommitted: Boolean get() = state.get() == 2
    fun tryCommit(): Boolean = state.compareAndSet(0, 2)
    val isCancelled: Boolean get() = state.get() == 1
}

object MaxStoryProtocol {
    fun videoUpload(): JSONObject = JSONObject().put("uploaderType", 0).put("type", 3).put("count", 1)

    fun publishPhoto(cid: Long, token: String, settings: Int = 1): JSONObject =
        publish(cid, settings, JSONObject().put("_type", "PHOTO").put("photoToken", validToken(token)))

    fun publishVideo(cid: Long, token: String, settings: Int = 1, durationMs: Long? = null): JSONObject {
        val media = JSONObject().put("_type", "VIDEO").put("videoType", 2).put("token", validToken(token))
        if (durationMs != null) { require(durationMs > 0); media.put("duration", durationMs) }
        return publish(cid, settings, media)
    }

    private fun publish(cid: Long, settings: Int, media: JSONObject): JSONObject {
        require(settings == 1 || settings == 2)
        return JSONObject().put("stories", JSONArray().put(JSONObject().put("cid", cid)
            .put("settings", settings).put("media", media).put("expiration", 86400000L)))
    }

    private fun validToken(value: String): String { require(value.isNotBlank()); return value }

    /** CDN upload returns an array; malformed entries must not hide a later valid token. */
    fun videoToken(cdn: JSONArray?, info: JSONObject?): String? {
        if (cdn != null) for (i in 0 until cdn.length()) {
            val token = cdn.optJSONObject(i)?.opt("token") as? String
            if (!token.isNullOrBlank()) return token
        }
        return (info?.opt("token") as? String)?.takeIf { it.isNotBlank() }
    }

    fun videoToken(body: String, infoToken: String?): String? {
        val fallback = infoToken?.takeIf { it.isNotBlank() }
        return try {
            when (val parsed = org.json.JSONTokener(body).nextValue()) {
                is JSONArray -> videoToken(parsed, null as JSONObject?) ?: fallback
                is JSONObject -> (parsed.opt("token") as? String)?.takeIf { it.isNotBlank() } ?: fallback
                else -> fallback
            }
        } catch (_: Exception) { fallback }
    }

    fun resumeIndex(ids: List<Long>, readCount: Int, savedId: Long?): Int {
        if (ids.isEmpty()) return 0
        val firstUnread = if (readCount in ids.indices) readCount else 0
        val saved = ids.indexOf(savedId)
        return if (saved > firstUnread && saved < ids.lastIndex) saved else firstUnread
    }
}
