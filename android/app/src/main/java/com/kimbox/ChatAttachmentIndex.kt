package com.kimbox

import java.io.File

/** 同一份索引决定 ZIP 路径和 JSONL 引用。顺序只能提供候选，不能证明文件归属。 */
internal class ChatAttachmentIndex(lines: List<ChatLine>, group: StagingGroup) {
    val confirmed = mutableMapOf<ChatLine.Message, List<File>>()
    val candidates = mutableMapOf<ChatLine.Message, File>()
    val paths: Map<File, String>

    init {
        val files = group.files.filterNot { it == group.body }
        fun source(file: File) = group.sourceNames[file] ?: file.name
        val unique = files.groupBy(::source).mapValues { it.value.singleOrNull() }
        val slots = mutableListOf<Pair<ChatLine.Message, File?>>()
        var incomplete = false
        for (message in lines.filterIsInstance<ChatLine.Message>()) {
            if (ChatTranscript.isAppAttachment(message.text)) {
                slots.add(message to null)
                continue
            }
            val matches = linkedSetOf<File>()
            for ((line, file) in ChatTranscript.attachmentLines(message.text, unique)) {
                if (file != null) {
                    matches.add(file)
                    slots.add(message to file)
                } else if (ChatTranscript.containsFileMarker(line) ||
                    ChatTranscript.containsAppMarker(line) ||
                    ChatTranscript.containsBareAttachmentMarker(line)
                ) {
                    incomplete = true
                }
            }
            if (matches.isNotEmpty()) confirmed[message] = matches.toList()
        }

        // 至少有一处文件名可核对，且所有已知位置都吻合，才为无文件名的应用消息给出候选。
        val order = group.attachmentOrder?.takeIf { it.size == files.size && it.toSet() == files.toSet() }
        if (!incomplete && order != null && confirmed.isNotEmpty() && slots.size == order.size &&
            slots.indices.all { i -> slots[i].second == null || slots[i].second == order[i] }) {
            slots.forEachIndexed { i, (message, file) -> if (file == null) candidates[message] = order[i] }
        }

        val ordered = linkedSetOf<File>()
        for ((message, file) in slots) (file ?: candidates[message])?.let { ordered.add(it) }
        ordered.addAll(order ?: files.sortedBy { it.name })
        val invalid = Regex("""[\\/:"<>|?*]""")
        paths = ordered.mapIndexed { i, file ->
            val safe = source(file).replace(invalid, "_")
            file to "attachments/${(i + 1).toString().padStart(3, '0')}-$safe"
        }.toMap()
    }
}
