package org.telegram.max

import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/** Disposable JSON cache scoped to an auth-owned opaque login namespace. Not auth authority. */
class MaxNamespaceCache private constructor(root: File, private val pathInspector: PathInspector) {
    interface PathInspector { fun isSymbolicLink(file: File): Boolean }
    private val suppliedRoot: File = root.absoluteFile
    private val canonicalRoot: File = suppliedRoot.canonicalFile
    private val ownerLock = Any()
    private val retired = HashSet<String>()
    private val handles = HashMap<String, Handle>()

    init {
        require(!pathInspector.isSymbolicLink(suppliedRoot)) { "Cache root symlink" }
        require(canonicalRoot == suppliedRoot) { "Cache root alias" }
    }

    fun open(namespace: String): Handle = synchronized(ownerLock) {
        validateNamespace(namespace)
        check(namespace !in retired) { "Namespace retired" }
        handles[namespace]?.takeUnless { it.closed } ?: createHandle(namespace).also { handles[namespace] = it }
    }

    fun retireNamespace(namespace: String) = synchronized(ownerLock) {
        validateNamespace(namespace)
        retired.add(namespace)
        handles.remove(namespace)?.closeLocked()
        val directory = File(canonicalRoot, namespace)
        if (safeDirectory(directory, false)) {
            directory.listFiles()?.forEach { file ->
                if (safeFile(directory, file) && file.isFile) file.delete()
            }
            if (safeDirectory(directory, false) && directory.listFiles()?.isEmpty() == true) directory.delete()
        }
        Unit
    }

    private fun createHandle(namespace: String): Handle {
        check(!pathInspector.isSymbolicLink(canonicalRoot)) { "Cache root symlink" }
        val dir = File(canonicalRoot, namespace)
        check(safeDirectory(dir, true)) { "Unsafe namespace directory" }
        return Handle(this, namespace, dir.canonicalFile)
    }

    private fun safeDirectory(directory: File, create: Boolean): Boolean {
        return try {
            if (create && !directory.exists() && !directory.mkdirs() && !directory.exists()) return false
            directory.exists() && directory.isDirectory && !pathInspector.isSymbolicLink(directory) &&
                directory.canonicalFile == directory.absoluteFile && directory.parentFile == canonicalRoot
        } catch (_: Exception) { false }
    }

    class Handle internal constructor(private val owner: MaxNamespaceCache, val namespace: String, private val directory: File) {
        @Volatile internal var closed = false
        private val lock get() = owner.ownerLock

        fun saveChats(json: String): Boolean = save("chats.json", json)
        fun loadChats(): String? = load("chats.json")
        fun savePeople(json: String): Boolean = save("people.json", json)
        fun loadPeople(): String? = load("people.json")
        fun saveBook(json: String): Boolean = save("book.json", json)
        fun loadBook(): String? = load("book.json")
        fun saveStoryPreviews(json: String): Boolean = save("story_previews.json", json)
        fun loadStoryPreviews(): String? = load("story_previews.json")
        fun savePeerStories(json: String): Boolean = save("story_peers.json", json)
        fun loadPeerStories(): String? = load("story_peers.json")
        fun saveStoryProgress(json: String): Boolean = save("story_progress.json", json)
        fun loadStoryProgress(): String? = load("story_progress.json")
        fun saveHistory(chatId: Long, json: String): Boolean = save("history_${chatId}.json", json)
        fun loadHistory(chatId: Long): String? = load("history_${chatId}.json")

        private fun save(name: String, json: String): Boolean = synchronized(lock) {
            if (!usable()) return@synchronized false
            try {
                require(name.matches(Regex("(?:chats|people|book|story_previews|story_peers|story_progress)\\.json|history_-?[0-9]+\\.json")))
                require(validJson(json))
                val bytes = json.toByteArray(StandardCharsets.UTF_8)
                if (bytes.size > MAX_BYTES) return@synchronized false
                val target = File(directory, name)
                if (!safeFile(target)) return@synchronized false
                val temp = File(directory, ".${UUID.randomUUID()}.tmp")
                try {
                    FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
                    if (!usable() || !safeFile(temp)) return@synchronized false
                    if (target.exists() && (!safeFile(target) || !target.delete())) return@synchronized false
                    if (!temp.renameTo(target)) return@synchronized false
                    true
                } finally { if (temp.exists()) temp.delete() }
            } catch (_: Exception) { false }
        }

        private fun load(name: String): String? = synchronized(lock) {
            if (!usable()) return@synchronized null
            try {
                val file = File(directory, name)
                if (!safeFile(file) || !file.isFile || file.length() > MAX_BYTES) return@synchronized null
                val bytes = file.inputStream().use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > MAX_BYTES) return@synchronized null
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                }
                val value = String(bytes, StandardCharsets.UTF_8)
                if (!validJson(value)) return@synchronized null
                if (usable()) value else null
            } catch (_: Exception) { null }
        }

        private fun usable(): Boolean = !closed && namespace !in owner.retired &&
            directory.parentFile == owner.canonicalRoot && directory.canonicalFile == directory

        private fun safeFile(file: File): Boolean = owner.safeFile(directory, file)

        internal fun closeLocked() { closed = true }
    }

    private fun safeFile(parent: File, file: File): Boolean = try {
        file.parentFile == parent && !pathInspector.isSymbolicLink(file) &&
            (!file.exists() || file.canonicalFile == file.absoluteFile)
    } catch (_: Exception) { false }

    companion object {
        private const val MAX_BYTES = 4 * 1024 * 1024
        @JvmStatic fun create(root: File): MaxNamespaceCache = MaxNamespaceCache(root, AndroidPathInspector)

        /** Test seam: production uses Android lstat; JVM tests can use their platform symlink API. */
        private object AndroidPathInspector : PathInspector {
            override fun isSymbolicLink(file: File): Boolean = try {
                val stat = android.system.Os.lstat(file.absolutePath)
                android.system.OsConstants.S_ISLNK(stat.st_mode)
            } catch (e: android.system.ErrnoException) {
                if (e.errno == android.system.OsConstants.ENOENT) false else true
            } catch (_: Exception) { true }
        }

        internal fun createForTests(root: File, inspector: PathInspector): MaxNamespaceCache = MaxNamespaceCache(root, inspector)

        private fun validateNamespace(namespace: String) {
            val uuid = UUID.fromString(namespace)
            require(uuid.toString() == namespace) { "Namespace must be canonical UUID" }
        }

        private fun validJson(value: String): Boolean = try {
            val tokener = JSONTokener(value)
            val parsed = tokener.nextValue()
            (parsed is JSONObject || parsed is org.json.JSONArray) && tokener.nextClean() == '\u0000'
        } catch (_: Exception) { false }

    }
}
