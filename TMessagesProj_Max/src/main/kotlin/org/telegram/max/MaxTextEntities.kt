package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject

/** Keeps MAX text entities in UTF-16 offsets while the composer text changes. */
class MaxTextEntities {
    data class StyleRange(val type: String, val from: Int, val length: Int)

    private data class Entity(
        val type: String,
        val from: Int,
        val length: Int,
        val fields: JSONObject,
    )

    private val entities = ArrayList<Entity>()

    fun addMention(from: Int, length: Int, userId: Long, name: String) {
        require(userId > 0L)
        val end = from.toLong() + length
        require(from >= 0 && length > 0 && end <= Int.MAX_VALUE)
        entities.removeAll { entity ->
            entity.type == USER_MENTION && entity.from < end && entity.from.toLong() + entity.length > from
        }
        val entity = JSONObject().put("type", USER_MENTION).put("from", from).put("length", length)
            .put("entityId", userId).put("entityName", name)
        add(entity)
    }

    fun restore(elements: JSONArray, text: CharSequence) {
        entities.clear()
        for (index in 0 until elements.length()) {
            val fields = elements.optJSONObject(index) ?: continue
            add(fields, text.length)
        }
    }

    fun edited(start: Int, removed: Int, added: Int) {
        require(start >= 0 && removed >= 0 && added >= 0)
        val editEnd = start.toLong() + removed
        val delta = added.toLong() - removed
        val next = ArrayList<Entity>(entities.size)
        entities.forEach { entity ->
            val entityEnd = entity.from.toLong() + entity.length
            when {
                entityEnd <= start -> next += entity
                entity.from.toLong() >= editEnd -> {
                    val shifted = entity.from.toLong() + delta
                    if (shifted >= 0 && shifted + entity.length <= Int.MAX_VALUE) {
                        next += entity.copy(from = shifted.toInt(), fields = copyRange(entity.fields, shifted.toInt(), entity.length))
                    }
                }
                entity.type != USER_MENTION -> {
                    val mappedStart = minOf(entity.from.toLong(), start.toLong())
                    val mappedEnd = if (entityEnd > editEnd) entityEnd + delta else start.toLong() + added
                    if (mappedStart >= 0 && mappedEnd > mappedStart && mappedEnd <= Int.MAX_VALUE) {
                        val from = mappedStart.toInt()
                        val length = (mappedEnd - mappedStart).toInt()
                        next += entity.copy(from = from, length = length, fields = copyRange(entity.fields, from, length))
                    }
                }
                else -> Unit
            }
        }
        entities.clear()
        entities.addAll(next)
    }

    fun toggleStyle(type: String, from: Int, length: Int, textLength: Int) {
        require(type in STYLE_TYPES && from >= 0 && length > 0)
        val end = from.toLong() + length
        require(end <= textLength && end <= Int.MAX_VALUE)
        if (covers(type, from, end.toInt())) {
            subtractStyle(type, from, end.toInt())
        } else {
            addStyle(type, from, end.toInt())
        }
    }

    fun isStyleApplied(type: String, from: Int, length: Int): Boolean {
        if (type !in STYLE_TYPES || from < 0 || length <= 0) return false
        val end = from.toLong() + length
        return end <= Int.MAX_VALUE && covers(type, from, end.toInt())
    }

    fun styleRanges(): List<StyleRange> =
        entities.asSequence().filter { it.type in STYLE_TYPES }
            .map { StyleRange(it.type, it.from, it.length) }.toList()

    fun clear() = entities.clear()

    fun elements(text: CharSequence): JSONArray {
        val result = JSONArray()
        entities.sortedBy { it.from }.forEach { entity ->
            val end = entity.from.toLong() + entity.length
            if (entity.from >= 0 && entity.length > 0 && end <= text.length) {
                result.put(copyRange(entity.fields, entity.from, entity.length))
            }
        }
        return result
    }

    private fun add(fields: JSONObject, textLength: Int = Int.MAX_VALUE) {
        val type = fields.opt("type") as? String ?: return
        if (type.isBlank()) return
        val from = exactInt(fields.opt("from")) ?: return
        val length = exactInt(fields.opt("length")) ?: return
        val end = from.toLong() + length
        if (from < 0 || length <= 0 || end > textLength || end > Int.MAX_VALUE) return
        if (type == USER_MENTION && (exactLong(fields.opt("entityId")) ?: 0L) <= 0L) return
        entities += Entity(type, from, length, JSONObject(fields.toString()))
    }

    private fun covers(type: String, from: Int, end: Int): Boolean {
        var cursor = from
        val ranges = entities.filter { it.type == type }.sortedBy { it.from }
        for (entity in ranges) {
            val entityEnd = entity.from + entity.length
            if (entityEnd > cursor) {
                if (entity.from > cursor) return false
                cursor = maxOf(cursor, entityEnd)
            }
        }
        return cursor >= end
    }

    private fun subtractStyle(type: String, from: Int, end: Int) {
        val next = ArrayList<Entity>(entities.size + 1)
        entities.forEach { entity ->
            if (entity.type != type) {
                next += entity
                return@forEach
            }
            val entityEnd = entity.from + entity.length
            if (entityEnd <= from || entity.from >= end) {
                next += entity
            } else {
                if (entity.from < from) {
                    val leftLength = from - entity.from
                    next += entity.copy(length = leftLength, fields = copyRange(entity.fields, entity.from, leftLength))
                }
                if (entityEnd > end) {
                    val rightLength = entityEnd - end
                    next += entity.copy(from = end, length = rightLength, fields = copyRange(entity.fields, end, rightLength))
                }
            }
        }
        entities.clear()
        entities.addAll(next)
    }

    private fun addStyle(type: String, from: Int, end: Int) {
        var mergedFrom = from
        var mergedEnd = end
        val merged = ArrayList<Entity>()
        var changed: Boolean
        do {
            changed = false
            val iterator = entities.iterator()
            while (iterator.hasNext()) {
                val entity = iterator.next()
                if (entity.type == type && entity.from <= mergedEnd && entity.from + entity.length >= mergedFrom) {
                    mergedFrom = minOf(mergedFrom, entity.from)
                    mergedEnd = maxOf(mergedEnd, entity.from + entity.length)
                    merged += entity
                    iterator.remove()
                    changed = true
                }
            }
        } while (changed)
        val fields = merged.firstOrNull()?.fields ?: JSONObject().put("type", type)
        entities += Entity(type, mergedFrom, mergedEnd - mergedFrom, copyRange(fields, mergedFrom, mergedEnd - mergedFrom))
    }

    private fun copyRange(fields: JSONObject, from: Int, length: Int): JSONObject =
        JSONObject(fields.toString()).put("from", from).put("length", length)

    private fun exactInt(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }

    private fun exactLong(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

    private companion object {
        const val USER_MENTION = "USER_MENTION"
        val STYLE_TYPES = setOf("STRONG", "EMPHASIZED", "UNDERLINE", "STRIKETHROUGH", "QUOTE")
    }
}
