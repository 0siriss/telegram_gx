package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxTextEntitiesTest {
    @Test fun restoreAndEditPreserveUnknownFieldsAndUtf16Ranges() {
        val text = "😀 abc!"
        val elements = JSONArray()
            .put(JSONObject().put("type", "CUSTOM_LINK").put("from", 6).put("length", 1)
                .put("url", "https://example.test/a"))
            .put(JSONObject().put("type", "CUSTOM_MARKUP").put("from", 3).put("length", 3)
                .put("source", JSONObject().put("id", 9)))
            .put(JSONObject().put("type", "USER_MENTION").put("from", 3).put("length", 3)
                .put("entityId", 42L).put("entityName", "Ada"))
            .put(JSONObject().put("type", "STRONG").put("from", 3).put("length", 3))
        val entities = MaxTextEntities()
        entities.restore(elements, text)

        entities.edited(4, removed = 0, added = 1)
        val updated = entities.elements("😀 abxc!")
        val link = (0 until updated.length()).mapNotNull(updated::optJSONObject)
            .single { it.optString("type") == "CUSTOM_LINK" }
        assertEquals(7, link.getInt("from"))
        assertEquals(1, link.getInt("length"))
        assertEquals("https://example.test/a", link.getString("url"))
        val markup = (0 until updated.length()).mapNotNull(updated::optJSONObject)
            .single { it.optString("type") == "CUSTOM_MARKUP" }
        assertEquals(3, markup.getInt("from"))
        assertEquals(4, markup.getInt("length"))
        assertEquals(9, markup.getJSONObject("source").getInt("id"))
        val strong = (0 until updated.length()).mapNotNull(updated::optJSONObject)
            .single { it.optString("type") == "STRONG" }
        assertEquals(3, strong.getInt("from"))
        assertEquals(4, strong.getInt("length"))
        assertFalse((0 until updated.length()).mapNotNull(updated::optJSONObject)
            .any { it.optString("type") == "USER_MENTION" })
    }

    @Test fun styleControlsToggleIntervalsWithoutDroppingOtherEntities() {
        val entities = MaxTextEntities()
        entities.restore(JSONArray()
            .put(JSONObject().put("type", "STRONG").put("from", 0).put("length", 5))
            .put(JSONObject().put("type", "CUSTOM_ENTITY").put("from", 1).put("length", 2)
                .put("custom", true)), "abcde")

        assertTrue(entities.isStyleApplied("STRONG", 1, 3))
        entities.toggleStyle("STRONG", 2, 2, textLength = 5)
        assertFalse(entities.isStyleApplied("STRONG", 1, 3))
        assertEquals(listOf(0 to 2, 4 to 1), entities.styleRanges().map { it.from to it.length })

        entities.toggleStyle("UNDERLINE", 1, 3, textLength = 5)
        assertTrue(entities.isStyleApplied("UNDERLINE", 1, 3))
        val result = entities.elements("abcde")
        val custom = (0 until result.length()).mapNotNull(result::optJSONObject)
            .single { it.optString("type") == "CUSTOM_ENTITY" }
        assertTrue(custom.getBoolean("custom"))
        assertEquals(2, custom.getInt("length"))
    }

    @Test fun malformedRangesAndMentionIdsAreIgnored() {
        val entities = MaxTextEntities()
        entities.restore(JSONArray()
            .put(JSONObject().put("type", "STRONG").put("from", -1).put("length", 2))
            .put(JSONObject().put("type", "STRONG").put("from", 2.5).put("length", 2))
            .put(JSONObject().put("type", "STRONG").put("from", 4).put("length", Int.MAX_VALUE))
            .put(JSONObject().put("type", "USER_MENTION").put("from", 0).put("length", 1).put("entityId", 0)),
            "😀x",
        )
        assertEquals(0, entities.elements("😀x").length())
    }
}
