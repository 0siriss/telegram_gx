package org.telegram.max

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import java.text.DateFormat
import java.util.Date

/** Call history from MAX opcode 79. */
class MaxCallHistoryFragment : BaseFragment() {
    private var destroyed = false
    private var request = 0
    private var busyIds = emptySet<Long>()
    private lateinit var rows: LinearLayout

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setTitle("Звонки MAX")
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) finishFragment()
                else if (id == MENU_REFRESH && busyIds.isEmpty()) load()
            }
        })
        actionBar.createMenu().addItem(MENU_REFRESH, org.telegram.messenger.R.drawable.msg_search)
            .contentDescription = "Обновить"
        val root = FrameLayout(context).apply {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        val scroll = ScrollView(context)
        rows = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        scroll.addView(rows)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        fragmentView = root
        load()
        return root
    }

    private fun load() {
        if (destroyed) return
        val token = ++request
        showMessage("Загружаем звонки…")
        MaxClient.loadCallHistory { result, error ->
            AndroidUtilities.runOnUIThread {
                if (destroyed || token != request) return@runOnUIThread
                if (error != null) {
                    showMessage("Не удалось загрузить журнал. Нажмите, чтобы повторить", retry = true)
                    return@runOnUIThread
                }
                render(result.orEmpty())
            }
        }
    }

    private fun render(history: List<MaxCallApi.HistoryItem>) {
        rows.removeAllViews()
        if (history.isEmpty()) {
            showMessage("Звонков пока нет")
            return
        }
        val me = MaxStore.accountId
        history.sortedByDescending { it.time }.forEach { call ->
            val outgoing = call.senderId == me
            val peerId = if (outgoing) call.contactIds.firstOrNull() ?: 0L else call.senderId
            val contact = MaxContacts.get(peerId)
            val name = contact?.name?.takeIf { it.isNotBlank() }
                ?: if (peerId > 0) "MAX · $peerId" else "Конференция MAX"
            val missed = if (outgoing) call.hangupType == "CANCELED" || call.durationSeconds == 0L
                else call.hangupType in setOf("CANCELED", "REJECTED", "MISSED") || call.durationSeconds == 0L
            val kind = when {
                missed && outgoing -> "Отменённый"
                missed -> "Пропущенный"
                outgoing -> "Исходящий"
                else -> "Входящий"
            }
            val timestamp = if (call.time > 10_000_000_000L) call.time else call.time * 1000L
            val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(timestamp))
            val details = if (call.durationSeconds > 0L) "$kind · ${call.durationSeconds} с · $date" else "$kind · $date"
            val row = LinearLayout(requireNotNull(parentActivity)).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), 1)
                isEnabled = call.historyId !in busyIds
                setOnClickListener {
                    if (call.historyId !in busyIds && peerId > 0L) {
                        val id = MaxCalls.startPersonal(peerId, name, call.callType.equals("VIDEO", ignoreCase = true))
                        if (id == null) showMessage("Не удалось начать звонок. Проверьте доступ к микрофону")
                        else presentFragment(MaxCallFragment(id))
                    }
                }
                setOnLongClickListener {
                    confirmDelete(call)
                    true
                }
            }
            row.addView(TextView(context).apply {
                text = name
                textSize = 16f
                setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            })
            row.addView(TextView(context).apply {
                text = details
                textSize = 14f
                setPadding(0, dp(4), 0, 0)
                setTextColor(if (missed) android.graphics.Color.rgb(205, 55, 55)
                    else Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            })
            rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
    }

    private fun confirmDelete(call: MaxCallApi.HistoryItem) {
        val context = parentActivity ?: return
        if (busyIds.isNotEmpty()) return
        showDialog(AlertDialog.Builder(context)
            .setTitle("Удалить запись о звонке?")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                if (destroyed || call.historyId in busyIds) return@setPositiveButton
                busyIds = setOf(call.historyId)
                MaxClient.deleteCallHistory(listOf(call.historyId)) { error ->
                    AndroidUtilities.runOnUIThread {
                        if (destroyed) return@runOnUIThread
                        busyIds = emptySet()
                        if (error != null) {
                            android.widget.Toast.makeText(context, "Не удалось удалить запись", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        load()
                    }
                }
            }.create())
    }

    private fun showMessage(message: String, retry: Boolean = false) {
        if (!::rows.isInitialized) return
        rows.removeAllViews()
        rows.addView(TextView(parentActivity).apply {
            text = message
            gravity = Gravity.CENTER
            textSize = 15f
            setPadding(dp(16), dp(32), dp(16), dp(32))
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            if (retry) setOnClickListener { load() }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun dp(value: Int) = AndroidUtilities.dp(value.toFloat())

    override fun onFragmentDestroy() {
        destroyed = true
        request++
        super.onFragmentDestroy()
    }

    private companion object {
        const val MENU_REFRESH = 1
    }
}
