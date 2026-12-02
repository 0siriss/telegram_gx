package org.telegram.max

import android.content.Context
import org.telegram.messenger.ApplicationLoader

/** Локальные черновики отдельно для каждого аккаунта и чата MAX. */
object MaxDrafts {
    private val prefs get() = ApplicationLoader.applicationContext.getSharedPreferences("max_drafts", Context.MODE_PRIVATE)
    private fun key(account: Long, chat: Long) = "${account}_$chat"

    fun get(account: Long, chat: Long): String = prefs.getString(key(account, chat), "") ?: ""

    fun set(account: Long, chat: Long, text: String) {
        if (account == 0L) return
        val editor = prefs.edit()
        if (text.isBlank()) editor.remove(key(account, chat)) else editor.putString(key(account, chat), text)
        editor.apply()
    }
}
