package org.telegram.max

import org.json.JSONArray
import org.telegram.messenger.ApplicationLoader
import java.io.File

/** Namespace-bound disposable MAX JSON cache. Legacy flat cache files are not imported. */
object MaxCache {
    private val owner: MaxNamespaceCache? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        try {
            val context = ApplicationLoader.applicationContext ?: return@lazy null
            MaxNamespaceCache.create(File(File(context.filesDir.canonicalFile, "max_cache"), "login_instances"))
        } catch (_: Throwable) { null }
    }

    private val handles = LinkedHashMap<String, Handle>()
    private val currentNamespace: String? get() = MaxAuthRuntime.namespace

    @Synchronized fun capture(namespace: String? = currentNamespace): Handle? {
        if (namespace.isNullOrBlank()) return null
        handles[namespace]?.let { return it }
        return try {
            val delegate = owner?.open(namespace) ?: return null
            Handle(namespace, delegate).also { handles[namespace] = it }
        } catch (_: Throwable) { null }
    }

    @Synchronized fun retire(namespace: String) {
        handles.remove(namespace)?.close()
        try { owner?.retireNamespace(namespace) } catch (_: Throwable) { }
    }

    /** Retires only the currently published active namespace; never sweeps legacy siblings. */
    @Synchronized fun clear() {
        currentNamespace?.let { retire(it) }
        try { MaxImages.clearDisk() } catch (_: Throwable) { }
    }

    class Handle internal constructor(val namespace: String, private val cache: MaxNamespaceCache.Handle) {
        @Volatile private var closed = false
        private val historyRevisions = HashMap<Long, Long>()

        fun saveChats(value: JSONArray?) { if (value != null) save { cache.saveChats(value.toString()) } }
        fun loadChats(): JSONArray? = load { cache.loadChats() }
        fun savePeople(value: JSONArray?) { if (value != null) save { cache.savePeople(value.toString()) } }
        fun loadPeople(): JSONArray? = load { cache.loadPeople() }
        fun saveBook(value: JSONArray?) { if (value != null) save { cache.saveBook(value.toString()) } }
        fun loadBook(): JSONArray? = load { cache.loadBook() }
        fun saveStoryPreviews(value: JSONArray?) { if (value != null) save { cache.saveStoryPreviews(value.toString()) } }
        fun loadStoryPreviews(): JSONArray? = load { cache.loadStoryPreviews() }
        fun savePeerStories(value: JSONArray?) { if (value != null) save { cache.savePeerStories(value.toString()) } }
        fun loadPeerStories(): JSONArray? = load { cache.loadPeerStories() }
        fun saveStoryProgress(value: JSONArray?) { if (value != null) save { cache.saveStoryProgress(value.toString()) } }
        fun loadStoryProgress(): JSONArray? = load { cache.loadStoryProgress() }
        @Synchronized fun saveHistory(chatId: Long, value: JSONArray?) {
            if (value != null) save { cache.saveHistory(chatId, value.toString()) }
        }
        @Synchronized fun loadHistory(chatId: Long): JSONArray? = load { cache.loadHistory(chatId) }

        @Synchronized fun historyRevision(chatId: Long): Long = historyRevisions[chatId] ?: 0L

        @Synchronized fun acceptHistory(chatId: Long, revision: Long, latest: JSONArray?): Boolean {
            if (closed || historyRevision(chatId) != revision) return false
            saveHistory(chatId, latest)
            return true
        }

        @Synchronized fun removeHistoryMessages(chatId: Long, ids: Set<Long>) {
            if (closed || ids.isEmpty()) return
            historyRevisions[chatId] = historyRevision(chatId) + 1
            val saved = loadHistory(chatId) ?: return
            val retained = JSONArray()
            for (index in 0 until saved.length()) {
                val row = saved.optJSONObject(index) ?: continue
                if (row.optString("id").toLongOrNull() !in ids) retained.put(row)
            }
            saveHistory(chatId, retained)
        }

        @Synchronized internal fun close() { closed = true }

        private inline fun save(block: () -> Boolean) {
            if (closed) return
            try { block() } catch (_: Throwable) { }
        }

        private inline fun load(block: () -> String?): JSONArray? {
            if (closed) return null
            return try { block()?.let(::JSONArray) } catch (_: Throwable) { null }
        }
    }

    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun saveChats(chats: JSONArray?) { capture()?.saveChats(chats) }
    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun loadChats(): JSONArray? = capture()?.loadChats()
    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun savePeople(people: JSONArray?) { capture()?.savePeople(people) }
    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun loadPeople(): JSONArray? = capture()?.loadPeople()
    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun saveBook(contacts: JSONArray?) { capture()?.saveBook(contacts) }
    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun loadBook(): JSONArray? = capture()?.loadBook()
    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun saveHistory(chatId: Long, messages: JSONArray?) { capture()?.saveHistory(chatId, messages) }
    @Deprecated("Capture a namespace-bound handle before cache operations")
    fun loadHistory(chatId: Long): JSONArray? = capture()?.loadHistory(chatId)
}
