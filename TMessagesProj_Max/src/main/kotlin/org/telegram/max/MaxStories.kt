package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Истории MAX, сверено с Komet (models/story.dart, backend/modules/stories.dart).
 * Владелец — `{ownerId, type}`: 0 человек, 1 чат, 2 канал. Кольцо — превью с числом
 * всех и просмотренных историй.
 */
data class MaxStoryOwner(val id: Long, val type: Int) {
    fun toJson(): JSONObject = JSONObject().put("ownerId", id).put("type", type)

    companion object {
        fun parse(json: JSONObject?): MaxStoryOwner? {
            if (json == null) return null
            val id = json.optLong("ownerId", 0L)
            if (id == 0L) return null
            return MaxStoryOwner(id, json.optInt("type", 0))
        }
    }
}

class MaxStoryPreview(
    val owner: MaxStoryOwner,
    val updateTime: Long,
    val total: Int,
    @Volatile var read: Int,
    val lastStoryExpirationTime: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().put("owner", owner.toJson()).put("updateTime", updateTime)
        .put("totalCount", total).put("readCount", read).put("lastStoryExpirationTime", lastStoryExpirationTime)

    fun isRestorable(nowMs: Long): Boolean {
        val updated = MaxStoryExpiry.millis(updateTime)
        val expires = MaxStoryExpiry.millis(lastStoryExpirationTime)
        return !isEmpty && updated > 0 && updated <= nowMs && nowMs - updated < MaxStoryExpiry.HORIZON_MS &&
            (expires == 0L || expires > nowMs)
    }

    val hasUnread: Boolean
        get() = total > read

    val isEmpty: Boolean
        get() = total <= 0

    /** Имя и аватарка владельца: человек — из контактов, чат или канал — из списка чатов. */
    val title: String
        get() = when {
            owner.type == 0 && owner.id == MaxStore.accountId -> "Ваша история"
            owner.type == 0 -> MaxContacts.get(owner.id)?.name ?: "Пользователь"
            else -> MaxClient.chatById(owner.id)?.title ?: "Канал"
        }

    val avatarUrl: String?
        get() = if (owner.type == 0) MaxContacts.get(owner.id)?.avatarUrl else MaxClient.chatById(owner.id)?.avatarUrl

    companion object {
        fun parse(json: JSONObject?): MaxStoryPreview? {
            val owner = MaxStoryOwner.parse(json?.optJSONObject("owner")) ?: return null
            return MaxStoryPreview(
                owner,
                json!!.optLong("updateTime", 0L),
                json.optInt("totalCount", 0),
                json.optInt("readCount", 0),
                json.optLong("lastStoryExpirationTime", 0L),
            )
        }
    }
}

class MaxStory(
    val id: Long,
    val owner: MaxStoryOwner,
    val time: Long,
    val isVideo: Boolean,
    /** Фото — `photoUrl`/`baseUrl`/`url`; видео — `mp4Url`/`videoUrl`/`MP4_1080`/`baseUrl`. */
    val url: String?,
    val thumbnail: String?,
    val durationMs: Long,
    val expiration: Long = 0L,
) {
    fun toJson(): JSONObject {
        val media = JSONObject().put("_type", if (isVideo) "VIDEO" else "PHOTO")
        if (url != null) media.put(if (isVideo) "mp4Url" else "photoUrl", url)
        if (thumbnail != null) media.put("thumbnail", thumbnail)
        if (durationMs > 0) media.put("duration", durationMs)
        return JSONObject().put("id", id).put("owner", owner.toJson()).put("time", time)
            .put("expiration", expiration).put("media", media)
    }

    fun isRestorable(nowMs: Long): Boolean {
        val created = MaxStoryExpiry.millis(time)
        val ttl = if (expiration > 0) minOf(expiration, MaxStoryExpiry.HORIZON_MS) else MaxStoryExpiry.HORIZON_MS
        return id != 0L && created > 0 && created <= nowMs && nowMs - created < ttl
    }

    companion object {
        fun parse(json: JSONObject?): MaxStory? {
            if (json == null) return null
            val owner = MaxStoryOwner.parse(json.optJSONObject("owner")) ?: return null
            val media = json.optJSONObject("media") ?: JSONObject()
            val type = media.optString("_type", "").uppercase()
            fun pick(vararg keys: String): String? = keys.map { media.optString(it, "") }.firstOrNull { it.isNotEmpty() }
            val video = type == "VIDEO"
            return MaxStory(
                json.optLong("id", 0L),
                owner,
                json.optLong("time", 0L),
                video,
                if (video) pick("mp4Url", "videoUrl", "MP4_1080", "MP4_720", "baseUrl") else pick("photoUrl", "baseUrl", "url"),
                media.optString("thumbnail", "").ifEmpty { null },
                media.optLong("duration", 0L),
                json.optLong("expiration", 0L),
            )
        }

        fun parseList(array: JSONArray?): List<MaxStory> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { parse(array.optJSONObject(it)) }.sortedBy { it.time }
        }
    }
}

/** Лента колец и загруженные истории владельцев. */
object MaxStoriesStore {
    /** Порядок как в ответе сервера; своя история всегда первой. */
    @Volatile
    var previews: List<MaxStoryPreview> = emptyList()

    val stories = ConcurrentHashMap<MaxStoryOwner, List<MaxStory>>()
    val progress = ConcurrentHashMap<MaxStoryOwner, MaxStoryProgress>()

    fun apply(preview: MaxStoryPreview) {
        val rest = previews.filter { it.owner != preview.owner }
        previews = if (preview.isEmpty) rest else sorted(listOf(preview) + rest)
        if (preview.isEmpty) { stories.remove(preview.owner); progress.remove(preview.owner) }
    }

    fun replaceAll(list: List<MaxStoryPreview>) {
        previews = sorted(list.filter { !it.isEmpty })
    }

    @Synchronized fun markRead(owner: MaxStoryOwner, storyId: Long): Boolean {
        if (storyId == 0L) return false
        val old = progress[owner] ?: MaxStoryProgress(null)
        if (storyId in old.readIds) return false
        progress[owner] = old.copy(readIds = old.readIds + storyId)
        previews.firstOrNull { it.owner == owner }?.let { it.read = minOf(it.total, it.read + 1) }
        return true
    }

    @Synchronized fun setLastViewed(owner: MaxStoryOwner, storyId: Long?) {
        val old = progress[owner] ?: MaxStoryProgress(null)
        progress[owner] = old.copy(lastStoryId = storyId?.takeUnless { it == 0L })
    }

    fun resumeIndex(owner: MaxStoryOwner, list: List<MaxStory>): Int = MaxStoryProtocol.resumeIndex(
        list.map { it.id }, previews.firstOrNull { it.owner == owner }?.read ?: 0, progress[owner]?.lastStoryId)

    @Synchronized fun restore(previewRows: JSONArray?, peerRows: JSONArray?, progressRows: JSONArray?, nowMs: Long) {
        val cached = (0 until minOf(previewRows?.length() ?: 0, 200)).mapNotNull {
            MaxStoryPreview.parse(previewRows?.optJSONObject(it))
        }.filter { it.isRestorable(nowMs) }
        val existing = previews.map { it.owner }.toSet()
        previews = sorted(previews + cached.filter { it.owner !in existing })
        val allowed = previews.filter { it.isRestorable(nowMs) }.map { it.owner }.toSet()
        for (i in 0 until minOf(peerRows?.length() ?: 0, 200)) {
            val row = peerRows?.optJSONObject(i) ?: continue
            val owner = MaxStoryOwner.parse(row.optJSONObject("owner")) ?: continue
            if (owner !in allowed) continue
            val rows = row.optJSONArray("stories")
            val list = (0 until minOf(rows?.length() ?: 0, 200)).mapNotNull { MaxStory.parse(rows?.optJSONObject(it)) }
                .filter { it.owner == owner && it.isRestorable(nowMs) }.sortedBy { it.time }
            if (list.isNotEmpty()) stories.putIfAbsent(owner, list)
        }
        for (i in 0 until minOf(progressRows?.length() ?: 0, 200)) {
            val row = progressRows?.optJSONObject(i) ?: continue
            val owner = MaxStoryOwner.parse(row.optJSONObject("owner")) ?: continue
            if (owner !in allowed) continue
            val validIds = stories[owner]?.map { it.id }?.toSet() ?: emptySet()
            val value = MaxStoryProgress.parse(row)
            progress.putIfAbsent(owner, value.copy(lastStoryId = value.lastStoryId?.takeIf { it in validIds }, readIds = value.readIds.intersect(validIds)))
        }
    }

    fun previewRows(): JSONArray = JSONArray().also { out -> previews.take(200).forEach { out.put(it.toJson()) } }
    fun peerRows(): JSONArray = JSONArray().also { out -> stories.entries.take(200).forEach { (owner, list) ->
        out.put(JSONObject().put("owner", owner.toJson()).put("stories", JSONArray().also { rows -> list.take(200).forEach { rows.put(it.toJson()) } }))
    } }
    fun progressRows(): JSONArray = JSONArray().also { out -> progress.entries.take(200).forEach { (owner, value) -> out.put(value.toJson(owner)) } }

    /** Своя — первой, дальше непросмотренные, потом просмотренные, свежие выше. */
    private fun sorted(list: List<MaxStoryPreview>): List<MaxStoryPreview> =
        list.sortedWith(compareBy<MaxStoryPreview>({ it.owner.type != 0 || it.owner.id != MaxStore.accountId }, { !it.hasUnread }, { -it.updateTime }))

    fun clear() {
        previews = emptyList()
        stories.clear()
        progress.clear()
    }
}

data class MaxStoryProgress(val lastStoryId: Long?, val readIds: Set<Long> = emptySet()) {
    fun toJson(owner: MaxStoryOwner): JSONObject = JSONObject().put("owner", owner.toJson())
        .put("lastStoryId", lastStoryId ?: JSONObject.NULL).put("readIds", JSONArray(readIds.take(200)))
    companion object {
        fun parse(row: JSONObject): MaxStoryProgress {
            val ids = row.optJSONArray("readIds")
            return MaxStoryProgress(row.optLong("lastStoryId", 0L).takeUnless { it == 0L },
                (0 until minOf(ids?.length() ?: 0, 200)).map { ids!!.optLong(it, 0L) }.filter { it != 0L }.toSet())
        }
    }
}

object MaxStoryExpiry {
    const val HORIZON_MS = 86400000L
    fun millis(value: Long): Long = when { value <= 0 -> 0; value < 1000000000000L -> value * 1000; else -> value }
}
