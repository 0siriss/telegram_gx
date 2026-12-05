package org.telegram.max

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme

/** Панель действий над выбранными сообщениями. Состояние выбора хранит экран. */
class MaxSelectionBar(
    context: Context,
    onClose: () -> Unit,
    onCopy: () -> Unit,
    onForward: () -> Unit,
    onDelete: () -> Unit
) : FrameLayout(context) {
    private val countView = TextView(context)
    private val copyButton = action(context, R.drawable.msg_copy, "Копировать", onCopy)
    private val forwardButton = action(context, R.drawable.msg_forward, "Переслать", onForward)
    private val deleteButton = action(context, R.drawable.msg_delete, "Удалить", onDelete)

    init {
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, AndroidUtilities.dp(56f), Gravity.TOP))
        row.addView(action(context, R.drawable.ic_ab_back, "Закрыть выделение", onClose), LinearLayout.LayoutParams(AndroidUtilities.dp(48f), AndroidUtilities.dp(48f)))
        countView.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = AndroidUtilities.bold()
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true
        }
        row.addView(countView, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        listOf(copyButton, forwardButton, deleteButton).forEach {
            row.addView(it, LinearLayout.LayoutParams(AndroidUtilities.dp(48f), AndroidUtilities.dp(48f)))
        }
        bind(0, false, false, false)
    }

    fun bind(count: Int, canCopy: Boolean, canForward: Boolean, canDelete: Boolean) {
        val safeCount = count.coerceAtLeast(0)
        countView.text = safeCount.toString()
        countView.contentDescription = "Выбрано: $safeCount"
        setAvailable(copyButton, canCopy && safeCount > 0)
        setAvailable(forwardButton, canForward && safeCount > 0)
        setAvailable(deleteButton, canDelete && safeCount > 0)
    }

    private fun setAvailable(button: ImageView, available: Boolean) {
        button.isEnabled = available
        button.alpha = if (available) 1f else 0.35f
    }

    private fun action(context: Context, icon: Int, description: String, callback: () -> Unit): ImageView =
        ImageView(context).apply {
            setImageResource(icon)
            setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = description
            setOnClickListener { callback() }
        }
}
