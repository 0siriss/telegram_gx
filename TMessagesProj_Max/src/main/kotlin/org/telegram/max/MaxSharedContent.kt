package org.telegram.max

import org.json.JSONObject

/** A page from MAX's chat media endpoint. */
data class MaxChatMediaPage(val messages: List<MaxMessage>, val total: Int)

/** A chat returned by CHAT_SEARCH_COMMON_PARTICIPANTS. */
data class MaxCommonChat(
    val id: Long,
    val title: String,
    val participantsCount: Int,
) {
    companion object {
        fun parse(json: JSONObject): MaxCommonChat? {
            val id = json.optLong("id", 0L)
            if (id == 0L) return null
            return MaxCommonChat(
                id = id,
                title = json.optString("title", "Чат $id"),
                participantsCount = json.optInt("participantsCount", json.optJSONObject("participants")?.length() ?: 0),
            )
        }
    }
}
