package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxMentionRangesTest {
    @Test fun supplementaryEmojiUsesTwoUtf16Units() {
        val text = "😀 @Анна"
        val ranges = MaxMentionRanges()
        ranges.add(3, 5, 17L, "Анна")
        val entity = ranges.elements(text).getJSONObject(0)
        assertEquals(3, entity.getInt("from"))
        assertEquals(5, entity.getInt("length"))
        assertEquals(17L, entity.getLong("entityId"))
    }

    @Test fun editBeforeMentionShiftsAndEditInsideDrops() {
        val ranges = MaxMentionRanges()
        ranges.add(3, 5, 17L, "Анна")
        ranges.edited(0, 0, 2)
        assertEquals(5, ranges.elements("hi 😀 @Анна").getJSONObject(0).getInt("from"))
        ranges.edited(6, 1, 2)
        assertEquals(0, ranges.elements("hi 😀 @Анна!").length())
    }

    @Test fun insertionAtBoundariesDoesNotExpandEntity() {
        val ranges = MaxMentionRanges()
        ranges.add(0, 4, 1L, "name")
        ranges.edited(4, 0, 1)
        assertEquals(4, ranges.elements("name ").getJSONObject(0).getInt("length"))
        ranges.edited(0, 0, 1)
        assertEquals(1, ranges.elements(" name ").getJSONObject(0).getInt("from"))
    }

    @Test fun truncatedTextCannotEmitOutOfBoundsEntity() {
        val ranges = MaxMentionRanges()
        ranges.add(4, 8, 1L, "name")
        assertEquals(0, ranges.elements("tiny").length())
    }
}
