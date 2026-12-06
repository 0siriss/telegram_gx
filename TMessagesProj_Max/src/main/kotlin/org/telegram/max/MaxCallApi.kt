package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

/** MAX call RPC payloads and response parsing, checked against Komet's CallsModule. */
object MaxCallApi {
    const val VIDEO_CHAT_START = 76
    const val VIDEO_CHAT_START_ACTIVE = 78
    const val VIDEO_CHAT_HISTORY = 79
    const val VIDEO_CHAT_CREATE_JOIN_LINK = 84
    const val LINK_INFO = 89
    const val VIDEO_CHAT_DELETE_HISTORY = 164
    const val VIDEO_CHAT_JOIN_BY_LINK = 166
    const val NOTIF_CALL_START = 137

    data class Endpoint(
        val conversationId: String,
        val endpoint: String,
        val callsUserId: Long,
        val peerExternalId: Long,
        val isVideo: Boolean,
    )

    data class Conference(
        val conversationId: String,
        val joinLink: String?,
        val callName: String?,
        val chatId: Long?,
    )

    data class LinkPreview(
        val conferenceId: String?,
        val callName: String?,
        val participantsCount: Int,
        val isVideo: Boolean,
    )

    data class IncomingCall(
        val conversationId: String,
        val callerId: Long,
        val vcp: String,
    )

    data class HistoryItem(
        val historyId: Long,
        val messageId: Long?,
        val senderId: Long,
        val time: Long,
        val callType: String?,
        val hangupType: String?,
        val durationSeconds: Long,
        val contactIds: List<Long>,
    )

    fun internalParams(deviceId: String): String = JSONObject()
        .put("platform", "ANDROID")
        .put("sdkVersion", "0.2.1.3")
        .put("clientAppKey", "CGPGAGLGDIHBABABA")
        .put("deviceId", deviceId)
        .put("protocolVersion", 5)
        .put("onlyAdminCanRecord", false)
        .put("isWaitForAdminEnabled", false)
        .put("hexCapability", "3c02f")
        .toString()

    fun startPersonal(conversationId: String, calleeId: Long, internalParams: String, isVideo: Boolean) =
        JSONObject()
            .put("conversationId", conversationId)
            .put("calleeIds", JSONArray().put(calleeId))
            .put("internalParams", internalParams)
            .put("isVideo", isVideo)

    fun startConference(conversationId: String) = JSONObject().put("conversationId", conversationId)

    fun createJoinLink(conversationId: String) = JSONObject().put("conversationId", conversationId)

    fun joinByLink(token: String, internalParams: String, isVideo: Boolean) = JSONObject()
        .put("joinLink", token)
        .put("internalParams", internalParams)
        .put("isVideo", isVideo)

    fun historyRequest() = JSONObject()

    fun deleteHistory(historyIds: List<Long>): JSONObject {
        require(historyIds.isNotEmpty() && historyIds.size <= 100) { "Invalid call history IDs" }
        require(historyIds.all { it > 0L }) { "Invalid call history ID" }
        return JSONObject().put("historyIds", JSONArray(historyIds.distinct()))
    }

    fun linkInfo(link: String): JSONObject {
        val token = normalizeJoinToken(link)
        require(token != null) { "Invalid call link" }
        return JSONObject().put("link", "joincall/$token")
    }

    fun normalizeJoinToken(value: String): String? {
        val raw = value.trim()
        if (raw.isEmpty() || raw.any(Char::isISOControl)) return null
        val pathToken = Regex("^(?:joincall/)?([A-Za-z0-9_-]+)$", RegexOption.IGNORE_CASE)
            .matchEntire(raw)?.groupValues?.get(1)
        if (pathToken != null) return pathToken
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("https", "http") || uri.userInfo != null ||
            uri.host?.lowercase() !in setOf("max.ru", "www.max.ru")) return null
        val path = uri.path.trim('/').split('/')
        if (path.size != 2 || !path[0].equals("joincall", ignoreCase = true) ||
            !path[1].matches(Regex("[A-Za-z0-9_-]+"))) return null
        return path[1]
    }

    fun newConversationId(): String = UUID.randomUUID().toString()

    fun parseEndpoint(payload: JSONObject, fallbackConversationId: String, fallbackPeerId: Long, isVideo: Boolean): Endpoint {
        val raw = payload.opt("internalCallerParams")
            ?: payload.opt("internalParams")
            ?: error("Call response has no caller parameters")
        val params = when (raw) {
            is JSONObject -> raw
            is String -> JSONObject(raw)
            else -> error("Call caller parameters have invalid shape")
        }
        val endpoint = params.optString("endpoint").takeIf { it.isNotBlank() }
            ?: error("Call response has no endpoint")
        val id = params.optJSONObject("id")
        val internalId = id?.optLong("internal", 0L) ?: 0L
        val externalId = id?.opt("external").let { value ->
            when (value) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull() ?: 0L
                else -> 0L
            }
        }
        return Endpoint(
            payload.optString("conversationId").takeIf { it.isNotBlank() } ?: fallbackConversationId,
            endpoint,
            internalId,
            externalId.takeIf { it > 0L } ?: fallbackPeerId,
            isVideo,
        )
    }

    fun parseConference(payload: JSONObject, fallbackConversationId: String): Conference {
        val id = payload.optString("conversationId").takeIf { it.isNotBlank() } ?: fallbackConversationId
        require(id.isNotBlank()) { "Conference response has no conversation ID" }
        val link = payload.optString("joinLink").takeIf { it.isNotBlank() }
        return Conference(
            id,
            link,
            payload.optString("callName").trim().takeIf { it.isNotEmpty() },
            payload.optLong("chatId").takeIf { it > 0L },
        )
    }

    fun parseJoinLink(payload: JSONObject): String? =
        payload.optString("joinLink").takeIf { it.isNotBlank() }

    fun parseLinkPreview(payload: JSONObject): LinkPreview? {
        val conference = payload.optJSONObject("videoConference") ?: return null
        return LinkPreview(
            conference.optString("conferenceId").takeIf { it.isNotBlank() },
            conference.optString("callName").trim().takeIf { it.isNotEmpty() },
            conference.optInt("participantsCount").coerceAtLeast(0),
            conference.optString("callType") == "VIDEO",
        )
    }

    fun parseIncomingCall(payload: JSONObject): IncomingCall? {
        val conversationId = payload.optString("conversationId").takeIf { it.isNotBlank() } ?: return null
        val callerId = payload.optLong("callerId").takeIf { it > 0L } ?: return null
        val vcp = payload.optString("vcp").takeIf { it.isNotBlank() } ?: return null
        return IncomingCall(conversationId, callerId, vcp)
    }

    fun parseHistory(payload: JSONObject): List<HistoryItem> {
        val rows = payload.optJSONArray("history") ?: return emptyList()
        return buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val historyId = row.optLong("id").takeIf { it > 0L } ?: continue
                val message = row.optJSONObject("message") ?: continue
                val attaches = message.optJSONArray("attaches") ?: continue
                val call = (0 until attaches.length()).asSequence()
                    .mapNotNull { attaches.optJSONObject(it) }
                    .firstOrNull { it.optString("_type") == "CALL" } ?: continue
                val contactIds = call.optJSONArray("contactIds")?.let { values ->
                    (0 until values.length()).mapNotNull { values.optLong(it).takeIf { id -> id > 0L } }
                }.orEmpty()
                add(
                    HistoryItem(
                        historyId,
                        message.optLong("id").takeIf { it > 0L },
                        message.optLong("sender"),
                        message.optLong("time"),
                        call.optString("callType").takeIf { it.isNotBlank() },
                        call.optString("hangupType").takeIf { it.isNotBlank() },
                        call.optLong("duration").coerceAtLeast(0L),
                        contactIds,
                    ),
                )
            }
        }
    }
}
