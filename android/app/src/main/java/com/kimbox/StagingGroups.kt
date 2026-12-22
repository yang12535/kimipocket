package com.kimbox

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class StagingGroup(
    val title: String,
    val files: List<File>,
    val body: File?,
    val grouped: Boolean,
    val wechat: Boolean = false,
    val id: String = "",
    val sourceNames: Map<File, String> = emptyMap(),
    val attachmentOrder: List<File>? = null,
) {
    val date: String get() = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        .format(Date(files.maxOf { it.lastModified() }))
}

/** 只持久化批次和文件身份。文件仍在原目录，正文只存一份，旧版本也能逐个使用。 */
internal object StagingGroups {
    private fun index(context: Context) =
        context.getSharedPreferences("staging-groups", Context.MODE_PRIVATE)

    fun record(
        context: Context, batch: String, files: List<File>, body: File?, subject: String?,
        wechat: Boolean = false, sourceNames: List<String> = emptyList(), complete: Boolean = true,
    ) {
        if (files.isEmpty() || (files.size == 1 && body == null && subject == null)) return
        val title = subject?.take(80)?.replace(Regex("[\\p{Cc}\\s]+"), " ")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: if (body != null) "分享记录" else "分享文件"
        val edit = index(context).edit()
        for ((i, entry) in StagingFiles.snapshot(files).withIndex()) {
            val value = JSONObject().put("batch", batch).put("title", title)
                .put("wechat", wechat).put("body", entry.file == body).put("size", entry.size)
                .put("modified", entry.modified.toMillis()).put("key", entry.fileKey.orEmpty())
            // 同名文件在中转站会自动编号，正文里的文件名仍为发送方的原名。
            if (wechat) sourceNames.getOrNull(i)?.let { value.put("source", StagingFiles.sanitizeName(it)) }
            if (wechat && complete) value.put("position", i).put("batchSize", files.size)
            edit.putString(entry.file.name, value.toString())
        }
        edit.apply()
    }

    fun forget(context: Context, files: Collection<File>) {
        val edit = index(context).edit()
        files.forEach { edit.remove(it.name) }
        edit.apply()
    }

    fun list(context: Context, files: List<File>): List<StagingGroup> {
        val prefs = index(context)
        val groups = linkedMapOf<String, MutableList<File>>()
        val titles = mutableMapOf<String, String>()
        val names = mutableMapOf<File, String>()
        val positions = mutableMapOf<File, Int>()
        val batchSizes = mutableMapOf<File, Int>()
        val chats = mutableSetOf<String>()
        val bodies = mutableMapOf<String, File>()
        for (file in files) {
            // 只从中转站实际枚举出的文件构建列表，索引不能引入其他路径。
            val info = runCatching {
                val raw = prefs.getString(file.name, null) ?: return@runCatching null
                val data = JSONObject(raw)
                val current = StagingFiles.snapshot(listOf(file)).single()
                data.takeIf {
                    it.getLong("size") == current.size && it.getLong("modified") == current.modified.toMillis() &&
                        it.getString("key") == current.fileKey.orEmpty() && it.optString("batch").isNotBlank()
                }
            }.getOrNull()
            val id = if (info == null) "file:${file.name}" else "batch:${info.getString("batch")}"
            if (info != null) {
                names[file] = info.optString("source", file.name)
                positions[file] = info.optInt("position", -1)
                batchSizes[file] = info.optInt("batchSize", -1)
                titles[id] = info.optString("title", "分享记录")
                if (info.optBoolean("body")) {
                    bodies[id] = file
                    // 前一版只有分享标题，保留已有聊天记录的整组入口。
                    if (info.optBoolean("wechat", ChatTranscript.isChatTitle(titles.getValue(id)))) chats.add(id)
                }
            }
            groups.getOrPut(id) { mutableListOf() }.add(file)
        }
        return groups.map { (id, members) ->
            val body = bodies[id]
            // 旧批次、导入不完整或后来删过文件时，不能从目录顺序或修改时间还原分享顺序。
            val order = if (id in chats && members.all { batchSizes[it] == members.size }) {
                members.sortedBy { positions[it] }.takeIf { sorted ->
                    sorted.indices.all { positions[sorted[it]] == it }
                }?.filterNot { it == body }
            } else null
            StagingGroup(titles[id] ?: members.first().name,
                members.sortedByDescending { it == body }, body, id in titles, id in chats, id,
                members.associateWith { names[it] ?: it.name }, order)
        }
    }
}
