package com.kimbox

internal data class MemorySourcePaths(
    val sessionId: String,
    val statePath: String,
    val wirePath: String,
)

internal object MemoryConsolidationPrompt {
    private val BATCH_ID = Regex("^mb_[0-9a-f]{16,64}$")

    fun build(batchId: String, sources: List<MemorySourcePaths>): String {
        require(BATCH_ID.matches(batchId))
        require(sources.size == 5 && sources.map { it.sessionId }.distinct().size == 5)
        return buildString {
            append("使用 memory-organizer skill 整理且只整理下面这一批 5 个会话。")
            append("禁止读取其它会话、联网、push 或修改共享主记忆；只产出本批草稿。\n\n")
            append("kimbox_batch_id: ").append(batchId).append('\n')
            sources.forEachIndexed { index, source ->
                append("\n来源 ").append(index + 1).append(" session ID: ").append(source.sessionId).append('\n')
                append("state.json: ").append(source.statePath).append('\n')
                append("wire.jsonl: ").append(source.wirePath).append('\n')
            }
        }
    }
}
