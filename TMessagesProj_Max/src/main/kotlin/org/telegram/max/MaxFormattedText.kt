package org.telegram.max

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.QuoteSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.view.View
import org.json.JSONArray

/** Parses MAX rich-text ranges and applies Android spans without changing UTF-16 offsets. */
object MaxFormattedText {
    internal data class Entity(
        val type: String,
        val from: Int,
        val length: Int,
        val entityId: Long? = null,
    )

    /** Entity offsets and lengths use UTF-16 code units, as MAX/Komet do. */
    internal fun parse(text: CharSequence, elements: JSONArray): List<Entity> {
        val result = ArrayList<Entity>()
        for (index in 0 until elements.length()) {
            val item = elements.optJSONObject(index) ?: continue
            val type = item.opt("type") as? String ?: continue
            if (type !in SUPPORTED_TYPES) continue

            val from = exactInt(item.opt("from")) ?: continue
            val length = exactInt(item.opt("length")) ?: continue
            if (from < 0 || length <= 0) continue
            val end = from.toLong() + length
            if (end > text.length || end > Int.MAX_VALUE) continue
            if (!isCodePointBoundary(text, from) || !isCodePointBoundary(text, end.toInt())) continue

            val entityId = if (type == USER_MENTION) exactLong(item.opt("entityId"))?.takeIf { it > 0L } ?: continue else null
            result += Entity(type, from, length, entityId)
        }
        return result
    }

    fun render(text: CharSequence, elements: JSONArray, onMention: (Long) -> Unit): CharSequence {
        val rendered = SpannableStringBuilder(text)
        parse(rendered, elements).forEach { entity ->
            val end = entity.from + entity.length
            val span = when (entity.type) {
                STRONG -> StyleSpan(Typeface.BOLD)
                EMPHASIZED -> StyleSpan(Typeface.ITALIC)
                UNDERLINE -> UnderlineSpan()
                STRIKETHROUGH -> StrikethroughSpan()
                QUOTE -> QuoteSpan()
                USER_MENTION -> MentionSpan(checkNotNull(entity.entityId), onMention)
                else -> return@forEach
            }
            rendered.setSpan(span, entity.from, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return rendered
    }

    private class MentionSpan(
        private val userId: Long,
        private val onMention: (Long) -> Unit,
    ) : ClickableSpan() {
        override fun onClick(widget: View) = onMention(userId)

        override fun updateDrawState(ds: android.text.TextPaint) {
            super.updateDrawState(ds)
            ds.isUnderlineText = false
        }
    }

    private fun isCodePointBoundary(text: CharSequence, index: Int): Boolean =
        index <= 0 || index >= text.length ||
            !(Character.isHighSurrogate(text[index - 1]) && Character.isLowSurrogate(text[index]))

    private fun exactInt(value: Any?): Int? {
        return when (value) {
            is Int -> value
            is Long -> value.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
            else -> null
        }
    }

    private fun exactLong(value: Any?): Long? {
        return when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }
    }

    private const val USER_MENTION = "USER_MENTION"
    private const val STRONG = "STRONG"
    private const val EMPHASIZED = "EMPHASIZED"
    private const val UNDERLINE = "UNDERLINE"
    private const val STRIKETHROUGH = "STRIKETHROUGH"
    private const val QUOTE = "QUOTE"
    private val SUPPORTED_TYPES = setOf(USER_MENTION, STRONG, EMPHASIZED, UNDERLINE, STRIKETHROUGH, QUOTE)
}
