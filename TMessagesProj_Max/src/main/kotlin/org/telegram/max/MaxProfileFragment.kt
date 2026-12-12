package org.telegram.max

import android.content.Context
import org.telegram.ui.ActionBar.AlertDialog
import android.widget.FrameLayout
import android.widget.EditText
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView

/**
 * Профиль в MAX: собеседник личного диалога или группа/канал. У человека — аватарка,
 * статус, телефон (нажатие копирует), «Написать». У группы — участники.
 */
class MaxProfileFragment(private val chatId: Long, private val userId: Long) :
    BaseFragment(), MaxClient.Listener {

    private val rows = ArrayList<Row>()
    private val adapter = Adapter()
    private var members: List<MaxContact> = emptyList()
    private var memberMarker = 0L
    private var membersEnd = false
    private var membersLoading = false
    private var membersError = false
    private var membersGeneration = 0
    private var destroyed = false
    private var managementBusy = false
    private var detailsGeneration = 0
    private var commonChats: List<MaxCommonChat> = emptyList()
    private val sharedContentEpoch = MaxClient.accountEpoch
    private var commonChatsLoading = false
    private var commonChatsError = false
    private var commonChatsLoaded = false

    /** Сырой объект контакта из опкода 32: описание, ссылка, регистрация, страна. */
    private var info: org.json.JSONObject? = null

    /** Свежие сведения о группе или канале из опкода 48. */
    private var chatRaw: org.json.JSONObject? = null

    /** Фото профиля человека (опкод 39), первым — текущее. */
    private var photos: List<String> = emptyList()

    /** Последние фото и видео переписки (опкод 51). */
    private enum class Content(val label: String, val types: List<String>) {
        MEDIA("Медиа", listOf("PHOTO", "VIDEO")), FILES("Файлы", listOf("FILE")),
        VOICE("Голосовые", listOf("AUDIO")), LINKS("Ссылки", listOf("SHARE"))
    }
    private class ContentPage {
        val messages = ArrayList<MaxMessage>()
        var started = false
        var loading = false
        var end = false
        var error = false
        var total = 0
    }
    private val content = Content.values().associateWith { ContentPage() }
    private var selectedContent = Content.MEDIA
    private lateinit var listView: RecyclerListView

    private val chat: MaxChat?
        get() = if (chatId != 0L || userId == 0L) MaxClient.chatById(chatId) ?: MaxChat.parse(chatRaw) else null

    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setAllowOverlayTitle(true)
        actionBar.setTitle("")
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) finishFragment()
            }
        })

        listView = RecyclerListView(context)
        listView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray))
        // Шапка профиля — одним цветом с панелью сверху, без тени, как в Telegram.
        actionBar.setBackgroundColor(Theme.getColor(Theme.key_avatar_backgroundActionBarBlue))
        actionBar.setItemsColor(Theme.getColor(Theme.key_profile_title), false)
        actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_avatar_actionBarSelectorBlue), false)
        actionBar.setTitleColor(Theme.getColor(Theme.key_profile_title))
        actionBar.setCastShadows(false)
        listView.layoutManager = LinearLayoutManager(context)
        listView.adapter = adapter
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val manager = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val page = content.getValue(selectedContent)
                if (!page.loading && !page.error && !page.end && page.messages.isNotEmpty() && manager.findLastVisibleItemPosition() >= rows.size - 5) {
                    val section = selectedContent
                    recyclerView.post {
                        if (!destroyed && section == selectedContent && !page.error) loadContent(section)
                    }
                }
            }
        })
        listView.setOnItemLongClickListener(RecyclerListView.OnItemLongClickListener { _, position ->
            val row = rows.getOrNull(position) as? Row.Member ?: return@OnItemLongClickListener false
            val current = chat
            if (current == null || !current.isAdmin(MaxStore.accountId) || row.contact.id == MaxStore.accountId || row.contact.id == current.ownerId || row.contact.id in current.adminIds) return@OnItemLongClickListener false
            removeMember(row.contact)
            true
        })
        listView.setOnItemClickListener(RecyclerListView.OnItemClickListener { _, position ->
            when (val row = rows.getOrNull(position)) {
                is Row.Info -> row.onClick?.invoke()
                is Row.Action -> row.onClick()
                is Row.Member -> if (row.contact.id != MaxStore.accountId) {
                    presentFragment(MaxProfileFragment(0L, row.contact.id))
                }
                else -> {}
            }
        })
        fragmentView = listView
        rebuild()
        if (userId != 0L) MaxClient.refreshPresence(listOf(userId))
        reloadMembers()
        loadDetails()
        return listView
    }

    /** Подробности как в Komet: сведения о человеке или чате, фото профиля, медиа переписки. */
    private fun loadDetails() {
        if (userId != 0L) {
            MaxClient.contactInfo(userId) { raw, _ ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed) return@runOnUIThread
                    if (raw != null) {
                        info = raw
                        rebuild()
                    }
                }
            }
            MaxClient.contactPhotos(userId) { urls, _ ->
                AndroidUtilities.runOnUIThread {
                    if (urls.isNotEmpty()) {
                        photos = urls
                        rebuild()
                    }
                }
            }
        } else if (chatId != 0L) {
            val generation = ++detailsGeneration
            MaxClient.chatInfo(chatId) { raw, _ ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || generation != detailsGeneration) return@runOnUIThread
                    if (raw != null) {
                        chatRaw = raw
                        rebuild()
                    }
                }
            }
        }
        loadContent(selectedContent)
        if (userId != 0L) loadCommonChats()
    }

    private fun loadCommonChats() {
        if (destroyed || sharedContentEpoch != MaxClient.accountEpoch) return
        if (commonChatsLoading) return
        commonChatsLoading = true
        commonChatsError = false
        MaxClient.commonChats(userId) { chats, error ->
            AndroidUtilities.runOnUIThread {
                if (destroyed || sharedContentEpoch != MaxClient.accountEpoch) return@runOnUIThread
                commonChatsLoading = false
                commonChatsError = error != null
                commonChatsLoaded = error == null
                if (error == null) commonChats = chats
                rebuild()
            }
        }
    }

    private fun openCommonChat(chatId: Long) {
        if (destroyed || isPaused() || sharedContentEpoch != MaxClient.accountEpoch) return
        if (MaxClient.chatById(chatId) != null) {
            presentFragment(MaxChatFragment(chatId))
            return
        }
        MaxClient.resolveVisibleChat(chatId, sharedContentEpoch) { result ->
            AndroidUtilities.runOnUIThread {
                if (destroyed || isPaused() || sharedContentEpoch != MaxClient.accountEpoch) return@runOnUIThread
                if (result != null) presentFragment(MaxChatFragment(chatId))
                else toast("Чат недоступен")
            }
        }
    }

    private fun loadContent(section: Content) {
        if (destroyed || sharedContentEpoch != MaxClient.accountEpoch) return
        val page = content.getValue(section)
        if (page.loading || page.end) return
        val mediaChat = if (userId != 0L) MaxClient.chatForContact(userId) else chat
        val anchor = if (page.started) page.messages.lastOrNull()?.id ?: 0L else mediaChat?.lastMessage?.id ?: 0L
        if (mediaChat == null || anchor == 0L) { page.end = true; rebuild(); return }
        page.loading = true
        page.error = false
        rebuildPreservingPosition()
        MaxClient.chatMediaPage(mediaChat.id, anchor, MEDIA_LIMIT, section.types) { result, error ->
            AndroidUtilities.runOnUIThread {
                if (destroyed || sharedContentEpoch != MaxClient.accountEpoch) return@runOnUIThread
                page.loading = false
                page.error = error != null
                if (error == null) {
                    page.started = true
                    val ids = page.messages.mapTo(HashSet()) { it.id }
                    val messages = result?.messages.orEmpty()
                    val fresh = messages.filter { ids.add(it.id) }
                    page.messages.addAll(fresh)
                    page.total = maxOf(page.total, result?.total ?: 0)
                    val attachmentCount = page.messages.sumOf { message -> message.attaches.count { it.type in section.types } }
                    page.end = fresh.isEmpty() || (page.total > 0 && attachmentCount >= page.total)
                }
                rebuildPreservingPosition()
            }
        }
    }

    private fun rebuildPreservingPosition() {
        val manager = listView.layoutManager as? LinearLayoutManager
        val position = manager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val offset = if (position != RecyclerView.NO_POSITION) manager?.findViewByPosition(position)?.top ?: 0 else 0
        rebuild()
        if (position != RecyclerView.NO_POSITION) {
            listView.post { (listView.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, offset) }
        }
    }

    /** Аватарка на весь экран; у человека листаются все его фото профиля. */
    private fun openAvatar(current: String?) {
        val activity = parentActivity ?: return
        val list = (listOfNotNull(current) + photos).filter { it.isNotBlank() }.distinct()
        if (list.isEmpty()) return
        if (userId == 0L) MaxMedia.showPhotos(activity, list, 0)
        else MaxMedia.showPhotos(activity, list, 0, photos.size) { offset, done ->
            MaxClient.contactPhotos(userId, offset) { urls, error -> done(urls, error) }
        }
    }

    private fun openMedia(message: MaxMessage) {
        val activity = parentActivity ?: return
        val attach = message.attaches.firstOrNull { it.isPhoto || it.isVideo } ?: return
        if (attach.isPhoto) {
            val urls = content.getValue(Content.MEDIA).messages.flatMap { m -> m.attaches.filter { it.isPhoto }.mapNotNull { it.url } }
            val start = urls.indexOf(attach.url).coerceAtLeast(0)
            MaxMedia.showPhotos(activity, urls, start)
        } else {
            val mediaChatId = if (userId != 0L) MaxClient.chatForContact(userId).id else chatId
            toast("Открываем видео…")
            MaxClient.videoUrl(mediaChatId, message.id, attach.videoId, attach.token ?: "") { url, error ->
                AndroidUtilities.runOnUIThread {
                    if (url != null) MaxMedia.openExternal(activity, url, "video/*")
                    else toast("Видео недоступно: " + MaxLog.describe(error))
                }
            }
        }
    }

    private fun dateText(ms: Long): String =
        java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale("ru")).format(java.util.Date(ms))

    private fun linkText(link: String): String =
        if (link.startsWith("http")) link else "https://max.ru/" + link.trimStart('@', '/')

    private fun canSeeInviteLink(current: MaxChat): Boolean =
        current.isAdmin(MaxStore.accountId) || "MEMBERS_CAN_SEE_PRIVATE_LINK" in current.options

    private fun reloadMembers() {
        membersGeneration++
        members = emptyList()
        memberMarker = 0L
        membersEnd = false
        membersLoading = false
        membersError = false
        loadMoreMembers()
    }

    private fun loadMoreMembers() {
        val current = chat ?: return
        if (current.isDialog || membersLoading || membersEnd) return
        membersLoading = true
        membersError = false
        val generation = membersGeneration
        val marker = memberMarker
        rebuild()
        MaxClient.loadMembers(current.id, marker) { page, error ->
            AndroidUtilities.runOnUIThread {
                if (generation != membersGeneration) return@runOnUIThread
                membersLoading = false
                if (error != null || page == null) membersError = true
                else {
                    val known = members.map { it.id }.toHashSet()
                    val added = page.members.filter { known.add(it.id) }
                    members = members + added
                    membersEnd = page.members.isEmpty() || added.isEmpty() || page.marker == marker
                    memberMarker = page.marker
                }
                rebuild()
            }
        }
    }

    // ---- управление группой ----

    private fun addMembers() {
        if (chat?.canAddMembers(MaxStore.accountId) != true || managementBusy) return
        presentFragment(MaxContactPickerFragment("Добавить участников", members.map { it.id }.toSet() + MaxStore.accountId) { ids ->
            val context = parentActivity ?: return@MaxContactPickerFragment
            fun submit(history: Boolean) {
                if (managementBusy) return
                managementBusy = true
                MaxClient.updateMembers(chatId, ids, add = true, showHistory = history) { error ->
                    AndroidUtilities.runOnUIThread {
                        managementBusy = false
                        if (destroyed) return@runOnUIThread
                        if (error != null) toast("Не удалось добавить: " + MaxLog.describe(error)) else { reloadMembers(); loadDetails() }
                    }
                }
            }
            showDialog(AlertDialog.Builder(context).setTitle("История переписки")
                .setMessage("Показать предыдущие сообщения новым участникам?")
                .setPositiveButton("Показать") { _, _ -> submit(true) }
                .setNegativeButton("Не показывать") { _, _ -> submit(false) }.create())
        })
    }

    private fun inviteLink(link: String) {
        val context = parentActivity ?: return
        val full = linkText(link)
        showDialog(AlertDialog.Builder(context).setTitle("Пригласить по ссылке").setMessage(full)
            .setPositiveButton("Копировать") { _, _ -> AndroidUtilities.addToClipboard(full); toast("Ссылка скопирована") }
            .setNeutralButton("Поделиться") { _, _ ->
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, full)
                }
                try { context.startActivity(android.content.Intent.createChooser(intent, "Пригласить")) }
                catch (_: Exception) { toast("Не удалось открыть отправку ссылки") }
            }.setNegativeButton("Закрыть", null).create())
    }

    private fun pickChatPhoto() {
        if (chat?.canEditInfo(MaxStore.accountId) != true || managementBusy) return
        try {
            startActivityForResult(android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
            }, 7201)
        } catch (_: Exception) { toast("Нет приложения для выбора фото") }
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (requestCode != 7201 || resultCode != android.app.Activity.RESULT_OK || managementBusy) return
        val uri = data?.data ?: return
        val context = parentActivity ?: return
        if (chat?.canEditInfo(MaxStore.accountId) != true) return
        managementBusy = true
        Thread {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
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
                } ?: throw IllegalStateException("Фото не открылось")
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Не удалось прочитать фото" }
                val options = android.graphics.BitmapFactory.Options()
                options.inSampleSize = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > 2048) options.inSampleSize *= 2
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    ?: throw IllegalStateException("Не удалось обработать фото")
                val matrix = android.graphics.Matrix()
                val orientation = try {
                    android.media.ExifInterface(java.io.ByteArrayInputStream(bytes)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
                } catch (_: Exception) { 1 }
                when (orientation) {
                    2 -> matrix.setScale(-1f, 1f)
                    3 -> matrix.setRotate(180f)
                    4 -> matrix.setScale(1f, -1f)
                    5 -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
                    6 -> matrix.setRotate(90f)
                    7 -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
                    8 -> matrix.setRotate(-90f)
                }
                val oriented = try {
                    if (matrix.isIdentity) bitmap else android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                } catch (e: Throwable) { bitmap.recycle(); throw e }
                val encoded = try {
                    java.io.ByteArrayOutputStream().use { output ->
                        require(oriented.compress(android.graphics.Bitmap.CompressFormat.JPEG, 87, output)) { "Не удалось обработать фото" }
                        output.toByteArray()
                    }
                } finally { if (oriented !== bitmap) oriented.recycle(); bitmap.recycle() }
                MaxClient.setChatPhoto(chatId, encoded) { error -> AndroidUtilities.runOnUIThread {
                    managementBusy = false
                    if (!destroyed) {
                        if (error != null) toast("Не удалось изменить фото: " + MaxLog.describe(error)) else loadDetails()
                    }
                } }
            } catch (e: Throwable) { AndroidUtilities.runOnUIThread {
                managementBusy = false
                if (!destroyed) toast("Не удалось изменить фото: " + MaxLog.describe(e))
            } }
        }.start()
    }

    private fun chatSettings() {
        val context = parentActivity ?: return
        val current = chat ?: return
        if (!current.isAdmin(MaxStore.accountId) || managementBusy) return
        val flags = listOf(
            "ONLY_ADMIN_CAN_ADD_MEMBER" to "Только администраторы добавляют участников",
            "ONLY_OWNER_CAN_CHANGE_ICON_TITLE" to "Только владелец меняет название и фото",
            "ALL_CAN_PIN_MESSAGE" to "Все участники могут закреплять сообщения",
            "MEMBERS_CAN_SEE_PRIVATE_LINK" to "Участники видят ссылку приглашения",
            "DISABLE_FORWARD" to "Запретить пересылку",
            "MESSAGE_COPY_NOT_ALLOWED" to "Запретить копирование",
            "SIGN_ADMIN" to "Подписывать публикации администраторов"
        )
        showDialog(AlertDialog.Builder(context).setTitle("Настройки чата")
            .setItems(flags.map { (key, label) -> (if (key in current.options) "✓ " else "") + label }.toTypedArray()) { _, index ->
                val (key, label) = flags[index]
                val enabled = key !in current.options
                showDialog(AlertDialog.Builder(context).setTitle(label).setMessage(if (enabled) "Включить эту настройку?" else "Выключить эту настройку?")
                    .setPositiveButton("Изменить") { _, _ ->
                        if (!managementBusy) {
                            managementBusy = true
                            MaxClient.setChatOption(chatId, key, enabled) { error -> AndroidUtilities.runOnUIThread {
                                managementBusy = false
                                if (!destroyed) {
                                    if (error != null) toast("Не удалось сохранить: " + MaxLog.describe(error)) else loadDetails()
                                }
                            } }
                        }
                    }.setNegativeButton("Отмена", null).create())
            }.setNegativeButton("Закрыть", null).create())
    }

    private fun removeMember(contact: MaxContact) {
        val current = chat ?: return
        if (!current.isAdmin(MaxStore.accountId) || contact.id == current.ownerId || contact.id in current.adminIds || contact.id == MaxStore.accountId || managementBusy) return
        val context = parentActivity ?: return
        showDialog(
            AlertDialog.Builder(context)
                .setTitle("Удалить из группы")
                .setMessage("Удалить ${contact.name} из группы?")
                .setPositiveButton("Удалить") { _, _ ->
                    if (managementBusy || destroyed) return@setPositiveButton
                    managementBusy = true
                    MaxClient.updateMembers(chatId, listOf(contact.id), add = false) { error ->
                        AndroidUtilities.runOnUIThread {
                            managementBusy = false
                            if (destroyed) return@runOnUIThread
                            if (error != null) toast("Не удалось удалить: " + MaxLog.describe(error)) else { reloadMembers(); loadDetails() }
                        }
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    private fun rename() {
        if (chat?.canEditInfo(MaxStore.accountId) != true || managementBusy) return
        val context = parentActivity ?: return
        val input = EditText(context)
        input.setText(chat?.title ?: "")
        input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18f)
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
        val wrap = FrameLayout(context)
        wrap.setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
        wrap.addView(input)
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(if (chat?.isChannel == true) "Название канала" else "Название группы")
                .setView(wrap)
                .setPositiveButton("Сохранить") { _, _ ->
                    val title = input.text.toString().trim()
                    if (title.isEmpty()) return@setPositiveButton
                    if (managementBusy || destroyed) return@setPositiveButton
                    managementBusy = true
                    MaxClient.renameChat(chatId, title) { error ->
                        AndroidUtilities.runOnUIThread {
                            managementBusy = false
                            if (destroyed) return@runOnUIThread
                            if (error != null) toast("Не удалось переименовать: " + MaxLog.describe(error)) else loadDetails()
                        }
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    private fun leave() {
        val context = parentActivity ?: return
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(if (chat?.isChannel == true) "Покинуть канал" else "Покинуть группу")
                .setMessage("Вы уверены, что хотите покинуть «${chat?.title ?: "чат"}»?")
                .setPositiveButton("Покинуть") { _, _ ->
                    if (managementBusy || destroyed) return@setPositiveButton
                    managementBusy = true
                    MaxClient.leaveChat(chatId) { error ->
                        AndroidUtilities.runOnUIThread {
                            managementBusy = false
                            if (destroyed) return@runOnUIThread
                            if (error != null) toast("Не удалось выйти: " + MaxLog.describe(error))
                            else {
                                // Переписка покинутой группы закроется сама при возврате к ней.
                                finishFragment()
                            }
                        }
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    /** Добавить в контакты или переименовать: опкод 34 ADD / UPDATE (Komet addContact, updateContact). */
    private fun editContact(inBook: Boolean) {
        val context = parentActivity ?: return
        val person = MaxContacts.get(userId)
        fun field(hint: String, value: String) = EditText(context).apply {
            this.hint = hint
            setText(value)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18f)
            setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
            setHintTextColor(Theme.getColor(Theme.key_dialogTextHint))
        }
        val first = field("Имя", person?.firstName ?: "")
        val last = field("Фамилия", person?.lastName ?: "")
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
        box.addView(first)
        box.addView(last)
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(if (inBook) "Изменить контакт" else "Добавить в контакты")
                .setView(box)
                .setPositiveButton("Сохранить") { _, _ ->
                    MaxClient.updateContact(userId, if (inBook) "UPDATE" else "ADD", first.text.toString().trim(), last.text.toString().trim()) { e ->
                        AndroidUtilities.runOnUIThread { if (e != null) toast("Не получилось: " + MaxLog.describe(e)) else rebuild() }
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
        )
    }

    /** Ответы сервера приходят в фоне — показываем всегда на главном потоке. */
    private fun toast(text: String) {
        AndroidUtilities.runOnUIThread {
            val context = parentActivity ?: return@runOnUIThread
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onFragmentCreate(): Boolean {
        MaxClient.addListener(this)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        destroyed = true
        detailsGeneration++
        membersGeneration++
        MaxClient.removeListener(this)
        super.onFragmentDestroy()
    }

    override fun onPresenceChanged(userId: Long) {
        AndroidUtilities.runOnUIThread { rebuild() }
    }

    override fun onContactsChanged() {
        AndroidUtilities.runOnUIThread { rebuild() }
    }

    private fun rebuild() {
        if (destroyed || !::listView.isInitialized) return
        rows.clear()
        val context = parentActivity
        fun copy(value: String, what: String) {
            AndroidUtilities.addToClipboard(value)
            if (context != null) Toast.makeText(context, "$what скопирован", Toast.LENGTH_SHORT).show()
        }
        if (userId != 0L) {
            val person = MaxContacts.get(userId)
            val name = person?.name ?: "Пользователь $userId"
            val actions = ArrayList<HeaderAction>()
            if (userId != MaxStore.accountId) {
                actions.add(HeaderAction(org.telegram.messenger.R.drawable.filled_profile_message_24, "Сообщение") {
                    val target = MaxClient.chatForContact(userId)
                    presentFragment(MaxChatFragment(target.id, userId), chatId != 0L)
                })
            }
            val phone = person?.phoneText.orEmpty()
            val dialogId = MaxClient.chatForContact(userId).id
            if (userId != MaxStore.accountId) {
                val muted = MaxClient.isMuted(dialogId)
                actions.add(HeaderAction(
                    if (muted) org.telegram.messenger.R.drawable.filled_profile_unmute_24 else org.telegram.messenger.R.drawable.filled_profile_mute_24,
                    if (muted) "Включить" else "Без звука",
                ) {
                    MaxClient.setMuted(dialogId, !muted) { e -> AndroidUtilities.runOnUIThread { if (e != null) toast("Не получилось: " + MaxLog.describe(e)) else rebuild() } }
                })
            }
            if (phone.isNotEmpty()) actions.add(HeaderAction(org.telegram.messenger.R.drawable.filled_profile_call_24, "Номер") { copy(phone, "Номер") })
            rows.add(Row.Header(userId, name, person?.avatarUrl ?: photos.firstOrNull(), MaxText.presence(userId), actions))
            // Как в Telegram: телефон «Мобильный», ссылка, «О себе»; дальше сведения как в Komet.
            val raw = info
            if (phone.isNotEmpty()) rows.add(Row.Info(phone, "Мобильный") { copy(phone, "Номер") })
            raw?.optString("link", "")?.takeIf { it.isNotEmpty() }?.let { link ->
                val full = linkText(link)
                rows.add(Row.Info(full, "Ссылка") { copy(full, "Адрес") })
            }
            val bio = raw?.optString("description", "")?.trim()?.ifEmpty { raw.optString("about", "").trim() }.orEmpty()
            if (bio.isNotEmpty()) rows.add(Row.Info(bio, "О себе", multiline = true) { copy(bio, "Текст") })
            raw?.optLong("registrationTime", 0L)?.takeIf { it > 0 }?.let { rows.add(Row.Info(dateText(it), "В MAX с")) }
            raw?.optString("country", "")?.takeIf { it.isNotEmpty() }?.let { rows.add(Row.Info(it, "Страна")) }
            when (raw?.optInt("gender", 0)) {
                1 -> rows.add(Row.Info("Мужской", "Пол"))
                2 -> rows.add(Row.Info("Женский", "Пол"))
            }
            rows.add(Row.Info(userId.toString(), "ID в MAX") { copy(userId.toString(), "ID") })
            rows.add(Row.Shadow)
            addMediaRows()
            if (userId != MaxStore.accountId) {
                when {
                    commonChatsLoading -> rows.add(Row.Section("Загрузка общих чатов…"))
                    commonChatsError -> rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_search, "Повторить загрузку общих чатов") { loadCommonChats() })
                    commonChatsLoaded -> {
                        rows.add(Row.Section("Общие чаты"))
                        if (commonChats.isEmpty()) rows.add(Row.Section("Общих чатов нет"))
                        else commonChats.forEach { shared ->
                                rows.add(Row.Info(shared.title, MaxText.members(shared.participantsCount)) {
                                    openCommonChat(shared.id)
                                })
                        }
                        rows.add(Row.Shadow)
                    }
                }
            }
            if (userId != MaxStore.accountId) {
                val inBook = MaxClient.contacts.any { it.id == userId }
                rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_block, "Пожаловаться", red = true) {
                    MaxComplaint.show(this, MaxComplaint.Target(6, userId))
                })
                rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_edit, if (inBook) "Изменить контакт" else "Добавить в контакты") { editContact(inBook) })
                if (inBook) rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_delete, "Удалить контакт", red = true) {
                    MaxClient.updateContact(userId, "REMOVE") { e -> AndroidUtilities.runOnUIThread { if (e != null) toast("Не получилось: " + MaxLog.describe(e)) else rebuild() } }
                })
                rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_block, "Заблокировать", red = true) {
                    MaxClient.setBlocked(userId, true) { e -> toast(if (e == null) "Пользователь заблокирован" else "Не получилось: " + MaxLog.describe(e)) }
                })
                rows.add(Row.Shadow)
            }
        } else {
            val current = chat
            val title = current?.title ?: "Чат"
            val subtitle = current?.let { if (it.participantsCount > 0) MaxText.members(it.participantsCount) else MaxText.chatSubtitle(it) } ?: ""
            val actions = ArrayList<HeaderAction>()
            if (current != null && current.isGroup) {
                if (current.canAddMembers(MaxStore.accountId)) actions.add(HeaderAction(org.telegram.messenger.R.drawable.filled_profile_member_24, "Добавить") { addMembers() })
                if (current.canEditInfo(MaxStore.accountId)) actions.add(HeaderAction(org.telegram.messenger.R.drawable.filled_profile_edit_24, "Название") { rename() })
                actions.add(HeaderAction(org.telegram.messenger.R.drawable.leave, "Выйти") { leave() })
            }
            if (current != null && current.isChannel) {
                if (current.ownerId == MaxStore.accountId) actions.add(HeaderAction(org.telegram.messenger.R.drawable.filled_profile_edit_24, "Название") { rename() })
                actions.add(HeaderAction(org.telegram.messenger.R.drawable.leave, "Выйти") { leave() })
            }
            rows.add(Row.Header(current?.avatarKey ?: chatId, title, current?.avatarUrl, subtitle, actions))
            val description = chatRaw?.optString("description", "")?.trim()?.ifEmpty { null } ?: current?.description
            if (!description.isNullOrEmpty()) rows.add(Row.Info(description, "Описание", multiline = true) { copy(description, "Текст") })
            val link = chatRaw?.optString("link", "")?.ifEmpty { null } ?: current?.link
            if (!link.isNullOrEmpty() && current != null && canSeeInviteLink(current)) {
                val full = linkText(link)
                rows.add(Row.Info(full, "Ссылка") { copy(full, "Адрес") })
            }
            rows.add(Row.Info(chatId.toString(), "ID чата") { copy(chatId.toString(), "ID") })
            if (current != null && !current.isDialog) {
                if (current.canEditInfo(MaxStore.accountId)) rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_photos, "Изменить фото") { pickChatPhoto() })
                if (current.isAdmin(MaxStore.accountId)) rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_edit, "Настройки чата") { chatSettings() })
                val invite = chatRaw?.optString("link", "")?.ifEmpty { null } ?: current.link
                if (!invite.isNullOrEmpty() && canSeeInviteLink(current)) {
                    rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_contact_add, "Пригласить по ссылке") { inviteLink(invite) })
                }
                if (current.ownerId != 0L) rows.add(Row.Info(MaxContacts.get(current.ownerId)?.name ?: current.ownerId.toString(), "Владелец") {
                    presentFragment(MaxProfileFragment(0L, current.ownerId))
                })
                current.adminIds.filter { it != current.ownerId }.forEach { id ->
                    rows.add(Row.Info(MaxContacts.get(id)?.name ?: id.toString(), "Администратор") { presentFragment(MaxProfileFragment(0L, id)) })
                }
                val muted = MaxClient.isMuted(chatId)
                rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_edit, if (muted) "Включить уведомления" else "Выключить уведомления") {
                    MaxClient.setMuted(chatId, !muted) { error -> AndroidUtilities.runOnUIThread {
                        if (error != null) toast("Не удалось сохранить: " + MaxLog.describe(error)) else rebuild()
                    } }
                })
            }
            rows.add(Row.Shadow)
            addMediaRows()
            if (current != null && !current.isDialog) {
                rows.add(Row.Section(if (current.participantsCount > 0) MaxText.members(current.participantsCount) else "Участники"))
                if (current.canAddMembers(MaxStore.accountId)) {
                    rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_contact_add, "Добавить участников") { addMembers() })
                }
                members.sortedWith(compareBy<MaxContact> { if (it.id == current.ownerId) 0 else if (it.id in current.adminIds) 1 else 2 }.thenBy { it.name.lowercase() })
                    .forEach { rows.add(Row.Member(it)) }
                if (membersLoading) rows.add(Row.Section("Загрузка участников…"))
                else if (membersError) rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_search, "Повторить загрузку участников") { loadMoreMembers() })
                else if (!membersEnd) rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_search, "Показать ещё участников") { loadMoreMembers() })
                rows.add(Row.Shadow)
            }
            if (current != null && current.isGroup) {
                rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_leave, "Покинуть группу", red = true) { leave() })
                rows.add(Row.Shadow)
            }
            if (current != null && current.isChannel) {
                rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_leave, "Покинуть канал", red = true) { leave() })
                rows.add(Row.Shadow)
            }
        }
        adapter.notifyDataSetChanged()
    }

    /** Раздел «Медиа» как в Telegram: последние фото и видео сеткой по три. */
    private fun addMediaRows() {
        rows.add(Row.Section("Общие материалы"))
        Content.values().forEach { section ->
            rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_search, (if (section == selectedContent) "✓ " else "") + section.label) {
                selectedContent = section
                if (!content.getValue(section).started) loadContent(section) else rebuild()
            })
        }
        val page = content.getValue(selectedContent)
        if (selectedContent == Content.MEDIA) page.messages.chunked(3).forEach { rows.add(Row.MediaRow(it)) }
        else page.messages.forEach { message ->
            message.attaches.filter { it.type in selectedContent.types }.forEach { attach ->
                val title = when (selectedContent) {
                    Content.FILES -> attach.name ?: "Файл"
                    Content.VOICE -> "Голосовое · " + MaxMedia.durationText(attach.duration)
                    Content.LINKS -> attach.raw.optString("url", "").ifEmpty { message.text.ifEmpty { "Ссылка" } }
                    else -> "Медиа"
                }
                rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_search, title) { openShared(message, attach) })
            }
        }
        when {
            page.loading -> rows.add(Row.Section("Загрузка…"))
            page.error -> rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_search, "Повторить загрузку") { loadContent(selectedContent) })
            page.messages.isEmpty() -> rows.add(Row.Section("Пока ничего нет"))
            !page.end -> rows.add(Row.Action(org.telegram.messenger.R.drawable.msg_search, "Показать ещё") { loadContent(selectedContent) })
        }
        rows.add(Row.Shadow)
    }

    override fun onChatsChanged() {
        AndroidUtilities.runOnUIThread { if (!destroyed) rebuild() }
    }

    override fun onResume() {
        super.onResume()
        if (!destroyed && ::listView.isInitialized && userId == 0L) loadDetails()
    }

    override fun onSessionReady() {
        AndroidUtilities.runOnUIThread { if (!destroyed && ::listView.isInitialized && userId == 0L) { reloadMembers(); loadDetails() } }
    }

    private fun openShared(message: MaxMessage, attach: MaxAttach) {
        val activity = parentActivity ?: return
        val id = if (userId != 0L) MaxClient.chatForContact(userId).id else chatId
        when {
            attach.isFile -> MaxClient.fileUrl(id, message.id, attach.fileId) { url, error ->
                AndroidUtilities.runOnUIThread {
                    if (url != null) MaxMedia.download(activity, url, attach.name ?: "file")
                    else toast("Файл недоступен: " + MaxLog.describe(error))
                }
            }
            attach.isAudio -> attach.url?.let { url -> MaxAudio.toggle(message.id, url) { toast("Не удалось воспроизвести: " + MaxLog.describe(it)) } }
            attach.type == "SHARE" -> attach.raw.optString("url", "").takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let { MaxMedia.openExternal(activity, it) }
        }
    }

    private class HeaderAction(val icon: Int, val title: String, val onClick: () -> Unit)

    private sealed class Row {
        class Header(val key: Long, val name: String, val avatar: String?, val status: String, val actions: List<HeaderAction>) : Row()
        class Info(val value: String, val label: String?, val multiline: Boolean = false, val onClick: (() -> Unit)? = null) : Row()
        class MediaRow(val items: List<MaxMessage>) : Row()
        class Action(val icon: Int, val title: String, val red: Boolean = false, val onClick: () -> Unit) : Row()
        class Section(val title: String) : Row()
        class Member(val contact: MaxContact) : Row()
        object Shadow : Row()
    }

    private inner class Adapter : RecyclerListView.SelectionAdapter() {

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean {
            val row = rows.getOrNull(holder.adapterPosition)
            return row is Row.Info || row is Row.Member || row is Row.Action
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Header -> 0
            is Row.Info -> if ((rows[position] as Row.Info).multiline) 7 else 1
            is Row.Section -> 2
            is Row.Member -> 3
            is Row.Action -> 4
            Row.Shadow -> 5
            is Row.MediaRow -> 6
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val context = parent.context
            val white = Theme.getColor(Theme.key_windowBackgroundWhite)
            val view: View = when (viewType) {
                0 -> HeaderCell(context)
                1 -> org.telegram.ui.Cells.TextDetailCell(context).also { it.setBackgroundColor(white) }
                2 -> org.telegram.ui.Cells.HeaderCell(context).also { it.setBackgroundColor(white) }
                3 -> MaxContactCell(context).also { it.setBackgroundColor(white) }
                4 -> org.telegram.ui.Cells.TextCell(context).also { it.setBackgroundColor(white) }
                6 -> MediaRowCell(context).also { it.setBackgroundColor(white) }
                7 -> org.telegram.ui.Cells.TextDetailCell(context, null, true, false).also { it.setBackgroundColor(white) }
                else -> org.telegram.ui.Cells.ShadowSectionCell(context)
            }
            view.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            return RecyclerListView.Holder(view)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val next = rows.getOrNull(position + 1)
            when (val row = rows[position]) {
                is Row.Header -> (holder.itemView as HeaderCell).bind(row) { openAvatar(row.avatar) }
                is Row.Info -> (holder.itemView as org.telegram.ui.Cells.TextDetailCell)
                    .setTextAndValue(row.value, row.label ?: "", next is Row.Info)
                is Row.Section -> (holder.itemView as org.telegram.ui.Cells.HeaderCell).setText(row.title)
                is Row.Action -> {
                    val cell = holder.itemView as org.telegram.ui.Cells.TextCell
                    cell.setTextAndIcon(row.title, row.icon, next is Row.Member || next is Row.Action)
                    if (row.red) cell.setColors(Theme.key_text_RedRegular, Theme.key_text_RedRegular)
                    else cell.setColors(Theme.key_windowBackgroundWhiteBlueIcon, Theme.key_windowBackgroundWhiteBlueButton)
                }
                is Row.Member -> {
                    val cell = holder.itemView as MaxContactCell
                    cell.resetColors()
                    cell.needDivider = next is Row.Member
                    cell.bind(row.contact)
                }
                is Row.MediaRow -> (holder.itemView as MediaRowCell).bind(row.items)
                Row.Shadow -> {}
            }
        }

        override fun getItemCount(): Int = rows.size
    }

    /**
     * Шапка профиля как в Telegram 13: цветной фон шапки, крупная аватарка, белые имя и
     * статус, ниже плитки действий (полупрозрачные, белые иконки ProfileActionsView).
     */
    private class HeaderCell(context: Context) : LinearLayout(context) {
        private val avatar = BackupImageView(context)
        private val name = TextView(context)
        private val status = TextView(context)
        private val buttons = LinearLayout(context)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Theme.getColor(Theme.key_avatar_backgroundActionBarBlue))
            setPadding(AndroidUtilities.dp(12f), AndroidUtilities.dp(4f), AndroidUtilities.dp(12f), AndroidUtilities.dp(12f))
            avatar.setRoundRadius(AndroidUtilities.dp(45f))
            addView(avatar, LayoutHelper.createLinear(90, 90))
            name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 20f)
            name.typeface = AndroidUtilities.bold()
            name.gravity = Gravity.CENTER
            name.maxLines = 2
            name.ellipsize = TextUtils.TruncateAt.END
            name.setTextColor(Theme.getColor(Theme.key_profile_title))
            addView(name, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24f, 12f, 24f, 0f))
            status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14f)
            status.gravity = Gravity.CENTER
            status.setTextColor(Theme.getColor(Theme.key_avatar_subtitleInProfileBlue))
            addView(status, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24f, 2f, 24f, 0f))
            buttons.orientation = HORIZONTAL
            addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 58, 0f, 16f, 0f, 0f))
        }

        fun bind(row: Row.Header, onAvatar: () -> Unit) {
            avatar.setOnClickListener { onAvatar() }
            name.text = MaxBubbles.emojify(row.name, name)
            status.text = row.status
            MaxImages.bindAvatar(avatar, row.key, row.name, row.avatar, 90)
            buttons.removeAllViews()
            buttons.visibility = if (row.actions.isEmpty()) GONE else VISIBLE
            row.actions.forEachIndexed { i, action ->
                val tile = LinearLayout(context)
                tile.orientation = VERTICAL
                tile.gravity = Gravity.CENTER
                tile.background = Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(12f), 0x28000000, 0x40000000)
                val icon = android.widget.ImageView(context)
                icon.setImageResource(action.icon)
                icon.colorFilter = android.graphics.PorterDuffColorFilter(0xffffffff.toInt(), android.graphics.PorterDuff.Mode.SRC_IN)
                tile.addView(icon, LayoutHelper.createLinear(24, 24))
                val label = TextView(context)
                label.text = action.title
                label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 12f)
                label.typeface = AndroidUtilities.bold()
                label.setTextColor(0xffffffff.toInt())
                label.isSingleLine = true
                tile.addView(label, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f, 4f, 0f, 0f))
                tile.setOnClickListener { action.onClick() }
                buttons.addView(tile, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1f, if (i == 0) 0 else 8, 0, 0, 0))
            }
        }
    }

    /** Строка сетки медиа: три квадратные превью, у видео — длительность. */
    private inner class MediaRowCell(context: Context) : LinearLayout(context) {
        init {
            orientation = HORIZONTAL
            setPadding(AndroidUtilities.dp(2f), 0, AndroidUtilities.dp(2f), 0)
        }

        fun bind(items: List<MaxMessage>) {
            removeAllViews()
            val side = (AndroidUtilities.displaySize.x - AndroidUtilities.dp(4f)) / 3
            for (i in 0 until 3) {
                val message = items.getOrNull(i)
                val tile = FrameLayout(context)
                if (message != null) {
                    val attach = message.attaches.first { it.isPhoto || it.isVideo }
                    val image = BackupImageView(context)
                    tile.addView(image, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
                    MaxImages.bindImage(image, attach.url, side, Theme.getColor(Theme.key_windowBackgroundGray))
                    if (attach.isVideo) {
                        val badge = TextView(context)
                        badge.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 12f)
                        badge.setTextColor(0xffffffff.toInt())
                        badge.text = "▶ " + MaxMedia.durationText(attach.duration)
                        badge.background = Theme.createRoundRectDrawable(AndroidUtilities.dp(8f), 0x88000000.toInt())
                        badge.setPadding(AndroidUtilities.dp(5f), AndroidUtilities.dp(1f), AndroidUtilities.dp(5f), AndroidUtilities.dp(1f))
                        tile.addView(badge, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM or Gravity.START, 4f, 0f, 0f, 4f))
                    }
                    tile.setOnClickListener { openMedia(message) }
                }
                val params = LinearLayout.LayoutParams(side, side)
                params.setMargins(AndroidUtilities.dp(1f), AndroidUtilities.dp(1f), AndroidUtilities.dp(1f), AndroidUtilities.dp(1f))
                addView(tile, params)
            }
        }
    }

    companion object {
        private const val MEDIA_LIMIT = 30
    }
}
