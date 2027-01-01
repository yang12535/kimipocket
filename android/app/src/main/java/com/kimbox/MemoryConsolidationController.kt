package com.kimbox

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class MemoryConsolidationController(
    context: Context,
    private val port: Int,
    private val isEngineAlive: () -> Boolean,
    private val scanPeriodMs: Long = 15_000L,
) {
    private val appContext = context.applicationContext
    private val api = EngineApi(appContext, port)
    private val scanner = MemorySessionScanner(sessionsRoot(appContext))
    private val store = MemoryConsolidationStore(stateFile(appContext))
    @Volatile private var closed = false
    private var periodic: ScheduledFuture<*>? = null

    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "memory-consolidation").apply { isDaemon = true }
    }

    @Synchronized
    fun start() {
        if (MemoryConsolidationSettings.isEnabled(appContext)) {
            ensurePeriodic()
            queuePass()
        }
    }

    @Synchronized
    private fun ensurePeriodic() {
        if (closed || periodic != null) return
        try {
            periodic = executor.scheduleWithFixedDelay(
                { runGuarded() }, scanPeriodMs, scanPeriodMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    @Synchronized
    fun onSettingsChanged() {
        if (closed) return
        if (!MemoryConsolidationSettings.isEnabled(appContext)) {
            periodic?.cancel(false)
            periodic = null
            return
        }
        ensurePeriodic()
        queuePass()
    }

    private fun queuePass() {
        try {
            executor.execute { runGuarded() }
        } catch (_: RejectedExecutionException) {
        }
    }

    fun close() {
        closed = true
        periodic?.cancel(false)
        periodic = null
        executor.shutdownNow()
    }

    private fun runGuarded() {
        if (closed || !isEngineAlive() || !MemoryConsolidationSettings.isEnabled(appContext)) return
        try {
            runOnce()
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "memory consolidation pass failed: ${t.javaClass.simpleName}")
        }
    }

    private fun runOnce() {
        synchronized(RUN_LOCK) {
            runOnceLocked()
        }
    }

    private fun runOnceLocked() {
        val records = scanner.scan()
        val state = store.load()
        val before = state.toJson().toString()
        state.ingest(records)
        state.recoverOrganizer(records)
        saveIfChanged(state, before)
        val batch = state.activeBatch ?: return

        if (batch.promptSubmitted) {
            val organizerId = batch.organizerSessionId
            if (organizerId == null || records.none { it.id == organizerId }) {
                state.finishBatch(batch.id)
                store.save(state)
                return
            }
            checkActive()
            val session = api.request("/api/v1/sessions/${URLEncoder.encode(organizerId, "UTF-8")}")
            if (isTerminal(session)) {
                val completed = session.optString("last_turn_outcome") == "completed"
                val successful = completed && batchDraftExists(batch)
                if (completed && !successful) {
                    Log.w(TAG, "memory consolidation organizer completed without its batch draft")
                }
                state.finishBatch(batch.id, successful = successful)
                store.save(state)
            }
            return
        }

        val sources = try {
            sourcePaths(batch)
        } catch (_: IOException) {
            state.skipBatch(batch.id)
            store.save(state)
            Log.w(TAG, "memory consolidation batch skipped because a source is unavailable")
            return
        }
        checkActive()
        val memoryRoot = File(appContext.filesDir, "home/memory")
        val workspaceId = MemoryWorkspace(api, memoryRoot).ensureTrusted()
        checkActive()
        var organizerId = batch.organizerSessionId
        if (organizerId == null) {
            val created = api.request("/api/v1/sessions", JSONObject()
                .put("workspace_id", workspaceId)
                .put("title", "记忆整理 ${batch.id.takeLast(8)}")
                .put("metadata", JSONObject()
                    .put("kimbox_role", MemoryConsolidationState.ORGANIZER_ROLE)
                    .put(MemoryConsolidationState.BATCH_ID_KEY, batch.id))
                .put("agent_config", organizerConfig(appContext)))
            organizerId = created.optString("id")
            if (!CompletionTracker.validSessionId(organizerId) ||
                created.optString("cwd").trimEnd('/') != memoryRoot.canonicalPath.trimEnd('/')
            ) {
                throw IOException("整理会话创建响应无效")
            }
            state.attachOrganizer(batch.id, organizerId)
            store.save(state)
        }

        checkActive()
        val prompt = MemoryConsolidationPrompt.build(batch.id, sources)
        val result = api.request(
            "/api/v1/sessions/${URLEncoder.encode(organizerId, "UTF-8")}/prompts/${batch.promptId}",
            JSONObject()
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", prompt)))
                .put("metadata", JSONObject().put(MemoryConsolidationState.BATCH_ID_KEY, batch.id))
                .put("skills", JSONArray().put(JSONObject().put("name", "memory-organizer"))),
            method = "PUT",
        )
        if (result.optString("prompt_id") != batch.promptId || result.optBoolean("aborted", false)) {
            throw IOException("整理提示词未被接受")
        }
        state.markPromptSubmitted(batch.id)
        store.save(state)
    }

    private fun sourcePaths(
        batch: MemoryBatch,
    ): List<MemorySourcePaths> {
        val sessionsRootFile = sessionsRoot(appContext)
        val sessionsRoot = sessionsRootFile.canonicalFile
        return batch.sources.map { source ->
            val wire = File(source.wirePath)
            val state = File(source.statePath)
            val sessionDir = wire.parentFile?.parentFile?.parentFile
                ?: throw IOException("来源会话路径无效")
            if (Files.isSymbolicLink(sessionsRootFile.toPath()) || sessionDir.name != source.sessionId ||
                !state.isFile || !wire.isFile ||
                Files.isSymbolicLink(state.toPath()) || Files.isSymbolicLink(wire.toPath()) ||
                !state.canonicalPath.startsWith(sessionsRoot.path + File.separator) ||
                !wire.canonicalPath.startsWith(sessionsRoot.path + File.separator)
            ) {
                throw IOException("来源会话 ${source.sessionId} 已缺失或路径不安全")
            }
            MemorySourcePaths(
                source.sessionId,
                state.canonicalPath,
                wire.canonicalPath,
                revision = source.revision,
                previouslyOrganized = source.previouslyOrganized,
            )
        }
    }

    private fun saveIfChanged(state: MemoryConsolidationState, before: String) {
        if (state.toJson().toString() != before) store.save(state)
    }

    private fun batchDraftExists(batch: MemoryBatch): Boolean {
        val drafts = File(appContext.filesDir,
            "home/memory/agents/memory-organizer/drafts").listFiles().orEmpty()
        return drafts.any { it.isFile && it.length() > 0L && it.name.endsWith("-${batch.id}.md") }
    }

    private fun checkActive() {
        if (closed || !isEngineAlive() || !MemoryConsolidationSettings.isEnabled(appContext)) {
            throw IOException("记忆整理已暂停")
        }
    }

    companion object {
        private const val TAG = "kimbox"
        private val RUN_LOCK = Any()

        internal fun organizerConfig(context: Context): JSONObject {
            val config = JSONObject().put("permission_mode", "auto")
            // KCC 在默认模型尚未解析时会拒绝单独传入的 thinking（40113）。
            val model = MemoryConsolidationSettings.model(context)
            if (model.isNotBlank()) {
                config.put("model", model)
                val thinking = MemoryConsolidationSettings.thinking(context)
                if (thinking.isNotBlank()) config.put("thinking", thinking)
            }
            return config
        }

        private fun sessionsRoot(context: Context): File =
            File(context.filesDir, "home/.kimi-code/sessions")

        private fun stateFile(context: Context): File =
            File(context.filesDir, "memory-consolidation/state.json")

        private fun isTerminal(session: JSONObject): Boolean =
            session.optString("activity") == "idle" &&
                session.optString("last_turn_outcome") in setOf("completed", "failed", "interrupted")

        fun isOrganizerSession(context: Context, sessionId: String): Boolean =
            runCatching {
                MemorySessionScanner(sessionsRoot(context)).scan()
                    .any { it.id == sessionId && it.isOrganizer }
            }.getOrDefault(false)

        fun statusSummary(context: Context): String {
            if (!MemoryConsolidationSettings.isEnabled(context)) return "当前状态：已关闭"
            return try {
                val state = MemoryConsolidationStore(stateFile(context)).load()
                val batch = state.activeBatch
                when {
                    batch == null -> "当前状态：已开启 · 下一批已积累 ${state.windowIds.size}/5 个版本"
                    batch.promptSubmitted -> "当前状态：正在整理本批 5 个会话版本 · 后续已积累 ${state.windowIds.size} 个"
                    else -> "当前状态：等待启动本批整理 · 后续已积累 ${state.windowIds.size} 个"
                }
            } catch (_: Exception) {
                "当前状态：状态文件读取失败，自动整理已暂停"
            }
        }
    }
}
