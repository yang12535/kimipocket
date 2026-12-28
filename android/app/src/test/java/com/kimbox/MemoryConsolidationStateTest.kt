package com.kimbox

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MemoryConsolidationStateTest {
    @Rule @JvmField val temp = TemporaryFolder()

    private fun session(
        root: File,
        id: String,
        createdAt: Long,
        prompt: String? = "hello",
        archived: Boolean = false,
        custom: JSONObject = JSONObject(),
        legacy: Boolean = false,
    ): File {
        val dir = File(root, "wm_workspace/$id").apply { mkdirs() }
        val state = JSONObject()
            .put("id", id)
            .put("createdAt", createdAt)
            .put("archived", archived)
            .put("custom", custom)
        if (prompt != null) state.put("lastPrompt", prompt)
        val stateFile = if (legacy) File(dir, "session-meta/state.json") else File(dir, "state.json")
        stateFile.parentFile!!.mkdirs()
        stateFile.writeText(state.toString())
        File(dir, "agents/main/wire.jsonl").apply {
            parentFile!!.mkdirs()
            writeText("{}\n")
        }
        return dir
    }

    private fun add(state: MemoryConsolidationState, root: File, first: Int, last: Int) {
        for (n in first..last) session(root, "session_$n", n.toLong())
        state.ingest(MemorySessionScanner(root).scan())
    }

    @Test fun scannerReadsRealLayoutAndFiltersMetadata() {
        val root = temp.newFolder("scan")
        val sessions = File(root, "sessions")
        session(sessions, "session_normal", 2)
        session(sessions, "session_blank", 1, prompt = null)
        session(sessions, "session_archived", 3, archived = true)
        session(sessions, "session_legacy", 4, legacy = true)
        session(sessions, "session_organizer", 5,
            custom = JSONObject().put("kimbox_role", "memory_consolidation"))
        session(sessions, "session_child", 6,
            custom = JSONObject().put("parent_session_id", "session_normal"))
        session(sessions, "bad id", 7)
        val outside = temp.newFile("outside.json")
        outside.writeText(JSONObject().put("id", "session_link").put("lastPrompt", "secret").toString())
        val linked = File(sessions, "wm_workspace/session_link")
        linked.mkdirs()
        Files.createSymbolicLink(File(linked, "state.json").toPath(), outside.toPath())

        val records = MemorySessionScanner(sessions).scan()
        val byId = records.associateBy { it.id }
        assertEquals(listOf("session_blank", "session_normal", "session_archived", "session_legacy",
            "session_organizer", "session_child"), records.map { it.id })
        assertTrue(byId.getValue("session_normal").isCountable)
        assertFalse(byId.getValue("session_blank").hasPrompt)
        assertTrue(byId.getValue("session_archived").archived)
        assertTrue(byId.getValue("session_organizer").isOrganizer)
        assertTrue(byId.getValue("session_child").isChild)
        assertFalse(byId.getValue("session_normal").isChild)
        assertTrue(byId.getValue("session_legacy").wireFile.isFile)
        assertFalse(records.any { it.id == "session_link" })
    }

    @Test fun firstScanBuildsBaselineWithoutProcessingOldSessions() {
        val root = temp.newFolder("baseline")
        val state = MemoryConsolidationState()
        for (n in 1..20) session(File(root, "sessions"), "session_$n", n.toLong())

        assertNull(state.ingest(MemorySessionScanner(File(root, "sessions")).scan()))
        assertTrue(state.initialized)
        assertEquals(20, state.knownIdCount)
        assertTrue(state.windowIds.isEmpty())
        assertNull(state.activeBatch)
    }

    @Test fun sixthAndEleventhSessionsTriggerOverlappingBatches() {
        val root = temp.newFolder("threshold")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(MemorySessionScanner(sessions).scan())
        add(state, sessions, 1, 5)
        assertNull(state.activeBatch)

        add(state, sessions, 6, 6)
        assertNotNull(state.activeBatch)
        val first = state.activeBatch!!
        assertEquals((1..5).map { "session_$it" }, first.sourceIds)
        assertEquals(listOf("session_6"), state.windowIds)
        assertEquals(5, first.sourceStatePaths.size)
        assertEquals(5, first.sourceWirePaths.size)
        assertTrue(Regex("^mb_[0-9a-f]{32}$").matches(first.id))
        assertTrue(first.promptId.startsWith("mp_"))
        assertTrue(Regex("^[A-Za-z0-9_-]{1,128}$").matches(first.promptId))

        add(state, sessions, 7, 10)
        assertEquals(first.id, state.activeBatch?.id)
        state.finishBatch(first.id)
        add(state, sessions, 11, 11)
        val second = state.activeBatch!!
        assertEquals((6..10).map { "session_$it" }, second.sourceIds)
        assertEquals(listOf("session_11"), state.windowIds)
    }

    @Test fun blankSessionCountsAfterPromptAndArchivedBlankIsIgnored() {
        val root = temp.newFolder("blank")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(MemorySessionScanner(sessions).scan())
        session(sessions, "session_blank", 1, prompt = null)
        session(sessions, "session_archived", 2, prompt = null, archived = true)
        state.ingest(MemorySessionScanner(sessions).scan())
        assertEquals(1, state.knownIdCount)
        assertTrue(state.windowIds.isEmpty())

        session(sessions, "session_blank", 1, prompt = "first real prompt")
        state.ingest(MemorySessionScanner(sessions).scan())
        assertEquals(2, state.knownIdCount)
        assertEquals(listOf("session_blank"), state.windowIds)
        state.ingest(MemorySessionScanner(sessions).scan())
        assertEquals(listOf("session_blank"), state.windowIds)
    }

    @Test fun activeBatchWaitsAndCrashRecoveryReusesExistingOrganizer() {
        val root = temp.newFolder("recovery")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(MemorySessionScanner(sessions).scan())
        add(state, sessions, 1, 6)
        val batch = state.activeBatch!!
        add(state, sessions, 7, 20)
        assertEquals(batch.id, state.activeBatch?.id)
        assertEquals((6..20).map { "session_$it" }, state.windowIds)

        val organizerId = "session_memory_worker"
        session(sessions, organizerId, 21,
            custom = JSONObject()
                .put("kimbox_role", "memory_consolidation")
                .put("kimbox_batch_id", batch.id))
        state.recoverOrganizer(MemorySessionScanner(sessions).scan())
        assertEquals(organizerId, state.activeBatch?.organizerSessionId)
        assertEquals(batch.id, state.recoverOrganizer(MemorySessionScanner(sessions).scan())?.id)
    }

    @Test fun deletedWindowSourceIsSkippedWithoutBlockingLaterBatch() {
        val root = temp.newFolder("deleted-window-source")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(MemorySessionScanner(sessions).scan())
        add(state, sessions, 1, 5)
        assertEquals((1..5).map { "session_$it" }, state.windowIds)
        File(sessions, "wm_workspace/session_2").deleteRecursively()

        add(state, sessions, 6, 7)

        assertEquals(listOf("session_1", "session_3", "session_4", "session_5", "session_6"),
            state.activeBatch?.sourceIds)
        assertEquals(listOf("session_7"), state.windowIds)
    }

    @Test fun storeRoundTripRetainsBatchAndCorruptionFailsClosed() {
        val root = temp.newFolder("store")
        val sessions = File(root, "sessions")
        val store = MemoryConsolidationStore(File(root, "private/state.json"))
        val state = MemoryConsolidationState()
        state.ingest(MemorySessionScanner(sessions).scan())
        add(state, sessions, 1, 6)
        val batch = state.activeBatch!!
        state.attachOrganizer(batch.id, "session_worker")
        store.save(state)

        val restored = store.load()
        assertTrue(restored.initialized)
        assertEquals(state.knownIdCount, restored.knownIdCount)
        assertEquals(state.windowIds, restored.windowIds)
        assertEquals(batch.id, restored.activeBatch?.id)
        assertEquals("session_worker", restored.activeBatch?.organizerSessionId)
        assertFalse(restored.activeBatch!!.promptSubmitted)
        restored.markPromptSubmitted(batch.id)
        store.save(restored)
        assertTrue(store.load().activeBatch!!.promptSubmitted)

        val storeFile = File(root, "private/state.json")
        storeFile.writeText("not json")
        try {
            store.load()
            fail("corrupt state must not silently reset")
        } catch (_: IOException) {
        }
    }

    @Test fun storeRoundTripKeepsMissingOrganizerNullForRecovery() {
        val root = temp.newFolder("store-null-organizer")
        val sessions = File(root, "sessions")
        val store = MemoryConsolidationStore(File(root, "private/state.json"))
        val state = MemoryConsolidationState()
        state.ingest(MemorySessionScanner(sessions).scan())
        add(state, sessions, 1, 6)
        val batch = state.activeBatch!!
        store.save(state)

        val restored = store.load()
        assertNull(restored.activeBatch?.organizerSessionId)
        session(sessions, "session_worker", 7,
            custom = JSONObject()
                .put("kimbox_role", "memory_consolidation")
                .put("kimbox_batch_id", batch.id))
        restored.recoverOrganizer(MemorySessionScanner(sessions).scan())
        assertEquals("session_worker", restored.activeBatch?.organizerSessionId)
        assertTrue(restored.activeBatch!!.promptSubmitted)
    }

    @Test fun concurrentScansProduceOnlyOneBatchAndNoDuplicateWindowEntries() {
        val root = temp.newFolder("concurrent")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(MemorySessionScanner(sessions).scan())
        for (n in 1..6) session(sessions, "session_$n", n.toLong())
        val records = MemorySessionScanner(sessions).scan()
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        repeat(8) {
            pool.execute {
                ready.countDown()
                start.await()
                repeat(50) { state.ingest(records) }
                done.countDown()
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals((1..5).map { "session_$it" }, state.activeBatch?.sourceIds)
        assertEquals(listOf("session_6"), state.windowIds)
    }
}
