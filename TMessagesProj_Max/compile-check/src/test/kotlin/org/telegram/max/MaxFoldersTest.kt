package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaxFoldersTest {
    @Test fun parsesFolderFieldsAndKometStringCodes() {
        val folder = MaxFolder.parse(JSONObject("""
            {"id":"work","title":"Работа","emoji":"💼","include":[12,"13"],
             "filters":["CHANNEL","UNREAD"],"options":["HIDE_EMPTY","NO_DELETE"],"favorites":[9]}
        """))!!

        assertEquals(setOf(12L, 13L), folder.include)
        assertEquals(setOf(MaxFolder.CHANNEL, MaxFolder.UNREAD), folder.filters)
        assertTrue(folder.hideEmpty)
        assertFalse(folder.canDelete)
        assertEquals(listOf(9L), folder.favorites)
    }

    @Test fun appliesServerFolderOrderAndKeepsUnlistedFoldersAtEnd() {
        val raw = JSONArray().put(JSONObject("""{"id":"later","title":"Later"}"""))
            .put(JSONObject("""{"id":"first","title":"First"}"""))
        val ordered = MaxFolder.parseList(raw, JSONArray().put("first"))

        assertEquals(listOf("first", "later"), ordered.map { it.id })
    }
}
