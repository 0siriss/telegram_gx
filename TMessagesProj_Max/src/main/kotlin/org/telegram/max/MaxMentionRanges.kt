package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject

/** UTF-16 offsets, as in Komet text_format.dart and Android editable text. */
class MaxMentionRanges {
    data class Mention(val from: Int, val length: Int, val userId: Long, val name: String)
    private val ranges = ArrayList<Mention>()

    fun add(from: Int, length: Int, userId: Long, name: String) {
        require(from >= 0 && length > 0 && userId != 0L)
        val end = from.toLong() + length
        require(end <= Int.MAX_VALUE)
        ranges.removeAll { it.from < end && it.from.toLong() + it.length > from }
        ranges.add(Mention(from, length, userId, name))
    }

    /** Drop entities touched by edits rather than silently mentioning the wrong person. */
    fun edited(start: Int, removed: Int, added: Int) {
        require(start >= 0 && removed >= 0 && added >= 0)
        val end = start.toLong() + removed
        val next = ranges.mapNotNull { range ->
            val rangeEnd = range.from.toLong() + range.length
            when {
                rangeEnd <= start -> range
                range.from >= end -> range.copy(from = range.from + added - removed)
                else -> null
            }
        }
        ranges.clear()
        ranges.addAll(next)
    }

    fun clear() = ranges.clear()

    fun restore(elements: JSONArray, text: String) {
        ranges.clear()
        for (i in 0 until elements.length()) {
            val item = elements.optJSONObject(i) ?: continue
            if (item.optString("type") != "USER_MENTION") continue
            val from = item.optInt("from", -1)
            val length = item.optInt("length", 0)
            val id = item.optLong("entityId")
            if (from < 0 || length <= 0 || id == 0L || from.toLong() + length > text.length) continue
            add(from, length, id, item.optString("entityName"))
        }
    }

    fun elements(text: String): JSONArray {
        val result = JSONArray()
        ranges.sortedBy { it.from }.filter { it.from >= 0 && it.from.toLong() + it.length <= text.length }.forEach {
            result.put(JSONObject().put("type", "USER_MENTION").put("from", it.from)
                .put("length", it.length).put("entityId", it.userId).put("entityName", it.name))
        }
        return result
    }
}
