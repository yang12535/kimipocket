package com.kimbox

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class MemorySessionRecord(
    val id: String,
    val createdAt: Long,
    val updatedAt: Long,
    val archived: Boolean,
    val hasPrompt: Boolean,
    val custom: JSONObject,
    val sessionDir: File,
    val stateFile: File,
) {
    val wireFile: File get() = File(sessionDir, "agents/main/wire.jsonl")
    val revision: Long get() = maxOf(updatedAt, createdAt).coerceAtLeast(0L)

    val isOrganizer: Boolean
        get() = custom.optString("kimbox_role") == MemoryConsolidationState.ORGANIZER_ROLE ||
            custom.optString("kimbox_kind") == "memory_cleanup"

    val isChild: Boolean
        get() = custom.has("parent_session_id") || custom.optString("child_session_kind") == "child"

    val isCountable: Boolean get() = !archived && hasPrompt && !isOrganizer && !isChild

    val hasUsableSources: Boolean
        get() = stateFile.isFile && wireFile.isFile &&
            !Files.isSymbolicLink(stateFile.toPath()) && !Files.isSymbolicLink(wireFile.toPath())
}

internal class MemorySessionScanner(private val sessionsRoot: File) {
    fun scan(): List<MemorySessionRecord> {
        if (!sessionsRoot.isDirectory || Files.isSymbolicLink(sessionsRoot.toPath())) return emptyList()
        val records = LinkedHashMap<String, MemorySessionRecord>()
        val firstLevel = sessionsRoot.listFiles().orEmpty().sortedBy { it.name }
        for (first in firstLevel) {
            if (!first.isDirectory || Files.isSymbolicLink(first.toPath())) continue
            readLayout(first, records)
            val secondLevel = first.listFiles().orEmpty().sortedBy { it.name }
            for (second in secondLevel) {
                if (!second.isDirectory || Files.isSymbolicLink(second.toPath())) continue
                readLayout(second, records)
            }
        }
        return records.values.sortedWith(compareBy<MemorySessionRecord> { it.createdAt }.thenBy { it.id })
    }

    private fun readLayout(sessionDir: File, records: MutableMap<String, MemorySessionRecord>) {
        val direct = File(sessionDir, "state.json")
        if (direct.isFile) {
            readState(sessionDir, direct)?.let { record ->
                records[record.id] = record
                return
            }
        }
        val legacy = File(sessionDir, "session-meta/state.json")
        if (legacy.isFile) {
            readState(sessionDir, legacy)?.let { record -> records.putIfAbsent(record.id, record) }
        }
    }

    private fun readState(sessionDir: File, stateFile: File): MemorySessionRecord? {
        if (Files.isSymbolicLink(stateFile.toPath()) || stateFile.length() > MAX_STATE_BYTES) return null
        return try {
            val json = JSONObject(stateFile.readText())
            val id = json.optString("id")
            if (!SESSION_ID.matches(id) || sessionDir.name != id) return null
            val custom = json.optJSONObject("custom") ?: JSONObject()
            val lastPrompt = (if (json.has("lastPrompt")) json.opt("lastPrompt")
            else json.opt("last_prompt")) as? String
            val createdAt = json.optLong("createdAt", 0L)
            MemorySessionRecord(
                id = id,
                createdAt = createdAt,
                updatedAt = json.optLong("updatedAt", createdAt),
                archived = json.optBoolean("archived", false),
                hasPrompt = !lastPrompt.isNullOrBlank(),
                custom = custom,
                sessionDir = sessionDir,
                stateFile = stateFile,
            )
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_STATE_BYTES = 1024 * 1024
        private val SESSION_ID = Regex("^[A-Za-z0-9_-]{1,160}$")
    }
}

internal data class MemorySourceSnapshot(
    val sessionId: String,
    val revision: Long,
    val statePath: String,
    val wirePath: String,
    val previouslyOrganized: Boolean,
)

internal data class MemoryBatch(
    val id: String,
    val promptId: String,
    val sources: List<MemorySourceSnapshot>,
    val organizerSessionId: String? = null,
    val promptSubmitted: Boolean = false,
    val attempt: Long = 0L,
) {
    val sourceIds: List<String> get() = sources.map { it.sessionId }
    val sourceStatePaths: List<String> get() = sources.map { it.statePath }
    val sourceWirePaths: List<String> get() = sources.map { it.wirePath }
    val updatedSourceIds: List<String> get() = sources.filter { it.previouslyOrganized }.map { it.sessionId }
}

internal class MemoryConsolidationState {
    var initialized: Boolean = false
        private set

    var revision: Long = 0L
        private set

    private val handledRevisions = LinkedHashMap<String, Long>()
    private val everOrganizedIds = LinkedHashSet<String>()
    private val pendingRevisions = LinkedHashMap<String, Long>()
    private val window = mutableListOf<String>()
    private var retryAfterMs = 0L
    private var retryAttempt = 0L
    private var legacyBaselineIds: MutableSet<String>? = null

    var activeBatch: MemoryBatch? = null
        private set

    val knownIdCount: Int @Synchronized get() = handledRevisions.size
    val windowIds: List<String> @Synchronized get() = window.toList()
    val retryAfter: Long @Synchronized get() = retryAfterMs

    @Synchronized
    fun pendingRevision(sessionId: String): Long? = pendingRevisions[sessionId]

    @Synchronized
    fun handledRevision(sessionId: String): Long? = handledRevisions[sessionId]

    @Synchronized
    fun ingest(records: List<MemorySessionRecord>, nowMs: Long = System.currentTimeMillis()): MemoryBatch? {
        if (!initialized) {
            records.filter { it.hasPrompt && !it.isOrganizer && !it.isChild }
                .forEach { handledRevisions[it.id] = it.revision }
            initialized = true
            revision++
            return activeBatch
        }
        var changed = false
        val legacyIds = legacyBaselineIds
        if (legacyIds != null) {
            for (record in records) {
                if (record.id in legacyIds && record.hasPrompt &&
                    record.id !in pendingRevisions && activeBatch?.sourceIds?.contains(record.id) != true
                ) {
                    handledRevisions[record.id] = record.revision
                }
                if (record.id in pendingRevisions) pendingRevisions[record.id] = record.revision
            }
            legacyBaselineIds = null
            changed = true
        }
        val byId = records.associateBy { it.id }
        val validWindowIds = window.filter { id ->
            val record = byId[id]
            record != null && record.isCountable && record.hasUsableSources
        }
        if (validWindowIds.size != window.size) {
            val retained = validWindowIds.toSet()
            window.retainAll(retained)
            pendingRevisions.keys.retainAll(retained)
            changed = true
        }
        for (record in records.sortedWith(compareBy<MemorySessionRecord> { it.createdAt }.thenBy { it.id })) {
            if (!record.isCountable || !record.hasUsableSources) continue
            val currentRevision = record.revision
            val pendingRevision = pendingRevisions[record.id]
            if (pendingRevision != null) {
                if (pendingRevision != currentRevision) {
                    pendingRevisions[record.id] = currentRevision
                    changed = true
                }
                continue
            }
            val activeRevision = activeBatch?.sources?.firstOrNull { it.sessionId == record.id }?.revision
            if (currentRevision != handledRevisions[record.id] && currentRevision != activeRevision) {
                window.add(record.id)
                pendingRevisions[record.id] = currentRevision
                changed = true
            }
        }
        if (activeBatch == null && nowMs >= retryAfterMs && window.size >= BATCH_SIZE) {
            val sourceIds = window.take(BATCH_SIZE)
            val sources = sourceIds.map { id ->
                val record = byId.getValue(id)
                MemorySourceSnapshot(
                    sessionId = id,
                    revision = pendingRevisions.getValue(id),
                    statePath = record.stateFile.absolutePath,
                    wirePath = record.wireFile.absolutePath,
                    previouslyOrganized = id in everOrganizedIds,
                )
            }
            repeat(BATCH_SIZE) { window.removeAt(0) }
            sourceIds.forEach(pendingRevisions::remove)
            val digest = digest(sources, retryAttempt)
            activeBatch = MemoryBatch(
                id = "mb_$digest",
                promptId = "mp_$digest",
                sources = sources,
                attempt = retryAttempt,
            )
            changed = true
        }
        if (changed) revision++
        return activeBatch
    }

    @Synchronized
    fun recoverOrganizer(records: List<MemorySessionRecord>): MemoryBatch? {
        val batch = activeBatch ?: return null
        val boundId = batch.organizerSessionId
        if (boundId != null) {
            val bound = records.firstOrNull {
                it.id == boundId && it.custom.optString("kimbox_role") == ORGANIZER_ROLE &&
                    it.custom.optString("kimbox_batch_id") == batch.id
            }
            if (bound == null || bound.archived) {
                finishBatch(batch.id, successful = false)
                return null
            }
            if (!batch.promptSubmitted && bound.hasPrompt) {
                activeBatch = batch.copy(promptSubmitted = true)
                revision++
            }
            return activeBatch
        }
        val existing = records
            .filter {
                !it.archived && it.custom.optString("kimbox_role") == ORGANIZER_ROLE &&
                    it.custom.optString("kimbox_batch_id") == batch.id
            }
            .minWithOrNull(compareBy<MemorySessionRecord> { it.createdAt }.thenBy { it.id })
            ?: return batch
        activeBatch = batch.copy(
            organizerSessionId = existing.id,
            promptSubmitted = batch.promptSubmitted || existing.hasPrompt,
        )
        revision++
        return activeBatch
    }

    @Synchronized
    fun attachOrganizer(batchId: String, sessionId: String): MemoryBatch {
        val batch = requireActive(batchId)
        check(batch.organizerSessionId == null || batch.organizerSessionId == sessionId) {
            "整理批次已绑定其他会话"
        }
        activeBatch = batch.copy(organizerSessionId = sessionId)
        if (activeBatch != batch) revision++
        return activeBatch!!
    }

    @Synchronized
    fun markPromptSubmitted(batchId: String): MemoryBatch {
        val batch = requireActive(batchId)
        activeBatch = batch.copy(promptSubmitted = true)
        if (activeBatch != batch) revision++
        return activeBatch!!
    }

    @Synchronized
    fun finishBatch(
        batchId: String,
        successful: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val batch = requireActive(batchId)
        if (successful) {
            for (source in batch.sources) {
                handledRevisions[source.sessionId] = source.revision
                everOrganizedIds.add(source.sessionId)
                if (pendingRevisions[source.sessionId] == source.revision) {
                    pendingRevisions.remove(source.sessionId)
                    window.remove(source.sessionId)
                }
            }
            retryAfterMs = 0L
            retryAttempt = 0L
        } else {
            for (source in batch.sources.asReversed()) {
                if (source.sessionId !in pendingRevisions) {
                    pendingRevisions[source.sessionId] = source.revision
                    window.add(0, source.sessionId)
                }
            }
            retryAfterMs = nowMs + RETRY_DELAY_MS
            retryAttempt++
        }
        activeBatch = null
        revision++
    }

    @Synchronized
    fun skipBatch(batchId: String) {
        val batch = requireActive(batchId)
        for (source in batch.sources) {
            handledRevisions[source.sessionId] = source.revision
            if (pendingRevisions[source.sessionId] == source.revision) {
                pendingRevisions.remove(source.sessionId)
                window.remove(source.sessionId)
            }
        }
        retryAfterMs = 0L
        retryAttempt = 0L
        activeBatch = null
        revision++
    }

    private fun requireActive(batchId: String): MemoryBatch {
        val batch = activeBatch ?: throw IllegalStateException("没有进行中的整理批次")
        require(batch.id == batchId) { "整理批次不匹配" }
        return batch
    }

    fun toJson(): JSONObject = synchronized(this) {
        JSONObject()
            .put("version", VERSION)
            .put("initialized", initialized)
            .put("handledRevisions", longMapJson(handledRevisions))
            .put("everOrganizedIds", JSONArray(everOrganizedIds.toList()))
            .put("pendingRevisions", longMapJson(pendingRevisions))
            .put("window", JSONArray(window.toList()))
            .put("activeBatch", activeBatch?.toJson() ?: JSONObject.NULL)
            .put("retryAfterMs", retryAfterMs)
            .put("retryAttempt", retryAttempt)
            .put("legacyBaselineIds", legacyBaselineIds?.let { JSONArray(it.toList()) } ?: JSONObject.NULL)
    }

    companion object {
        const val ORGANIZER_ROLE = "memory_consolidation"
        const val BATCH_ID_KEY = "kimbox_batch_id"
        const val BATCH_SIZE = 5
        const val RETRY_DELAY_MS = 5 * 60 * 1000L
        private const val VERSION = 2

        private fun digest(sourceIds: List<String>): String = digestText(sourceIds.joinToString("\n"))

        private fun digest(sources: List<MemorySourceSnapshot>, attempt: Long): String =
            digestText(buildString {
                if (attempt > 0L) append("attempt:").append(attempt).append('\n')
                sources.forEachIndexed { index, source ->
                    if (index > 0) append('\n')
                    append(source.sessionId).append('@').append(source.revision)
                }
            })

        private fun digestText(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }.take(32)
        }

        fun fromJson(json: JSONObject): MemoryConsolidationState {
            if (json.optInt("version", -1) == 1) return fromLegacyJson(json)
            if (json.optInt("version", -1) != VERSION) throw IOException("不支持的记忆整理状态版本")
            val state = MemoryConsolidationState()
            state.initialized = json.optBoolean("initialized", false)
            state.handledRevisions += json.optJSONObject("handledRevisions").longMap()
            state.everOrganizedIds += json.optJSONArray("everOrganizedIds").stringList()
            state.pendingRevisions += json.optJSONObject("pendingRevisions").longMap()
            state.window += json.optJSONArray("window").stringList()
            if (state.window.size != state.window.toSet().size ||
                state.window.toSet() != state.pendingRevisions.keys
            ) {
                throw IOException("记忆整理待处理窗口无效")
            }
            state.retryAfterMs = json.optLong("retryAfterMs", 0L)
            if (state.retryAfterMs < 0L) throw IOException("记忆整理重试时间无效")
            state.retryAttempt = json.optLong("retryAttempt", 0L)
            if (state.retryAttempt < 0L) throw IOException("记忆整理重试序号无效")
            state.legacyBaselineIds = json.optJSONArray("legacyBaselineIds")?.let {
                it.stringList().toMutableSet()
            }
            state.activeBatch = json.optJSONObject("activeBatch")?.let { batchJson ->
                batchFromJson(batchJson, state.pendingRevisions, state.retryAttempt)
            }
            return state
        }

        private fun fromLegacyJson(json: JSONObject): MemoryConsolidationState {
            val state = MemoryConsolidationState()
            state.initialized = json.optBoolean("initialized", false)
            val knownIds = json.optJSONArray("knownIds").stringList()
            if (knownIds.size != knownIds.toSet().size) throw IOException("旧记忆整理已知会话无效")
            state.legacyBaselineIds = knownIds.toMutableSet()
            val storedWindow = json.optJSONArray("window").stringList()
            if (storedWindow.size != storedWindow.toSet().size || storedWindow.any { it !in knownIds }) {
                throw IOException("旧记忆整理待处理窗口无效")
            }
            state.window += storedWindow
            storedWindow.forEach { state.pendingRevisions[it] = 0L }
            state.activeBatch = json.optJSONObject("activeBatch")?.let { batchJson ->
                val sourceIds = batchJson.optJSONArray("sourceIds").stringList()
                val statePaths = batchJson.optJSONArray("sourceStatePaths").stringList()
                val wirePaths = batchJson.optJSONArray("sourceWirePaths").stringList()
                if (sourceIds.size != BATCH_SIZE || sourceIds.toSet().size != BATCH_SIZE ||
                    statePaths.size != BATCH_SIZE || wirePaths.size != BATCH_SIZE ||
                    sourceIds.any { it !in knownIds || it in storedWindow } ||
                    statePaths.any { !File(it).isAbsolute } || wirePaths.any { !File(it).isAbsolute }
                ) {
                    throw IOException("旧记忆整理批次无效")
                }
                val sources = sourceIds.indices.map { index ->
                    MemorySourceSnapshot(sourceIds[index], 0L, statePaths[index], wirePaths[index], false)
                }
                MemoryBatch(
                    id = batchJson.optString("id"),
                    promptId = batchJson.optString("promptId"),
                    sources = sources,
                    organizerSessionId = (batchJson.opt("organizerSessionId") as? String)?.ifBlank { null },
                    promptSubmitted = batchJson.optBoolean("promptSubmitted", false),
                ).also { validateBatchIdentity(it) }
            }
            return state
        }

        private fun batchFromJson(
            json: JSONObject,
            pending: Map<String, Long>,
            expectedAttempt: Long,
        ): MemoryBatch {
            val sourcesJson = json.optJSONArray("sources") ?: throw IOException("记忆整理批次缺少来源")
            val attempt = json.optLong("attempt", 0L)
            if (attempt < 0L || attempt != expectedAttempt) throw IOException("记忆整理批次重试序号无效")
            val sources = List(sourcesJson.length()) { index ->
                val source = sourcesJson.optJSONObject(index) ?: throw IOException("记忆整理来源无效")
                val revision = source.optLong("revision", -1L)
                if (revision < 0L) throw IOException("记忆整理来源版本无效")
                MemorySourceSnapshot(
                    sessionId = source.optString("sessionId").ifBlank { throw IOException("记忆整理来源 ID 为空") },
                    revision = revision,
                    statePath = source.optString("statePath"),
                    wirePath = source.optString("wirePath"),
                    previouslyOrganized = source.optBoolean("previouslyOrganized", false),
                )
            }
            if (sources.size != BATCH_SIZE || sources.map { it.sessionId }.toSet().size != BATCH_SIZE ||
                sources.any { !File(it.statePath).isAbsolute || !File(it.wirePath).isAbsolute } ||
                sources.any { pending[it.sessionId] == it.revision }
            ) {
                throw IOException("记忆整理批次无效")
            }
            return MemoryBatch(
                id = json.optString("id"),
                promptId = json.optString("promptId"),
                sources = sources,
                organizerSessionId = (json.opt("organizerSessionId") as? String)?.ifBlank { null },
                promptSubmitted = json.optBoolean("promptSubmitted", false),
                attempt = attempt,
            ).also { validateBatchIdentity(it) }
        }

        private fun validateBatchIdentity(batch: MemoryBatch) {
            val versionedDigest = digest(batch.sources, batch.attempt)
            val legacyDigest = digest(batch.sourceIds)
            if (batch.id !in setOf("mb_$versionedDigest", "mb_$legacyDigest") ||
                batch.promptId !in setOf("mp_$versionedDigest", "mp_$legacyDigest")
            ) {
                throw IOException("记忆整理批次标识无效")
            }
        }

        private fun MemoryBatch.toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("promptId", promptId)
            .put("sources", JSONArray().also { array ->
                sources.forEach { source ->
                    array.put(JSONObject()
                        .put("sessionId", source.sessionId)
                        .put("revision", source.revision)
                        .put("statePath", source.statePath)
                        .put("wirePath", source.wirePath)
                        .put("previouslyOrganized", source.previouslyOrganized))
                }
            })
            .put("organizerSessionId", organizerSessionId ?: JSONObject.NULL)
            .put("promptSubmitted", promptSubmitted)
            .put("attempt", attempt)

        private fun longMapJson(map: Map<String, Long>): JSONObject =
            JSONObject().also { json -> map.forEach { (id, value) -> json.put(id, value) } }

        private fun JSONObject?.longMap(): LinkedHashMap<String, Long> {
            this ?: return LinkedHashMap()
            val result = LinkedHashMap<String, Long>()
            keys().forEach { id ->
                val value = optLong(id, -1L)
                if (id.isBlank() || value < 0L) throw IOException("记忆整理版本映射无效")
                result[id] = value
            }
            return result
        }

        private fun JSONArray?.stringList(): List<String> {
            this ?: return emptyList()
            return List(length()) { index ->
                optString(index).takeIf { it.isNotBlank() } ?: throw IOException("记忆整理状态包含空标识")
            }
        }
    }
}

internal class MemoryConsolidationStore(private val file: File) {
    @Synchronized
    fun load(): MemoryConsolidationState {
        if (!file.exists()) return MemoryConsolidationState()
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile || file.length() > MAX_STORE_BYTES) {
            throw IOException("记忆整理状态文件无效")
        }
        return try {
            MemoryConsolidationState.fromJson(JSONObject(file.readText()))
        } catch (e: Exception) {
            throw IOException("无法读取记忆整理状态", e)
        }
    }

    @Synchronized
    fun save(state: MemoryConsolidationState) {
        if (Files.isSymbolicLink(file.toPath())) throw IOException("记忆整理状态不能是符号链接")
        val parent = file.parentFile ?: throw IOException("记忆整理状态目录无效")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("无法创建记忆整理状态目录")
        val temporary = File.createTempFile(".${file.name}.", ".tmp", parent)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(state.toJson().toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(
                temporary.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Exception) {
            throw IOException("无法保存记忆整理状态", e)
        } finally {
            temporary.delete()
        }
    }

    companion object {
        private const val MAX_STORE_BYTES = 16 * 1024 * 1024
    }
}
