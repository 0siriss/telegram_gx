package org.telegram.max

import org.json.JSONObject
import java.net.URI

/** Parsed inline keyboard metadata. This type parses only; it performs no actions. */
class MaxBotKeyboard private constructor(
    val callbackId: String,
    rows: List<List<Button>>,
) {
    val rows: List<List<Button>> = rows.map { it.toList() }.toList()

    data class Button(
        val type: String,
        val text: String,
        val url: String? = null,
        val webApp: String? = null,
        val contactId: Long? = null,
        val payload: String? = null,
    )

    companion object {
        private const val MAX_ROWS = 20
        private const val MAX_BUTTONS_PER_ROW = 8
        private const val MAX_TEXT_LENGTH = 256

        fun parse(raw: JSONObject?): MaxBotKeyboard? {
            return try {
            raw ?: return null
            if (raw.optString("_type") != "INLINE_KEYBOARD") return null
            val callbackId = raw.optString("callbackId", "")
            val keyboard = raw.optJSONObject("keyboard") ?: return null
            val sourceRows = keyboard.optJSONArray("buttons") ?: return null
            if (sourceRows.length() > MAX_ROWS) return null
            val rows = ArrayList<List<Button>>(sourceRows.length())
            for (rowIndex in 0 until sourceRows.length()) {
                val sourceRow = sourceRows.optJSONArray(rowIndex) ?: return null
                if (sourceRow.length() > MAX_BUTTONS_PER_ROW) return null
                val row = ArrayList<Button>(sourceRow.length())
                for (buttonIndex in 0 until sourceRow.length()) {
                    val item = sourceRow.optJSONObject(buttonIndex) ?: return null
                    val type = item.optString("type", "").uppercase()
                    val text = item.optString("text", "")
                    if (type.isBlank() || text.isBlank() || text.length > MAX_TEXT_LENGTH) return null
                    val url = optionalString(item, "url") ?: if (item.has("url") && !item.isNull("url")) return null else null
                    val webApp = optionalString(item, "webApp") ?: if (item.has("webApp") && !item.isNull("webApp")) return null else null
                    val payload = optionalString(item, "payload") ?: if (item.has("payload") && !item.isNull("payload")) return null else null
                    val contactId = if (!item.has("contactId") || item.isNull("contactId")) null else {
                        when (val value = item.opt("contactId")) {
                            is Int -> value.toLong()
                            is Long -> value
                            is String -> value.toLongOrNull()
                            else -> null
                        }?.takeIf { it != 0L } ?: return null
                    }
                    row += Button(type, text, url, webApp, contactId, payload)
                }
                rows += row.toList()
            }
            if (callbackId.isBlank() && rows.none { row -> row.any {
                it.type == "LINK" || it.type == "CLIPBOARD" || (it.type == "OPEN_APP" && (it.contactId ?: 0L) > 0L)
            } }) return null
            MaxBotKeyboard(callbackId, rows)
        } catch (_: Exception) {
            null
        }
        }

        /** MAX callback request (opcode 118) body; caller owns transport and response handling. */
        fun callbackPayload(chatId: Long, messageId: Long, callbackId: String, payload: String?): JSONObject {
            require(messageId > 0) { "messageId must be positive" }
            require(callbackId.isNotBlank()) { "callbackId must not be blank" }
            return JSONObject().put("chatId", chatId).put("messageId", messageId)
                .put("callbackId", callbackId).put("payload", payload)
        }

        /** Accepts only absolute HTTP(S) URLs with a host and no user information. */
        fun safeUrl(value: String?): String? {
            if (value.isNullOrBlank() || value.any { it.isISOControl() }) return null
            return try {
                val uri = URI(value)
                val scheme = uri.scheme?.lowercase() ?: return null
                if (scheme != "http" && scheme != "https") return null
                if (uri.rawUserInfo != null || uri.host.isNullOrBlank()) return null
                value
            } catch (_: Exception) {
                null
            }
        }

        private fun optionalString(item: JSONObject, key: String): String? {
            if (!item.has(key) || item.isNull(key)) return null
            val value = item.opt(key)
            return value as? String
        }
    }
}
