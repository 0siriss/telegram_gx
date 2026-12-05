package org.telegram.max

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

class MaxAuthDiskBackendTest {
    @Test fun aliasedAppDirectoryAllowsLegacyLoginAndExplicitRetirement() {
        val parent = Files.createTempDirectory("auth-app-dir").toFile()
        try {
            val aliasedParent = File(parent, ".")
            assertNotEquals(aliasedParent.absoluteFile, aliasedParent.canonicalFile)
            val root = MaxAuthRuntime.authDirectory(aliasedParent)
            val backend = MaxAuthDiskBackend(root, { "legacy-token" }, FakeOps())
            val owner = MaxAuthOwnership(backend) { UUID.randomUUID().toString() }
            owner.initialize()
            assertEquals("legacy-token", (backend.readAuth() as MaxAuthSnapshot.MigratedToken).token)
            assertTrue(owner.completeRetirement())
            assertEquals(MaxAuthSnapshot.SignedOut, backend.readAuth())
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test fun writesSyncTempBeforeRenameBeforeDirectorySync() = withBackend { root, ops, backend ->
        backend.writeAuth(active())
        assertTrue(ops.events.any { it.startsWith("writeSync:.$AUTH_FILE.") })
        val sync = ops.events.indexOfLast { it.startsWith("sync:") }
        val renamed = ops.events.indexOf("rename:$AUTH_FILE")
        val tempSync = ops.events.indexOfFirst { it.startsWith("writeSync:.$AUTH_FILE.") }
        assertTrue(tempSync < renamed && renamed < sync)
        assertTrue(File(root, AUTH_FILE).isFile)
    }

    @Test fun renameFailurePreservesOldPrimaryAndCleansTemp() = withBackend { root, ops, backend ->
        backend.writeAuth(active("old"))
        val before = File(root, AUTH_FILE).readBytes()
        ops.failNext = "rename"
        try { backend.writeAuth(active("new")); fail("expected rename failure") } catch (_: IllegalStateException) { }
        assertArrayEquals(before, File(root, AUTH_FILE).readBytes())
        assertFalse(ops.names(root).any { it.endsWith(".tmp") })
    }

    @Test fun postRenameDirectorySyncFailureIsUncertainAndDoesNotRollback() = withBackend { root, ops, backend ->
        backend.writeAuth(active("old"))
        ops.failNext = "sync"
        try { backend.writeAuth(active("new")); fail("expected uncertain commit") }
        catch (e: MaxAuthDiskBackend.CommitUncertainException) { assertNotNull(e.cause) }
        assertEquals("new", (MaxAuthRecordCodec.decode(File(root, AUTH_FILE).readBytes()) as MaxAuthSnapshot.Active).token)
    }

    @Test fun deletingAlreadyAbsentMarkerStillSyncsDirectory() = withBackend { _, ops, backend ->
        backend.writeRetirementVeto()
        ops.events.clear()
        backend.deleteRetirementVeto()
        ops.events.clear()
        backend.deleteRetirementVeto()
        assertEquals(1, ops.events.count { it.startsWith("sync:") })
    }

    @Test fun failedFirstParentSyncRetriesBeforeCommit() = withBackend { _, ops, backend ->
        ops.failNext = "sync"
        try { backend.writeAuth(active()); fail("expected parent sync error") } catch (_: IllegalStateException) { }
        ops.events.clear()
        backend.writeAuth(active())
        assertTrue(ops.events.first().startsWith("sync:"))
        assertTrue(ops.events.indexOfFirst { it.startsWith("sync:") } < ops.events.indexOfFirst { it.startsWith("writeSync:") })
    }

    @Test fun orphanBlocksOrdinaryReadButExplicitResetRetiresInOrder() = withBackend { root, ops, backend ->
        backend.writeRunMarker()
        File(root, ".$AUTH_FILE.crash.tmp").writeText("partial")
        try { backend.readAuth(); fail("orphan must fail closed") } catch (_: IllegalStateException) { }
        ops.events.clear()
        backend.resetToSignedOut()
        val veto = ops.events.indexOf("rename:$RETIRE_FILE")
        val signedOut = ops.events.indexOf("rename:$AUTH_FILE")
        val cleanup = ops.events.indexOf("remove:.$AUTH_FILE.crash.tmp")
        val run = ops.events.indexOf("remove:$RUN_FILE")
        val retire = ops.events.indexOf("remove:$RETIRE_FILE")
        assertTrue(veto >= 0 && signedOut > veto && cleanup > signedOut && run > cleanup && retire > run)
        assertTrue(File(root, AUTH_FILE).isFile)
        assertFalse(File(root, ".$AUTH_FILE.crash.tmp").exists())
        assertFalse(backend.readRetirementVeto())
    }

    @Test fun resetFailuresKeepRetirementVetoOrSignedOutStateFailClosed() = withBackend { root, ops, backend ->
        backend.writeAuth(active())
        ops.failRenameDestination = AUTH_FILE
        try { backend.resetToSignedOut(); fail("expected reset failure") } catch (_: IllegalStateException) { }
        assertTrue(backend.readRetirementVeto())
        ops.failNext = "rename"
        try { backend.writeRetirementVeto(); fail("expected veto write failure") } catch (_: IllegalStateException) { }
        assertTrue(backend.readRetirementVeto())
        assertTrue(File(root, AUTH_FILE).isFile)
    }

    private fun active(token: String = "auth-secret") = MaxAuthSnapshot.Active(token, 12L, UUID.randomUUID().toString())

    private fun withBackend(block: (File, FakeOps, MaxAuthDiskBackend) -> Unit) {
        val parent = Files.createTempDirectory("auth-parent").toFile()
        val root = File(parent, "max_auth")
        assertTrue(root.mkdir())
        val ops = FakeOps()
        val backend = MaxAuthDiskBackend(root, { null }, ops)
        try { block(root, ops, backend) } finally { parent.deleteRecursively() }
    }

    private class FakeOps : AuthDiskFileOps {
        val events = mutableListOf<String>()
        var failNext: String? = null
        var failRenameDestination: String? = null
        private fun failure(step: String) { if (failNext == step) { failNext = null; throw IllegalStateException("injected $step failure") } }
        fun names(dir: File) = dir.list()?.toList().orEmpty()
        override fun kind(file: File): AuthDiskFileOps.Kind = when {
            !file.exists() && !Files.isSymbolicLink(file.toPath()) -> AuthDiskFileOps.Kind.ABSENT
            Files.isSymbolicLink(file.toPath()) -> AuthDiskFileOps.Kind.OTHER
            file.isDirectory -> AuthDiskFileOps.Kind.DIRECTORY
            file.isFile -> AuthDiskFileOps.Kind.REGULAR
            else -> AuthDiskFileOps.Kind.OTHER
        }
        override fun list(directory: File): Array<String>? = directory.list()
        override fun read(file: File, limit: Int): ByteArray {
            val bytes = file.readBytes(); require(bytes.size in 1..limit); return bytes
        }
        override fun createTemp(directory: File, name: String): File = File.createTempFile(".$name.", ".tmp", directory)
        override fun writeAndSync(file: File, bytes: ByteArray) {
            events += "writeSync:${file.name}"
            failure("write")
            file.writeBytes(bytes)
        }
        override fun rename(source: File, destination: File) {
            events += "rename:${destination.name}"
            if (failRenameDestination == destination.name) { failRenameDestination = null; throw IllegalStateException("injected rename target") }
            failure("rename")
            Files.move(source.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
        override fun remove(file: File) {
            events += "remove:${file.name}"
            failure("remove")
            Files.deleteIfExists(file.toPath())
        }
        override fun syncDirectory(directory: File) {
            events += "sync:${directory.name}"
            failure("sync")
        }
    }

    private companion object {
        const val AUTH_FILE = "auth.json"
        const val RUN_FILE = "run.marker"
        const val RETIRE_FILE = "retire.marker"
    }
}
