package com.kimbox

internal data class MemorySourcePaths(
    val sessionId: String,
    val statePath: String,
    val wirePath: String,
    val revision: Long = 0L,
    val previouslyOrganized: Boolean = false,
)

internal object MemoryConsolidationPrompt {
    private val BATCH_ID = Regex("^mb_[0-9a-f]{16,64}$")

    fun build(batchId: String, sources: List<MemorySourcePaths>): String {
        require(BATCH_ID.matches(batchId))
        require(sources.size == 5 && sources.map { it.sessionId }.distinct().size == 5)
        return buildString {
            append("使用 memory-organizer skill 整理且只整理下面这一批 5 个会话版本。")
            append("禁止读取其它会话、联网或 push。把本批候选与来源写入草稿箱，")
            append("并把稳定事实去重合并进 ~/memory/MEMORY.md；写入前重读并检查并发变化，不得覆盖他人修改。\n\n")
            append("kimbox_batch_id: ").append(batchId).append('\n')
            val indexedSources = sources.withIndex().toList()
            val groups = listOf(
                "需要整理的会话" to indexedSources.filter { !it.value.previouslyOrganized },
                "整理过但后续又唤起更新的会话" to indexedSources.filter { it.value.previouslyOrganized },
            )
            for ((title, group) in groups) {
                append("\n## ").append(title).append('\n')
                if (group.isEmpty()) {
                    append("本次无\n")
                    continue
                }
                group.forEach { (index, source) ->
                    append("\n来源 ").append(index + 1).append(" session ID: ").append(source.sessionId).append('\n')
                    append("版本 updatedAt: ").append(source.revision).append('\n')
                    append("state.json: ").append(source.statePath).append('\n')
                    append("wire.jsonl: ").append(source.wirePath).append('\n')
                }
            }
        }
    }
}
