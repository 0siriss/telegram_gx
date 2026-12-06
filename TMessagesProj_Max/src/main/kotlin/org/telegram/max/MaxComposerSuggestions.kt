package org.telegram.max

import android.content.Context
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.Theme

/** Только отображение подсказок; замена текста и обработка упоминаний остаются у экрана. */
class MaxComposerSuggestions(context: Context, private val onSelected: (Suggestion) -> Unit) : FrameLayout(context) {
    data class Suggestion(val label: String, val detail: String, val replacement: String, val userId: Long = 0L)

    private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(context).apply {
        isFillViewport = false
        addView(rows, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    init {
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        visibility = View.GONE
    }

    fun bind(items: List<Suggestion>, onMore: (() -> Unit)? = null) {
        rows.removeAllViews()
        scroll.scrollTo(0, 0)
        items.forEach { item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                val horizontal = AndroidUtilities.dp(16f)
                setPadding(horizontal, AndroidUtilities.dp(6f), horizontal, AndroidUtilities.dp(6f))
                minimumHeight = AndroidUtilities.dp(52f)
                contentDescription = if (item.detail.isBlank()) item.label else "${item.label}, ${item.detail}"
                isFocusable = true
                setOnClickListener { onSelected(item) }
            }
            row.addView(text(item.label, 16f, Theme.key_windowBackgroundWhiteBlackText, true))
            if (item.detail.isNotBlank()) {
                row.addView(text(item.detail, 13f, Theme.key_windowBackgroundWhiteGrayText, false))
            }
            rows.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        if (onMore != null) {
            rows.addView(text("Загрузить ещё участников", 14f, Theme.key_windowBackgroundWhiteBlackText, false).apply {
                gravity = Gravity.CENTER
                minimumHeight = AndroidUtilities.dp(48f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                setOnClickListener { onMore() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        visibility = if (items.isEmpty() && onMore == null) View.GONE else View.VISIBLE
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxHeight = AndroidUtilities.dp(240f)
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = MeasureSpec.getSize(heightMeasureSpec)
        val boundedSize = if (mode == MeasureSpec.UNSPECIFIED) maxHeight else minOf(size, maxHeight)
        val boundedMode = if (mode == MeasureSpec.EXACTLY && size <= maxHeight) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(boundedSize, boundedMode))
    }

    private fun text(value: String, size: Float, colorKey: Int, bold: Boolean): TextView = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
        setTextColor(Theme.getColor(colorKey))
        if (bold) typeface = AndroidUtilities.bold()
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
}
