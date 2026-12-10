package com.kimbox

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption

/** 用户取消导入，或页面销毁时中断；调用方据此回滚本批已保存的文件。 */
internal class StagingCancelledException : IOException("已取消")

/** 目标分区空间不足（写入前预检或写入过程中 ENOSPC）。 */
internal class StagingNoSpaceException : IOException("存储空间不足")

internal class StagingClearResult(
    val deleted: Int,
    val bytes: Long,
    val failed: Int,
    val skippedDirectories: Int,
)

/**
 * 「文件中转站」的纯文件系统实现，不依赖 Android，方便 JVM 单元测试。
 *
 * 安全边界：
 * - 只认调用方给出的目录（App 上是 `files/staging`）下的普通文件；
 * - 列表忽略隐藏临时文件、目录和符号链接，绝不跟随链接递归；
 * - 单个删除要求规范化后的父目录就是中转站目录，`..`、其他目录一律拒绝；
 * - 清空只删除目录里的非隐藏文件/链接，不进入任何子目录。
 *
 * 导入流程：先写 `.part-*.tmp` 隐藏临时文件并 fsync，再硬链接/改名到最终文件名。
 * 失败、取消、进程被杀都不会留下看起来可用的半截文件；重名时追加 ` (n)`，绝不覆盖。
 */
internal object StagingFiles {

    const val FALLBACK_NAME = "shared_file"

    /** ext4 文件名上限 255 字节；留出 ` (n)` 后缀和中文多字节的余量 */
    private const val MAX_NAME_BYTES = 180
    private const val MIN_FREE_RESERVE = 64L * 1024
    private const val COPY_BUFFER = 64 * 1024
    private const val PART_PREFIX = ".part-"
    private const val PART_SUFFIX = ".tmp"
    private const val STALE_PART_MS = 24L * 60 * 60 * 1000
    private const val MAX_NAME_ATTEMPTS = 100_000

    private val LOCK = Any()
    private val CONTROL_CHARS = Regex("[\\u0000-\\u001f\\u007f]")

    /** 去掉路径分隔符和控制字符；空名、`.`、`..` 用兜底名；隐藏文件改名为 `_.xxx` */
    fun sanitizeName(raw: String?): String {
        val leaf = raw.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
        var name = leaf.replace(CONTROL_CHARS, "_").trim()
        if (name.isEmpty() || name == "." || name == "..") name = FALLBACK_NAME
        // 以点开头的名字一律加前缀：既避开导入临时文件，也避免上传选择器里看起来像空文件
        while (name.startsWith(".")) name = "_" + name
        name = limitNameBytes(name)
        if (name.isBlank()) name = FALLBACK_NAME
        return name
    }

    /** 第 index 个候选名：0 原名，1 追加 ` (1)`，2 追加 ` (2)` … */
    fun numberedName(desired: String, index: Int): String {
        if (index <= 0) return desired
        val dot = desired.lastIndexOf('.')
        val hasExtension = dot in 1 until desired.length - 1
        val stem = if (hasExtension) desired.substring(0, dot) else desired
        val extension = if (hasExtension) desired.substring(dot) else ""
        return "$stem ($index)$extension"
    }

    /** 列表用：只返回中转站目录下、非隐藏、非符号链接的普通文件 */
    fun listManagedFiles(dir: File): List<File> =
        if (!isRealDirectory(dir)) emptyList()
        else dir.listFiles()?.filter { isManaged(dir, it) } ?: emptyList()

    /** 是否是可以安全展示/读写的文件：非隐藏、普通文件、规范化父目录正好是中转站目录 */
    fun isManaged(dir: File, file: File): Boolean {
        if (file.name.isEmpty() || file.name.startsWith(".")) return false
        if (!isRealDirectory(dir)) return false
        return try {
            val parent = file.absoluteFile.parentFile?.canonicalFile ?: return false
            parent == dir.canonicalFile &&
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 删除单个文件。只接受普通文件且父目录必须等于中转站目录；
     * 任何越界路径（`../`、其他目录、符号链接）都返回 false。
     */
    fun deleteManaged(dir: File, file: File): Boolean = try {
        if (!isManaged(dir, file)) false else Files.deleteIfExists(file.toPath())
    } catch (_: Exception) {
        false
    }

    /** 清空中转站：不递归、不跟随链接；隐藏临时文件（可能正在导入）保持不动 */
    fun clearManaged(dir: File): StagingClearResult {
        if (!isRealDirectory(dir)) {
            val exists = try {
                Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
            return StagingClearResult(0, 0, if (exists) 1 else 0, 0)
        }
        val entries = dir.listFiles() ?: return StagingClearResult(0, 0, 0, 0)
        var deleted = 0
        var bytes = 0L
        var failed = 0
        var skippedDirectories = 0
        for (entry in entries) {
            if (entry.name.startsWith(".")) continue
            try {
                val path = entry.toPath()
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    skippedDirectories++
                    continue
                }
                val size = if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) entry.length() else 0L
                if (Files.deleteIfExists(path)) {
                    deleted++
                    bytes += size
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return StagingClearResult(deleted, bytes, failed, skippedDirectories)
    }

    /** 回收上次进程被杀留下的导入临时文件；只删除超过 [maxAgeMs] 的隐藏文件 */
    fun purgeStaleParts(dir: File, now: Long = System.currentTimeMillis(), maxAgeMs: Long = STALE_PART_MS) {
        if (!isRealDirectory(dir)) return
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            if (!entry.name.startsWith(PART_PREFIX) || !entry.name.endsWith(PART_SUFFIX)) continue
            try {
                val path = entry.toPath()
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                    entry.lastModified() < now - maxAgeMs
                ) {
                    entry.delete()
                }
            } catch (_: Exception) {
                // 清理失败不影响本次导入
            }
        }
    }

    /**
     * 把 [input] 原子地保存为 [dir] 下的一个文件。
     *
     * - [expectedSize] 只用于进度和写入前空间预检，允许为 null；
     * - [isCancelled] 在每个读块前检查，取消时抛 [StagingCancelledException] 并删除临时文件；
     * - 完成后按 [desiredName] 生成不重名的最终文件名，重名自动追加 ` (n)`；
     * - 任何异常都不会留下临时文件或最终文件。
     */
    fun copyAtomically(
        input: InputStream,
        dir: File,
        desiredName: String,
        expectedSize: Long?,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long?) -> Unit,
    ): File {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("无法创建中转站目录")
        }
        // files/staging 被换成符号链接时拒绝导入，避免写到链接指向的其他目录
        if (!isRealDirectory(dir)) throw IOException("中转站目录异常")
        purgeStaleParts(dir)
        if (expectedSize != null && expectedSize > 0) {
            val usable = dir.usableSpace
            // usableSpace 为 0 通常表示查询失败，此时不拦截，交给写入时的 ENOSPC
            if (usable > 0 && expectedSize > usable - MIN_FREE_RESERVE) {
                throw StagingNoSpaceException()
            }
        }
        val part = File.createTempFile(PART_PREFIX, PART_SUFFIX, dir)
        try {
            var copied = 0L
            try {
                FileOutputStream(part).use { out ->
                    BufferedInputStream(input).use { src ->
                        val buffer = ByteArray(COPY_BUFFER)
                        while (true) {
                            if (isCancelled()) throw StagingCancelledException()
                            val n = src.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            copied += n
                            onProgress(copied, expectedSize)
                        }
                    }
                    out.fd.sync()
                }
            } catch (e: IOException) {
                if (e is StagingCancelledException || e is StagingNoSpaceException) throw e
                if (isNoSpace(e)) throw StagingNoSpaceException()
                throw e
            }
            // EOF 后的 fsync/关闭可能耗时；最终落位前再检查一次，避免取消后仍出现完整文件。
            if (isCancelled()) throw StagingCancelledException()
            return placeAtomically(dir, part, desiredName)
        } catch (t: Throwable) {
            try {
                part.delete()
            } catch (_: Exception) {
                // 删不掉就留给 purgeStaleParts，隐藏文件不会出现在列表里
            }
            throw t
        }
    }

    /** ENOSPC 在不同 Android 版本/文件系统上可能藏在 message 或 cause 里 */
    fun isNoSpace(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            val message = (current.message ?: "").lowercase()
            if (message.contains("enospc") || message.contains("no space left")) return true
            current = current.cause
            depth++
        }
        return false
    }

    // ── 内部实现 ────────────────────────────────────────────

    /** 中转站目录本身必须是真实目录，不能是符号链接（防止链接指向 home/workspace 后被清空） */
    private fun isRealDirectory(dir: File): Boolean = try {
        val path = dir.toPath()
        !Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
    } catch (_: Exception) {
        false
    }

    private fun limitNameBytes(name: String): String {
        if (name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return name
        val dot = name.lastIndexOf('.')
        val extension = if (dot in 1 until name.length - 1) name.substring(dot).take(32) else ""
        var stem = if (extension.isEmpty()) name else name.substring(0, dot)
        while (stem.isNotEmpty() &&
            (stem + extension).toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES
        ) {
            stem = stem.dropLast(1)
        }
        val result = (stem.ifEmpty { FALLBACK_NAME } + extension).trim()
        return result.ifEmpty { FALLBACK_NAME }
    }

    /** 尽力把临时文件变成最终文件；同一进程内由 LOCK 兜底，跨进程由系统调用保证不覆盖 */
    private fun placeAtomically(dir: File, part: File, desiredName: String): File {
        val base = sanitizeName(desiredName)
        var index = 0
        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, numberedName(base, index))
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    // 硬链接是原子的：目标已存在会失败，不会静默覆盖
                    Files.createLink(candidate.toPath(), part.toPath())
                    try {
                        Files.deleteIfExists(part.toPath())
                    } catch (_: Exception) {
                        // 最终文件已经就位，残留的隐藏 part 交给 purgeStaleParts
                    }
                    return candidate
                } catch (_: FileAlreadyExistsException) {
                    // 另一个线程/进程刚占了这个名字，换下一个
                } catch (_: UnsupportedOperationException) {
                    return placeByRename(dir, part, base)
                } catch (_: IOException) {
                    // 少数文件系统不支持硬链接，退回“先占位再改名”；失败会继续抛出
                    return placeByRename(dir, part, base)
                }
            }
            index++
        }
        throw IOException("无法为中转文件分配文件名")
    }

    /**
     * 硬链接不可用时的兜底：createNewFile 原子占位（O_EXCL），再把临时文件改名覆盖空占位。
     * 只在同一进程内加锁；跨进程仍靠 createNewFile 保证不覆盖已有文件。
     */
    private fun placeByRename(dir: File, part: File, base: String): File = synchronized(LOCK) {
        var index = 0
        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, numberedName(base, index))
            if (candidate.createNewFile()) {
                if (part.renameTo(candidate)) return candidate
                candidate.delete()
                throw IOException("无法保存中转文件")
            }
            index++
        }
        throw IOException("无法为中转文件分配文件名")
    }
}
