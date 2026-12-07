package org.telegram.max

import android.content.Context
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme

internal class MaxGlobalMessageSearchFragment : BaseFragment() {
    private val epoch = MaxClient.accountEpoch
    private var search: Job? = null
    private var destroyed = false
    private var selection = 0L
    private lateinit var input: EditText
    private lateinit var results: LinearLayout
    private val valid get() = !destroyed && epoch == MaxClient.accountEpoch && MaxClient.isLoggedIn

    override fun createView(context: Context): View {
        actionBar.setTitle("Поиск по сообщениям")
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) { if (id == -1) finishFragment() }
        })
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        input = EditText(context).apply {
            hint = "Текст сообщения"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) { startSearch(); true } else false
            }
        }
        root.addView(input, LinearLayout.LayoutParams(-1, -2))
        root.addView(label(context, "Найти").apply { setOnClickListener { startSearch() } })
        results = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(context).apply { addView(results) }, LinearLayout.LayoutParams(-1, 0, 1f))
        fragmentView = root
        return root
    }

    private fun startSearch() {
        val query = input.text.toString().trim()
        if (!valid || query.isEmpty()) return
        search?.cancel()
        selection++
        AndroidUtilities.hideKeyboard(input)
        showStatus("Поиск…")
        search = CoroutineScope(Dispatchers.Main.immediate).launch {
            val hits = try {
                MaxClient.searchAllMessages(query, epoch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (valid) showStatus("Поиск недоступен. Повторите запрос")
                return@launch
            }
            if (!valid) return@launch
            results.removeAllViews()
            if (hits.isEmpty()) showStatus("Сообщения не найдены")
            for ((chatId, message) in hits) {
                val title = MaxClient.chatById(chatId)?.title ?: "Чат MAX"
                results.addView(label(results.context, "$title\n${message.displayText}").apply {
                    setOnClickListener { openResult(chatId, message) }
                })
            }
        }
    }

    private fun openResult(chatId: Long, message: MaxMessage) {
        if (!valid) return
        val current = ++selection
        if (MaxClient.chatById(chatId) != null) {
            presentFragment(MaxChatFragment(chatId, initialSearchResult = message))
            return
        }
        MaxClient.resolveVisibleChat(chatId, epoch) { chat ->
            AndroidUtilities.runOnUIThread {
                if (!valid || selection != current) return@runOnUIThread
                if (chat != null) presentFragment(MaxChatFragment(chatId, initialSearchResult = message))
                else android.widget.Toast.makeText(results.context, "Чат недоступен", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showStatus(value: String) {
        results.removeAllViews()
        results.addView(label(results.context, value))
    }

    private fun label(context: Context, value: String) = TextView(context).apply {
        text = value
        textSize = 16f
        setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        val padding = AndroidUtilities.dp(12f)
        setPadding(padding, padding, padding, padding)
    }

    override fun onFragmentDestroy() {
        destroyed = true
        search?.cancel()
        super.onFragmentDestroy()
    }
}
