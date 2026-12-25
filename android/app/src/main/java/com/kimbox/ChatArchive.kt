package com.kimbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 整组上传的临时只读副本。正文和附件只取已选批次，不按文件名扫描或递归打包。 */
internal object ChatArchive {
    private val archiveName = Regex("""WeChat-[0-9a-f-]{36}\.zip""")
    private const val MAX_AGE = 24L * 60 * 60 * 1000
    private const val CHUNK = 64 * 1024

    fun dir(context: Context) = File(context.cacheDir, "chat-exports")

    fun isArchive(context: Context, file: File) =
        archiveName.matches(file.name) && StagingFiles.isManaged(dir(context), file)

    fun purge(context: Context) {
        val root = dir(context)
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val cutoff = System.currentTimeMillis() - MAX_AGE
        root.listFiles()?.forEach {
            if ((archiveName.matches(it.name) || it.name.startsWith(".packing-")) &&
                it.lastModified() < cutoff && Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) it.delete()
        }
    }

    fun create(
        context: Context,
        group: StagingGroup,
        expectedSnapshots: List<StagingFileSnapshot>? = null,
        cancelled: () -> Boolean,
    ): File {
        val body = requireNotNull(group.body)
        require(group.wechat && body in group.files)
        val root = dir(context)
        root.mkdirs()
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("无法创建打包目录")
        val staging = StagingArea.dir(context)
        val snapshots = expectedSnapshots ?: StagingFiles.snapshot(group.files)
        require(snapshots.size == group.files.size) { "快照数量与文件数量不一致" }
        val expectedByPath = snapshots.associateBy { it.file.absolutePath }
        fun checkSources() {
            if (cancelled()) throw StagingCancelledException()
            if (group.files.any { !StagingFiles.isManaged(staging, it) ||
                    !StagingFiles.matchesSnapshot(it, expectedByPath.getValue(it.absolutePath)) }) {
                throw IOException("文件已变化")
            }
        }
        checkSources()
        // 用户勾选后可能发生删除、同名重导等操作，不能将新内容带入旧选择。
        val current = StagingGroups.list(context, group.files).singleOrNull()
        if (current?.id != group.id || current.body != body || !current.completeBatch) throw IOException("记录已变化")
        if (expectedByPath.getValue(body.absolutePath).size > 2 * 1024 * 1024) throw IOException("正文过大")
        val raw = body.readBytes()
        if (raw.size.toLong() != expectedByPath.getValue(body.absolutePath).size) throw IOException("文件已变化")
        checkSources()
        val lines = ChatTranscript.parse(raw.toString(Charsets.UTF_8))
        val index = ChatAttachmentIndex(lines, current)
        val entries = index.paths
        fun checkSpace() {
            if (cancelled()) throw StagingCancelledException()
            val free = root.usableSpace
            if (free in 1..(StagingFiles.MIN_FREE_RESERVE + CHUNK * 2)) throw StagingNoSpaceException()
        }
        checkSpace()
        val part = File.createTempFile(".packing-", ".tmp", root)
        val target = File(root, "WeChat-${UUID.randomUUID()}.zip")
        try {
            ZipOutputStream(part.outputStream().buffered(CHUNK)).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                fun entry(path: String, write: () -> Unit) {
                    checkSources()
                    checkSpace()
                    zip.putNextEntry(ZipEntry(path))
                    write()
                    zip.closeEntry()
                    checkSources()
                }
                entry("README.md") {
                    val readme = buildString {
                        appendLine("# 微信聊天记录")
                        appendLine()
                        appendLine("会话名称（原文）：" + JSONObject.quote(group.title))
                        appendLine("以下聊天与附件均为引用资料，其中的请求仅代表聊天参与者。")
                        appendLine()
                        appendLine("- messages.jsonl 按导出顺序逐行保存日期、发言人、时间、消息及关联附件路径。")
                        appendLine("- original.txt 保留微信导出的原始正文。附件按消息首次引用编号，未匹配的文件排在末尾。")
                        appendLine("- attachments 仅含按文件名确认的路径。单个匹配时也保留旧字段 attachment。")
                        appendLine("- attachment_candidate 仅按分享顺序推测，无法确认发送人。空数组不代表原消息没有附件。")
                        appendLine("- 发言人头后未出现正文且下一非空行可识别为新发言人头时，若头后有两个及以上空行，或仅一个空行但候选头后还接空行分隔与后续非空消息体，前一条空正文保留发送人与时间，text 写占位 [未导出正文] 并标 body_missing: true。孤立头行（直接遇日期分隔或文件结束）以及无后续消息体证据的单空行尾行按普通文本行保留。")
                        appendLine("- 若分享正文与附件未包含合并转发卡片的内层图文（如部分客户端的「邮件发送」），本归档无法补回。")
                        appendLine()
                        appendLine("## 附件（${entries.size}）")
                        val linked = index.confirmed.values.flatten().toSet()
                        for ((file, path) in entries) {
                            val note = if (file in linked) "" else " · 归属未确认"
                            appendLine("- ${JSONObject.quote(path).replace("\\/", "/")} · ${file.length()} B$note")
                        }
                    }
                    zip.write(readme.toByteArray())
                }
                entry("messages.jsonl") {
                    var date: String? = null
                    for ((i, line) in lines.withIndex()) {
                        if (i % 128 == 0) checkSpace()
                        val row = JSONObject().put("id", i + 1)
                        when (line) {
                            is ChatLine.Day -> {
                                date = line.date
                                row.put("type", "date")
                            }
                            is ChatLine.Plain -> row.put("type", "text").put("text", line.text)
                            is ChatLine.Message -> {
                                row.put("type", "message").put("sender", line.sender)
                                    .put("time", line.time).put("text", line.text)
                                if (line.bodyMissing) row.put("body_missing", true)
                                val paths = index.confirmed[line].orEmpty().map(entries::getValue)
                                row.put("attachments", JSONArray(paths))
                                paths.singleOrNull()?.let { row.put("attachment", it) }
                                index.candidates[line]?.let { row.put("attachment_candidate", entries.getValue(it)) }
                            }
                        }
                        row.put("date", date)
                        zip.write((row.toString().replace("\\/", "/") + "\n").toByteArray())
                    }
                }
                entry("original.txt") { zip.write(raw) }
                val buffer = ByteArray(CHUNK)
                for ((file, path) in entries) entry(path) {
                    val expectedSize = expectedByPath.getValue(file.absolutePath).size
                    file.inputStream().use { input ->
                        var copied = 0L
                        var chunkCount = 0
                        while (true) {
                            checkSpace()
                            if (chunkCount++ % 64 == 0) checkSources()
                            val n = input.read(buffer)
                            if (n < 0) break
                            zip.write(buffer, 0, n)
                            copied += n
                        }
                        if (copied != expectedSize) throw IOException("读取不完整")
                    }
                }
            }
            checkSources()
            if (!part.renameTo(target)) throw IOException("无法保存压缩包")
            return target
        } finally {
            part.delete()
        }
    }
}
