package com.kimbox

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class MemoryConsolidationControllerTest {
    private class Engine(context: android.content.Context) : AutoCloseable {
        val server = MockWebServer()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val promptSubmitted = CountDownLatch(1)
        val organizerStatusChecked = CountDownLatch(1)
        val organizerId = "session_memory_organizer"
        val memoryRoot = File(context.filesDir, "home/memory").canonicalFile
        val workspaceId = "wm_12345678-1234-1234-1234-123456789abc"
        @Volatile var organizerActivity = "turn"
        @Volatile var organizerOutcome = "completed"

        init {
            server.start()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add(request)
                    val path = request.path.orEmpty()
                    val data = when {
                        path == "/api/v1/workspaces" && request.method == "GET" -> JSONObject()
                            .put("items", org.json.JSONArray().put(JSONObject()
                                .put("id", workspaceId)
                                .put("root", memoryRoot.path)))
                        path == "/api/v1/workspaces/$workspaceId/trust" && request.method == "GET" ->
                            JSONObject().put("trusted", true)
                        path == "/api/v1/sessions" && request.method == "POST" -> JSONObject()
                            .put("id", organizerId)
                            .put("cwd", memoryRoot.path)
                        path == "/api/v1/sessions/$organizerId" && request.method == "GET" -> {
                            organizerStatusChecked.countDown()
                            JSONObject()
                                .put("id", organizerId)
                                .put("activity", organizerActivity)
                                .put("last_turn_outcome", if (organizerActivity == "idle") organizerOutcome else JSONObject.NULL)
                        }
                        path.startsWith("/api/v1/sessions/$organizerId/prompts/") && request.method == "PUT" -> {
                            val promptId = path.substringAfterLast('/')
                            promptSubmitted.countDown()
                            JSONObject()
                                .put("prompt_id", promptId)
                                .put("submitted", true)
                                .put("accepted_as", "turn")
                        }
                        else -> return jsonResponse(404, JSONObject().put("code", 404).put("data", JSONObject()))
                    }
                    return jsonResponse(200, JSONObject().put("code", 0).put("data", data))
                }
            }
        }

        private fun jsonResponse(code: Int, body: JSONObject): MockResponse = MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body.toString())

        override fun close() = server.shutdown()
    }

    private fun writeSession(
        context: android.content.Context,
        id: String,
        createdAt: Long,
        updatedAt: Long = createdAt,
        prompt: String? = "prompt",
        custom: JSONObject = JSONObject(),
    ) {
        val dir = File(context.filesDir, "home/.kimi-code/sessions/wm_workspace/$id")
        val wire = File(dir, "agents/main/wire.jsonl")
        wire.parentFile!!.mkdirs()
        wire.writeText("{}\n")
        val state = JSONObject()
            .put("id", id)
            .put("createdAt", createdAt)
            .put("updatedAt", updatedAt)
            .put("archived", false)
            .put("custom", custom)
        if (prompt != null) state.put("lastPrompt", prompt)
        File(dir, "state.json").writeText(state.toString())
    }

    private fun stateFile(context: android.content.Context) =
        File(context.filesDir, "memory-consolidation/state.json")

    private fun writeBatchDraft(context: android.content.Context, batchId: String) {
        val draft = File(context.filesDir,
            "home/memory/agents/memory-organizer/drafts/2026-12-28-000000-$batchId.md")
        draft.parentFile!!.mkdirs()
        draft.writeText("# test draft\n")
    }

    private fun awaitState(context: android.content.Context, predicate: (MemoryConsolidationState) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching { MemoryConsolidationStore(stateFile(context)).load() }.getOrNull()
            if (state != null && predicate(state)) return
            Thread.sleep(20)
        }
        throw AssertionError("timed out waiting for memory consolidation state")
    }

    private fun prepare(context: android.content.Context, engine: Engine) {
        val token = File(context.filesDir, "home/.kimi-code/server.token")
        token.parentFile!!.mkdirs()
        token.writeText("test-token")
        assertTrue(MemoryConsolidationSettings.setEnabled(context, true))
        KimiState.running = true
        KimiState.port = engine.server.port
    }

    private fun awaitPrompt(context: android.content.Context, engine: Engine) {
        val completed = engine.promptSubmitted.await(5, TimeUnit.SECONDS)
        val state = runCatching { MemoryConsolidationStore(stateFile(context)).load() }.getOrNull()
        val diagnostics = "requests=" + engine.requests.map { "${it.method} ${it.path}" } +
            " initialized=${state?.initialized} batch=${state?.activeBatch}"
        assertTrue(diagnostics, completed)
    }

    @Test fun thinkingRequiresAnExplicitOrganizerModel() {
        val context = RuntimeEnvironment.getApplication()
        try {
            assertTrue(MemoryConsolidationSettings.setModelConfig(context, " ", "high"))
            val defaults = MemoryConsolidationController.organizerConfig(context)
            assertFalse(defaults.has("model"))
            assertFalse(defaults.has("thinking"))
            assertTrue(MemoryConsolidationSettings.setModelConfig(context, "custom-model", "high"))
            val explicit = MemoryConsolidationController.organizerConfig(context)
            assertEquals("custom-model", explicit.getString("model"))
            assertEquals("high", explicit.getString("thinking"))
        } finally {
            MemoryConsolidationSettings.setModelConfig(context, "", "")
        }
    }

    @Test fun fifthSessionCreatesOneAutoSessionAndRepeatedPassDoesNotDuplicateIt() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            controller.onSettingsChanged()
            awaitState(context) { it.initialized }
            for (n in 1..5) writeSession(context, "session_$n", n.toLong())

            controller.onSettingsChanged()
            awaitPrompt(context, engine)
            awaitState(context) { it.activeBatch?.promptSubmitted == true }
            val batch = MemoryConsolidationStore(stateFile(context)).load().activeBatch!!

            val create = engine.requests.single { it.path == "/api/v1/sessions" && it.method == "POST" }
            val body = JSONObject(create.body.readUtf8())
            assertEquals(engine.workspaceId, body.getString("workspace_id"))
            assertEquals("auto", body.getJSONObject("agent_config").getString("permission_mode"))
            assertFalse(body.getJSONObject("agent_config").has("model"))
            assertFalse(body.getJSONObject("agent_config").has("thinking"))
            assertEquals(batch.id, body.getJSONObject("metadata").getString("kimbox_batch_id"))
            val prompt = engine.requests.single { it.method == "PUT" }
            val promptBody = JSONObject(prompt.body.readUtf8())
            assertEquals("memory-organizer", promptBody.getJSONArray("skills").getJSONObject(0).getString("name"))
            val text = promptBody.getJSONArray("content").getJSONObject(0).getString("text")
            for (n in 1..5) assertTrue(text.contains("session_$n"))
            assertFalse(text.contains("session_6"))

            writeSession(context, engine.organizerId, 7, prompt = null,
                custom = JSONObject()
                    .put("kimbox_role", "memory_consolidation")
                    .put("kimbox_batch_id", batch.id))
            engine.requests.clear()
            controller.onSettingsChanged()
            assertTrue(engine.organizerStatusChecked.await(5, TimeUnit.SECONDS))
            assertEquals(1, engine.requests.count {
                it.path == "/api/v1/sessions/${engine.organizerId}" && it.method == "GET"
            })
            assertFalse(engine.requests.any { it.path == "/api/v1/sessions" && it.method == "POST" })
            assertFalse(engine.requests.any { it.method == "PUT" })
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun crashRecoveryReusesOrganizerFoundByBatchMetadata() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..6) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val scanner = MemorySessionScanner(File(context.filesDir, "home/.kimi-code/sessions"))
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            val batch = state.activeBatch!!
            writeSession(context, engine.organizerId, 7, prompt = null,
                custom = JSONObject()
                    .put("kimbox_role", "memory_consolidation")
                    .put("kimbox_batch_id", batch.id))
            MemoryConsolidationStore(stateFile(context)).save(state)

            controller.onSettingsChanged()
            awaitPrompt(context, engine)
            awaitState(context) { it.activeBatch?.promptSubmitted == true }
            assertEquals(engine.organizerId,
                MemoryConsolidationStore(stateFile(context)).load().activeBatch?.organizerSessionId)
            assertFalse(engine.requests.any { it.path == "/api/v1/sessions" && it.method == "POST" })
            assertEquals(1, engine.requests.count { it.method == "PUT" })
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun updatedSessionsAreSubmittedAgainWithRevisionAndReactivatedGroup() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..5) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val scanner = MemorySessionScanner(File(context.filesDir, "home/.kimi-code/sessions"))
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            val first = state.activeBatch!!
            state.finishBatch(first.id, successful = true)
            for (n in 1..5) {
                writeSession(context, "session_$n", n.toLong(), updatedAt = 100L + n)
            }
            state.ingest(scanner.scan())
            val second = state.activeBatch!!
            assertTrue(second.id != first.id)
            assertTrue(second.sources.all { it.previouslyOrganized })
            MemoryConsolidationStore(stateFile(context)).save(state)

            controller.onSettingsChanged()
            awaitPrompt(context, engine)
            val prompt = engine.requests.single { it.method == "PUT" }
            val text = JSONObject(prompt.body.readUtf8())
                .getJSONArray("content").getJSONObject(0).getString("text")
            val reactivated = text.substringAfter("## 整理过但后续又唤起更新的会话")
            for (n in 1..5) assertTrue(reactivated.contains("session_$n"))
            assertTrue(reactivated.contains("版本 updatedAt: 102"))
            assertEquals(second.id, MemoryConsolidationStore(stateFile(context)).load().activeBatch?.id)
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun enablingWithExistingSessionsOnlyBuildsBaseline() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..6) writeSession(context, "session_$n", n.toLong())

            controller.onSettingsChanged()
            awaitState(context) { it.initialized }
            val state = MemoryConsolidationStore(stateFile(context)).load()
            assertNull(state.activeBatch)
            assertEquals(6, state.knownIdCount)
            Thread.sleep(150)
            assertTrue(engine.requests.isEmpty())
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun unavailableActiveSourceSkipsBatchWithoutCallingEngine() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..5) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val sessionsRoot = File(context.filesDir, "home/.kimi-code/sessions")
            val scanner = MemorySessionScanner(sessionsRoot)
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            assertNotNull(state.activeBatch)
            MemoryConsolidationStore(stateFile(context)).save(state)
            File(sessionsRoot, "wm_workspace/session_2/agents/main/wire.jsonl").delete()

            controller.onSettingsChanged()

            awaitState(context) { it.activeBatch == null }
            val skipped = MemoryConsolidationStore(stateFile(context)).load()
            assertTrue(skipped.windowIds.isEmpty())
            assertEquals(1L, skipped.handledRevision("session_1"))
            assertTrue(engine.requests.isEmpty())
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun terminalOrganizerReleasesCompletedBatch() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..6) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val scanner = MemorySessionScanner(File(context.filesDir, "home/.kimi-code/sessions"))
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            val batch = state.activeBatch!!
            writeSession(context, engine.organizerId, 7, prompt = null,
                custom = JSONObject()
                    .put("kimbox_role", "memory_consolidation")
                    .put("kimbox_batch_id", batch.id))
            state.attachOrganizer(batch.id, engine.organizerId)
            state.markPromptSubmitted(batch.id)
            MemoryConsolidationStore(stateFile(context)).save(state)
            writeBatchDraft(context, batch.id)
            engine.organizerActivity = "idle"

            controller.onSettingsChanged()
            awaitState(context) { it.activeBatch == null }
            assertNotNull(engine.requests.singleOrNull {
                it.path == "/api/v1/sessions/${engine.organizerId}" && it.method == "GET"
            })
            assertFalse(engine.requests.any { it.method == "PUT" })
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun completedOrganizerWithoutDraftIsRetriedInsteadOfMarkedOrganized() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..5) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val scanner = MemorySessionScanner(File(context.filesDir, "home/.kimi-code/sessions"))
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            val batch = state.activeBatch!!
            writeSession(context, engine.organizerId, 6, prompt = null,
                custom = JSONObject()
                    .put("kimbox_role", "memory_consolidation")
                    .put("kimbox_batch_id", batch.id))
            state.attachOrganizer(batch.id, engine.organizerId)
            state.markPromptSubmitted(batch.id)
            MemoryConsolidationStore(stateFile(context)).save(state)
            engine.organizerActivity = "idle"

            controller.onSettingsChanged()
            awaitState(context) {
                it.activeBatch == null && it.windowIds.size == 5 && it.retryAfter > System.currentTimeMillis()
            }
            val missingDraft = MemoryConsolidationStore(stateFile(context)).load()
            val retry = missingDraft.ingest(scanner.scan(), nowMs = missingDraft.retryAfter)!!
            assertTrue(retry.id != batch.id)
            assertTrue(retry.sources.none { it.previouslyOrganized })
            assertFalse(engine.requests.any { it.method == "PUT" })
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun failedOrganizerRequeuesSourcesWithoutMarkingThemOrganized() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..5) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val scanner = MemorySessionScanner(File(context.filesDir, "home/.kimi-code/sessions"))
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            val batch = state.activeBatch!!
            writeSession(context, engine.organizerId, 6, prompt = null,
                custom = JSONObject()
                    .put("kimbox_role", "memory_consolidation")
                    .put("kimbox_batch_id", batch.id))
            state.attachOrganizer(batch.id, engine.organizerId)
            state.markPromptSubmitted(batch.id)
            MemoryConsolidationStore(stateFile(context)).save(state)
            engine.organizerActivity = "idle"
            engine.organizerOutcome = "failed"

            controller.onSettingsChanged()
            awaitState(context) {
                it.activeBatch == null && it.windowIds.size == 5 && it.retryAfter > System.currentTimeMillis()
            }
            val failed = MemoryConsolidationStore(stateFile(context)).load()
            assertEquals((1..5).map { "session_$it" }, failed.windowIds)
            val retry = failed.ingest(scanner.scan(), nowMs = failed.retryAfter)!!
            assertTrue(retry.id != batch.id)
            assertEquals((1..5).map { "session_$it" }, retry.sourceIds)
            assertTrue(retry.sources.none { it.previouslyOrganized })
            assertFalse(engine.requests.any { it.method == "PUT" })
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun crashRecoveryInfersSubmittedPromptFromOrganizerState() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..6) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val scanner = MemorySessionScanner(File(context.filesDir, "home/.kimi-code/sessions"))
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            val batch = state.activeBatch!!
            writeSession(context, engine.organizerId, 7, prompt = "accepted before restart",
                custom = JSONObject()
                    .put("kimbox_role", "memory_consolidation")
                    .put("kimbox_batch_id", batch.id))
            state.attachOrganizer(batch.id, engine.organizerId)
            MemoryConsolidationStore(stateFile(context)).save(state)

            controller.onSettingsChanged()
            assertTrue(engine.organizerStatusChecked.await(5, TimeUnit.SECONDS))
            awaitState(context) { it.activeBatch?.promptSubmitted == true }
            assertEquals(engine.organizerId,
                MemoryConsolidationStore(stateFile(context)).load().activeBatch?.organizerSessionId)
            assertFalse(engine.requests.any { it.path == "/api/v1/sessions" && it.method == "POST" })
            assertFalse(engine.requests.any { it.method == "PUT" })
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }

    @Test fun boundOrganizerMissingBeforeSubmissionRequeuesBatchWithoutPut() {
        val context = RuntimeEnvironment.getApplication()
        val engine = Engine(context)
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        val controller = MemoryConsolidationController(context, engine.server.port, { true }, 600_000)
        try {
            prepare(context, engine)
            for (n in 1..6) writeSession(context, "session_$n", n.toLong())
            val state = MemoryConsolidationState()
            val scanner = MemorySessionScanner(File(context.filesDir, "home/.kimi-code/sessions"))
            state.ingest(emptyList())
            state.ingest(scanner.scan())
            val batch = state.activeBatch!!
            state.attachOrganizer(batch.id, engine.organizerId)
            MemoryConsolidationStore(stateFile(context)).save(state)

            controller.onSettingsChanged()
            awaitState(context) { it.activeBatch == null }
            val restored = MemoryConsolidationStore(stateFile(context)).load()
            assertEquals((1..6).map { "session_$it" }, restored.windowIds)
            assertTrue(restored.retryAfter > System.currentTimeMillis())
            assertTrue(engine.requests.isEmpty())
        } finally {
            controller.close()
            engine.close()
            KimiState.running = oldRunning
            KimiState.port = oldPort
            MemoryConsolidationSettings.setEnabled(context, false)
        }
    }
}
