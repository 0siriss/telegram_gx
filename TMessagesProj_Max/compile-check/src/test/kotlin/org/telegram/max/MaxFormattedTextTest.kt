package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxFormattedTextTest {
    @Test fun keepsMentionAndOverlappingStylesAtUtf16Offsets() {
        val source = "😀 @Ada"
        val styles = listOf("STRONG", "EMPHASIZED", "UNDERLINE", "STRIKETHROUGH")
        val elements = JSONArray()
        styles.forEach { elements.put(entity(it, 3, 4)) }
        elements.put(entity("QUOTE", 0, source.length))
        elements.put(entity("USER_MENTION", 3, 4, 42))

        val result = MaxFormattedText.parse(source, elements)
        assertEquals(styles + listOf("QUOTE", "USER_MENTION"), result.map { it.type })
        assertEquals(42L, result.last().entityId)
        assertEquals("@Ada", source.substring(result.last().from, result.last().from + result.last().length))
    }

    @Test fun dropsMalformedOrUnsupportedEntities() {
        val elements = JSONArray()
            .put(entity("USER_MENTION", 1, 1, 5))
            .put(entity("USER_MENTION", 2, 0, 5))
            .put(entity("USER_MENTION", 2, Int.MAX_VALUE, 5))
            .put(entity("USER_MENTION", 2, 1, 0))
            .put(entity("URL", 2, 1, 5))
            .put(JSONObject().put("type", "STRONG").put("from", 2.5).put("length", 1))
            .put(entity("STRONG", -1, 1))
        assertTrue(MaxFormattedText.parse("😀x", elements).isEmpty())
        assertTrue(MaxFormattedText.parse("", JSONArray().put(entity("QUOTE", 0, 1))).isEmpty())
    }

    private fun entity(type: String, from: Int, length: Int, entityId: Long? = null): JSONObject =
        JSONObject().put("type", type).put("from", from).put("length", length).apply {
            if (entityId != null) put("entityId", entityId)
        }
}
