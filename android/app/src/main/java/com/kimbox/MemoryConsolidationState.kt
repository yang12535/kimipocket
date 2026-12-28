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
    val archived: Boolean,
    val hasPrompt: Boolean,
    val custom: JSONObject,
    val sessionDir: File,
    val stateFile: File,
) {
    val wireFile: File get() = File(sessionDir, "agents/main/wire.jsonl")

    val isOrganizer: Boolean
        get() = custom.optString("kimbox_role") == MemoryConsolidationState.ORGANIZER_ROLE ||
            custom.optString("kimbox_kind") == "memory_cleanup"

    val isChild: Boolean
        get() = custom.has("parent_session_id") || custom.optString("child_session_kind") == "child"

    val isCountable: Boolean get() = !archived && hasPrompt && !isOrganizer && !isChild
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
            if (!SESSION_ID.matches(id)) return null
            if (sessionDir.name != id) return null
            val custom = json.optJSONObject("custom") ?: JSONObject()
            val lastPrompt = if (json.has("lastPrompt")) json.optString("lastPrompt")
            else json.optString("last_prompt")
            MemorySessionRecord(
                id = id,
                createdAt = json.optLong("createdAt", 0L),
                archived = json.optBoolean("archived", false),
                hasPrompt = lastPrompt.isNotBlank(),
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

internal data class MemoryBatch(
    val id: String,
    val promptId: String,
    val sourceIds: List<String>,
    val sourceStatePaths: List<String>,
    val sourceWirePaths: List<String>,
    val organizerSessionId: String? = null,
    val promptSubmitted: Boolean = false,
)

internal class MemoryConsolidationState {
    var initialized: Boolean = false
        private set

    var revision: Long = 0L
        private set

    private val knownIds = LinkedHashSet<String>()
    private val window = mutableListOf<String>()

    var activeBatch: MemoryBatch? = null
        private set

    val knownIdCount: Int @Synchronized get() = knownIds.size
    val windowIds: List<String> @Synchronized get() = window.toList()

    @Synchronized
    fun ingest(records: List<MemorySessionRecord>): MemoryBatch? {
        if (!initialized) {
            records.forEach { knownIds.add(it.id) }
            initialized = true
            revision++
            return activeBatch
        }
        var changed = false
        val byId = records.associateBy { it.id }
        for (record in records.sortedWith(compareBy<MemorySessionRecord> { it.createdAt }.thenBy { it.id })) {
            if (record.id in knownIds) continue
            if (record.archived || record.isOrganizer || record.isChild) {
                knownIds.add(record.id)
                changed = true
                continue
            }
            if (!record.hasPrompt) continue
            knownIds.add(record.id)
            window.add(record.id)
            changed = true
        }
        if (activeBatch == null && records.isNotEmpty()) {
            val validWindowIds = window.filter { id ->
                val record = byId[id]
                record != null && record.isCountable && record.stateFile.isFile && record.wireFile.isFile &&
                    !Files.isSymbolicLink(record.stateFile.toPath()) && !Files.isSymbolicLink(record.wireFile.toPath())
            }
            if (validWindowIds.size != window.size) {
                window.retainAll(validWindowIds.toSet())
                changed = true
            }
        }
        if (activeBatch == null && window.size >= BATCH_THRESHOLD) {
            val sourceIds = window.take(BATCH_SIZE)
            val sourceStatePaths = sourceIds.map { id ->
                byId[id]?.stateFile?.absolutePath
                    ?: throw IOException("会话 $id 的本地状态在校验期间已消失")
            }
            val sourceWirePaths = sourceIds.map { id ->
                byId[id]?.wireFile?.absolutePath
                    ?: throw IOException("会话 $id 的本地状态在校验期间已消失")
            }
            repeat(BATCH_SIZE) { window.removeAt(0) }
            val digest = digest(sourceIds)
            activeBatch = MemoryBatch(
                id = "mb_$digest",
                promptId = "mp_$digest",
                sourceIds = sourceIds,
                sourceStatePaths = sourceStatePaths,
                sourceWirePaths = sourceWirePaths,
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
                finishBatch(batch.id)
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
                it.custom.optString("kimbox_role") == ORGANIZER_ROLE &&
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
    fun finishBatch(batchId: String) {
        requireActive(batchId)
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
            .put("knownIds", JSONArray(knownIds.toList()))
            .put("window", JSONArray(window.toList()))
            .put("activeBatch", activeBatch?.toJson() ?: JSONObject.NULL)
    }

    companion object {
        const val ORGANIZER_ROLE = "memory_consolidation"
        const val BATCH_ID_KEY = "kimbox_batch_id"
        const val BATCH_SIZE = 5
        const val BATCH_THRESHOLD = 6
        private const val VERSION = 1

        private fun digest(sourceIds: List<String>): String {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(sourceIds.joinToString("\n").toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }.take(32)
        }

        fun fromJson(json: JSONObject): MemoryConsolidationState {
            if (json.optInt("version", -1) != VERSION) throw IOException("不支持的记忆整理状态版本")
            val state = MemoryConsolidationState()
            state.initialized = json.optBoolean("initialized", false)
            val storedKnownIds = json.optJSONArray("knownIds").stringList()
            val storedWindow = json.optJSONArray("window").stringList()
            state.knownIds.addAll(storedKnownIds)
            state.window.addAll(storedWindow)
            if (state.knownIds.size != storedKnownIds.size ||
                state.window.size != storedWindow.toSet().size ||
                state.window.any { it !in state.knownIds }
            ) {
                throw IOException("记忆整理状态包含重复或未知会话")
            }
            val batchJson = json.optJSONObject("activeBatch")
            if (batchJson != null) {
                val sourceIds = batchJson.optJSONArray("sourceIds").stringList()
                val sourceStatePaths = batchJson.optJSONArray("sourceStatePaths").stringList()
                val sourceWirePaths = batchJson.optJSONArray("sourceWirePaths").stringList()
                if (sourceIds.size != BATCH_SIZE || sourceIds.toSet().size != BATCH_SIZE ||
                    sourceStatePaths.size != BATCH_SIZE || sourceStatePaths.any { !File(it).isAbsolute } ||
                    sourceWirePaths.size != BATCH_SIZE || sourceWirePaths.any { !File(it).isAbsolute } ||
                    sourceIds.any { it !in state.knownIds } || sourceIds.any { it in state.window }
                ) {
                    throw IOException("记忆整理批次无效")
                }
                val digest = digest(sourceIds)
                val batch = MemoryBatch(
                    id = batchJson.optString("id"),
                    promptId = batchJson.optString("promptId"),
                    sourceIds = sourceIds,
                    sourceStatePaths = sourceStatePaths,
                    sourceWirePaths = sourceWirePaths,
                    organizerSessionId = (batchJson.opt("organizerSessionId") as? String)?.ifBlank { null },
                    promptSubmitted = batchJson.optBoolean("promptSubmitted", false),
                )
                if (batch.id != "mb_$digest" || batch.promptId != "mp_$digest") {
                    throw IOException("记忆整理批次标识无效")
                }
                state.activeBatch = batch
            }
            return state
        }

        private fun MemoryBatch.toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("promptId", promptId)
            .put("sourceIds", JSONArray(sourceIds))
            .put("sourceStatePaths", JSONArray(sourceStatePaths))
            .put("sourceWirePaths", JSONArray(sourceWirePaths))
            .put("organizerSessionId", organizerSessionId ?: JSONObject.NULL)
            .put("promptSubmitted", promptSubmitted)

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
