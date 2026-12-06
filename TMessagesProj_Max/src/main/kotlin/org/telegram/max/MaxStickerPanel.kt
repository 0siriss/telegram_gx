package org.telegram.max

import android.content.Context
import android.graphics.Rect
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.EditText
import android.text.TextWatcher
import android.text.Editable
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.Theme

/** Панель с данными MAX; запросы устаревают при смене вкладки или закрытии экрана. */
class MaxStickerPanel(context: Context, private val onSticker: (MaxClient.Sticker) -> Unit) : FrameLayout(context) {
    private val account = MaxStore.accountId
    private val accountEpoch = MaxClient.accountEpoch
    private val tabs = LinearLayout(context)
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val favorite = TextView(context)
    private val search = EditText(context)
    private var searchIndex: List<MaxClient.Sticker>? = null
    private var searchLoading = false
    private val runSearch = Runnable { loadSelected() }
    private var packs: List<MaxClient.StickerPack> = emptyList()
    private var openedPack: MaxClient.StickerPack? = null
    private var selected = -2L // -2: недавние, -1: избранные наборы
    private var generation = 0
    private var disposed = false
    private var favoritePending = false
    private val animatedCells = ArrayList<MaxAnimatedSticker>()
    private val stickerBounds = Rect()
    private val scroll = ScrollView(context).apply { addView(content) }

    private fun updatePlayback() {
        animatedCells.forEach { cell ->
            cell.setPlaybackVisible(cell.isShown && cell.getGlobalVisibleRect(stickerBounds))
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this || isAttachedToWindow) post { updatePlayback() }
    }

    init {
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val top = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val horizontal = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs)
        }
        top.addView(horizontal, LinearLayout.LayoutParams(0, dp(48f), 1f))
        favorite.apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            setOnClickListener { toggleFavorite() }
        }
        top.addView(favorite, LinearLayout.LayoutParams(dp(48f), dp(48f)))
        root.addView(top)
        search.apply {
            hint = "Emoji, тег или ссылка на набор"
            isSingleLine = true
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    generation++
                    AndroidUtilities.cancelRunOnUIThread(runSearch)
                    AndroidUtilities.runOnUIThread(runSearch, 250L)
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        root.addView(search, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48f)))
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> updatePlayback() }
        root.addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun refresh() {
        if (!valid()) return
        val token = ++generation
        status("Загружаем стикеры…")
        MaxClient.stickerPacks { result, error -> AndroidUtilities.runOnUIThread {
            if (!valid(token)) return@runOnUIThread
            if (error != null) { status("Не удалось загрузить наборы", true) { refresh() }; return@runOnUIThread }
            packs = result
            openedPack?.takeUnless { pack -> packs.any { it.id == pack.id } }?.let { packs = packs + it }
            searchIndex = null
            if (selected >= 0 && packs.none { it.id == selected }) selected = -2L
            renderTabs()
            loadSelected()
        } }
    }

    fun openPack(pack: MaxClient.StickerPack) {
        if (!valid()) return
        openedPack = pack
        if (packs.none { it.id == pack.id }) packs = packs + pack
        selected = pack.id
        search.setText("")
        renderTabs()
        loadSelected()
    }

    fun destroy() {
        disposed = true
        generation++
        AndroidUtilities.cancelRunOnUIThread(runSearch)
        clearContent()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        generation++
        AndroidUtilities.cancelRunOnUIThread(runSearch)
        clearContent()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (valid()) refresh()
    }

    private fun clearContent() {
        animatedCells.forEach { it.recycle() }
        animatedCells.clear()
        content.removeAllViews()
    }

    private fun valid(token: Int = generation) = !disposed && account == MaxStore.accountId && accountEpoch == MaxClient.accountEpoch && token == generation
    private fun dp(value: Float) = AndroidUtilities.dp(value)

    private fun renderTabs() {
        tabs.removeAllViews()
        fun tab(title: String, id: Long) {
            val view = TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                setTextColor(Theme.getColor(if (selected == id) Theme.key_windowBackgroundWhiteBlueText2 else Theme.key_windowBackgroundWhiteGrayText))
                gravity = Gravity.CENTER
                setPadding(dp(16f), 0, dp(16f), 0)
                contentDescription = title
                setOnClickListener { selected = id; search.setText(""); renderTabs(); loadSelected() }
                val pack = packs.firstOrNull { it.id == id }
                if (pack != null) setOnLongClickListener { showPack(pack); true }
            }
            tabs.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48f)))
        }
        tab("Недавние", -2L)
        tab("Избранные", -1L)
        packs.forEach { tab(it.name.ifEmpty { "Набор" }, it.id) }
        val pack = packs.firstOrNull { it.id == selected && it.id > 0 }
        favorite.visibility = if (pack == null) View.GONE else View.VISIBLE
        favorite.text = if (pack?.favorite == true) "★" else "☆"
        favorite.contentDescription = if (pack?.favorite == true) "Убрать набор из избранного" else "Добавить набор в избранное"
        favorite.isEnabled = !favoritePending
    }

    private fun toggleFavorite() {
        val pack = packs.firstOrNull { it.id == selected && it.id > 0 } ?: return
        if (favoritePending) return
        favoritePending = true
        renderTabs()
        MaxClient.favoriteStickerPack(pack.id, !pack.favorite) { error -> AndroidUtilities.runOnUIThread {
            if (!valid()) return@runOnUIThread
            favoritePending = false
            if (error != null) status("Не удалось изменить избранное", true) { toggleFavorite() } else refresh()
            renderTabs()
        } }
    }

    private fun loadSelected() {
        if (!valid()) return
        val token = ++generation
        status("Загружаем стикеры…")
        val query = search.text.toString().trim()
        if (query.isNotEmpty()) {
            searchStickers(query, token)
            return
        }
        if (selected == -2L) {
            MaxClient.recentStickers { ids, error -> AndroidUtilities.runOnUIThread {
                if (!valid(token)) return@runOnUIThread
                if (error != null) status("Не удалось загрузить недавние", true) { loadSelected() }
                else loadIds(ids, token)
            } }
        } else {
            val ids = if (selected == -1L) packs.filter { it.favorite }.flatMap { it.ids }.distinct()
                else packs.firstOrNull { it.id == selected }?.ids ?: emptyList()
            loadIds(ids, token, packs.firstOrNull { it.id == selected })
        }
    }

    private fun loadIds(ids: List<Long>, token: Int, pack: MaxClient.StickerPack? = null) {
        if (ids.isEmpty()) { status("Здесь пока нет стикеров"); return }
        MaxClient.stickers(ids) { stickers, error -> AndroidUtilities.runOnUIThread {
            if (!valid(token)) return@runOnUIThread
            if (error != null) { status("Не удалось загрузить стикеры", true) { loadSelected() }; return@runOnUIThread }
            if (stickers.isEmpty()) { status("Стикеры недоступны"); return@runOnUIThread }
            renderStickers(stickers, pack)
        } }
    }

    private fun searchStickers(query: String, token: Int) {
        if (MaxClient.stickerPackPath(query) != null) {
            MaxClient.resolveStickerPack(query) { pack, error -> AndroidUtilities.runOnUIThread {
                if (!valid(token)) return@runOnUIThread
                if (pack == null || error != null) status("Набор не найден", true, ::loadSelected)
                else loadIds(pack.ids, token, pack)
            } }
            return
        }
        val index = searchIndex
        if (index != null) {
            val normalized = query.replace("\uFE0F", "")
            val matching = index.filter { sticker ->
                sticker.tags.any { it.replace("\uFE0F", "").contains(normalized, ignoreCase = true) }
            }
            if (matching.isEmpty()) status("Стикеры не найдены") else renderStickers(matching)
            return
        }
        if (searchLoading) return
        searchLoading = true
        MaxClient.stickers(packs.flatMap { it.ids }.distinct()) { stickers, error -> AndroidUtilities.runOnUIThread {
            searchLoading = false
            if (!valid() || !isAttachedToWindow) return@runOnUIThread
            if (error == null) {
                searchIndex = stickers
                loadSelected()
            } else if (search.text.isNotBlank()) status("Не удалось выполнить поиск", true, ::loadSelected)
        } }
    }

    private fun packTitle(pack: MaxClient.StickerPack): TextView = TextView(context).apply {
        text = pack.name
        setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
        setOnClickListener { showPack(pack) }
    }

    private fun showPack(pack: MaxClient.StickerPack) {
        val builder = org.telegram.ui.ActionBar.AlertDialog.Builder(context)
            .setTitle(pack.name)
            .setMessage("Стикеры · ${pack.ids.size}")
            .setNegativeButton("Закрыть", null)
        pack.link?.let { link ->
            builder.setPositiveButton("Копировать ссылку") { _, _ -> AndroidUtilities.addToClipboard(link) }
        }
        builder.create().show()
    }

    private fun renderStickers(stickers: List<MaxClient.Sticker>, pack: MaxClient.StickerPack? = null) {
            clearContent()
            if (pack != null) content.addView(packTitle(pack))
            val grid = GridLayout(context).apply { columnCount = maxOf(1, this@MaxStickerPanel.width / dp(80f)) }
            content.addView(grid, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            stickers.forEach { sticker ->
                val cell = FrameLayout(context)
                val image = MaxAnimatedSticker(context)
                image.setPlaybackVisible(false)
                image.bind(sticker.url, sticker.lottieUrl)
                animatedCells.add(image)
                cell.addView(image, LayoutParams(dp(72f), dp(72f), Gravity.CENTER))
                cell.contentDescription = if (sticker.lottieUrl.isNullOrEmpty()) "Стикер" else "Анимированный стикер"
                cell.setOnClickListener { onSticker(sticker) }
                val source = pack ?: packs.firstOrNull { it.id == sticker.setId }
                if (source != null) cell.setOnLongClickListener { showPack(source); true }
                grid.addView(cell, GridLayout.LayoutParams().apply { width = dp(80f); height = dp(80f) })
            }
            scroll.post { updatePlayback() }
    }

    private fun status(message: String, retry: Boolean = false, action: (() -> Unit)? = null) {
        clearContent()
        val label = TextView(context).apply {
            text = if (retry) "$message\nНажмите, чтобы повторить" else message
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            if (retry) setOnClickListener { action?.invoke() }
        }
        content.addView(label, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(120f)))
    }
}
