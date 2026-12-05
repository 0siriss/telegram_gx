package org.telegram.max

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Minimal seam for durable file operations; production remains backed by Android Os. */
internal interface AuthDiskFileOps {
    enum class Kind { ABSENT, REGULAR, DIRECTORY, OTHER }
    fun kind(file: File): Kind
    fun list(directory: File): Array<String>?
    fun read(file: File, limit: Int): ByteArray
    fun createTemp(directory: File, name: String): File
    fun writeAndSync(file: File, bytes: ByteArray)
    fun rename(source: File, destination: File)
    fun remove(file: File)
    fun syncDirectory(directory: File)
}

/** Lazily referenced by the constructor default so JVM tests can inject a fake without loading Os. */
internal object AndroidAuthDiskFileOps : AuthDiskFileOps {
    override fun kind(file: File): AuthDiskFileOps.Kind = try {
        val stat = android.system.Os.lstat(file.absolutePath)
        when {
            android.system.OsConstants.S_ISREG(stat.st_mode) -> AuthDiskFileOps.Kind.REGULAR
            android.system.OsConstants.S_ISDIR(stat.st_mode) -> AuthDiskFileOps.Kind.DIRECTORY
            else -> AuthDiskFileOps.Kind.OTHER
        }
    } catch (e: android.system.ErrnoException) {
        if (e.errno == android.system.OsConstants.ENOENT) AuthDiskFileOps.Kind.ABSENT else throw e
    }

    override fun list(directory: File): Array<String>? = directory.list()
    override fun read(file: File, limit: Int): ByteArray {
        val size = file.length()
        require(size in 1..limit.toLong()) { "Invalid auth file size" }
        val bytes = ByteArray(size.toInt())
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < bytes.size) {
                val count = input.read(bytes, offset, bytes.size - offset)
                if (count <= 0) throw IllegalStateException("Truncated auth file")
                offset += count
            }
            if (input.read() != -1) throw IllegalStateException("Auth file changed while reading")
        }
        return bytes
    }
    override fun createTemp(directory: File, name: String): File = File.createTempFile(".$name.", ".tmp", directory)
    override fun writeAndSync(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { stream -> stream.write(bytes); stream.fd.sync() }
    }
    override fun rename(source: File, destination: File) = android.system.Os.rename(source.absolutePath, destination.absolutePath)
    override fun remove(file: File) {
        try { android.system.Os.remove(file.absolutePath) } catch (e: android.system.ErrnoException) {
            if (e.errno != android.system.OsConstants.ENOENT) throw e
        }
    }
    override fun syncDirectory(directory: File) {
        val fd = android.system.Os.open(directory.absolutePath, android.system.OsConstants.O_RDONLY, 0)
        try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
    }
}

/** Fail-closed, atomic disk implementation of the authentication ownership boundary. */
class MaxAuthDiskBackend internal constructor(
    private val root: File,
    private val legacyTokenReader: () -> String?,
    private val fileOps: AuthDiskFileOps = AndroidAuthDiskFileOps,
) : MaxAuthOwnershipBackend {
    constructor(root: File, legacyTokenReader: () -> String?) : this(root, legacyTokenReader, AndroidAuthDiskFileOps)

    private val rootPath: String
    private var parentSynced = false

    init {
        require(root.isAbsolute) { "Auth directory must be absolute" }
        rootPath = root.canonicalPath
        require(rootPath == root.absoluteFile.path) { "Auth directory must be canonical" }
    }

    @Synchronized override fun readAuth(): MaxAuthSnapshot? {
        ensureDirectory(create = false)
        rejectOrphanArtifacts()
        val file = File(rootPath, AUTH_FILE)
        if (!exists(file)) return null
        requireRegular(file)
        return MaxAuthRecordCodec.decode(readBytes(file, MAX_AUTH_BYTES))
    }

    @Synchronized override fun writeAuth(snapshot: MaxAuthSnapshot) {
        writeAtomic(AUTH_FILE, MaxAuthRecordCodec.encode(snapshot), MAX_AUTH_BYTES)
    }

    @Synchronized override fun readRunMarker(): Boolean = readMarker(RUN_MARKER)
    @Synchronized override fun writeRunMarker() = writeMarker(RUN_MARKER)
    @Synchronized override fun deleteRunMarker() = remove(RUN_MARKER)
    @Synchronized override fun readRetirementVeto(): Boolean = readMarker(RETIRE_MARKER)
    @Synchronized override fun writeRetirementVeto() = writeMarker(RETIRE_MARKER)
    @Synchronized override fun deleteRetirementVeto() = remove(RETIRE_MARKER)
    @Synchronized override fun readLegacyToken(): String? = legacyTokenReader()

    /** Explicitly destructive recovery. Never called during ordinary startup. */
    @Synchronized override fun resetToSignedOut() {
        ensureDirectory(create = true)
        writeAtomic(RETIRE_MARKER, MARKER_CONTENT.toByteArray(Charsets.UTF_8), MARKER_CONTENT.toByteArray(Charsets.UTF_8).size, checkArtifacts = false)
        writeAtomic(AUTH_FILE, MaxAuthRecordCodec.encode(MaxAuthSnapshot.SignedOut), MAX_AUTH_BYTES, checkArtifacts = false)
        val names = File(rootPath).list() ?: throw IllegalStateException("Cannot inspect auth directory")
        names.filter { isRecognizedArtifact(it) }.forEach { name ->
            val file = File(rootPath, name)
            requireRegular(file)
            fileOps.remove(file)
        }
        syncDirectoryCertain()
        remove(RUN_MARKER)
        remove(RETIRE_MARKER)
    }

    private fun readMarker(name: String): Boolean {
        ensureDirectory(create = false)
        rejectOrphanArtifacts()
        val file = File(rootPath, name)
        if (!exists(file)) return false
        requireRegular(file)
        require(readBytes(file, MARKER_CONTENT.toByteArray(Charsets.UTF_8).size).contentEquals(MARKER_CONTENT.toByteArray(Charsets.UTF_8))) {
            "Malformed auth marker"
        }
        return true
    }

    private fun writeMarker(name: String) = writeAtomic(name, MARKER_CONTENT.toByteArray(Charsets.UTF_8), MARKER_CONTENT.toByteArray(Charsets.UTF_8).size)

    private fun writeAtomic(name: String, contents: ByteArray, limit: Int, checkArtifacts: Boolean = true) {
        ensureDirectory(create = true)
        ensureParentSync()
        if (checkArtifacts) rejectOrphanArtifacts()
        val destination = File(rootPath, name)
        if (exists(destination)) requireRegular(destination)
        val bytes = contents
        require(bytes.size <= limit) { "Auth data too large" }
        val temp = fileOps.createTemp(File(rootPath), name)
        var renamed = false
        try {
            fileOps.writeAndSync(temp, bytes)
            requireRegular(temp)
            fileOps.rename(temp, destination)
            renamed = true
            fileOps.syncDirectory(File(rootPath))
        } catch (failure: Throwable) {
            if (renamed) throw CommitUncertainException(failure)
            throw failure
        } finally {
            if (!renamed) fileOps.remove(temp)
        }
    }

    private fun remove(name: String) {
        ensureDirectory(create = false)
        val file = File(rootPath, name)
        if (exists(file)) {
            requireRegular(file)
            fileOps.remove(file)
        }
        try { fileOps.syncDirectory(File(rootPath)) } catch (failure: Throwable) { throw CommitUncertainException(failure) }
    }

    private fun ensureDirectory(create: Boolean) {
        val dir = File(rootPath)
        if (!exists(dir)) {
            if (!create) return
            val parent = dir.parentFile ?: throw IllegalStateException("Missing auth parent")
            require(parent.exists() && parent.isDirectory && parent.canonicalPath == parent.absoluteFile.path) { "Invalid auth parent" }
            if (!dir.mkdir() && !exists(dir)) throw IllegalStateException("Cannot create auth directory")
        }
        requireDirectory(dir)
        val parent = dir.parentFile ?: throw IllegalStateException("Missing auth parent")
        require(parent.exists() && parent.isDirectory && parent.canonicalPath == parent.absoluteFile.path) { "Invalid auth parent" }
    }

    private fun rejectOrphanArtifacts() {
        val dir = File(rootPath)
        if (!exists(dir)) return
        val children = fileOps.list(dir) ?: throw IllegalStateException("Cannot inspect auth directory")
        for (name in children) {
            if (isRecognizedArtifact(name)) {
                throw IllegalStateException("Unexpected auth artifact")
            }
        }
    }

    private fun readBytes(file: File, limit: Int): ByteArray {
        val result = fileOps.read(file, limit)
        require(result.isNotEmpty() && result.size <= limit) { "Invalid auth file size" }
        return result
    }

    private fun exists(file: File): Boolean = fileOps.kind(file) != AuthDiskFileOps.Kind.ABSENT

    private fun requireRegular(file: File) {
        require(fileOps.kind(file) == AuthDiskFileOps.Kind.REGULAR) { "Auth path is not a regular file" }
    }

    private fun requireDirectory(file: File) {
        require(fileOps.kind(file) == AuthDiskFileOps.Kind.DIRECTORY && file.canonicalPath == rootPath) { "Invalid auth directory" }
    }

    private fun syncDirectory() = fileOps.syncDirectory(File(rootPath))

    private fun syncDirectoryCertain() {
        try { syncDirectory() } catch (failure: Throwable) { throw CommitUncertainException(failure) }
    }

    private fun ensureParentSync() {
        if (parentSynced) return
        val parent = File(rootPath).parentFile ?: throw IllegalStateException("Missing auth parent")
        fileOps.syncDirectory(parent)
        parentSynced = true
    }

    private fun isRecognizedArtifact(name: String) =
        name == "$AUTH_FILE.bak" || name == "$RUN_MARKER.bak" || name == "$RETIRE_MARKER.bak" ||
            (name.startsWith(".$AUTH_FILE.") && name.endsWith(".tmp")) ||
            (name.startsWith(".$RUN_MARKER.") && name.endsWith(".tmp")) ||
            (name.startsWith(".$RETIRE_MARKER.") && name.endsWith(".tmp"))

    class CommitUncertainException(cause: Throwable) : IllegalStateException("Auth commit durability uncertain", cause)

    private companion object {
        const val AUTH_FILE = "auth.json"
        const val RUN_MARKER = "run.marker"
        const val RETIRE_MARKER = "retire.marker"
        const val VERSION = 1
        const val MAX_AUTH_BYTES = 196608
        const val MARKER_CONTENT = "max-auth-marker-v1\n"
    }
}
