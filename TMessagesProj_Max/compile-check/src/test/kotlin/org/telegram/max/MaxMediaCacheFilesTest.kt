package org.telegram.max

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MaxMediaCacheFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val a = UUID.randomUUID().toString()
    private val b = UUID.randomUUID().toString()
    private fun files() = MaxMediaCacheFiles(temp.root) { Files.isSymbolicLink(it.toPath()) }

    @Test fun clearOnlyTouchesRecognizedFilesOfOneLogin() {
        val cache = files()
        cache.write(a, "same-url", byteArrayOf(1, 2)) { true }
        cache.write(b, "same-url", byteArrayOf(3)) { true }
        val other = File(temp.root, "max_images/old").apply { parentFile.mkdirs(); writeText("legacy") }
        val foreign = File(temp.root, "max_image_cache_v2/$a/notes").apply { writeText("unknown") }
        val nested = File(temp.root, "max_image_cache_v2/$a/nested/item").apply { parentFile.mkdirs(); writeText("nested") }
        assertEquals(2L, cache.size(a))
        cache.clear(a)
        cache.write(a, "late-result", byteArrayOf(4)) { false }
        assertEquals(0L, cache.size(a))
        assertArrayEquals(byteArrayOf(3), cache.read(b, "same-url"))
        assertTrue(listOf(other, foreign, nested).all { it.isFile })
    }

    @Test fun rejectedDirectoryIsNeverTraversed() {
        files().write(a, "url", byteArrayOf(1)) { true }
        val untrusted = MaxMediaCacheFiles(temp.root) { it.name == a }
        assertTrue(runCatching { untrusted.clear(a) }.isFailure)
        assertTrue(runCatching { untrusted.clear("../other") }.isFailure)
        assertEquals(1L, files().size(a))
    }
}
