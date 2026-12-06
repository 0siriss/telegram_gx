package org.telegram.max

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme

/** Isolated comment thread for a channel post. Thread messages never enter the channel timeline. */
class MaxCommentsFragment(private val chatId: Long, private val post: MaxMessage) : BaseFragment(), MaxClient.Listener {
    private val accountId = MaxStore.accountId
    private val epoch = MaxClient.accountEpoch
    private val comments = linkedMapOf<Long, MaxMessage>()
    private val deletedIds = hashSetOf<Long>()
    private var cursor = post.time
    private var loading = false
    private var hasMore = true
    private var loadError = false
    private var replyTo: MaxMessage? = null
    private var generation = 0
    private var destroyed = false
    private lateinit var rows: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var send: TextView
    private lateinit var replyLabel: TextView

    private fun valid() = !destroyed && accountId == MaxStore.accountId && epoch == MaxClient.accountEpoch
    private fun dp(value: Float) = AndroidUtilities.dp(value)

    override fun onFragmentCreate(): Boolean {
        MaxClient.addListener(this)
        return super.onFragmentCreate()
    }

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setTitle("Комментарии")
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) { if (id == -1) finishFragment() }
        })
        val root = FrameLayout(context).apply { setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite)) }
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(12f)) }
        scroll = ScrollView(context).apply { isFillViewport = true; addView(rows) }
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        replyLabel = TextView(context).apply {
            visibility = View.GONE
            maxLines = 1
            setPadding(dp(16f), dp(6f), dp(16f), dp(6f))
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText2))
            setOnClickListener { selectReply(null) }
        }
        column.addView(replyLabel, LinearLayout.LayoutParams(-1, -2))
        val composer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        input = EditText(context).apply {
            hint = "Комментарий"; setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            minLines = 1; maxLines = 4; background = null
        }
        send = TextView(context).apply {
            text = "Отправить"; setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(Color.rgb(33, 150, 243)); gravity = Gravity.CENTER; setPadding(dp(10f), dp(10f), dp(4f), dp(10f))
            setOnClickListener { sendComment() }
        }
        composer.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        composer.addView(send, LinearLayout.LayoutParams(-2, -2))
        column.addView(composer, LinearLayout.LayoutParams(-1, -2))
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        fragmentView = root
        renderPost()
        load()
        return root
    }

    override fun onFragmentDestroy() {
        destroyed = true
        generation++
        MaxClient.removeListener(this)
        super.onFragmentDestroy()
    }

    private fun load() {
        if (!valid() || loading || !hasMore) return
        loading = true
        loadError = false
        render()
        val request = ++generation
        MaxClient.loadComments(chatId, post.id, cursor) { result, error ->
            AndroidUtilities.runOnUIThread {
                if (!valid() || request != generation) return@runOnUIThread
                loading = false
                loadError = error != null
                if (!loadError) {
                    val page = result.orEmpty()
                    val nextCursor = page.maxOfOrNull { it.time }
                    hasMore = nextCursor != null && nextCursor > cursor
                    if (nextCursor != null) cursor = maxOf(cursor, nextCursor)
                    for (comment in page) if (comment.id !in deletedIds) comments.putIfAbsent(comment.id, comment)
                }
                render()
            }
        }
    }

    private fun sendComment() {
        val value = input.text?.toString()?.trim().orEmpty()
        if (!valid() || value.isEmpty()) return
        send.isEnabled = false
        val reply = replyTo
        MaxClient.sendComment(chatId, post.id, value, reply) { message, error ->
            AndroidUtilities.runOnUIThread {
                if (!valid()) return@runOnUIThread
                send.isEnabled = true
                if (error != null || message == null) {
                    android.widget.Toast.makeText(input.context, "Не удалось подтвердить отправку комментария", android.widget.Toast.LENGTH_SHORT).show()
                    return@runOnUIThread
                }
                if (input.text.toString().trim() == value) input.text.clear()
                if (replyTo === reply) selectReply(null)
                comments[message.id] = message
                render()
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun selectReply(message: MaxMessage?) {
        replyTo = message
        replyLabel.text = message?.let { "Ответ: ${it.displayText}   ×" }
        replyLabel.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun renderPost() {
        val card = text("Публикация\n${post.displayText}", 15f, true)
        card.setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        card.setBackgroundColor(Theme.getColor(Theme.key_chat_inBubble))
        rows.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12f) })
    }

    private fun render() {
        if (!valid()) return
        rows.removeViews(1, (rows.childCount - 1).coerceAtLeast(0))
        if (comments.isEmpty() && !loading && !loadError) rows.addView(text("Комментариев пока нет", 14f, false).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(24f), 0, dp(24f))
        }, LinearLayout.LayoutParams(-1, -2))
        comments.values.sortedWith(compareBy<MaxMessage> { it.time }.thenBy { it.id }).forEach { message ->
            val author = if (message.isOutgoing) "Вы" else MaxContacts.get(message.senderId)?.name ?: "Участник"
            val reply = message.reply?.text?.takeIf { it.isNotBlank() }?.let { "↳ $it\n" }.orEmpty()
            val bubble = text("$author\n$reply${message.displayText}", 16f, true).apply {
                setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
                setBackgroundColor(Theme.getColor(if (message.isOutgoing) Theme.key_chat_outBubble else Theme.key_chat_inBubble))
                setOnClickListener { selectReply(message); input.requestFocus() }
            }
            rows.addView(bubble, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6f) })
        }
        if (loading || loadError || hasMore) {
            val label = when {
                loading -> "Загружаем комментарии…"
                loadError -> "Не удалось загрузить. Повторить"
                else -> "Показать ещё комментарии"
            }
            rows.addView(text(label, 14f, false).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12f), dp(18f), dp(12f), dp(18f))
                if (!loading) setOnClickListener { load() }
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun text(value: String, size: Float, primary: Boolean) = TextView(parentActivity).apply {
        text = value; setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
        setTextColor(Theme.getColor(if (primary) Theme.key_windowBackgroundWhiteBlackText else Theme.key_windowBackgroundWhiteGrayText))
    }

    override fun onCommentReceived(changedChatId: Long, changedPostId: Long, message: MaxMessage) {
        if (changedChatId != chatId || changedPostId != post.id || !valid()) return
        AndroidUtilities.runOnUIThread {
            if (!valid() || changedChatId != chatId || changedPostId != post.id) return@runOnUIThread
            if (message.id in deletedIds) return@runOnUIThread
            comments[message.id] = message
            if (::rows.isInitialized) render()
        }
    }

    /** Delete notifications carry chat id and message ids, but no postId in Komet's protocol. */
    override fun onMessagesDeleted(changedChatId: Long, ids: List<Long>) {
        if (changedChatId != chatId || !valid()) return
        AndroidUtilities.runOnUIThread {
            if (!valid() || changedChatId != chatId) return@runOnUIThread
            var changed = false
            if (loading) deletedIds.addAll(ids)
            ids.forEach {
                if (comments.remove(it) != null) {
                    deletedIds.add(it)
                    changed = true
                    if (replyTo?.id == it) selectReply(null)
                }
            }
            if (changed && ::rows.isInitialized) render()
        }
    }
}
