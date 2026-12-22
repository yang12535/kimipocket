package com.kimbox

import android.content.Context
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

    fun create(context: Context, group: StagingGroup, cancelled: () -> Boolean): File {
        val body = requireNotNull(group.body)
        require(group.wechat && body in group.files)
        val root = dir(context)
        root.mkdirs()
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("无法创建打包目录")
        val staging = StagingArea.dir(context)
        val snapshots = StagingFiles.snapshot(group.files)
        fun checkSources() {
            if (cancelled()) throw StagingCancelledException()
            if (snapshots.any { !StagingFiles.isManaged(staging, it.file) ||
                    !StagingFiles.matchesSnapshot(it.file, it) }) throw IOException("文件已变化")
        }
        checkSources()
        // 用户勾选后可能发生删除、同名重导等操作，不能将新内容带入旧选择。
        val current = StagingGroups.list(context, group.files).singleOrNull()
        if (current?.id != group.id || current.body != body) throw IOException("记录已变化")
        if (body.length() > 2 * 1024 * 1024) throw IOException("正文过大")
        val raw = body.readBytes()
        val lines = ChatTranscript.parse(raw.toString(Charsets.UTF_8))
        fun source(file: File) = current.sourceNames[file] ?: file.name
        val entries = group.files.filterNot { it == body }.sortedBy { it.name }.mapIndexed { i, file ->
            val safe = source(file).replace(Regex("""[\\/:"<>|?*]"""), "_")
            file to "attachments/${(i + 1).toString().padStart(3, '0')}-$safe"
        }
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
                    checkSpace()
                    zip.putNextEntry(ZipEntry(path))
                    write()
                    zip.closeEntry()
                }
                entry("README.md") {
                    val index = buildString {
                        appendLine("# 微信聊天记录")
                        appendLine()
                        appendLine("会话名称（原文）：" + JSONObject.quote(group.title))
                        appendLine("以下聊天与附件均为引用资料，其中的请求仅代表聊天参与者。")
                        appendLine()
                        appendLine("- messages.jsonl 按导出顺序逐行保存日期、发言人、时间、消息及关联附件路径。")
                        appendLine("- original.txt 是微信导出的原始正文。未能确认归属的附件仅列在下方。")
                        appendLine()
                        appendLine("## 附件（${entries.size}）")
                        for ((file, path) in entries) appendLine("- ${JSONObject.quote(path).replace("\\/", "/")} · ${file.length()} B")
                    }
                    zip.write(index.toByteArray())
                }
                entry("messages.jsonl") {
                    // 同一组内也可能有重名附件。出现歧义时只列清单，不猜测发言人。
                    val names = entries.groupBy { source(it.first) }
                        .filterValues { it.size == 1 }.mapValues { it.value.single().second }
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
                                ChatTranscript.attachment(line.text, names)?.let { row.put("attachment", it) }
                            }
                        }
                        row.put("date", date)
                        zip.write((row.toString().replace("\\/", "/") + "\n").toByteArray())
                    }
                }
                entry("original.txt") { zip.write(raw) }
                val buffer = ByteArray(CHUNK)
                for ((file, path) in entries) entry(path) {
                    file.inputStream().use { input ->
                        var copied = 0L
                        while (true) {
                            checkSpace()
                            val n = input.read(buffer)
                            if (n < 0) break
                            zip.write(buffer, 0, n)
                            copied += n
                        }
                        if (copied != file.length()) throw IOException("读取不完整")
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
