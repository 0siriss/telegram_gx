package org.telegram.max

import android.content.Context
import org.telegram.messenger.ApplicationLoader
import org.json.JSONArray

/** Локальные черновики отдельно для каждого аккаунта и чата MAX. */
object MaxDrafts {
    private val prefs get() = ApplicationLoader.applicationContext.getSharedPreferences("max_drafts", Context.MODE_PRIVATE)
    private fun key(account: Long, chat: Long) = "${account}_$chat"
    private fun entitiesKey(account: Long, chat: Long) = "${key(account, chat)}_entities"

    fun get(account: Long, chat: Long): String = prefs.getString(key(account, chat), "") ?: ""

    data class Draft(val text: String, val elements: JSONArray)

    fun getDraft(account: Long, chat: Long): Draft {
        val text = get(account, chat)
        val stored = prefs.getString(entitiesKey(account, chat), null)
        val elements = if (stored.isNullOrEmpty()) JSONArray() else try {
            JSONArray(stored)
        } catch (_: Exception) {
            JSONArray()
        }
        return Draft(text, elements)
    }

    fun set(account: Long, chat: Long, text: String, elements: JSONArray = JSONArray()) {
        if (account == 0L) return
        val editor = prefs.edit()
        if (text.isBlank()) {
            editor.remove(key(account, chat))
            editor.remove(entitiesKey(account, chat))
        } else {
            editor.putString(key(account, chat), text)
            if (elements.length() == 0) editor.remove(entitiesKey(account, chat))
            else editor.putString(entitiesKey(account, chat), JSONArray(elements.toString()).toString())
        }
        editor.apply()
    }
}
