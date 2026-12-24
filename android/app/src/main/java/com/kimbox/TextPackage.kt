package com.kimbox

import android.annotation.SuppressLint
import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class TextEncodingException(message: String) : IOException(message)

/** 把中转站里的纯文本（.txt）在上传时合并打包成一个 UTF-8 TXT 文件，放进专用缓存目录。 */
internal object TextPackage {
    private val packageName = Regex("""文本分享-[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9a-f]{4}\.txt""")
    private val packingTempName = Regex(
        """\.packing-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.tmp"""
    )
    private const val MAX_AGE = 24L * 60 * 60 * 1000
    const val MAX_PACKAGE_BYTES = 2L * 1024 * 1024
    private const val PREFIX_READ_BYTES = 8192

    fun dir(context: Context): File = File(context.cacheDir, "text-packages")

    fun isTextFile(file: File): Boolean = file.extension.equals("txt", ignoreCase = true)
    internal fun isPackingTempName(name: String): Boolean = packingTempName.matches(name)

    fun isPackage(context: Context, file: File): Boolean =
        packageName.matches(file.name) && StagingFiles.isManaged(dir(context), file)

    fun purge(context: Context) {
        val root = dir(context)
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val cutoff = System.currentTimeMillis() - MAX_AGE
        for (file in StagingFiles.listManagedFiles(root)) {
            if (packageName.matches(file.name) && file.lastModified() < cutoff) {
                StagingFiles.deleteManaged(root, file)
            }
        }
        for (file in root.listFiles() ?: emptyArray()) {
            if (!isPackingTempName(file.name)) continue
            if (file.lastModified() >= cutoff) continue
            runCatching {
                if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    file.canonicalFile.parentFile == root.canonicalFile
                ) {
                    Files.deleteIfExists(file.toPath())
                }
            }
        }
    }

    /** 纯函数：单段原样编码，多段用空行分隔，不改动各段内部字节。 */
    fun mergeUtf8(texts: List<String>): ByteArray {
        require(texts.isNotEmpty())
        return (if (texts.size == 1) texts.single() else texts.joinToString("\n\n")).toByteArray(Charsets.UTF_8)
    }

    /** 严格 UTF-8 解码：非法字节序列直接抛 TextEncodingException，绝不静默替换成 U+FFFD 改写原文。 */
    fun decodeUtf8Strict(bytes: ByteArray): String {
        try {
            return Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw TextEncodingException("文本文件不是有效的 UTF-8 编码")
        }
    }

    /** 读取时即限制累计字节数，防止预检后文件被外部替换增大导致超量读入。 */
    private fun readBounded(file: File, maxBytes: Long): ByteArray {
        file.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size().toLong() + n > maxBytes) throw StagingTooLargeException(MAX_PACKAGE_BYTES)
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    /** 纯函数：从文本开头提取首个非空行作为短标题，去掉控制字符与多余空白。 */
    fun snippetTitle(prefix: String, maxChars: Int = 32): String? {
        if (maxChars <= 0) return null
        val line = prefix.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        return line.replace(Regex("[\\p{Cc}\\s]+"), " ").trim().take(maxChars).takeIf { it.isNotEmpty() }
    }

    /** 只读正文开头少量字节生成标题，不为标题把大文件整份读进内存。 */
    fun titleFromFile(body: File): String? = runCatching {
        body.inputStream().use { input ->
            val buf = ByteArray(PREFIX_READ_BYTES)
            val n = input.read(buf)
            if (n > 0) snippetTitle(String(buf, 0, n, Charsets.UTF_8)) else null
        }
    }.getOrNull()

    /** 阻塞打包，必须在工作线程调用。只接受中转站内受管理的 .txt，绝不把其他类型文件拼进文本。 */
    @SuppressLint("UsableSpace") // 2MB 小包，仅作保守可用空间预检；写盘失败仍由 IOException 兜底
    fun create(
        context: Context,
        files: List<File>,
        expectedSnapshots: List<StagingFileSnapshot>? = null,
        expectedGroupId: String? = null,
        expectedBody: File? = null,
        cancelled: () -> Boolean,
    ): File {
        require(files.isNotEmpty()) { "没有可打包的文本文件" }
        val stagingDir = StagingArea.dir(context)
        val snapshots = expectedSnapshots ?: StagingFiles.snapshot(files)
        require(snapshots.size == files.size) { "快照数量与文件数量不一致" }
        fun checkSources() {
            if (cancelled()) throw StagingCancelledException()
            if (files.any { !StagingFiles.isManaged(stagingDir, it) || !isTextFile(it) }) {
                throw IOException("所选文件不是中转站内的纯文本文件")
            }
            if (snapshots.zip(files).any { (snap, file) -> !StagingFiles.matchesSnapshot(file, snap) }) {
                throw IOException("文件已变化")
            }
            if (expectedGroupId != null) {
                val current = StagingGroups.list(context, files).singleOrNull()
                if (current?.id != expectedGroupId || current.body != expectedBody || !current.completeBatch ||
                    current.textPackFiles() != files
                ) {
                    throw IOException("记录已变化")
                }
            }
        }
        checkSources()
        if (snapshots.any { it.size > MAX_PACKAGE_BYTES } || snapshots.sumOf { it.size } > MAX_PACKAGE_BYTES) {
            throw StagingTooLargeException(MAX_PACKAGE_BYTES)
        }
        var totalRead = 0L
        val texts = files.map { file ->
            checkSources()
            val bytes = readBounded(file, (MAX_PACKAGE_BYTES - totalRead).coerceAtLeast(0L))
            totalRead += bytes.size
            decodeUtf8Strict(bytes)
        }
        checkSources()
        val bytes = mergeUtf8(texts)
        if (bytes.size > MAX_PACKAGE_BYTES) throw StagingTooLargeException(MAX_PACKAGE_BYTES)

        val root = dir(context)
        root.mkdirs()
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("无法创建文本打包目录")
        val free = root.usableSpace
        if (free in 1..(StagingFiles.MIN_FREE_RESERVE + bytes.size)) throw StagingNoSpaceException()

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val suffix = UUID.randomUUID().toString().take(4)
        val target = File(root, "文本分享-$stamp-$suffix.txt")
        val part = File(root, ".packing-${UUID.randomUUID()}.tmp")
        try {
            part.writeBytes(bytes)
            checkSources()
            if (!part.renameTo(target)) throw IOException("无法保存 TXT 文件")
            return target
        } finally {
            part.delete()
        }
    }
}
