package com.kimbox

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 用户取消导入，或页面销毁时中断；调用方据此回滚本批已保存的文件。 */
internal class StagingCancelledException : IOException("已取消")

/** 目标分区空间不足（写入前预检或写入过程中 ENOSPC）。 */
internal class StagingNoSpaceException : IOException("存储空间不足")

/** 文件或中转站总量达到上限；不能用来源自报的 SIZE 代替这个运行时限制。 */
internal class StagingTooLargeException(val limit: Long) : IOException("文件超过中转站上限")

/** 外部 Provider 的 query/open/read 超过有界时间未响应。 */
internal class StagingTimeoutException(message: String = "来源响应超时") : IOException(message)

internal data class StagingTimeouts(
    val queryMs: Long = 5_000L,
    val getTypeMs: Long = 3_000L,
    val openMs: Long = 15_000L,
    val readStallMs: Long = 20_000L,
    val pollMs: Long = 50L,
)

internal class StagingClearResult(
    val deleted: Int,
    val bytes: Long,
    val failed: Int,
    val skippedDirectories: Int,
)

internal data class StagingCopyLimits(
    val maxFileBytes: Long = StagingFiles.MAX_FILE_BYTES,
    val totalRemainingBytes: Long = StagingFiles.MAX_TOTAL_BYTES,
    val minFreeReserve: Long = StagingFiles.MIN_FREE_RESERVE,
)

/**
 * 外部 ContentProvider 阻塞调用的有界执行器。
 * - 超时或取消立即放弃等待并回调关流，不让卡死的 worker 拖住调用线程。
 * - 每个 worker 只有在任务体真正退出时才归还信号量许可：永久忽略中断/close 的卡死线程数
 *   有硬上限（[maxConcurrent]），但不会挤占后续正常分享——后续任务直接在空闲许可上开新线程跑。
 */
internal class StagingIoRunner(private val maxConcurrent: Int = 4) {
    private val permits = Semaphore(maxConcurrent)
    private val closePermits = Semaphore(2)

    /** 关闭动作放到独立守护线程做，避免 Provider 的 close() 自身卡死 fsync/落位/取消；并发关流数有上限。 */
    fun closeAsync(input: InputStream?) {
        if (input == null || !closePermits.tryAcquire()) return
        Thread({
            try {
                input.close()
            } catch (_: Exception) {
            } finally {
                closePermits.release()
            }
        }, "staging-stream-close").apply { isDaemon = true }.start()
    }

    /** 给 copyAtomically 用的流：它的 close() 只触发幂等异步关闭，绝不内联阻塞。 */
    fun nonBlockingCloseStream(input: InputStream, closed: AtomicBoolean): InputStream =
        object : FilterInputStream(input) {
            override fun close() {
                if (closed.compareAndSet(false, true)) closeAsync(input)
            }
        }

    /**
     * 在受控 worker 上执行 [block] 并等待结果。
     * [stallBased] 为 true 时按「距上次 tick 的空闲时长」判超时（适合大文件慢速但在持续传输的 read），
     * 否则按任务总时长判超时（适合 query/open/getType）。取消与超时都会调用一次 [onAbort]。
     */
    fun <T> call(
        timeoutMs: Long,
        pollMs: Long = 50L,
        stallBased: Boolean = false,
        isCancelled: () -> Boolean,
        onAbort: () -> Unit = {},
        block: (tick: () -> Unit) -> T,
    ): T {
        if (isCancelled()) throw StagingCancelledException()
        if (!permits.tryAcquire()) throw StagingTimeoutException("来源并发请求过多")
        val startNs = System.nanoTime()
        val lastActivity = AtomicLong(startNs)
        val future = FutureTask(Callable<T> {
            try {
                block { lastActivity.set(System.nanoTime()) }
            } finally {
                permits.release()
            }
        })
        val worker = Thread(future, "staging-provider-io").apply { isDaemon = true }
        try {
            worker.start()
        } catch (t: Throwable) {
            permits.release()
            throw t
        }
        val timeoutNs = timeoutMs.coerceAtLeast(1L) * 1_000_000L
        val waitMs = pollMs.coerceIn(5L, 200L)
        var aborted = false
        fun abort() {
            if (aborted) return
            aborted = true
            future.cancel(true)
            try { onAbort() } catch (_: Exception) { }
        }
        try {
            while (true) {
                if (isCancelled()) {
                    abort()
                    throw StagingCancelledException()
                }
                try {
                    val value = future.get(waitMs, TimeUnit.MILLISECONDS)
                    if (isCancelled()) {
                        abort()
                        throw StagingCancelledException()
                    }
                    return value
                } catch (_: TimeoutException) {
                    val now = System.nanoTime()
                    val expired = if (stallBased) now - lastActivity.get() >= timeoutNs
                    else now - startNs >= timeoutNs
                    if (expired) {
                        abort()
                        throw StagingTimeoutException("来源响应超时")
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            abort()
            throw StagingCancelledException()
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is StagingCancelledException) throw cause
            if (cause is IOException) throw cause
            if (cause is RuntimeException) throw cause
            if (cause is Error) throw cause
            throw IOException("来源读取失败", cause)
        }
    }
}

/** 确认框展示时的不可变元数据；File 本身只是路径，不能把 File.length() 当作历史快照。 */
internal data class StagingFileSnapshot(
    val file: File,
    val size: Long,
    val modified: FileTime,
    val fileKey: String?,
)

/**
 * 「文件中转站」的纯文件系统实现，不依赖 Android，方便 JVM 单元测试。
 *
 * 列表只返回目录直属、非隐藏、非符号链接的普通文件。删除不跟随链接，也不递归。
 * 导入先写隐藏 part 并 fsync；批次模式再把完整文件藏为 pending，整批确认后才公开。
 * 因而取消、进程被杀以及硬链接不可用的 Android 设备都不会露出 0 字节或半截正式文件。
 */
internal object StagingFiles {

    const val FALLBACK_NAME = "shared_file"
    const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024
    const val MIN_FREE_RESERVE = 512L * 1024 * 1024
    const val PART_PREFIX = ".part-"
    const val PENDING_PREFIX = ".pending-"
    private const val PART_SUFFIX = ".tmp"
    internal const val STALE_PART_MS = 24L * 60 * 60 * 1000
    private const val MAX_NAME_BYTES = 180
    private const val COPY_BUFFER = 64 * 1024
    private const val MAX_NAME_ATTEMPTS = 100_000
    private val LOCK = Any()
    private val CONTROL_CHARS = Regex("[\\u0000-\\u001f\\u007f]")

    fun sanitizeName(raw: String?): String {
        val leaf = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        var name = leaf.replace(CONTROL_CHARS, "_").trim()
        if (name.isEmpty() || name == "." || name == "..") name = FALLBACK_NAME
        while (name.startsWith(".")) name = "_$name"
        name = limitNameBytes(name)
        return if (name.isBlank()) FALLBACK_NAME else name
    }

    fun numberedName(desired: String, index: Int): String {
        if (index <= 0) return desired
        val dot = desired.lastIndexOf('.')
        val hasExtension = dot in 1 until desired.length - 1
        val stem = if (hasExtension) desired.substring(0, dot) else desired
        val extension = if (hasExtension) desired.substring(dot) else ""
        return "$stem ($index)$extension"
    }

    /** listFiles 已保证是直属子项，无需为每个文件再做一次 canonicalFile。 */
    fun listManagedFiles(dir: File): List<File> {
        if (!isRealDirectory(dir)) return emptyList()
        return dir.listFiles()?.filter { entry ->
            !entry.name.startsWith(".") && try {
                Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
        } ?: emptyList()
    }

    fun isManaged(dir: File, file: File): Boolean {
        if (file.name.isEmpty() || file.name.startsWith(".") || !isRealDirectory(dir)) return false
        return try {
            file.absoluteFile.parentFile?.canonicalFile == dir.canonicalFile &&
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        }
    }

    fun deleteManaged(dir: File, file: File): Boolean = try {
        isManaged(dir, file) && Files.deleteIfExists(file.toPath())
    } catch (_: Exception) {
        false
    }

    fun snapshot(files: List<File>): List<StagingFileSnapshot> = files.map { file ->
        val attrs = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            null
        }
        StagingFileSnapshot(
            file = file,
            size = attrs?.size() ?: file.length(),
            modified = attrs?.lastModifiedTime() ?: FileTime.fromMillis(file.lastModified()),
            fileKey = attrs?.fileKey()?.toString(),
        )
    }

    fun matchesSnapshot(file: File, snapshot: StagingFileSnapshot): Boolean {
        if (file.absolutePath != snapshot.file.absolutePath) return false
        val attrs = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            null
        } ?: return false
        return attrs.size() == snapshot.size &&
            attrs.lastModifiedTime() == snapshot.modified &&
            attrs.fileKey()?.toString() == snapshot.fileKey
    }

    /**
     * 清空默认目录项；传入 [targets] 时只删确认框展示过的快照，不误删随后新分享的文件。
     * 子目录始终保留并计数，调用方不能在有 skippedDirectories 时声称已经完全清空。
     */
    fun clearManaged(dir: File, targets: Collection<File>? = null): StagingClearResult {
        if (!isRealDirectory(dir)) {
            val exists = try { Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { false }
            return StagingClearResult(0, 0, if (exists) 1 else 0, 0)
        }
        val entries = dir.listFiles() ?: return StagingClearResult(0, 0, 0, 0)
        val skippedDirectories = entries.count { entry ->
            !entry.name.startsWith(".") && try {
                Files.isDirectory(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
        }
        val selected = targets ?: entries.filterNot { it.name.startsWith(".") }
        var deleted = 0
        var bytes = 0L
        var failed = 0
        for (entry in selected) {
            if (entry.name.startsWith(".")) continue
            try {
                val path = entry.toPath()
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue
                val size = if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) entry.length() else 0L
                if (targets != null) {
                    if (deleteManaged(dir, entry)) {
                        deleted++
                        bytes += size
                    } else if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                        failed++
                    }
                } else if (Files.deleteIfExists(path)) {
                    deleted++
                    bytes += size
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return StagingClearResult(deleted, bytes, failed, skippedDirectories)
    }

    private fun isTemporaryPartName(name: String): Boolean =
        (name.startsWith(PART_PREFIX) || name.startsWith(PENDING_PREFIX)) && name.endsWith(PART_SUFFIX)

    private fun listTemporaryParts(dir: File): List<File> {
        if (!isRealDirectory(dir)) return emptyList()
        return dir.listFiles()?.filter { entry ->
            isTemporaryPartName(entry.name) && try {
                Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
        } ?: emptyList()
    }

    /**
     * 统计未公开文件占用的磁盘字节：可见文件 + 隐藏 `.part` + 隐藏 `.pending`。
     * [excludeBatchId] 用于配额循环时仅排除本批另由调用方累加的 `.pending` 前缀，避免重复计算；
     * 本批仍在写的 `.part` 也计入占用。
     */
    fun occupiedBytes(dir: File, excludeBatchId: String? = null): Long {
        if (!isRealDirectory(dir)) return 0L
        val excludedPending = excludeBatchId?.let { "$PENDING_PREFIX$it-" }
        var bytes = 0L
        for (file in listManagedFiles(dir)) bytes += file.length()
        for (file in listTemporaryParts(dir)) {
            if (excludedPending != null && file.name.startsWith(excludedPending)) continue
            bytes += file.length()
        }
        return bytes
    }

    fun purgeStaleParts(dir: File, now: Long = System.currentTimeMillis(), maxAgeMs: Long = STALE_PART_MS): Int {
        if (!isRealDirectory(dir)) return 0
        var deleted = 0
        for (entry in listTemporaryParts(dir)) {
            try {
                if (entry.lastModified() < now - maxAgeMs && entry.delete()) deleted++
            } catch (_: Exception) {
                // 隐藏临时文件清理失败不影响导入，也不会被列表或上传选中。
            }
        }
        return deleted
    }

    /** 按批次删除隐藏文件；可重复调用，用来兜底来源流永久阻塞时的取消清理。 */
    fun deleteBatch(dir: File, batchId: String) {
        if (!isRealDirectory(dir)) return
        val partPrefix = "$PART_PREFIX$batchId-"
        val pendingPrefix = "$PENDING_PREFIX$batchId-"
        for (entry in dir.listFiles() ?: return) {
            if (!entry.name.startsWith(partPrefix) && !entry.name.startsWith(pendingPrefix)) continue
            try {
                if (!Files.isDirectory(entry.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(entry.toPath())
                }
            } catch (_: Exception) {
                // 稍后的 worker finally 和超时清理还会再试。
            }
        }
    }

    /**
     * 保存一个流。[expectedSize] 仅用于进度和明显截断检测，绝不用于信任来源的空间声明。
     * 每块写入前都按已写字节检查单文件/总量上限以及真实可用空间，未知 SIZE 也受限。
     * [batchId] 非空时返回隐藏 pending，必须由 [publishPending] 才会公开到中转站。
     */
    fun copyAtomically(
        input: InputStream,
        dir: File,
        desiredName: String,
        expectedSize: Long?,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long?) -> Unit,
        limits: StagingCopyLimits = StagingCopyLimits(),
        usableSpace: () -> Long = { dir.usableSpace },
        batchId: String? = null,
    ): File {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("无法创建中转站目录")
        if (!isRealDirectory(dir)) throw IOException("中转站目录异常")
        purgeStaleParts(dir)
        val allowed = minOf(limits.maxFileBytes, limits.totalRemainingBytes)
        if (allowed <= 0L) throw StagingTooLargeException(allowed)
        val prefix = if (batchId == null) PART_PREFIX else "$PART_PREFIX$batchId-"
        val part = File.createTempFile(prefix, PART_SUFFIX, dir)
        try {
            var copied = 0L
            try {
                FileOutputStream(part).use { out ->
                    val src = if (input is BufferedInputStream) input else BufferedInputStream(input)
                    val buffer = ByteArray(COPY_BUFFER)
                    while (true) {
                        if (isCancelled()) throw StagingCancelledException()
                        val n = src.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        val required = copied + n
                        if (required > allowed) throw StagingTooLargeException(allowed)
                        val usable = usableSpace()
                        // usableSpace == 0 视为查询失败，真正的 ENOSPC 由写入异常兜底。
                        // usableSpace 已扣掉之前写入的块，所以这里只检查本块，避免重复累计。
                        if (usable > 0 && n > usable - limits.minFreeReserve) {
                            throw StagingNoSpaceException()
                        }
                        out.write(buffer, 0, n)
                        copied = required
                        onProgress(copied, expectedSize)
                    }
                    // 某些云盘在 EOF 后 close 才报错；完整字节已拿到，不能因此丢弃文件。
                    try { src.close() } catch (_: Exception) { }
                    out.fd.sync()
                }
            } catch (e: IOException) {
                if (e is StagingCancelledException || e is StagingNoSpaceException || e is StagingTooLargeException) throw e
                if (isNoSpace(e)) throw StagingNoSpaceException()
                throw e
            }
            if (isCancelled()) throw StagingCancelledException()
            // SIZE 经常不准，所以不要求完全相等；但正常 EOF 连声明的一半都不到，明显是截断。
            if (expectedSize != null && expectedSize > 0 && copied < expectedSize / 2) {
                throw IOException("来源文件提前结束：声明 $expectedSize 字节，实际 $copied 字节")
            }
            return if (batchId == null) {
                placeAtomically(dir, part, desiredName)
            } else {
                val pending = File(dir, "$PENDING_PREFIX$batchId-${UUID.randomUUID()}$PART_SUFFIX")
                if (!part.renameTo(pending)) throw IOException("无法暂存中转文件")
                pending
            }
        } catch (t: Throwable) {
            try { part.delete() } catch (_: Exception) { }
            throw t
        }
    }

    /** 只在整批提交时公开完整文件；重名仍自动编号，不覆盖已有文件。 */
    fun publishPending(dir: File, pending: File, desiredName: String): File {
        if (!pending.name.startsWith(PENDING_PREFIX) || !isRealDirectory(dir)) throw IOException("无效的待提交文件")
        try {
            if (pending.absoluteFile.parentFile?.canonicalFile != dir.canonicalFile ||
                !Files.isRegularFile(pending.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) throw IOException("待提交文件不存在")
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("无法检查待提交文件", e)
        }
        return placeAtomically(dir, pending, desiredName)
    }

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
        while (stem.isNotEmpty() && (stem + extension).toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) {
            stem = stem.dropLast(1)
        }
        val result = (stem.ifEmpty { FALLBACK_NAME } + extension).trim()
        return result.ifEmpty { FALLBACK_NAME }
    }

    /** 文件锁同时覆盖普通/远程进程，保证不支持硬链接时也不会互相改名覆盖。 */
    private fun <T> withPlacementLock(dir: File, block: () -> T): T {
        val lockFile = File(dir, ".placement.lock")
        return synchronized(LOCK) {
            FileOutputStream(lockFile, true).channel.use { channel ->
                channel.lock().use { block() }
            }
        }
    }

    private fun placeAtomically(dir: File, part: File, desiredName: String): File = withPlacementLock(dir) {
        val base = sanitizeName(desiredName)
        var index = 0
        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, numberedName(base, index))
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createLink(candidate.toPath(), part.toPath())
                    try { Files.deleteIfExists(part.toPath()) } catch (_: Exception) { }
                    return@withPlacementLock candidate
                } catch (_: FileAlreadyExistsException) {
                    // 另一个进程刚占了这个名字。
                } catch (_: UnsupportedOperationException) {
                    return@withPlacementLock placeByRenameLocked(dir, part, base)
                } catch (_: IOException) {
                    // Android 的 app_data_file SELinux 策略通常在这里拒绝硬链接。
                    return@withPlacementLock placeByRenameLocked(dir, part, base)
                }
            }
            index++
        }
        throw IOException("无法为中转文件分配文件名")
    }

    /** 不创建可见的 0 字节占位；完整隐藏文件在锁内直接 rename 到最终名字。 */
    private fun placeByRenameLocked(dir: File, part: File, base: String): File {
        var index = 0
        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, numberedName(base, index))
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (part.renameTo(candidate)) return candidate
                if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("无法保存中转文件")
                }
            }
            index++
        }
        throw IOException("无法为中转文件分配文件名")
    }
}
