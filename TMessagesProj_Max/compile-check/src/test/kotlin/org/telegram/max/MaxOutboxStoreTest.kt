package org.telegram.max

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class MaxOutboxStoreTest {
    @Test fun atomicWriterOrdersSyncRenameDirectorySyncAndUncertainFailureKeepsCommittedBytes() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            val ops = FakeOutboxOps()
            val store = MaxOutboxStore(dir, 1024 * 1024, ops)
            store.save(emptyList())
            val write = ops.events.indexOfFirst { it.startsWith("write:") }
            val rename = ops.events.indexOf("rename")
            val sync = ops.events.indexOf("sync:${dir.name}")
            assertTrue(write >= 0 && write < rename && rename < sync)

            ops.events.clear()
            ops.failSync = true
            assertThrows(MaxOutboxStore.OutboxCommitUncertainException::class.java) { store.save(emptyList()) }
            assertTrue(java.io.File(dir, "max-outbox.json").length() > 0)
        } finally { dir.deleteRecursively() }
    }

    @Test fun roundTripsSnapshot() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            val mediaDir = File(dir, "media")
            val bytes = byteArrayOf(1, 2, 3)
            val writer = MaxMediaSnapshots(mediaDir, 20, 40, FakeOutboxOps())
            val staged = writer.stage(2, bytes.inputStream())
            val attachments = listOf(
                MaxOutboxAttachment("PHOTO", "drafts/photo.jpg"),
                MaxOutboxAttachment("FILE", staged.ref, fileName = "Отчёт за декабрь.pdf"),
            )
            val record = MaxOutboxRecord(MaxOutboxKey(2, 0, 8), MaxOutboxIntent("hello", "[]", 3, attachments, 123), MaxOutboxStatus.RETRYABLE, 4, 2)
            val store = store(dir)
            store.save(listOf(record))
            val loaded = store.load().single()
            assertEquals(record.key, loaded.key)
            assertEquals(record.intent.text, loaded.intent.text)
            assertEquals(record.intent.elementsJson, loaded.intent.elementsJson)
            assertEquals(record.intent.replyId, loaded.intent.replyId)
            assertEquals(record.intent.attachments, loaded.intent.attachments)
            val reopened = MaxMediaSnapshots(mediaDir, 20, 40, FakeOutboxOps())
            val restoredFile = loaded.intent.attachments.last()
            assertArrayEquals(bytes, reopened.resolve(loaded.key.accountId, restoredFile.localRef).readBytes())
            assertEquals(record.intent.scheduledAt, loaded.intent.scheduledAt)
            assertEquals(record.status, loaded.status)
            assertEquals(record.epoch, loaded.epoch)
            assertEquals(record.attempt, loaded.attempt)
        } finally { dir.deleteRecursively() }
    }

    @Test fun roundTripsBoundedAudioAndRoundVideoMetadata() {
        val dir = Files.createTempDirectory("outbox-audio").toFile()
        try {
            val wave = List(80) { index -> "%02x".format(index % 121) }.joinToString("")
            val records = listOf(
                MaxOutboxRecord(
                    MaxOutboxKey(4, 8, -1),
                    MaxOutboxIntent("voice", attachments = listOf(
                        MaxOutboxAttachment("AUDIO", "audio.media", durationMs = 12_345, wave = wave),
                    )),
                ),
                MaxOutboxRecord(
                    MaxOutboxKey(4, 8, -2),
                    MaxOutboxIntent("round", attachments = listOf(
                        MaxOutboxAttachment("ROUND_VIDEO", "round.media", durationMs = 60_000),
                    )),
                ),
            )
            val store = store(dir)
            store.save(records)
            val loaded = store.load()
            assertEquals(12_345L, loaded[0].intent.attachments.single().durationMs)
            assertEquals(wave, loaded[0].intent.attachments.single().wave)
            assertEquals(60_000L, loaded[1].intent.attachments.single().durationMs)
            assertNull(loaded[1].intent.attachments.single().wave)
        } finally { dir.deleteRecursively() }
    }

    @Test fun acceptsLegacyAudioWithoutMetadataAndRejectsInvalidNewMetadata() {
        val dir = Files.createTempDirectory("outbox-audio-legacy").toFile()
        try {
            val legacy = MaxOutboxRecord(
                MaxOutboxKey(4, 8, -1),
                MaxOutboxIntent("legacy voice", attachments = listOf(MaxOutboxAttachment("AUDIO", "audio.media"))),
            )
            store(dir).save(listOf(legacy))
            assertNull(store(dir).load().single().intent.attachments.single().wave)
            assertNull(store(dir).load().single().intent.attachments.single().durationMs)

            val validWave = "00".repeat(80)
            listOf(
                { MaxOutboxAttachment("AUDIO", "audio.media", durationMs = 100, wave = null) },
                { MaxOutboxAttachment("AUDIO", "audio.media", durationMs = 0, wave = validWave) },
                { MaxOutboxAttachment("AUDIO", "audio.media", durationMs = 100, wave = "0A".repeat(80)) },
                { MaxOutboxAttachment("AUDIO", "audio.media", durationMs = 100, wave = "79".repeat(80)) },
                { MaxOutboxAttachment("AUDIO", "audio.media", durationMs = 100, wave = "00".repeat(79)) },
                { MaxOutboxAttachment("ROUND_VIDEO", "round.media", durationMs = 60_001) },
                { MaxOutboxAttachment("ROUND_VIDEO", "round.media", durationMs = 1, wave = validWave) },
                { MaxOutboxAttachment("FILE", "file.media", durationMs = 100) },
            ).forEach { create ->
                assertThrows(IllegalArgumentException::class.java) { create() }
            }

            store(dir).save(listOf(MaxOutboxRecord(
                MaxOutboxKey(4, 8, -2),
                MaxOutboxIntent("voice", attachments = listOf(
                    MaxOutboxAttachment("AUDIO", "audio.media", durationMs = 100, wave = validWave),
                )),
            )))
            val file = File(dir, "max-outbox.json")
            val saved = file.readText()
            val waveStart = saved.indexOf("\"wave\":\"") + "\"wave\":\"".length
            val waveEnd = saved.indexOf('"', waveStart)
            file.writeText(saved.replaceRange(waveStart, waveEnd, "00".repeat(81)))
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectsOversizeAndUnsafeReferences() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            assertThrows(IllegalArgumentException::class.java) {
                store(dir, 20).save(listOf(MaxOutboxRecord(MaxOutboxKey(1, 1, 1), MaxOutboxIntent("a very long message"))))
            }
            listOf("../secret", "a/../../b", "content://provider/item", "https://example.test/file", "C:\\secret").forEach { ref ->
                assertThrows(IllegalArgumentException::class.java) { MaxOutboxAttachment("FILE", ref) }
            }
            listOf("../report.pdf", "dir\\report.pdf", "report\r\n.pdf", "x".repeat(256)).forEach { name ->
                assertThrows(IllegalArgumentException::class.java) {
                    MaxOutboxAttachment("FILE", "drafts/report.media", fileName = name)
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun malformedAndOversizedFilesAreRejected() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            val file = java.io.File(dir, "max-outbox.json")
            file.writeText("not json")
            assertThrows(Exception::class.java) { store(dir).load() }
            file.writeText("{}".repeat(20))
            assertThrows(IllegalStateException::class.java) { store(dir, 10).load() }
        } finally { dir.deleteRecursively() }
    }

    @Test fun persistedInFlightRemainsAmbiguousAfterReloadAndRecovery() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            val core = MaxOutboxCore()
            val key = MaxOutboxKey(1, 0, 9)
            core.enqueue(key, MaxOutboxIntent("sent?"))
            val preparation = core.prepare(key)!!
            core.start(key, preparation.epoch, preparation.attempt)
            val store = store(dir)
            store.save(core.snapshot())
            val recovered = MaxOutboxCore()
            recovered.restore(store.load())
            recovered.recoverAfterRestart()
            assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, recovered.get(key)!!.status)
            assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, recovered.get(key)!!.status)
        } finally { dir.deleteRecursively() }
    }

    @Test fun restoredMediaBatchResumesOnlyTheUnstartedAttachment() {
        val dir = Files.createTempDirectory("media-outbox").toFile()
        try {
            val namespace = java.util.UUID.randomUUID().toString()
            val mediaDir = File(dir, "media")
            val media = MaxMediaSnapshots(mediaDir, 20, 40, FakeOutboxOps())
            val first = MaxOutboxKey(2, 8, -1)
            val second = MaxOutboxKey(2, 8, -2)
            val firstRef = media.stage(2, byteArrayOf(1).inputStream()).ref
            val secondRef = media.stage(2, byteArrayOf(2).inputStream()).ref
            val journal = MaxOutboxJournal(MaxOutboxCore(), store(dir), expectedAccountId = 2)
            journal.restore()
            journal.enqueueBatch(listOf(
                first to MaxOutboxIntent("подпись", replyId = 7,
                    attachments = listOf(MaxOutboxAttachment("FILE", firstRef, fileName = "first.bin"))),
                second to MaxOutboxIntent("", attachments = listOf(MaxOutboxAttachment("FILE", secondRef, fileName = "second.bin"))),
            ))
            val attempt = journal.prepare(first)!!
            journal.start(first, attempt.epoch, attempt.attempt)

            val reopened = MaxMediaSnapshots(mediaDir, 20, 40, FakeOutboxOps())
            val runtime = MaxOutboxRuntime(namespace, 2, 1, MaxOutboxJournal(MaxOutboxCore(), store(dir), 2),
                object : MaxOutboxTransport {
                    override fun send(record: MaxOutboxRecord, finalAdmission: () -> Boolean): MaxOutboxTransport.Result {
                        assertEquals(second, record.key)
                        val file = record.intent.attachments.single()
                        assertEquals("second.bin", file.fileName)
                        assertArrayEquals(byteArrayOf(2), reopened.resolve(2, file.localRef).readBytes())
                        assertTrue(finalAdmission())
                        return MaxOutboxTransport.Result(true, 99)
                    }
                }, runtimeAdmission = { true })
            assertEquals(listOf(MaxOutboxStatus.DELIVERY_UNKNOWN, MaxOutboxStatus.QUEUED),
                runtime.restoreOnce().map { it.status })
            assertFalse(runtime.dispatch(first))
            assertTrue(runtime.dispatch(second))
            val records = runtime.snapshot()
            assertEquals(MaxOutboxStatus.DELIVERY_UNKNOWN, records.first { it.key == first }.status)
            assertEquals(99L, records.first { it.key == second }.serverId)
            runtime.close()
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectsNegativeFencesAndAcknowledgementWithoutServerId() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            val store = store(dir)
            assertThrows(IllegalArgumentException::class.java) {
                store.save(listOf(MaxOutboxRecord(MaxOutboxKey(1, 0, 1), MaxOutboxIntent("x"), epoch = -1)))
            }
            val file = java.io.File(dir, "max-outbox.json")
            file.writeText("""{"version":1,"records":[{"account":1,"chat":0,"cid":1,"text":"x","elements":null,"reply":null,"scheduled":null,"status":"ACKNOWLEDGED","epoch":0,"attempt":0,"serverId":null,"attachments":[]}] }""")
            assertThrows(IllegalStateException::class.java) { store.load() }
        } finally { dir.deleteRecursively() }
    }

    @Test fun writeFailureDoesNotAcceptEnqueueOrGrantDispatchPermit() {
        val store = FailingStore()
        val core = MaxOutboxCore()
        val journal = MaxOutboxJournal(core, store)
        journal.restore()
        store.failWrites = true
        val key = MaxOutboxKey(1, 0, 7)
        assertThrows(IllegalStateException::class.java) { journal.enqueue(key, MaxOutboxIntent("x")) }
        assertNull(core.get(key))
        assertTrue(journal.dispatchable().isEmpty())
        assertTrue(journal.isStorageUnavailable())
        store.failWrites = false
        assertThrows(IllegalStateException::class.java) { journal.prepare(key) }
        assertTrue(journal.dispatchable().isEmpty())
    }

    @Test fun ackCorrelatedDuringRetryRemainsTerminal() {
        val store = FailingStore()
        val core = MaxOutboxCore()
        val journal = MaxOutboxJournal(core, store)
        journal.restore()
        val key = MaxOutboxKey(5, 0, 7)
        journal.enqueue(key, MaxOutboxIntent("x"))
        val prepared = journal.prepare(key)!!
        val flight = journal.start(key, prepared.epoch, prepared.attempt)!!
        journal.fail(key, flight.epoch, flight.attempt, true)
        assertTrue(journal.correlate(5, 0, 7, 99, flight.epoch))
        assertFalse(journal.retry(key, true))
        assertFalse(journal.fail(key, prepared.epoch, flight.attempt, true))
        assertEquals(MaxOutboxStatus.ACKNOWLEDGED, core.get(key)!!.status)
    }

    @Test fun failedStartCommitReturnsNoAdmissionAndRestoresQueuedSnapshot() {
        val store = FailingStore()
        val core = MaxOutboxCore()
        val journal = MaxOutboxJournal(core, store)
        journal.restore()
        val key = MaxOutboxKey(3, 0, 2)
        journal.enqueue(key, MaxOutboxIntent("x"))
        val prepared = journal.prepare(key)!!
        store.failWrites = true
        assertThrows(IllegalStateException::class.java) { journal.start(key, prepared.epoch, prepared.attempt) }
        assertEquals(MaxOutboxStatus.PREPARING, core.get(key)!!.status)
        assertTrue(journal.isStorageUnavailable())
        assertFalse(journal.snapshot().any { it.status == MaxOutboxStatus.IN_FLIGHT })
        store.failWrites = false
        assertThrows(IllegalStateException::class.java) { journal.start(key, prepared.epoch, prepared.attempt) }
        assertTrue(journal.dispatchable().isEmpty())
    }

    @Test fun backupOnlyAndCorruptPrimaryFailClosedWithoutRecovery() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            val primary = java.io.File(dir, "max-outbox.json")
            val backup = java.io.File(dir, "max-outbox.json.bak")
            val valid = """{"version":1,"records":[]}"""
            backup.writeText(valid)
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
            backup.delete()
            primary.writeText("corrupt")
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
            backup.writeText("also corrupt")
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
        } finally { dir.deleteRecursively() }
    }

    @Test fun primaryAbsentWithOrphanTempFailsClosed() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            java.io.File(dir, ".max-outbox.json.orphan.tmp").writeText("partial")
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectsMalformedUtf8TrailingDataAndCoercedIntegerFields() {
        val dir = Files.createTempDirectory("outbox").toFile()
        try {
            val file = java.io.File(dir, "max-outbox.json")
            file.writeBytes(byteArrayOf('{'.code.toByte(), '}'.code.toByte(), 0xC3.toByte(), 0x28))
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
            file.writeText("{\"version\":1,\"records\":[]} trailing")
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
            file.writeText("{\"version\":1,\"records\":[]}\u0000 trailing")
            assertThrows(IllegalStateException::class.java) { store(dir).load() }
            val record = "\"chat\":0,\"cid\":1,\"text\":\"x\",\"elements\":null,\"reply\":null,\"scheduled\":null,\"status\":\"QUEUED\",\"epoch\":0,\"attempt\":0,\"serverId\":null,\"attachments\":[]"
            listOf("\"account\":\"1\",$record", "\"account\":1.0,$record").forEach { body ->
                file.writeText("{\"version\":1,\"records\":[{$body}]}")
                assertThrows(IllegalStateException::class.java) { store(dir).load() }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun directoryParentSyncRetriesAfterFailureEvenWithExistingDirectory() {
        val parent = Files.createTempDirectory("outbox-parent").toFile()
        val dir = java.io.File(parent, "queue").also { assertTrue(it.mkdir()) }
        try {
            val ops = FakeOutboxOps()
            val store = MaxOutboxStore(dir, 1024 * 1024, ops)
            ops.failSync = true
            assertThrows(MaxOutboxStore.OutboxCommitUncertainException::class.java) { store.save(emptyList()) }
            ops.events.clear()
            store.save(emptyList())
            assertTrue(ops.events.first() == "sync:${parent.name}")
        } finally { parent.deleteRecursively() }
    }

    @Test fun failedInvalidationQuarantinesEvenSameAccountUntilExplicitPurge() {
        val store = FailingStore()
        val core = MaxOutboxCore()
        val journal = MaxOutboxJournal(core, store)
        journal.restore()
        val key = MaxOutboxKey(4, 0, 3)
        journal.enqueue(key, MaxOutboxIntent("x"))
        val prepared = journal.prepare(key)!!
        store.failWrites = true
        assertThrows(IllegalStateException::class.java) { journal.invalidateAccount(4) }
        assertTrue(journal.dispatchable().isEmpty())
        store.failWrites = false
        assertTrue(journal.isStorageUnavailable())
        assertTrue(journal.dispatchable().isEmpty())
        assertThrows(IllegalStateException::class.java) { journal.start(key, prepared.epoch, prepared.attempt) }
        assertEquals(key, journal.get(key)?.key)
        assertTrue(journal.snapshot().any { it.key == key })
    }

    @Test fun successfulInvalidationStillRequiresExplicitPurgeBeforeSameAccountReuse() {
        val store = FailingStore()
        val core = MaxOutboxCore()
        val journal = MaxOutboxJournal(core, store)
        journal.restore()
        val key = MaxOutboxKey(6, 0, 1)
        journal.enqueue(key, MaxOutboxIntent("old"))
        assertTrue(journal.invalidateAccount(6) > 0)
        assertTrue(journal.dispatchable().isEmpty())
        assertNull(journal.prepare(key))
        journal.enqueue(MaxOutboxKey(6, 0, 2), MaxOutboxIntent("new login"))
        assertTrue(journal.dispatchable().isEmpty())
        assertNull(journal.prepare(MaxOutboxKey(6, 0, 2)))
        journal.purgeAccount(6)
        assertTrue(journal.dispatchable().isEmpty())
    }

    @Test fun poisonedJournalRemainsDisplayReadableAndNeverDispatchable() {
        val store = FailingStore()
        val core = MaxOutboxCore()
        val journal = MaxOutboxJournal(core, store)
        journal.restore()
        val key = MaxOutboxKey(8, 0, 1)
        journal.enqueue(key, MaxOutboxIntent("visible"))
        val prep = journal.prepare(key)!!
        store.failWrites = true
        assertThrows(IllegalStateException::class.java) { journal.start(key, prep.epoch, prep.attempt) }
        store.failWrites = false
        assertTrue(journal.isStorageUnavailable())
        assertEquals("visible", journal.get(key)!!.intent.text)
        assertTrue(journal.snapshot().any { it.key == key })
        assertTrue(journal.dispatchable().isEmpty())
        assertThrows(IllegalStateException::class.java) { journal.enqueue(MaxOutboxKey(8, 0, 2), MaxOutboxIntent("new")) }
    }

    private class FailingStore : MaxOutboxSnapshotStore {
        var records = emptyList<MaxOutboxRecord>()
        var failWrites = false
        override fun load() = records
        override fun save(records: Collection<MaxOutboxRecord>) {
            if (failWrites) throw IllegalStateException("disk failure")
            this.records = records.toList()
        }
    }

    private fun store(dir: java.io.File, maxBytes: Int = 8 * 1024 * 1024) = MaxOutboxStore(dir, maxBytes, FakeOutboxOps())

    private class FakeOutboxOps : AuthDiskFileOps {
        val events = mutableListOf<String>()
        var failSync = false
        override fun kind(file: java.io.File): AuthDiskFileOps.Kind = when {
            !file.exists() && !Files.isSymbolicLink(file.toPath()) -> AuthDiskFileOps.Kind.ABSENT
            Files.isSymbolicLink(file.toPath()) -> AuthDiskFileOps.Kind.OTHER
            file.isDirectory -> AuthDiskFileOps.Kind.DIRECTORY
            file.isFile -> AuthDiskFileOps.Kind.REGULAR
            else -> AuthDiskFileOps.Kind.OTHER
        }
        override fun list(directory: java.io.File): Array<String>? = directory.list()
        override fun read(file: java.io.File, limit: Int): ByteArray = file.readBytes().also { require(it.size <= limit) }
        override fun createTemp(directory: java.io.File, name: String): java.io.File = java.io.File.createTempFile(".$name.", ".tmp", directory)
        override fun writeAndSync(file: java.io.File, bytes: ByteArray) {
            events += "write:${file.name}"
            file.writeBytes(bytes)
        }
        override fun rename(source: java.io.File, destination: java.io.File) {
            events += "rename"
            Files.move(source.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        override fun remove(file: java.io.File) { Files.deleteIfExists(file.toPath()) }
        override fun syncDirectory(directory: java.io.File) {
            events += "sync:${directory.name}"
            if (failSync) { failSync = false; throw IllegalStateException("injected sync failure") }
        }
    }
}
