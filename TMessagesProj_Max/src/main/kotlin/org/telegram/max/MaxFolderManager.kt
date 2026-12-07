package org.telegram.max

import android.text.InputFilter
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import android.app.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme

/** Small folder editor and manager backed by the checked-in Komet folder RPC contract. */
object MaxFolderManager {
    private val filterLabels = listOf(
        "Непрочитанные" to MaxFolder.UNREAD,
        "Прочитанные" to MaxFolder.READ,
        "Каналы" to MaxFolder.CHANNEL,
        "Группы" to MaxFolder.CHAT,
        "Личные чаты" to MaxFolder.DIALOG,
        "Я владелец" to MaxFolder.OWNER,
        "Я администратор" to MaxFolder.ADMIN,
        "Контакты" to MaxFolder.CONTACT,
        "Не контакты" to MaxFolder.NOT_CONTACT,
        "Боты" to MaxFolder.BOT,
        "Без звука" to MaxFolder.MUTED,
        "Со звуком" to MaxFolder.NOT_MUTED,
    )

    fun show(fragment: BaseFragment) {
        showList(fragment)
    }

    private fun showList(fragment: BaseFragment) {
        val context = fragment.parentActivity ?: return
        val epoch = MaxClient.accountEpoch
        val folders = MaxClient.folders
        val titles = folders.map { (it.emoji?.let { emoji -> "$emoji " } ?: "") + it.title }.toTypedArray()
        val builder = AlertDialog.Builder(context)
            .setTitle("Папки чатов MAX")
            .setItems(titles) { _, index ->
                if (epoch != MaxClient.accountEpoch) { notify(fragment, "Аккаунт изменился, откройте список папок заново"); return@setItems }
                showActions(fragment, folders.getOrNull(index) ?: return@setItems)
            }
            .setPositiveButton("Создать папку") { _, _ ->
                if (epoch != MaxClient.accountEpoch) notify(fragment, "Аккаунт изменился, откройте список папок заново") else showEditor(fragment, null)
            }
            .setNegativeButton("Закрыть", null)
        fragment.showDialog(builder.create())
    }

    private fun showActions(fragment: BaseFragment, folder: MaxFolder) {
        val context = fragment.parentActivity ?: return
        val epoch = MaxClient.accountEpoch
        val actions = ArrayList<String>()
        val ids = ArrayList<Int>()
        if (folder.canEditTitle || folder.canEditFilters) { actions.add("Изменить"); ids.add(0) }
        if (folder.canDelete) { actions.add("Удалить"); ids.add(1) }
        actions.add("Переместить выше"); ids.add(2)
        actions.add("Переместить ниже"); ids.add(3)
        fragment.showDialog(AlertDialog.Builder(context).setTitle(folder.title).setItems(actions.toTypedArray()) { _, index ->
            if (epoch != MaxClient.accountEpoch || MaxClient.folders.none { it.id == folder.id }) {
                notify(fragment, "Аккаунт или папка изменились. Откройте список папок заново")
                return@setItems
            }
            when (ids[index]) {
                0 -> showEditor(fragment, folder)
                1 -> fragment.showDialog(AlertDialog.Builder(context).setTitle("Удалить папку?")
                    .setMessage("Папка «${folder.title}» будет удалена.")
                    .setPositiveButton("Удалить") { _, _ ->
                        MaxClient.deleteFolder(folder.id) { error -> AndroidUtilities.runOnUIThread {
                            if (error != null) notify(fragment, "Не удалось удалить папку: ${MaxLog.describe(error)}")
                            else showList(fragment)
                        } }
                    }.setNegativeButton("Отмена", null).create())
                2, 3 -> {
                    val order = MaxClient.folders.map { it.id }.toMutableList()
                    val from = order.indexOf(folder.id)
                    val to = (from + if (ids[index] == 2) -1 else 1).coerceIn(0, order.lastIndex)
                    if (from != to) { val moved = order.removeAt(from); order.add(to, moved); MaxClient.reorderFolders(order) { e -> AndroidUtilities.runOnUIThread {
                        if (e != null) notify(fragment, "Не удалось изменить порядок: ${MaxLog.describe(e)}") else showList(fragment)
                    } } }
                }
            }
        }.setNegativeButton("Назад") { _, _ -> showList(fragment) }.create())
    }

    private fun showEditor(
        fragment: BaseFragment,
        folder: MaxFolder?,
        initialTitle: String = folder?.title.orEmpty(),
        initialInclude: Set<Long> = folder?.include.orEmpty(),
        initialFilters: Set<Int> = folder?.filters.orEmpty(),
        initialFavorites: List<Long> = folder?.favorites.orEmpty(),
    ) {
        val context = fragment.parentActivity ?: return
        val editorEpoch = MaxClient.accountEpoch
        val title = EditText(context).apply {
            hint = "Название папки"
            setTextSize(16f)
            setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
            setHintTextColor(Theme.getColor(Theme.key_dialogTextHint))
            filters = arrayOf(InputFilter.LengthFilter(20))
            setText(initialTitle)
            isEnabled = folder?.canEditTitle != false
        }
        val include = initialInclude.toMutableSet()
        val selected = initialFilters.toMutableSet()
        val favorites = initialFavorites.toMutableList()
        val filterText = TextView(context).apply { setTextColor(Theme.getColor(Theme.key_dialogTextBlack)); setPadding(0, AndroidUtilities.dp(12f), 0, AndroidUtilities.dp(12f)) }
        val chatsText = TextView(context).apply { setTextColor(Theme.getColor(Theme.key_dialogTextBlack)); setPadding(0, AndroidUtilities.dp(12f), 0, AndroidUtilities.dp(12f)) }
        val favoritesText = TextView(context).apply {
            text = "Закреплённые сверху (${favorites.size})"
            setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
            setPadding(0, AndroidUtilities.dp(12f), 0, AndroidUtilities.dp(12f))
        }
        fun updateLabels() {
            filterText.text = "Фильтры: " + (filterLabels.filter { it.second in selected }.joinToString { it.first }.ifEmpty { "не выбраны" })
            chatsText.text = "Отдельно добавленные чаты: ${include.size}"
        }
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
            addView(title)
            addView(filterText)
            addView(chatsText)
            addView(favoritesText)
        }
        val builder = AlertDialog.Builder(context)
            .setTitle(if (folder == null) "Новая папка" else "Изменить папку")
            .setView(form)
            .setPositiveButton("Сохранить") { _, _ ->
                if (editorEpoch != MaxClient.accountEpoch || (folder != null && MaxClient.folders.none { it.id == folder.id })) {
                    notify(fragment, "Аккаунт или папка изменились. Откройте редактор заново")
                    return@setPositiveButton
                }
                val cleanTitle = title.text.toString().trim()
                if (cleanTitle.isEmpty()) { notify(fragment, "Введите название папки"); return@setPositiveButton }
                MaxClient.saveFolder(folder, cleanTitle, include, selected, favorites) { error ->
                    AndroidUtilities.runOnUIThread {
                        if (error != null) notify(fragment, "Не удалось сохранить папку: ${MaxLog.describe(error)}") else showList(fragment)
                    }
                }
            }
            .setNegativeButton("Отмена", null)
        if (folder?.canEditFilters != false) filterText.setOnClickListener {
            chooseFilters(fragment, selected) { next -> showEditor(fragment, folder, title.text.toString(), include, next, favorites) }
            }
        if (folder?.canEditFilters != false) chatsText.setOnClickListener {
            chooseChats(fragment, include) { next -> showEditor(fragment, folder, title.text.toString(), next, selected, favorites) }
        }
        favoritesText.setOnClickListener {
            chooseFavorites(fragment, favorites) { next -> showEditor(fragment, folder, title.text.toString(), include, selected, next) }
        }
        updateLabels()
        fragment.showDialog(builder.create())
    }

    private fun chooseFilters(fragment: BaseFragment, selected: Set<Int>, done: (Set<Int>) -> Unit) {
        val context = fragment.parentActivity ?: return
        val labels = filterLabels.map { it.first }.toTypedArray()
        val working = selected.toMutableSet()
        val checked = BooleanArray(filterLabels.size) { filterLabels[it].second in working }
        fragment.showDialog(AlertDialog.Builder(context).setTitle("Фильтры")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val code = filterLabels[which].second
                if (isChecked) working.add(code) else working.remove(code)
            }.setPositiveButton("Готово") { _, _ -> done(working) }.setNegativeButton("Отмена", null).create())
    }

    private fun chooseChats(fragment: BaseFragment, include: Set<Long>, done: (Set<Long>) -> Unit) {
        val context = fragment.parentActivity ?: return
        val chats = MaxClient.chats
        val labels = chats.map { it.title }.toTypedArray()
        val working = include.toMutableSet()
        val checked = BooleanArray(chats.size) { chats[it].id in working }
        fragment.showDialog(AlertDialog.Builder(context).setTitle("Отдельные чаты")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val id = chats[which].id
                if (isChecked) working.add(id) else working.remove(id)
            }.setPositiveButton("Готово") { _, _ -> done(working) }.setNegativeButton("Отмена", null).create())
    }

    private fun chooseFavorites(fragment: BaseFragment, favorites: List<Long>, done: (List<Long>) -> Unit) {
        val context = fragment.parentActivity ?: return
        val chats = MaxClient.chats
        val labels = chats.map { it.title }.toTypedArray()
        val working = favorites.toMutableList()
        val checked = BooleanArray(chats.size) { chats[it].id in working }
        fragment.showDialog(AlertDialog.Builder(context).setTitle("Закреплённые чаты")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val id = chats[which].id
                if (isChecked) { if (id !in working) working.add(id) } else working.remove(id)
            }.setPositiveButton("Готово") { _, _ -> done(working) }.setNegativeButton("Отмена", null).create())
    }

    private fun notify(fragment: BaseFragment, text: String) {
        val context = fragment.parentActivity ?: return
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    }
}
