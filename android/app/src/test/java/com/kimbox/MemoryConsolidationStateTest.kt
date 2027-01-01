package com.kimbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MemoryConsolidationStateTest {
    @Rule @JvmField val temp = TemporaryFolder()

    private fun session(
        root: File,
        id: String,
        createdAt: Long,
        updatedAt: Long = createdAt,
        prompt: String? = "hello",
        archived: Boolean = false,
        custom: JSONObject = JSONObject(),
        legacy: Boolean = false,
        explicitNullPrompt: Boolean = false,
    ): File {
        val dir = File(root, "wm_workspace/$id").apply { mkdirs() }
        val state = JSONObject()
            .put("id", id)
            .put("createdAt", createdAt)
            .put("updatedAt", updatedAt)
            .put("archived", archived)
            .put("custom", custom)
        if (explicitNullPrompt) state.put("lastPrompt", JSONObject.NULL)
        else if (prompt != null) state.put("lastPrompt", prompt)
        val stateFile = if (legacy) File(dir, "session-meta/state.json") else File(dir, "state.json")
        stateFile.parentFile!!.mkdirs()
        stateFile.writeText(state.toString())
        File(dir, "agents/main/wire.jsonl").apply {
            parentFile!!.mkdirs()
            writeText("{}\n")
        }
        return dir
    }

    private fun records(root: File) = MemorySessionScanner(root).scan()

    private fun add(
        state: MemoryConsolidationState,
        root: File,
        first: Int,
        last: Int,
        nowMs: Long = 0L,
    ) {
        for (number in first..last) session(root, "session_$number", number.toLong())
        state.ingest(records(root), nowMs)
    }

    private fun legacyDigest(sourceIds: List<String>): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(sourceIds.joinToString("\n").toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(32)
    }

    @Test fun scannerReadsRealLayoutAndFiltersMetadata() {
        val root = temp.newFolder("scan")
        val sessions = File(root, "sessions")
        session(sessions, "session_normal", 2, updatedAt = 20)
        session(sessions, "session_blank", 1, prompt = null)
        session(sessions, "session_explicit_null", 8, explicitNullPrompt = true)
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

        val scanned = records(sessions)
        val byId = scanned.associateBy { it.id }
        assertEquals(listOf("session_blank", "session_normal", "session_archived", "session_legacy",
            "session_organizer", "session_child", "session_explicit_null"), scanned.map { it.id })
        assertTrue(byId.getValue("session_normal").isCountable)
        assertEquals(20L, byId.getValue("session_normal").revision)
        assertFalse(byId.getValue("session_blank").hasPrompt)
        assertFalse(byId.getValue("session_explicit_null").hasPrompt)
        assertTrue(byId.getValue("session_archived").archived)
        assertTrue(byId.getValue("session_organizer").isOrganizer)
        assertTrue(byId.getValue("session_child").isChild)
        assertFalse(byId.getValue("session_normal").isChild)
        assertTrue(byId.getValue("session_legacy").wireFile.isFile)
        assertFalse(scanned.any { it.id == "session_link" })
    }

    @Test fun firstScanBuildsBaselineWithoutProcessingOldSessions() {
        val root = temp.newFolder("baseline")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        for (number in 1..20) session(sessions, "session_$number", number.toLong())

        assertNull(state.ingest(records(sessions), 0L))
        assertTrue(state.initialized)
        assertEquals(20, state.knownIdCount)
        assertEquals(20L, state.handledRevision("session_20"))
        assertTrue(state.windowIds.isEmpty())
        assertNull(state.activeBatch)

        session(sessions, "session_20", 20, updatedAt = 21)
        state.ingest(records(sessions), 0L)
        assertEquals(listOf("session_20"), state.windowIds)
        assertEquals(21L, state.pendingRevision("session_20"))
    }

    @Test fun fifthSessionTriggersImmediatelyAndTenthFormsNextBatch() {
        val root = temp.newFolder("threshold")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 4)
        assertNull(state.activeBatch)
        assertEquals((1..4).map { "session_$it" }, state.windowIds)

        add(state, sessions, 5, 5)
        val first = state.activeBatch!!
        assertEquals((1..5).map { "session_$it" }, first.sourceIds)
        assertEquals((1..5).map { it.toLong() }, first.sources.map { it.revision })
        assertTrue(first.updatedSourceIds.isEmpty())
        assertTrue(state.windowIds.isEmpty())
        assertEquals(5, first.sourceStatePaths.size)
        assertEquals(5, first.sourceWirePaths.size)
        assertTrue(Regex("^mb_[0-9a-f]{32}$").matches(first.id))
        assertTrue(Regex("^mp_[0-9a-f]{32}$").matches(first.promptId))

        add(state, sessions, 6, 9)
        assertEquals(first.id, state.activeBatch?.id)
        assertEquals((6..9).map { "session_$it" }, state.windowIds)
        state.finishBatch(first.id, nowMs = 1L)
        add(state, sessions, 10, 10, nowMs = 1L)
        val second = state.activeBatch!!
        assertEquals((6..10).map { "session_$it" }, second.sourceIds)
        assertNotEquals(first.id, second.id)
        assertTrue(state.windowIds.isEmpty())
    }

    @Test fun updatedOrganizedSessionRejoinsQueueAndIsMarkedAsUpdate() {
        val root = temp.newFolder("updated-source")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val first = state.activeBatch!!
        state.finishBatch(first.id, nowMs = 1L)
        assertEquals(1L, state.handledRevision("session_1"))

        session(sessions, "session_1", 1, updatedAt = 100)
        state.ingest(records(sessions), 1L)
        state.ingest(records(sessions), 1L)
        assertEquals(listOf("session_1"), state.windowIds)
        assertEquals(100L, state.pendingRevision("session_1"))
        add(state, sessions, 6, 9, nowMs = 1L)

        val second = state.activeBatch!!
        assertEquals(listOf("session_1", "session_6", "session_7", "session_8", "session_9"),
            second.sourceIds)
        assertEquals(listOf("session_1"), second.updatedSourceIds)
        assertEquals(100L, second.sources.first().revision)
        assertNotEquals(first.id, second.id)
    }

    @Test fun updatesDuringActiveBatchUseFixedSnapshotAndMoveToNextBatch() {
        val root = temp.newFolder("active-update")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val first = state.activeBatch!!
        session(sessions, "session_1", 1, updatedAt = 100)
        add(state, sessions, 6, 9)

        assertEquals(1L, first.sources.first().revision)
        assertEquals(1L, state.activeBatch!!.sources.first().revision)
        assertEquals(listOf("session_1", "session_6", "session_7", "session_8", "session_9"),
            state.windowIds)
        session(sessions, "session_1", 1, updatedAt = 200)
        state.ingest(records(sessions), 0L)
        assertEquals(200L, state.pendingRevision("session_1"))
        assertEquals(5, state.windowIds.size)

        state.finishBatch(first.id, nowMs = 1L)
        assertEquals(1L, state.handledRevision("session_1"))
        assertEquals(200L, state.pendingRevision("session_1"))
        state.ingest(records(sessions), 1L)
        val second = state.activeBatch!!
        assertNotEquals(first.id, second.id)
        assertEquals(200L, second.sources.first().revision)
        assertEquals(listOf("session_1"), second.updatedSourceIds)
    }

    @Test fun failedBatchRequeuesInOrderAndRetriesAfterCooldownWithNewIdentity() {
        val root = temp.newFolder("retry")
        val sessions = File(root, "sessions")
        val store = MemoryConsolidationStore(File(root, "private/state.json"))
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val first = state.activeBatch!!
        state.finishBatch(first.id, successful = false, nowMs = 1_000L)

        assertNull(state.activeBatch)
        assertEquals((1..5).map { "session_$it" }, state.windowIds)
        assertEquals(1_000L + MemoryConsolidationState.RETRY_DELAY_MS, state.retryAfter)
        store.save(state)
        val restored = store.load()
        assertEquals(state.retryAfter, restored.retryAfter)
        restored.ingest(records(sessions), state.retryAfter - 1)
        assertNull(restored.activeBatch)
        assertEquals((1..5).map { "session_$it" }, restored.windowIds)

        restored.ingest(records(sessions), state.retryAfter)
        val retry = restored.activeBatch!!
        assertEquals(first.sourceIds, retry.sourceIds)
        assertEquals(1L, retry.attempt)
        assertNotEquals(first.id, retry.id)
        assertNotEquals(first.promptId, retry.promptId)
    }

    @Test fun blankSessionCountsAfterPromptAndArchivedBlankIsIgnored() {
        val root = temp.newFolder("blank")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        session(sessions, "session_blank", 1, prompt = null)
        session(sessions, "session_archived", 2, prompt = null, archived = true)
        state.ingest(records(sessions), 0L)
        assertEquals(0, state.knownIdCount)
        assertTrue(state.windowIds.isEmpty())

        session(sessions, "session_blank", 1, updatedAt = 10, prompt = "first real prompt")
        state.ingest(records(sessions), 0L)
        assertEquals(listOf("session_blank"), state.windowIds)
        state.ingest(records(sessions), 0L)
        assertEquals(listOf("session_blank"), state.windowIds)
        for (number in 3..6) session(sessions, "session_$number", number.toLong())
        state.ingest(records(sessions), 0L)
        assertEquals(listOf("session_blank", "session_3", "session_4", "session_5", "session_6"),
            state.activeBatch?.sourceIds)
    }

    @Test fun activeBatchWaitsAndCrashRecoveryReusesExistingOrganizer() {
        val root = temp.newFolder("recovery")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val batch = state.activeBatch!!
        add(state, sessions, 6, 20)
        assertEquals(batch.id, state.activeBatch?.id)
        assertEquals((6..20).map { "session_$it" }, state.windowIds)

        val organizerId = "session_memory_worker"
        val custom = JSONObject()
            .put("kimbox_role", "memory_consolidation")
            .put("kimbox_batch_id", batch.id)
        session(sessions, organizerId, 21, prompt = null, custom = custom)
        state.recoverOrganizer(records(sessions))
        assertEquals(organizerId, state.activeBatch?.organizerSessionId)
        assertFalse(state.activeBatch!!.promptSubmitted)
        session(sessions, organizerId, 21, updatedAt = 22, prompt = "organize", custom = custom)
        assertEquals(batch.id, state.recoverOrganizer(records(sessions))?.id)
        assertTrue(state.activeBatch!!.promptSubmitted)
    }

    @Test fun explicitNullOrganizerPromptDoesNotMarkSubmission() {
        val root = temp.newFolder("null-organizer-prompt")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val batch = state.activeBatch!!
        session(sessions, "session_null_worker", 6, explicitNullPrompt = true,
            custom = JSONObject()
                .put("kimbox_role", "memory_consolidation")
                .put("kimbox_batch_id", batch.id))

        state.recoverOrganizer(records(sessions))

        assertEquals("session_null_worker", state.activeBatch?.organizerSessionId)
        assertFalse(state.activeBatch!!.promptSubmitted)
    }

    @Test fun missingBoundOrganizerFailsBatchAndRestoresSources() {
        val root = temp.newFolder("missing-organizer")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val batch = state.activeBatch!!
        state.attachOrganizer(batch.id, "session_missing")

        assertNull(state.recoverOrganizer(records(sessions)))
        assertNull(state.activeBatch)
        assertEquals(batch.sourceIds, state.windowIds)
        assertTrue(state.retryAfter > 0L)
    }

    @Test fun archivedRecoveredOrganizerIsNotAttached() {
        val root = temp.newFolder("archived-recovery")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val batch = state.activeBatch!!
        session(sessions, "session_archived_worker", 6, archived = true,
            custom = JSONObject()
                .put("kimbox_role", "memory_consolidation")
                .put("kimbox_batch_id", batch.id))

        state.recoverOrganizer(records(sessions))

        assertEquals(batch.id, state.activeBatch?.id)
        assertNull(state.activeBatch?.organizerSessionId)
    }

    @Test fun skippedInvalidBatchIsNotMarkedAsPreviouslyOrganized() {
        val root = temp.newFolder("skipped-batch")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val skipped = state.activeBatch!!

        state.skipBatch(skipped.id)

        assertNull(state.activeBatch)
        assertEquals(0L, state.retryAfter)
        assertEquals(1L, state.handledRevision("session_1"))
        session(sessions, "session_1", 1, updatedAt = 100)
        add(state, sessions, 6, 9)
        val next = state.activeBatch!!
        assertEquals(listOf("session_1", "session_6", "session_7", "session_8", "session_9"),
            next.sourceIds)
        assertTrue(next.updatedSourceIds.isEmpty())
    }

    @Test fun deletedWindowSourceIsSkippedWithoutBlockingLaterBatch() {
        val root = temp.newFolder("deleted-window-source")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 4)
        File(sessions, "wm_workspace/session_2").deleteRecursively()

        add(state, sessions, 5, 7)

        assertEquals(listOf("session_1", "session_3", "session_4", "session_5", "session_6"),
            state.activeBatch?.sourceIds)
        assertEquals(listOf("session_7"), state.windowIds)
    }

    @Test fun emptyScanClearsPendingSourcesWithoutCreatingInvalidBatch() {
        val root = temp.newFolder("empty-scan")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 4)
        assertEquals(4, state.windowIds.size)

        sessions.deleteRecursively()
        assertNull(state.ingest(emptyList(), 0L))
        assertTrue(state.windowIds.isEmpty())
        assertNull(state.pendingRevision("session_1"))
    }

    @Test fun storeRoundTripRetainsBatchAndCorruptionFailsClosed() {
        val root = temp.newFolder("store")
        val sessions = File(root, "sessions")
        val store = MemoryConsolidationStore(File(root, "private/state.json"))
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 6)
        val batch = state.activeBatch!!
        state.attachOrganizer(batch.id, "session_worker")
        store.save(state)

        val restored = store.load()
        assertTrue(restored.initialized)
        assertEquals(2, restored.toJson().getInt("version"))
        assertEquals(state.knownIdCount, restored.knownIdCount)
        assertEquals(state.windowIds, restored.windowIds)
        assertEquals(batch.id, restored.activeBatch?.id)
        assertEquals(batch.sources, restored.activeBatch?.sources)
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
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 5)
        val batch = state.activeBatch!!
        store.save(state)

        val json = state.toJson().getJSONObject("activeBatch")
        assertTrue(json.isNull("organizerSessionId"))
        val restored = store.load()
        assertNull(restored.activeBatch?.organizerSessionId)
        session(sessions, "session_worker", 6,
            custom = JSONObject()
                .put("kimbox_role", "memory_consolidation")
                .put("kimbox_batch_id", batch.id))
        restored.recoverOrganizer(records(sessions))
        assertEquals("session_worker", restored.activeBatch?.organizerSessionId)
        assertTrue(restored.activeBatch!!.promptSubmitted)
    }

    @Test fun legacyPendingWindowMigratesWithCurrentRevisions() {
        val root = temp.newFolder("legacy-window")
        val sessions = File(root, "sessions")
        session(sessions, "session_old", 50)
        val pendingIds = (1..5).map { number ->
            "session_$number".also { session(sessions, it, number.toLong()) }
        }
        val knownIds = listOf("session_old") + pendingIds
        val store = MemoryConsolidationStore(File(root, "private/state.json"))
        File(root, "private").mkdirs()
        File(root, "private/state.json").writeText(JSONObject()
            .put("version", 1)
            .put("initialized", true)
            .put("knownIds", JSONArray(knownIds))
            .put("window", JSONArray(pendingIds))
            .put("activeBatch", JSONObject.NULL)
            .toString())

        val migrated = store.load()
        store.save(migrated)
        val restored = store.load()
        assertNull(restored.activeBatch)
        restored.ingest(records(sessions), 0L)

        assertEquals(50L, restored.handledRevision("session_old"))
        assertEquals(pendingIds, restored.activeBatch?.sourceIds)
        assertEquals((1..5).map { it.toLong() }, restored.activeBatch?.sources?.map { it.revision })
        assertTrue(restored.activeBatch!!.updatedSourceIds.isEmpty())
    }

    @Test fun legacyActiveBatchSurvivesRoundTripAndUpdatedVersionsAreProcessedAgain() {
        val root = temp.newFolder("legacy-active")
        val sessions = File(root, "sessions")
        val sourceIds = (1..5).map { number ->
            "session_$number".also { session(sessions, it, number.toLong()) }
        }
        val scanned = records(sessions).associateBy { it.id }
        val digest = legacyDigest(sourceIds)
        val batchJson = JSONObject()
            .put("id", "mb_$digest")
            .put("promptId", "mp_$digest")
            .put("sourceIds", JSONArray(sourceIds))
            .put("sourceStatePaths", JSONArray(sourceIds.map { scanned.getValue(it).stateFile.absolutePath }))
            .put("sourceWirePaths", JSONArray(sourceIds.map { scanned.getValue(it).wireFile.absolutePath }))
            .put("organizerSessionId", JSONObject.NULL)
            .put("promptSubmitted", false)
        val store = MemoryConsolidationStore(File(root, "private/state.json"))
        File(root, "private").mkdirs()
        File(root, "private/state.json").writeText(JSONObject()
            .put("version", 1)
            .put("initialized", true)
            .put("knownIds", JSONArray(sourceIds))
            .put("window", JSONArray())
            .put("activeBatch", batchJson)
            .toString())

        val migrated = store.load()
        assertEquals("mb_$digest", migrated.activeBatch?.id)
        assertNull(migrated.activeBatch?.organizerSessionId)
        store.save(migrated)
        val restored = store.load()
        assertEquals("mb_$digest", restored.activeBatch?.id)
        restored.ingest(records(sessions), 0L)
        assertEquals(sourceIds, restored.windowIds)
        assertEquals((1..5).map { it.toLong() }, sourceIds.map { restored.pendingRevision(it) })

        restored.finishBatch("mb_$digest", nowMs = 1L)
        restored.ingest(records(sessions), 1L)
        val next = restored.activeBatch!!
        assertNotEquals("mb_$digest", next.id)
        assertEquals(sourceIds, next.updatedSourceIds)
        assertEquals((1..5).map { it.toLong() }, next.sources.map { it.revision })
    }

    @Test fun duplicatePendingWindowInStoreFailsClosed() {
        val root = temp.newFolder("invalid-store")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        add(state, sessions, 1, 4)
        val json = state.toJson()
        json.put("window", JSONArray(listOf("session_1", "session_1", "session_2", "session_3", "session_4")))

        try {
            MemoryConsolidationState.fromJson(json)
            fail("duplicate window entries must not load")
        } catch (_: IOException) {
        }
    }

    @Test fun concurrentScansProduceOnlyOneBatchAndNoDuplicateWindowEntries() {
        val root = temp.newFolder("concurrent")
        val sessions = File(root, "sessions")
        val state = MemoryConsolidationState()
        state.ingest(records(sessions), 0L)
        for (number in 1..6) session(sessions, "session_$number", number.toLong())
        val scanned = records(sessions)
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        repeat(8) {
            pool.execute {
                ready.countDown()
                start.await()
                repeat(50) { state.ingest(scanned, 0L) }
                done.countDown()
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals((1..5).map { "session_$it" }, state.activeBatch?.sourceIds)
        assertEquals(listOf("session_6"), state.windowIds)
        assertNotNull(state.activeBatch)
    }
}
