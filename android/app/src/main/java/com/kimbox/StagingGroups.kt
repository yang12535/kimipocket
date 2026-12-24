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
    val shareOrder: List<File>? = null,
    val batchSize: Int? = null,
) {
    val date: String get() = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        .format(Date(files.maxOf { it.lastModified() }))

    /** 仅当导入时记录了完整批大小且现存成员一个不少时，才允许按整组 ZIP/TXT 打包；旧缺省/部分导入只走散件。 */
    val completeBatch: Boolean get() = batchSize != null && batchSize == files.size

    fun textPackFiles(): List<File> = shareOrder ?: files
}

/** 只持久化批次、文件身份与短标题摘要（存于应用私有 SharedPreferences）；正文文件只存一份，旧版本也能逐个使用。 */
internal object StagingGroups {
    private fun index(context: Context) =
        context.getSharedPreferences("staging-groups", Context.MODE_PRIVATE)

    fun record(
        context: Context, batch: String, files: List<File>, body: File?, subject: String?,
        wechat: Boolean = false, sourceNames: List<String> = emptyList(), complete: Boolean = true,
    ) {
        if (files.isEmpty() || (files.size == 1 && body == null && subject == null)) return
        val subjectTitle = subject?.take(80)?.replace(Regex("[\\p{Cc}\\s]+"), " ")?.trim()
            ?.takeIf { it.isNotEmpty() }
        val title = subjectTitle ?: (if (body != null) {
            TextPackage.titleFromFile(body) ?: "分享文本"
        } else "分享文件")
        val edit = index(context).edit()
        for ((i, entry) in StagingFiles.snapshot(files).withIndex()) {
            val value = JSONObject().put("batch", batch).put("title", title)
                .put("wechat", wechat).put("body", entry.file == body).put("size", entry.size)
                .put("modified", entry.modified.toMillis()).put("key", entry.fileKey.orEmpty())
                .put("hasBody", body != null)
            // 同名文件在中转站会自动编号，正文里的文件名仍为发送方的原名。
            if (wechat) sourceNames.getOrNull(i)?.let { value.put("source", StagingFiles.sanitizeName(it)) }
            if (complete) value.put("position", i).put("batchSize", files.size)
            edit.putString(entry.file.name, value.toString())
        }
        edit.apply()
    }

    fun forget(context: Context, files: Collection<File>) {
        val prefs = index(context)
        val removing = files.map { it.name }.toSet()
        val deletedBodyBatches = mutableSetOf<String>()
        for (name in removing) {
            val raw = prefs.getString(name, null) ?: continue
            val data = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val batch = data.optString("batch")
            if (batch.isNotBlank() && data.optBoolean("body", false)) deletedBodyBatches.add(batch)
        }
        val edit = index(context).edit()
        removing.forEach { edit.remove(it) }
        if (deletedBodyBatches.isNotEmpty()) {
            val byBatch = mutableMapOf<String, MutableList<Pair<String, JSONObject>>>()
            for ((key, value) in prefs.all) {
                if (key in removing || value !is String) continue
                val data = runCatching { JSONObject(value) }.getOrNull() ?: continue
                val batch = data.optString("batch")
                if (batch in deletedBodyBatches) byBatch.getOrPut(batch) { mutableListOf() }.add(key to data)
            }
            for ((_, entries) in byBatch) {
                if (entries.any { it.second.optBoolean("body", false) }) continue
                for ((key, data) in entries) {
                    if (data.optString("title") != "分享文件") {
                        edit.putString(key, data.put("title", "分享文件").toString())
                    }
                }
            }
        }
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
                val entryIsBody = info.optBoolean("body")
                val batchHasBody = info.optBoolean("hasBody", entryIsBody)
                names[file] = info.optString("source", file.name)
                positions[file] = info.optInt("position", -1)
                batchSizes[file] = info.optInt("batchSize", -1)
                if (entryIsBody || !batchHasBody) {
                    titles[id] = info.optString("title", "分享记录")
                } else if (id !in titles) {
                    titles[id] = "分享文件"
                }
                if (entryIsBody) {
                    bodies[id] = file
                    // 前一版只有分享标题，保留已有聊天记录的整组入口。
                    if (info.optBoolean("wechat", ChatTranscript.isChatTitle(titles.getValue(id)))) chats.add(id)
                }
            }
            groups.getOrPut(id) { mutableListOf() }.add(file)
        }
        return groups.map { (id, members) ->
            val body = bodies[id]
            val batchSizesForGroup = members.map { batchSizes[it] ?: -1 }.toSet()
            val batchSize = batchSizesForGroup.singleOrNull()?.takeIf { it > 0 }
            // 旧批次、导入不完整或后来删过文件时，不能从目录顺序或修改时间还原分享顺序。
            val positionOrder = if (members.all { batchSizes[it] == members.size }) {
                members.sortedBy { positions[it] }.takeIf { sorted ->
                    sorted.indices.all { positions[sorted[it]] == it }
                }
            } else null
            val order = if (id in chats) positionOrder?.filterNot { it == body } else null
            StagingGroup(titles[id] ?: members.first().name,
                members.sortedByDescending { it == body }, body, id in titles, id in chats, id,
                members.associateWith { names[it] ?: it.name }, order, positionOrder, batchSize)
        }
    }
}

/**
 * 上传选择器的勾选身份状态：只保存首次勾选时的不可变文件快照，跨页面重绘不重新认领同名新文件。
 * 纯 Kotlin/JVM 实现，不依赖 Android UI，方便直接做本地单元测试。
 */
internal class StagingSelection {
    private val snapshots = linkedMapOf<String, StagingFileSnapshot>()

    val files: List<File> get() = snapshots.values.map { it.file }
    val size: Int get() = snapshots.size
    val isEmpty: Boolean get() = snapshots.isEmpty()
    val isNotEmpty: Boolean get() = snapshots.isNotEmpty()

    operator fun contains(file: File): Boolean = snapshots.containsKey(file.absolutePath)
    fun containsAll(files: Collection<File>): Boolean = files.all { it in this }

    /**
     * 仅当每个文件当前都与本屏渲染快照一致、且已选成员的快照未被替换时才加入。
     * 已在选中的文件保留首次勾选快照，绝不因后续重绘把同名新文件换成已选身份。
     */
    fun select(
        filesToAdd: Collection<File>,
        renderedSnapshots: Map<String, StagingFileSnapshot>,
        stagingDir: File,
    ): Boolean {
        val unique = filesToAdd.distinctBy { it.absolutePath }
        for (file in unique) {
            val rendered = renderedSnapshots[file.absolutePath] ?: return false
            if (!StagingFiles.isManaged(stagingDir, file) || !StagingFiles.matchesSnapshot(file, rendered)) return false
            val existing = snapshots[file.absolutePath]
            if (existing != null && existing != rendered) return false
        }
        for (file in unique) {
            snapshots.putIfAbsent(file.absolutePath, renderedSnapshots.getValue(file.absolutePath))
        }
        return true
    }

    fun deselect(filesToRemove: Collection<File>) {
        for (file in filesToRemove) snapshots.remove(file.absolutePath)
    }

    fun retainOnly(filesToKeep: Collection<File>) {
        val keep = filesToKeep.map { it.absolutePath }.toSet()
        snapshots.keys.retainAll(keep)
    }

    /** 逐项核对首次勾选快照，移除已删除、被同名替换或不再是普通受管文件的项；返回移除数量。 */
    fun prune(stagingDir: File): Int {
        var removed = 0
        val it = snapshots.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val file = entry.value.file
            if (!StagingFiles.isManaged(stagingDir, file) || !StagingFiles.matchesSnapshot(file, entry.value)) {
                it.remove()
                removed++
            }
        }
        return removed
    }

    fun snapshotMapFor(files: List<File>): Map<String, StagingFileSnapshot> =
        files.mapNotNull { file -> snapshots[file.absolutePath]?.let { file.absolutePath to it } }.toMap()

    fun clear() {
        snapshots.clear()
    }
}
