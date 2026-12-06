package org.telegram.max

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper

/** Explains that a shared item must be selected again after signing in. */
class MaxShareLoginFragment : BaseFragment() {
    override fun createView(context: Context): android.view.View {
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back)
        actionBar.setTitle("Отправка в MAX")
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(AndroidUtilities.dp(28f), AndroidUtilities.dp(24f), AndroidUtilities.dp(28f), AndroidUtilities.dp(24f))
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        val explanation = TextView(context).apply {
            text = "Сначала войдите в MAX. После входа снова откройте меню «Поделиться» и выберите MAX."
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
        }
        column.addView(explanation, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        val login = TextView(context).apply {
            text = "Войти в MAX"
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText))
            background = Theme.createRoundRectDrawable(AndroidUtilities.dp(22f), Theme.getColor(Theme.key_featuredStickers_addButton))
            setOnClickListener { presentFragment(MaxLoginFragment()) }
        }
        column.addView(login, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 0f, 20f, 0f, 0f))
        fragmentView = column
        return column
    }
}
