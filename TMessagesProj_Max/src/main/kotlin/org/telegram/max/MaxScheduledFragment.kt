package org.telegram.max

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.text.TextUtils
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
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

/** Отложенные сообщения MAX с серверной историей и локальной очередью. */
class MaxScheduledFragment(private val chatId: Long) : BaseFragment(), MaxClient.Listener {
    private val account = MaxStore.accountId
    private val epoch = MaxClient.accountEpoch
    private var destroyed = false
    private var request = 0
    private var busy = false
    @Volatile private var outboxRefreshPosted = false
    private val outboxRefresh = Runnable {
        outboxRefreshPosted = false
        if (valid() && !busy) load()
    }
    private lateinit var content: LinearLayout

    private fun valid() = !destroyed && account == MaxStore.accountId && epoch == MaxClient.accountEpoch
    private fun dp(value: Float) = AndroidUtilities.dp(value)

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setTitle("Отложенные сообщения")
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) finishFragment() else if (id == 1) load()
            }
        })
        actionBar.createMenu().addItem(1, org.telegram.messenger.R.drawable.msg_search).contentDescription = "Обновить список"
        val root = FrameLayout(context)
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(content) }
        root.addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        fragmentView = root
        load()
        return root
    }

    override fun onFragmentDestroy() {
        destroyed = true
        request++
        AndroidUtilities.cancelRunOnUIThread(outboxRefresh)
        MaxClient.removeListener(this)
        super.onFragmentDestroy()
    }

    override fun onFragmentCreate(): Boolean {
        MaxClient.addListener(this)
        return super.onFragmentCreate()
    }

    override fun onTextOutboxChanged(changedChatId: Long) {
        if (changedChatId != chatId || !valid() || outboxRefreshPosted) return
        outboxRefreshPosted = true
        AndroidUtilities.runOnUIThread(outboxRefresh, 300L)
    }

    private fun text(value: String, size: Float, secondary: Boolean = false): TextView = TextView(parentActivity).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
        setTextColor(Theme.getColor(if (secondary) Theme.key_windowBackgroundWhiteGrayText else Theme.key_windowBackgroundWhiteBlackText))
    }

    private fun status(message: String, retry: Boolean = false) {
        content.removeAllViews()
        val label = text(if (retry) "$message\nНажмите, чтобы повторить" else message, 15f, true)
        label.gravity = Gravity.CENTER
        label.setPadding(dp(20f), dp(32f), dp(20f), dp(32f))
        if (retry) label.setOnClickListener { load() }
        content.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun load() {
        if (!valid() || busy) return
        val token = ++request
        status("Загружаем сообщения…")
        MaxClient.loadTextOutbox(chatId, epoch) { view, error -> AndroidUtilities.runOnUIThread {
            if (!valid() || token != request) return@runOnUIThread
            MaxClient.scheduledMessages(chatId) { result, serverError -> AndroidUtilities.runOnUIThread {
                if (!valid() || token != request) return@runOnUIThread
                render(result.orEmpty(), view, serverError, error)
            } }
        } }
    }

    private fun render(
        serverRows: List<MaxMessage>,
        outbox: MaxClient.TextOutboxView?,
        serverError: Throwable?,
        outboxError: Throwable?,
    ) {
        content.removeAllViews()
        if (outbox?.recoveryRequired == true) {
            val recovery = text("Отправка приостановлена · Возобновить", 14f).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
                setOnClickListener { confirmRecovery() }
            }
            content.addView(recovery, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        if (serverError != null || outboxError != null) {
            val message = when {
                serverError != null && outboxError != null -> "Не удалось загрузить серверный список и очередь"
                serverError != null -> "Не удалось загрузить серверный список"
                else -> "Не удалось загрузить сохранённую очередь"
            }
            val retry = text("$message · Повторить", 14f, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
                setOnClickListener { load() }
            }
            content.addView(retry, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val localRecords = outbox?.records.orEmpty().filter {
            it.key.chatId == chatId && it.key.accountId == account && it.intent.scheduledAt != null &&
                it.status != MaxOutboxStatus.ACKNOWLEDGED
        }.filterNot { record ->
            serverRows.any { server ->
                server.senderId == account &&
                    ((record.serverId != null && server.id == record.serverId) ||
                        (record.key.cid != 0L && server.cid == record.key.cid &&
                            server.scheduledAt == record.intent.scheduledAt))
            }
        }
        val rows = serverRows + localRecords.map(::localMessage)
        if (rows.isEmpty()) {
            if (serverError == null && outboxError == null) {
                val empty = text("Нет отложенных сообщений", 15f, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(20f), dp(28f), dp(20f), dp(28f))
                }
                content.addView(empty, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            return
        }
        rows.sortedBy { it.scheduledAt ?: Long.MAX_VALUE }.forEach(::addMessage)
    }

    private fun localMessage(record: MaxOutboxRecord): MaxMessage {
        val intent = record.intent
        val label = intent.attachments.firstOrNull()?.let { attachment ->
            when (attachment.kind) {
                "PHOTO" -> "Фото"
                "VIDEO" -> "Видео"
                "AUDIO" -> "Голосовое сообщение"
                "ROUND_VIDEO" -> "Видеосообщение"
                else -> attachment.fileName ?: "Файл"
            }
        }
        val message = MaxMessage(
            record.serverId ?: 0L,
            record.key.cid,
            record.key.accountId,
            intent.text,
            -record.key.cid,
            label,
            false,
            reply = intent.replyId?.let { MaxReply(it, 0L, "Сообщение") },
            elements = try {
                intent.elementsJson?.let { org.json.JSONArray(it) } ?: org.json.JSONArray()
            } catch (_: Exception) {
                org.json.JSONArray()
            },
            scheduledAt = intent.scheduledAt,
        )
        message.outboxStatus = record.status
        message.outboxSynthetic = true
        message.pending = record.status in setOf(MaxOutboxStatus.QUEUED, MaxOutboxStatus.PREPARING, MaxOutboxStatus.IN_FLIGHT)
        message.failed = record.status in setOf(MaxOutboxStatus.RETRYABLE, MaxOutboxStatus.FAILED, MaxOutboxStatus.DELIVERY_UNKNOWN)
        return message
    }

    private fun confirmRecovery() {
        if (!valid() || busy) return
        val context = parentActivity ?: return
        showDialog(AlertDialog.Builder(context)
            .setTitle("Возобновить отправку?")
            .setMessage("Сообщения, которые ещё не отправлялись, продолжат отправляться. Сообщения с неизвестной доставкой не будут отправлены повторно.")
            .setPositiveButton("Возобновить") { _, _ ->
                if (!valid() || busy) return@setPositiveButton
                busy = true
                request++
                MaxClient.recoverTextOutbox(epoch) { error -> AndroidUtilities.runOnUIThread {
                    if (!valid()) return@runOnUIThread
                    busy = false
                    if (error != null) uncertain()
                    load()
                } }
            }
            .setNegativeButton("Отмена", null).create())
    }

    private fun addMessage(message: MaxMessage) {
        val context = parentActivity ?: return
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
            minimumHeight = dp(72f)
            setOnClickListener { if (!busy) showActions(message) }
        }
        val date = message.scheduledAt?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) } ?: "Время не указано"
        row.addView(text(date, 14f, true))
        message.outboxStatus?.let { state ->
            val label = when {
                (message.scheduledAt ?: 0L) <= System.currentTimeMillis() &&
                    state in setOf(MaxOutboxStatus.QUEUED, MaxOutboxStatus.RETRYABLE, MaxOutboxStatus.FAILED) ->
                    "Время отправки прошло"
                state == MaxOutboxStatus.QUEUED || state == MaxOutboxStatus.PREPARING -> "Сохранено в очереди"
                state == MaxOutboxStatus.IN_FLIGHT -> "Отправляется"
                state == MaxOutboxStatus.RETRYABLE -> "Не отправлено · можно повторить"
                state == MaxOutboxStatus.DELIVERY_UNKNOWN -> "Результат отправки неизвестен"
                else -> "Не отправлено"
            }
            row.addView(text(label, 13f, true))
        }
        row.addView(text(message.text.ifBlank { message.attachLabel ?: "Сообщение" }, 16f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        content.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun showActions(message: MaxMessage) {
        val context = parentActivity ?: return
        if (message.outboxSynthetic && message.outboxStatus != null) {
            showOutboxActions(message)
            return
        }
        val actions = if (canEdit(message)) arrayOf<CharSequence>("Изменить", "Удалить") else arrayOf<CharSequence>("Удалить")
        showDialog(AlertDialog.Builder(context).setTitle("Отложенное сообщение").setItems(actions) { _, which ->
            if (actions[which] == "Изменить") edit(message) else confirmDelete(message)
        }.setNegativeButton("Отмена", null).create())
    }

    private fun showOutboxActions(message: MaxMessage) {
        val context = parentActivity ?: return
        val status = message.outboxStatus ?: return
        val canRetry = status == MaxOutboxStatus.RETRYABLE &&
            (message.scheduledAt ?: 0L) > System.currentTimeMillis()
        val canDiscard = status in setOf(
            MaxOutboxStatus.QUEUED,
            MaxOutboxStatus.RETRYABLE,
            MaxOutboxStatus.FAILED,
            MaxOutboxStatus.DELIVERY_UNKNOWN,
        )
        val actions = buildList {
            if (canRetry) add("Повторить отправку")
            if (canDiscard) add("Удалить из очереди")
        }.toTypedArray()
        if (actions.isEmpty()) return
        showDialog(AlertDialog.Builder(context).setTitle("Отложенное сообщение")
            .setItems(actions) { _, which ->
                when (actions[which]) {
                    "Повторить отправку" -> retryQueued(message)
                    "Удалить из очереди" -> discardQueued(message)
                }
            }
            .setNegativeButton("Закрыть", null).create())
    }

    private fun retryQueued(message: MaxMessage) {
        if (!valid() || busy || message.outboxStatus != MaxOutboxStatus.RETRYABLE ||
            (message.scheduledAt ?: 0L) <= System.currentTimeMillis()) return
        busy = true
        request++
        MaxClient.retryTextOutbox(chatId, message.cid, epoch) { error -> AndroidUtilities.runOnUIThread {
            if (!valid()) return@runOnUIThread
            busy = false
            if (error != null) uncertain() else load()
        } }
    }

    private fun discardQueued(message: MaxMessage) {
        if (!valid() || busy || !message.outboxSynthetic) return
        busy = true
        request++
        MaxClient.discardTextOutbox(chatId, message.cid, epoch) { error -> AndroidUtilities.runOnUIThread {
            if (!valid()) return@runOnUIThread
            busy = false
            if (error != null) uncertain() else load()
        } }
    }

    private fun edit(message: MaxMessage) {
        if (!valid() || busy || !canEdit(message)) return
        val context = parentActivity ?: return
        val originalTime = message.scheduledAt ?: return
        val input = EditText(context).apply { setText(message.text); setSelection(text.length) }
        showDialog(AlertDialog.Builder(context).setTitle("Изменить сообщение").setView(input)
            .setPositiveButton("Выбрать время") { _, _ -> chooseDate(message, input.text.toString(), originalTime) }
            .setNegativeButton("Отмена", null).create())
    }

    private fun canEdit(message: MaxMessage) = message.scheduledAt != null && message.attaches.isEmpty() &&
        message.attachLabel == null && message.elements.length() == 0 && message.inlineKeyboard == null

    private fun chooseDate(message: MaxMessage, value: String, originalTime: Long) {
        val context = parentActivity ?: return
        val date = Calendar.getInstance().apply { timeInMillis = originalTime }
        DatePickerDialog(context, { _, year, month, day ->
            if (!valid()) return@DatePickerDialog
            date.set(Calendar.YEAR, year); date.set(Calendar.MONTH, month); date.set(Calendar.DAY_OF_MONTH, day)
            TimePickerDialog(context, { _, hour, minute ->
                if (!valid() || busy || !canEdit(message)) return@TimePickerDialog
                date.set(Calendar.HOUR_OF_DAY, hour); date.set(Calendar.MINUTE, minute)
                val time = date.timeInMillis
                if (time <= System.currentTimeMillis()) {
                    showDialog(AlertDialog.Builder(context).setTitle("Выберите будущее время").setPositiveButton("Хорошо", null).create())
                    return@TimePickerDialog
                }
                busy = true
                request++
                MaxClient.editScheduledMessage(chatId, message.id, value, time) { error -> AndroidUtilities.runOnUIThread {
                    if (!valid()) return@runOnUIThread
                    busy = false
                    if (error == null) load() else uncertain()
                } }
            }, date.get(Calendar.HOUR_OF_DAY), date.get(Calendar.MINUTE), true).show()
        }, date.get(Calendar.YEAR), date.get(Calendar.MONTH), date.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun confirmDelete(message: MaxMessage) {
        val context = parentActivity ?: return
        showDialog(AlertDialog.Builder(context).setTitle("Удалить отложенное сообщение?")
            .setPositiveButton("Удалить") { _, _ ->
                if (!valid() || busy) return@setPositiveButton
                busy = true
                request++
                MaxClient.deleteScheduledMessage(chatId, message.id) { error -> AndroidUtilities.runOnUIThread {
                    if (!valid()) return@runOnUIThread
                    busy = false
                    if (error == null) load() else uncertain()
                } }
            }.setNegativeButton("Отмена", null).create())
    }

    private fun uncertain() {
        val context = parentActivity ?: return
        showDialog(AlertDialog.Builder(context).setTitle("Не удалось подтвердить действие")
            .setMessage("Изменение могло сохраниться. Проверьте список перед повтором.")
            .setPositiveButton("Обновить список") { _, _ -> load() }
            .setNegativeButton("Закрыть", null).create())
    }
}
