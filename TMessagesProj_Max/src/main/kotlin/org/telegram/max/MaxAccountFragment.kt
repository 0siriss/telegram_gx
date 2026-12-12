package org.telegram.max

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Свой аккаунт MAX, как профиль и настройки у Komet: имя и фото, активные сеансы с
 * завершением чужих, чёрный список, выход. Оформление — ячейки настроек Telegram.
 */
class MaxAccountFragment : BaseFragment(), MaxClient.Listener {

    private sealed class Row {
        object Header : Row()
        class Action(val icon: Int, val title: String, val red: Boolean = false, val onClick: () -> Unit) : Row()
        class Section(val title: String) : Row()
        class Info(val value: String, val label: String, val onClick: (() -> Unit)? = null) : Row()
        class Person(val contact: MaxContact) : Row()
        class Note(val text: String) : Row()
        object Shadow : Row()
    }

    private val rows = ArrayList<Row>()
    private val adapter = Adapter()
    private lateinit var listView: RecyclerListView
    private var sessions: List<MaxClient.SessionInfo>? = null
    private var blocked: List<MaxContact>? = null
    private var sessionsError = false
    private var blockedError = false
    private var destroyed = false
    private var busy = false
    private var generation = 0
    private var logoutBusy = false
    private var logoutOperation = 0
    private val accountId = MaxStore.accountId
    private val storageOwner = MaxAuthRuntime.namespace
    private var storageBytes: Long? = null
    private var storagePending = false
    private var storageClearing = false
    private var profilePhotoId: Long? = null

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setTitle("")
        actionBar.setBackgroundColor(Theme.getColor(Theme.key_avatar_backgroundActionBarBlue))
        actionBar.setItemsColor(Theme.getColor(Theme.key_profile_title), false)
        actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_avatar_actionBarSelectorBlue), false)
        actionBar.setCastShadows(false)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) finishFragment()
            }
        })

        listView = RecyclerListView(context)
        listView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray))
        listView.layoutManager = LinearLayoutManager(context)
        listView.adapter = adapter
        listView.setOnItemClickListener(RecyclerListView.OnItemClickListener { _, position ->
            when (val row = rows.getOrNull(position)) {
                is Row.Action -> row.onClick()
                is Row.Info -> row.onClick?.invoke()
                is Row.Person -> confirmUnblock(row.contact)
                else -> {}
            }
        })
        fragmentView = listView
        refreshStorage()
        rebuild()
        load()
        return listView
    }

    override fun onFragmentCreate(): Boolean {
        MaxClient.addListener(this)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        destroyed = true
        generation++
        MaxClient.removeListener(this)
        super.onFragmentDestroy()
    }

    override fun onContactsChanged() {
        AndroidUtilities.runOnUIThread { rebuild() }
    }

    private fun load() {
        if (destroyed || MaxStore.accountId != accountId) return
        val current = ++generation
        sessionsError = false
        blockedError = false
        MaxClient.sessions { list, error -> AndroidUtilities.runOnUIThread {
            if (destroyed || MaxStore.accountId != accountId || current != generation) return@runOnUIThread
            sessionsError = error != null
            if (list != null) sessions = list
            rebuild()
        } }
        MaxClient.blocked { list, error -> AndroidUtilities.runOnUIThread {
            if (destroyed || MaxStore.accountId != accountId || current != generation) return@runOnUIThread
            blockedError = error != null
            if (list != null) blocked = list
            rebuild()
        } }
        MaxClient.contactInfo(accountId) { raw, _ -> AndroidUtilities.runOnUIThread {
            if (destroyed || MaxStore.accountId != accountId || current != generation) return@runOnUIThread
            profilePhotoId = raw?.optLong("photoId", 0L)?.takeIf { it > 0L }
            rebuild()
        } }
    }

    override fun onSessionReady() {
        AndroidUtilities.runOnUIThread { if (!destroyed && ::listView.isInitialized) { load(); rebuild() } }
    }

    private fun me(): MaxContact? = MaxContacts.get(MaxStore.accountId)

    private fun privacy() {
        val context = parentActivity ?: return
        if (busy) return
        val config = MaxClient.privacySettings()
        if (config == null) { toast("Настройки ещё не получены. Обновите соединение и повторите"); return }
        val choices = listOf(
            "INCOMING_CALL" to "Кто может звонить",
            "CHATS_INVITE" to "Кто может приглашать в чаты",
            "SEARCH_BY_PHONE" to "Кто может найти по номеру",
            "PHONE_NUMBER_PRIVACY" to "Кто видит номер телефона",
            "HIDDEN" to "Скрывать время посещения",
            "SHOW_READ_MARK" to "Показывать отметки прочтения",
            "AUDIO_TRANSCRIPTION_ENABLED" to "Расшифровка голосовых",
            "PUSH_DETAILS" to "Текст сообщения в уведомлении",
            "UNSAFE_FILES" to "Разрешать небезопасные файлы",
            "ALT_KEYBOARD" to "Альтернативная клавиатура"
        )
        fun value(key: String): String = when (val v = config.opt(key)) {
            true -> "Включено"
            false -> "Выключено"
            "ALL" -> "Все"
            "CONTACTS" -> "Контакты"
            "NOBODY", "NONE" -> "Никто"
            else -> "Не получено"
        }
        showDialog(AlertDialog.Builder(context).setTitle("Конфиденциальность MAX")
            .setItems(choices.map { (key, label) -> "$label: ${value(key)}" }.toTypedArray()) { _, index ->
                val (key, label) = choices[index]
                fun save(value: Any) {
                    if (busy || destroyed) return
                    busy = true
                    MaxClient.updatePrivacy(key, value) { _, error -> AndroidUtilities.runOnUIThread {
                        busy = false
                        if (!destroyed) { toast(if (error == null) "Настройка сохранена" else "Не удалось сохранить настройку"); privacy() }
                    } }
                }
                if (config.optBoolean("SAFE_MODE", false) && index <= 4) {
                    toast("Эта настройка ограничена безопасным режимом MAX")
                    return@setItems
                }
                if (index < 4) {
                    val values = if (key == "PHONE_NUMBER_PRIVACY") listOf("ALL", "CONTACTS", "NOBODY") else listOf("ALL", "CONTACTS")
                    showDialog(AlertDialog.Builder(context).setTitle(label)
                        .setItems(values.map { when (it) { "ALL" -> "Все"; "CONTACTS" -> "Мои контакты"; else -> "Никто" } }.toTypedArray()) { _, i -> save(values[i]) }
                        .setNegativeButton("Отмена", null).create())
                } else {
                    if (!config.has(key)) { toast("Текущее значение не получено от сервера"); return@setItems }
                    val enabled = !config.optBoolean(key)
                    val message = when (key) {
                        "HIDDEN" -> "Изменится видимость вашего посещения. Вы также можете перестать видеть время посещения других людей."
                        "UNSAFE_FILES" -> "Небезопасные файлы могут содержать вредоносные программы. Открывайте только файлы из доверенных источников."
                        else -> "Изменить настройку?"
                    }
                    showDialog(AlertDialog.Builder(context).setTitle(label).setMessage(message)
                        .setPositiveButton(if (enabled) "Включить" else "Выключить") { _, _ -> save(enabled) }
                        .setNegativeButton("Отмена", null).create())
                }
            }.setNegativeButton("Закрыть", null).create())
    }

    private fun openPassword() {
        if (busy || destroyed || MaxStore.accountId != accountId) return
        busy = true
        MaxClient.twoFactorPanel { panel, error -> AndroidUtilities.runOnUIThread {
            busy = false
            if (destroyed) return@runOnUIThread
            if (panel == null || error != null) { toast("Не удалось получить состояние облачного пароля"); return@runOnUIThread }
            if (!panel.enabled) passwordForm(panel)
            else secretField("Облачный пароль", "Текущий пароль", password = true) { password ->
                if (busy) return@secretField
                busy = true
                MaxClient.checkTwoFactor(panel.trackId, password) { failure -> AndroidUtilities.runOnUIThread {
                    busy = false
                    if (destroyed) return@runOnUIThread
                    if (failure != null) toast("Пароль не принят. Попробуйте снова") else passwordActions(panel)
                } }
            }
        } }
    }

    private fun secretField(title: String, hint: String, password: Boolean = false, onDone: (String) -> Unit) {
        if (destroyed || MaxStore.accountId != accountId) return
        val context = parentActivity ?: return
        val field = input(context, hint, "")
        field.inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        field.isSaveEnabled = false
        val box = LinearLayout(context).apply { setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0); addView(field) }
        showDialog(AlertDialog.Builder(context).setTitle(title).setView(box)
            .setPositiveButton("Далее") { _, _ ->
                val value = field.text.toString()
                field.setText("")
                if (destroyed || MaxStore.accountId != accountId) return@setPositiveButton
                if (value.isNotEmpty()) onDone(value) else toast("Поле не должно быть пустым")
            }.setNegativeButton("Отмена") { _, _ -> field.setText("") }.create())
    }

    private fun passwordActions(panel: MaxClient.TwoFactorPanel) {
        val context = parentActivity ?: return
        showDialog(AlertDialog.Builder(context).setTitle("Облачный пароль включён")
            .setItems(arrayOf("Изменить пароль", "Изменить почту восстановления", "Отключить облачный пароль")) { _, index ->
                when (index) {
                    0 -> passwordForm(panel)
                    1 -> recoveryEmail(panel.trackId) { commitPassword(panel, null, null, true, emailOnly = true) }
                    2 -> showDialog(AlertDialog.Builder(context).setTitle("Отключить облачный пароль?")
                        .setMessage("Дополнительная защита входа будет отключена на всём аккаунте MAX.")
                        .setPositiveButton("Отключить") { _, _ -> commitPassword(panel, null, null, false, remove = true) }
                        .setNegativeButton("Отмена", null).create())
                }
            }.setNegativeButton("Закрыть", null).create())
    }

    private fun passwordForm(panel: MaxClient.TwoFactorPanel) {
        val context = parentActivity ?: return
        val first = input(context, "Новый пароль", "")
        val second = input(context, "Повторите пароль", "")
        val hint = input(context, "Подсказка (необязательно)", "")
        listOf(first, second).forEach {
            it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            it.isSaveEnabled = false
        }
        hint.isSaveEnabled = false
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
            addView(first); addView(second); addView(hint)
        }
        showDialog(AlertDialog.Builder(context).setTitle(if (panel.enabled) "Изменить облачный пароль" else "Включить облачный пароль")
            .setView(box).setPositiveButton("Далее") { _, _ ->
                val password = first.text.toString()
                val repeated = second.text.toString()
                val help = hint.text.toString().trim().ifEmpty { null }
                first.setText(""); second.setText(""); hint.setText("")
                if (password.isEmpty() || password != repeated) { toast("Пароли пустые или не совпадают"); return@setPositiveButton }
                if (help != null && help.contains(password, ignoreCase = true)) { toast("Подсказка не должна содержать пароль"); return@setPositiveButton }
                if (panel.enabled) commitPassword(panel, password, help, false)
                else {
                    if (busy) return@setPositiveButton
                    busy = true
                    MaxClient.prepareTwoFactor(panel.trackId, password, help) { failure -> AndroidUtilities.runOnUIThread {
                    busy = false
                    if (destroyed) return@runOnUIThread
                    if (failure != null) { toast("Пароль или подсказка не приняты. Откройте настройку заново"); return@runOnUIThread }
                    showDialog(AlertDialog.Builder(context).setTitle("Почта восстановления")
                    .setMessage("Почта поможет восстановить доступ, если вы забудете облачный пароль.")
                    .setPositiveButton("Добавить почту") { _, _ -> recoveryEmail(panel.trackId) { commitPassword(panel, password, help, true) } }
                    .setNegativeButton("Без почты") { _, _ ->
                        showDialog(AlertDialog.Builder(context).setTitle("Продолжить без почты?")
                            .setMessage("При потере пароля восстановить доступ может быть невозможно.")
                            .setPositiveButton("Продолжить") { _, _ -> commitPassword(panel, password, help, false) }
                            .setNegativeButton("Отмена", null).create())
                    }.create())
                    } }
                }
            }.setNegativeButton("Отмена") { _, _ -> first.setText(""); second.setText(""); hint.setText("") }.create())
    }

    private fun recoveryEmail(track: String, onVerified: () -> Unit) {
        secretField("Почта восстановления", "Адрес электронной почты") { email ->
            if (busy) return@secretField
            busy = true
            MaxClient.verifyRecoveryEmail(track, email.trim()) { _, error -> AndroidUtilities.runOnUIThread {
                busy = false
                if (destroyed) return@runOnUIThread
                if (error != null) { toast("Не удалось отправить код на почту"); return@runOnUIThread }
                fun askCode() {
                    secretField("Подтверждение почты", "Код из письма") { code ->
                        if (busy) return@secretField
                        busy = true
                        MaxClient.checkRecoveryCode(track, code.trim()) { failure -> AndroidUtilities.runOnUIThread {
                            busy = false
                            if (!destroyed) {
                                if (failure == null) onVerified() else { toast("Код не принят. Попробуйте снова"); askCode() }
                            }
                        } }
                    }
                }
                askCode()
            } }
        }
    }

    private fun commitPassword(panel: MaxClient.TwoFactorPanel, password: String?, hint: String?, email: Boolean,
                               remove: Boolean = false, emailOnly: Boolean = false) {
        if (busy || destroyed || MaxStore.accountId != accountId) return
        busy = true
        MaxClient.saveTwoFactor(panel.trackId, password, hint, panel.enabled, email, remove, emailOnly) { error -> AndroidUtilities.runOnUIThread {
            busy = false
            if (destroyed) return@runOnUIThread
            if (error != null) toast("Изменение не подтверждено. Проверьте состояние облачного пароля перед повтором")
            else {
                MaxClient.twoFactorPanel { fresh, failure -> AndroidUtilities.runOnUIThread {
                    if (!destroyed) toast(
                        if (failure != null || fresh == null) "Запрос принят. Проверьте состояние облачного пароля"
                        else if (fresh.enabled == remove) "Состояние пока не изменилось. Проверьте позже перед повтором"
                        else if (fresh.enabled) "Облачный пароль включён" else "Облачный пароль выключен"
                    )
                } }
            }
        } }
    }

    private fun refreshStorage(clear: Boolean = false) {
        val owner = storageOwner ?: return
        if (storagePending || destroyed || owner != MaxAuthRuntime.namespace) return
        storagePending = true
        storageClearing = clear
        rebuild()
        MaxImages.inspectStorage(owner, clear) { size ->
            if (!destroyed && owner == MaxAuthRuntime.namespace) {
                storageBytes = size
                storagePending = false
                storageClearing = false
                if (clear) toast(if (size == null) "Не удалось полностью очистить кеш" else "Кеш изображений очищен")
                rebuild()
            }
        }
    }

    private fun confirmClearImages() {
        val context = parentActivity ?: return
        if (storagePending || storageOwner != MaxAuthRuntime.namespace) return
        showDialog(AlertDialog.Builder(context).setTitle("Очистить кеш изображений?")
            .setMessage("Аватары, фотографии и миниатюры этого аккаунта будут загружаться заново при просмотре. Переписка, неотправленные сообщения и файлы в «Загрузках» останутся на месте.")
            .setPositiveButton("Очистить") { _, _ -> refreshStorage(true) }
            .setNegativeButton("Отмена", null).create())
    }

    private fun rebuild() {
        if (destroyed || MaxStore.accountId != accountId || !::listView.isInitialized) return
        rows.clear()
        rows.add(Row.Header)
        val me = me()
        me?.phoneText?.takeIf { it.isNotEmpty() }?.let { rows.add(Row.Info(it, "Номер телефона")) }
        rows.add(Row.Info(MaxStore.accountId.toString(), "ID в MAX") {
            AndroidUtilities.addToClipboard(MaxStore.accountId.toString())
            toast("ID скопирован")
        })
        rows.add(Row.Shadow)
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_edit, "Изменить имя") { editName() })
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_addphoto, "Сменить фото") { pickPhoto() })
        profilePhotoId?.let { rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_delete, "Удалить фото", red = true) { confirmRemovePhoto(it) }) }
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_edit, "Конфиденциальность") { privacy() })
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_block, "Облачный пароль") { openPassword() })
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_retry, "Обновить данные аккаунта") { load(); rebuild() })
        rows.add(Row.Shadow)

        if (storageOwner != null && storageOwner == MaxAuthRuntime.namespace) {
            rows.add(Row.Section("Память устройства"))
            val amount = storageBytes
            val label = when {
                storageClearing -> "Очищаем…"
                storagePending -> "Считаем…"
                amount == null -> "Проверить ещё раз"
                amount == 0L -> "0 Б"
                else -> android.text.format.Formatter.formatShortFileSize(listView.context, amount)
            }
            rows.add(Row.Info(label, "Кеш изображений MAX") { refreshStorage() })
            if (!storagePending && amount != null && amount > 0) rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_delete, "Очистить кеш изображений") { confirmClearImages() })
            rows.add(Row.Note("Только аватары, фото и миниатюры, сохранённые для этого аккаунта с момента обновления. Очистка не затрагивает чаты и файлы в «Загрузках»."))
            rows.add(Row.Shadow)
        }

        rows.add(Row.Section("Активные сеансы"))
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_link, "Вход в MAX Web по ссылке из QR") { askWebLoginLink() })
        val list = sessions
        when {
            sessionsError -> rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_retry, "Не удалось загрузить сеансы — повторить") { load(); rebuild() })
            list == null -> rows.add(Row.Note("Загружаем…"))
            else -> {
                val fmt = SimpleDateFormat("d MMM, HH:mm", Locale("ru"))
                list.forEach { s ->
                    val parts = listOf(s.info, s.location, if (s.time > 0) fmt.format(Date(s.time)) else "")
                        .filter { it.isNotEmpty() }.joinToString(" · ")
                    rows.add(Row.Info(s.client.ifEmpty { "Неизвестное устройство" } + if (s.current) " — это устройство" else "", parts))
                }
                if (list.count { !it.current } > 0) {
                    rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_block, "Завершить другие сеансы", red = true) { confirmCloseSessions() })
                }
            }
        }
        rows.add(Row.Shadow)

        rows.add(Row.Section("Чёрный список"))
        val blockedList = blocked
        when {
            blockedError -> rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_retry, "Не удалось загрузить чёрный список — повторить") { load(); rebuild() })
            blockedList == null -> rows.add(Row.Note("Загружаем…"))
            blockedList.isEmpty() -> rows.add(Row.Note("Никого нет"))
            else -> blockedList.forEach { rows.add(Row.Person(it)) }
        }
        rows.add(Row.Shadow)
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_contact_add, "Заблокировать пользователя") {
            presentFragment(MaxContactPickerFragment("Заблокировать", (blocked ?: emptyList()).map { it.id }.toSet()) { ids ->
                if (ids.size != 1) { toast("Выберите одного пользователя"); return@MaxContactPickerFragment }
                val id = ids.first()
                val context = parentActivity ?: return@MaxContactPickerFragment
                showDialog(AlertDialog.Builder(context).setTitle("Заблокировать пользователя")
                    .setMessage("Заблокировать ${MaxContacts.get(id)?.name ?: id}?")
                    .setPositiveButton("Заблокировать") { _, _ ->
                        MaxClient.setBlocked(id, true) { error -> AndroidUtilities.runOnUIThread {
                            if (error != null) toast("Не удалось заблокировать") else load()
                        } }
                    }.setNegativeButton("Отмена", null).create())
            })
        })
        rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_leave, "Выйти из MAX", red = true) { confirmLogout() })
        rows.add(Row.Shadow)
        adapter.notifyDataSetChanged()
    }

    private fun input(context: Context, hint: String, value: String): EditText {
        val view = EditText(context)
        view.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        view.hint = hint
        view.setText(value)
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18f)
        view.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
        view.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint))
        return view
    }

    /** Своё имя — опкод 16 (Komet updateProfileName). */
    private fun editName() {
        val context = parentActivity ?: return
        val me = me()
        val first = input(context, "Имя", me?.firstName ?: "")
        val last = input(context, "Фамилия", me?.lastName ?: "")
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
        box.addView(first)
        box.addView(last)
        showDialog(
            AlertDialog.Builder(context)
                .setTitle("Ваше имя")
                .setView(box)
                .setPositiveButton("Сохранить") { _, _ ->
                    val f = first.text.toString().trim()
                    if (f.isEmpty()) return@setPositiveButton
                    MaxClient.updateProfileName(f, last.text.toString().trim()) { e ->
                        toast(if (e == null) "Имя изменено" else "Не получилось: " + MaxLog.describe(e))
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    private fun pickPhoto() {
        val intent = Intent(Intent.ACTION_GET_CONTENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "image/*"
        try {
            startActivityForResult(Intent.createChooser(intent, null), REQ_PHOTO)
        } catch (e: Throwable) {
            toast("Нет приложения для выбора фото")
        }
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_PHOTO || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val context = parentActivity ?: return
        toast("Загружаем фото…")
        Thread {
            try {
                val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16384)
                    var total = 0
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 8 * 1024 * 1024) { "Фото больше 8 МБ" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } ?: throw IllegalStateException("фото не открылось")
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 1280 || bounds.outHeight / sample > 1280) sample *= 2
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                require(bitmap != null) { "Не удалось обработать фото" }
                val matrix = android.graphics.Matrix()
                val orientation = try { android.media.ExifInterface(java.io.ByteArrayInputStream(raw)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1) } catch (_: Exception) { 1 }
                when (orientation) {
                    2 -> matrix.setScale(-1f, 1f)
                    3 -> matrix.setRotate(180f)
                    4 -> matrix.setScale(1f, -1f)
                    5 -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
                    6 -> matrix.setRotate(90f)
                    7 -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
                    8 -> matrix.setRotate(-90f)
                }
                val oriented = try { if (matrix.isIdentity) bitmap else android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true) }
                    catch (e: Throwable) { bitmap.recycle(); throw e }
                val bytes = try { java.io.ByteArrayOutputStream().use { out ->
                    require(oriented.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out))
                    out.toByteArray()
                } } finally { if (oriented !== bitmap) oriented.recycle(); bitmap.recycle() }
                MaxClient.updateProfilePhoto(bytes) { e ->
                    AndroidUtilities.runOnUIThread {
                        if (destroyed || MaxStore.accountId != accountId) return@runOnUIThread
                        if (e == null) {
                            toast("Фото обновлено")
                            load()
                        } else toast("Не получилось: " + MaxLog.describe(e))
                    }
                }
            } catch (e: Throwable) {
                toast("Не получилось: " + MaxLog.describe(e))
            }
        }.start()
    }

    private fun confirmRemovePhoto(photoId: Long) {
        val context = parentActivity ?: return
        if (busy || destroyed || MaxStore.accountId != accountId) return
        showDialog(AlertDialog.Builder(context)
            .setTitle("Удалить фото профиля")
            .setMessage("Удалить текущее фото профиля MAX?")
            .setPositiveButton("Удалить") { _, _ ->
                if (busy || destroyed || MaxStore.accountId != accountId || profilePhotoId != photoId) return@setPositiveButton
                busy = true
                MaxClient.removeProfilePhoto(photoId) { freshPhotoId, error -> AndroidUtilities.runOnUIThread {
                    if (destroyed || MaxStore.accountId != accountId) return@runOnUIThread
                    busy = false
                    if (error == null) {
                        profilePhotoId = freshPhotoId
                        toast("Фото удалено")
                        rebuild()
                    } else toast("Не получилось удалить фото: " + MaxLog.describe(error))
                } }
            }
            .setNegativeButton("Отмена", null)
            .create())
    }

    private var webLoginPending = false

    private fun askWebLoginLink() {
        val context = parentActivity ?: return
        if (webLoginPending || !MaxClient.isLoggedIn) return
        val epoch = MaxClient.accountEpoch
        val input = EditText(context).apply {
            hint = "https://max.ru/:auth/…"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        showDialog(AlertDialog.Builder(context).setTitle("Ссылка из QR-кода MAX Web").setView(input)
            .setPositiveButton("Продолжить") { _, _ ->
                val link = MaxWebQrLink.parse(input.text.toString())
                input.text.clear()
                if (link == null) {
                    Toast.makeText(context, "Некорректная ссылка MAX Web", Toast.LENGTH_SHORT).show()
                } else if (epoch == MaxClient.accountEpoch) {
                    AndroidUtilities.runOnUIThread {
                        if (parentActivity != null && epoch == MaxClient.accountEpoch) {
                            confirmWebLogin(context, link, epoch)
                        }
                    }
                }
            }.setNegativeButton("Отмена", null).create())
    }

    private fun confirmWebLogin(context: Context, link: String, epoch: Long) {
        showDialog(AlertDialog.Builder(context).setTitle("Разрешить вход в MAX Web?")
            .setMessage("Подтверждайте только QR-код, который открыт в вашем браузере. Вход будет выполнен в текущий аккаунт MAX.")
            .setPositiveButton("Разрешить вход") { _, _ ->
                if (webLoginPending || epoch != MaxClient.accountEpoch || !MaxClient.isLoggedIn) return@setPositiveButton
                webLoginPending = true
                MaxClient.approveWebSession(link, epoch) { success -> AndroidUtilities.runOnUIThread {
                    webLoginPending = false
                    if (parentActivity == null || epoch != MaxClient.accountEpoch) return@runOnUIThread
                    Toast.makeText(context, if (success) "Вход в MAX Web подтверждён" else "MAX не подтвердил вход",
                        Toast.LENGTH_SHORT).show()
                    if (success) { load(); rebuild() }
                } }
            }.setNegativeButton("Отмена", null).create())
    }

    private fun confirmCloseSessions() {
        val context = parentActivity ?: return
        showDialog(
            AlertDialog.Builder(context)
                .setTitle("Завершить другие сеансы")
                .setMessage("Выйти из MAX на всех устройствах, кроме этого?")
                .setPositiveButton("Завершить") { _, _ ->
                    if (busy || destroyed || MaxStore.accountId != accountId) return@setPositiveButton
                    busy = true
                    MaxClient.closeOtherSessions { e ->
                        AndroidUtilities.runOnUIThread {
                            busy = false
                            if (destroyed || MaxStore.accountId != accountId) return@runOnUIThread
                            toast(if (e == null) "Другие сеансы завершены" else "Не удалось завершить сеансы")
                            if (e == null) load()
                        }
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    private fun confirmUnblock(contact: MaxContact) {
        val context = parentActivity ?: return
        showDialog(
            AlertDialog.Builder(context)
                .setTitle("Разблокировать")
                .setMessage("Разблокировать ${contact.name}?")
                .setPositiveButton("Разблокировать") { _, _ ->
                    if (busy || destroyed || MaxStore.accountId != accountId) return@setPositiveButton
                    busy = true
                    MaxClient.setBlocked(contact.id, false) { e ->
                        AndroidUtilities.runOnUIThread {
                            busy = false
                            if (destroyed || MaxStore.accountId != accountId) return@runOnUIThread
                            if (e != null) toast("Не получилось: " + MaxLog.describe(e))
                            else {
                                blocked = blocked?.filter { it.id != contact.id }
                                rebuild()
                            }
                        }
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    private fun confirmLogout() {
        if (destroyed || logoutBusy) return
        val context = parentActivity ?: return
        showDialog(
            AlertDialog.Builder(context)
                .setTitle("Выйти из MAX")
                .setMessage("Аккаунт MAX будет отключён на этом устройстве. Telegram это не затронет.")
                .setPositiveButton("Выйти") { _, _ ->
                    performLogout()
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    private fun performLogout() {
        if (destroyed || logoutBusy) return
        logoutBusy = true
        val operation = ++logoutOperation
        MaxClient.logout { error -> AndroidUtilities.runOnUIThread {
            if (destroyed || operation != logoutOperation) return@runOnUIThread
            logoutBusy = false
            if (error == null) finishFragment() else {
                val context = parentActivity ?: return@runOnUIThread
                showDialog(AlertDialog.Builder(context).setTitle("Не удалось выйти")
                    .setMessage("Не удалось сохранить выход. Отправка отключена. Повторите завершение выхода.")
                    .setPositiveButton("Повторить") { _, _ -> performLogout() }
                    .setNegativeButton("Отмена", null).create())
            }
        } }
    }

    private fun toast(text: String) {
        AndroidUtilities.runOnUIThread {
            if (destroyed) return@runOnUIThread
            val context = parentActivity ?: return@runOnUIThread
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    private inner class Adapter : RecyclerListView.SelectionAdapter() {
        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean {
            val row = rows.getOrNull(holder.adapterPosition)
            return row is Row.Action || row is Row.Person || (row is Row.Info && row.onClick != null)
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            Row.Header -> 0
            is Row.Action -> 1
            is Row.Section -> 2
            is Row.Info -> 3
            is Row.Person -> 4
            is Row.Note -> 5
            Row.Shadow -> 6
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val context = parent.context
            val white = Theme.getColor(Theme.key_windowBackgroundWhite)
            val view: View = when (viewType) {
                0 -> HeaderView(context)
                1 -> org.telegram.ui.Cells.TextCell(context).also { it.setBackgroundColor(white) }
                2 -> org.telegram.ui.Cells.HeaderCell(context).also { it.setBackgroundColor(white) }
                3 -> org.telegram.ui.Cells.TextDetailCell(context).also { it.setBackgroundColor(white) }
                4 -> MaxContactCell(context).also { it.setBackgroundColor(white) }
                5 -> org.telegram.ui.Cells.TextInfoPrivacyCell(context)
                else -> org.telegram.ui.Cells.ShadowSectionCell(context)
            }
            view.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            return RecyclerListView.Holder(view)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val next = rows.getOrNull(position + 1)
            when (val row = rows[position]) {
                Row.Header -> (holder.itemView as HeaderView).bind()
                is Row.Action -> {
                    val cell = holder.itemView as org.telegram.ui.Cells.TextCell
                    cell.setTextAndIcon(row.title, row.icon, next is Row.Action)
                    if (row.red) cell.setColors(Theme.key_text_RedRegular, Theme.key_text_RedRegular)
                    else cell.setColors(Theme.key_windowBackgroundWhiteGrayIcon, Theme.key_windowBackgroundWhiteBlackText)
                }
                is Row.Section -> (holder.itemView as org.telegram.ui.Cells.HeaderCell).setText(row.title)
                is Row.Info -> (holder.itemView as org.telegram.ui.Cells.TextDetailCell)
                    .setTextAndValue(row.value, row.label, next is Row.Info || next is Row.Action)
                is Row.Person -> {
                    val cell = holder.itemView as MaxContactCell
                    cell.resetColors()
                    cell.needDivider = next is Row.Person
                    cell.bind(row.contact)
                }
                is Row.Note -> (holder.itemView as org.telegram.ui.Cells.TextInfoPrivacyCell).setText(row.text)
                Row.Shadow -> {}
            }
        }

        override fun getItemCount(): Int = rows.size
    }

    /** Шапка: своя аватарка (нажатие — сменить), имя и «в сети», как профиль Telegram. */
    private inner class HeaderView(context: Context) : LinearLayout(context) {
        private val avatar = BackupImageView(context)
        private val name = TextView(context)
        private val status = TextView(context)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Theme.getColor(Theme.key_avatar_backgroundActionBarBlue))
            setPadding(0, AndroidUtilities.dp(4f), 0, AndroidUtilities.dp(20f))
            avatar.setRoundRadius(AndroidUtilities.dp(45f))
            avatar.setOnClickListener { pickPhoto() }
            addView(avatar, LayoutHelper.createLinear(90, 90))
            name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 20f)
            name.typeface = AndroidUtilities.bold()
            name.gravity = Gravity.CENTER
            name.setTextColor(Theme.getColor(Theme.key_profile_title))
            addView(name, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24f, 12f, 24f, 0f))
            status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14f)
            status.gravity = Gravity.CENTER
            status.setTextColor(Theme.getColor(Theme.key_avatar_subtitleInProfileBlue))
            status.text = "в сети"
            addView(status, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24f, 2f, 24f, 0f))
        }

        fun bind() {
            val me = me()
            val title = me?.name ?: "Мой аккаунт"
            name.text = MaxBubbles.emojify(title, name)
            MaxImages.bindAvatar(avatar, MaxStore.accountId, title, me?.avatarUrl, 90)
        }
    }

    companion object {
        private const val REQ_PHOTO = 7301
    }
}
