package org.telegram.max

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MaxMediaSnapshotsTest {
    @get:Rule val temp = TemporaryFolder()
    private val ops = TestFileOps()
    private fun snapshots(root: File, item: Long = 200, account: Long = 500, fileOps: AuthDiskFileOps = ops) =
        MaxMediaSnapshots(root.absoluteFile, item, account, fileOps)

    @Test fun snapshotIsOwnedAndAccountScoped() {
        val store = snapshots(temp.root, 20, 40)
        val snapshot = store.stage(1L, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        assertEquals(3L, snapshot.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), store.resolve(1L, snapshot.ref).readBytes())
        try { store.resolve(2L, snapshot.ref); fail("Cross-account ref accepted") } catch (_: IllegalArgumentException) { }
        assertTrue(store.discard(1L, snapshot.ref))
    }

    @Test fun quotaCountsActualReadAndRemovesPartialFile() {
        val store = snapshots(temp.root, 4, 8)
        try { store.stage(1L, ByteArrayInputStream(ByteArray(5))); fail("Oversized input") } catch (_: IllegalArgumentException) { }
        assertTrue(File(temp.root, "1").listFiles()!!.isEmpty())
        store.stage(1L, ByteArrayInputStream(ByteArray(4)))
        store.stage(1L, ByteArrayInputStream(ByteArray(4)))
        try { store.stage(1L, ByteArrayInputStream(byteArrayOf(1))); fail("Quota exceeded") } catch (_: IllegalArgumentException) { }
    }

    @Test fun interruptedCopyClosesInputWithoutPublishing() {
        var closed = false
        val input = object : InputStream() {
            override fun read(): Int = throw IOException("interrupted")
            override fun close() { closed = true }
        }
        val store = snapshots(temp.root, 4, 8)
        try { store.stage(1L, input); fail("Expected IO failure") } catch (_: IOException) { }
        assertTrue(closed)
        assertTrue(File(temp.root, "1").listFiles()!!.isEmpty())
    }

    @Test fun maliciousRefsAreRejected() {
        val store = snapshots(temp.root, 4, 8)
        listOf("../other", "content://file", "C:\\file", "/file", "x.media.part").forEach {
            try { store.resolve(1L, it); fail("Unsafe reference $it") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun closeFailureDoesNotPublishFinalizedFile() {
        val store = snapshots(temp.root, 4, 8)
        val input = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun close() { throw IOException("close failed") }
        }
        try { store.stage(1L, input); fail("Close failure ignored") } catch (_: IOException) { }
        assertTrue(File(temp.root, "1").listFiles()!!.isEmpty())
    }

    @Test fun sweepOnlyRemovesUnreferencedFiles() {
        val store = snapshots(temp.root, 4, 8)
        val kept = store.stage(1L, ByteArrayInputStream(byteArrayOf(1)))
        val orphan = store.stage(1L, ByteArrayInputStream(byteArrayOf(2)))
        File(File(temp.root, "1"), "${java.util.UUID.randomUUID()}.media.part").writeText("x")
        store.sweep(1L, setOf(kept.ref))
        assertTrue(store.resolve(1L, kept.ref).exists())
        assertFalse(File(File(temp.root, "1"), orphan.ref).exists())
        assertEquals(1, File(temp.root, "1").listFiles()!!.size)
    }

    @Test fun sameAccountInDifferentRootsNeverResolvesOrSweepsAcrossRoots() {
        val firstRoot = temp.newFolder("first")
        val secondRoot = temp.newFolder("second")
        val first = snapshots(firstRoot)
        val second = snapshots(secondRoot)
        val saved = first.stage(7, ByteArrayInputStream(byteArrayOf(1, 2)))
        assertTrue(runCatching { second.resolve(7, saved.ref) }.isFailure)
        second.stage(7, ByteArrayInputStream(byteArrayOf(3)))
        second.sweep(7, emptySet())
        assertTrue(first.resolve(7, saved.ref).exists())
    }

    @Test fun renameAndPostRenameSyncFailuresDoNotReturnSnapshot() {
        val renameRoot = temp.newFolder("rename")
        val renameOps = TestFileOps().apply { failRename = true }
        assertTrue(runCatching { snapshots(renameRoot, fileOps = renameOps).stage(1, ByteArrayInputStream(byteArrayOf(1))) }.isFailure)
        assertTrue(File(renameRoot, "1").listFiles()!!.isEmpty())

        val syncRoot = temp.newFolder("sync")
        val syncOps = TestFileOps()
        val syncStore = snapshots(syncRoot, fileOps = syncOps)
        syncStore.stage(1, ByteArrayInputStream(byteArrayOf(0)))
        syncStore.discard(1, File(syncRoot, "1").listFiles()!!.single().name)
        syncOps.failNextAccountSync = true
        assertTrue(runCatching { syncStore.stage(1, ByteArrayInputStream(byteArrayOf(1))) }.isFailure)
        assertTrue(File(syncRoot, "1").listFiles()!!.single().name.matches(Regex("[0-9a-f-]{36}\\.media")))
    }

    @Test fun cleanupLeavesUnknownFilesUntouched() {
        val root = temp.newFolder("unknown")
        val store = snapshots(root)
        store.stage(1, ByteArrayInputStream(byteArrayOf(1)))
        val dir = File(root, "1")
        val unknown = File(dir, "keep-me.bin").apply { writeText("x") }
        store.clearAccount(1)
        assertTrue(unknown.exists())
        val created = store.stage(1, ByteArrayInputStream(byteArrayOf(2)))
        val unknownMedia = File(dir, "random.media").apply { writeText("x") }
        store.sweep(1, setOf(created.ref))
        assertTrue(unknownMedia.exists())
    }

    @Test fun stageRetriesRootAndParentSyncAfterFailureOnExistingDirectories() {
        val parentRoot = temp.newFolder("parent-sync")
        snapshots(parentRoot).stage(1, ByteArrayInputStream(byteArrayOf(0)))
        val parentOps = TestFileOps().apply { failSyncPath = parentRoot.parentFile.absolutePath }
        val parentStore = snapshots(parentRoot, fileOps = parentOps)
        assertTrue(runCatching { parentStore.stage(1, ByteArrayInputStream(byteArrayOf(1))) }.isFailure)
        assertTrue(parentStore.stage(1, ByteArrayInputStream(byteArrayOf(2))).size == 1L)
        assertTrue(parentOps.syncedPaths.count { it == parentRoot.parentFile.absolutePath } >= 2)

        val root = temp.newFolder("root-sync")
        snapshots(root).stage(1, ByteArrayInputStream(byteArrayOf(0)))
        val rootOps = TestFileOps().apply { failSyncPath = root.absolutePath }
        val rootStore = snapshots(root, fileOps = rootOps)
        assertTrue(runCatching { rootStore.stage(1, ByteArrayInputStream(byteArrayOf(1))) }.isFailure)
        assertTrue(rootStore.stage(1, ByteArrayInputStream(byteArrayOf(2))).size == 1L)
        assertTrue(rootOps.syncedPaths.count { it == root.absolutePath } >= 2)
    }

    @Test fun accountCreationRootSyncFailureRetriesBeforeReturningSnapshot() {
        val root = temp.newFolder("new-account-sync")
        val ops = TestFileOps()
        val store = snapshots(root, fileOps = ops)
        store.stage(1, ByteArrayInputStream(byteArrayOf(1)))
        ops.failSyncPath = root.absolutePath

        assertTrue(runCatching { store.stage(2, ByteArrayInputStream(byteArrayOf(2))) }.isFailure)
        val syncsBeforeRetry = ops.syncedPaths.count { it == root.absolutePath }
        assertEquals(1L, store.stage(2, ByteArrayInputStream(byteArrayOf(3))).size)
        assertTrue(ops.syncedPaths.count { it == root.absolutePath } > syncsBeforeRetry)
    }

    private class TestFileOps : AuthDiskFileOps {
        var failRename = false
        var failNextAccountSync = false
        var failSyncPath: String? = null
        val syncedPaths = mutableListOf<String>()
        override fun kind(file: File): AuthDiskFileOps.Kind = try {
            if (Files.isSymbolicLink(file.toPath())) AuthDiskFileOps.Kind.OTHER
            else if (file.isFile) AuthDiskFileOps.Kind.REGULAR
            else if (file.isDirectory) AuthDiskFileOps.Kind.DIRECTORY
            else AuthDiskFileOps.Kind.ABSENT
        } catch (_: Exception) { AuthDiskFileOps.Kind.OTHER }
        override fun list(directory: File): Array<String>? = directory.list()
        override fun read(file: File, limit: Int): ByteArray = file.readBytes().also { require(it.size <= limit) }
        override fun createTemp(directory: File, name: String): File = File.createTempFile(".$name.", ".tmp", directory)
        override fun writeAndSync(file: File, bytes: ByteArray) { file.writeBytes(bytes) }
        override fun rename(source: File, destination: File) {
            if (failRename) throw IOException("rename failure")
            check(source.renameTo(destination))
        }
        override fun remove(file: File) { check(!file.exists() || file.delete()) }
        override fun syncDirectory(directory: File) {
            syncedPaths += directory.absolutePath
            if (failSyncPath == directory.absolutePath) { failSyncPath = null; throw IOException("sync failure") }
            if (failNextAccountSync && directory.name == "1") { failNextAccountSync = false; throw IOException("sync failure") }
        }
    }
}
