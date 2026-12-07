package org.telegram.max

import java.nio.file.Files
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class MaxNamespaceCacheTest {
    private val jvmPaths = object : MaxNamespaceCache.PathInspector {
        override fun isSymbolicLink(file: File): Boolean = try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) { true }
    }

    private fun cache(root: File) = MaxNamespaceCache.createForTests(root, jvmPaths)

    @Test fun storySnapshotsStayInCapturedNamespaceAndRetireTogether() {
        val root = Files.createTempDirectory("story_namespace").toFile()
        try {
            val owner = cache(root)
            val first = UUID.randomUUID().toString()
            val second = UUID.randomUUID().toString()
            val old = owner.open(first)
            val next = owner.open(second)
            assertTrue(old.saveStoryPreviews("[{\"owner\":{\"ownerId\":7,\"type\":0}}]"))
            assertTrue(old.savePeerStories("[{\"stories\":[]}]"))
            assertTrue(old.saveStoryProgress("[{\"lastStoryId\":null,\"readIds\":[10]}]"))
            assertNull(next.loadStoryPreviews()); assertNull(next.loadPeerStories()); assertNull(next.loadStoryProgress())
            assertTrue(next.saveStoryPreviews("[]"))
            assertNotNull(old.loadStoryProgress())
            owner.retireNamespace(first)
            assertNull(old.loadStoryPreviews()); assertNull(old.loadPeerStories()); assertNull(old.loadStoryProgress())
            assertFalse(old.saveStoryProgress("[]"))
            assertEquals("[]", next.loadStoryPreviews())
        } finally { root.deleteRecursively() }
    }

    @Test fun capturedHandleNeverChangesNamespaceAndRetirementBlocksOldAndNewHandles() {
        val root = Files.createTempDirectory("namespace").toFile()
        try {
            val owner = cache(root)
            val first = UUID.randomUUID().toString()
            val next = UUID.randomUUID().toString()
            val old = owner.open(first)
            assertTrue(old.saveChats("[{\"id\":1}]"))
            owner.retireNamespace(first)
            assertFalse(old.saveChats("[{\"id\":2}]"))
            assertNull(old.loadChats())
            assertTrue(owner.open(next).saveChats("[{\"id\":2}]"))
            assertFalse(File(root, next).resolve("chats.json").readText().contains("1"))
            assertTrue(runCatching { owner.open(first) }.isFailure)
        } finally { root.deleteRecursively() }
    }

    @Test fun malformedDataAndOversizeAreCacheMissOrRejected() {
        val root = Files.createTempDirectory("namespace").toFile()
        try {
            val handle = cache(root).open(UUID.randomUUID().toString())
            assertFalse(handle.saveChats("not json"))
            assertNull(handle.loadChats())
            assertFalse(handle.saveBook("{\"large\":\"${"x".repeat(4 * 1024 * 1024)}\"}"))
            File(root, handle.namespace).resolve("people.json").writeText("not-json")
            assertNull(handle.loadPeople())
        } finally { root.deleteRecursively() }
    }

    @Test fun historiesAreIndependentIncludingZeroAndNegativeIds() {
        val root = Files.createTempDirectory("namespace").toFile()
        try {
            val handle = cache(root).open(UUID.randomUUID().toString())
            assertTrue(handle.saveHistory(0, "[{\"id\":0}]"))
            assertTrue(handle.saveHistory(-7, "[{\"id\":-7}]"))
            assertEquals("[{\"id\":0}]", handle.loadHistory(0))
            assertEquals("[{\"id\":-7}]", handle.loadHistory(-7))
            assertNull(handle.loadHistory(7))
        } finally { root.deleteRecursively() }
    }

    @Test fun confirmedDeletionKeepsOtherRowsAndRejectsLateHistory() {
        val root = Files.createTempDirectory("namespace").toFile()
        try {
            val namespace = UUID.randomUUID().toString()
            val handle = MaxCache.Handle(namespace, cache(root).open(namespace))
            val old = JSONArray("""[{"id":"7"},{"id":8}]""")
            val inFlight = handle.historyRevision(42)
            assertTrue(handle.acceptHistory(42, inFlight, old))
            handle.removeHistoryMessages(42, setOf(7))
            assertFalse(handle.acceptHistory(42, inFlight, old))
            assertEquals(8L, handle.loadHistory(42)!!.getJSONObject(0).getLong("id"))
            assertEquals(1, handle.loadHistory(42)!!.length())
            assertTrue(handle.acceptHistory(42, handle.historyRevision(42), JSONArray("""[{"id":8},{"id":9}]""")))
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsTraversalAndSymlinkNamespaceWhereSupported() {
        val root = Files.createTempDirectory("namespace").toFile()
        try {
            val owner = cache(root)
            assertTrue(runCatching { owner.open("../outside") }.isFailure)
            assertTrue(runCatching { owner.open("AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA") }.isFailure)
            val outside = Files.createTempDirectory("outside")
            val id = UUID.randomUUID().toString()
            try {
                Files.createSymbolicLink(root.toPath().resolve(id), outside)
                assertTrue(runCatching { owner.open(id) }.isFailure)
            } catch (_: UnsupportedOperationException) {
                // Symlink creation is unavailable on this filesystem/provider.
            } catch (_: java.io.IOException) {
                // Symlink creation may require privileges unavailable to the test process.
            } catch (_: SecurityException) {
                // Symlink creation may be prohibited by the environment.
            } finally {
                outside.toFile().deleteRecursively()
            }
        } finally { root.deleteRecursively() }
    }
}
