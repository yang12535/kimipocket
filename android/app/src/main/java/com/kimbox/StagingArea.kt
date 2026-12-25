package com.kimbox

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 一次导入的结果：成功（含最终文件）、失败（带用户可读原因）或用户取消。 */
internal sealed class StagingImportResult {
    class Success(val file: File, val desiredName: String) : StagingImportResult()
    class Failure(val name: String, val reason: String) : StagingImportResult()
    object Cancelled : StagingImportResult()
}

/**
 * 「文件中转站」的 Android 拼接层：目录固定在 App 私有持久目录 `filesDir/staging`，
 * 不碰 `home/`（引擎登录态、配置、记忆）和 `workspace/`（用户产出物）。
 *
 * 分享进来的 `content://` URI 只在这里读取并复制；复制完成前来源 App 的临时授权始终有效，
 * 不会把临时 URI 当作永久路径保存。
 */
internal object StagingArea {

    const val DIR_NAME = "staging"
    private const val MAINTENANCE_INTERVAL_MS = 60_000L

    private val ioRunner = StagingIoRunner(maxConcurrent = 4)
    private val lastMaintenanceMs = AtomicLong(0L)
    private val maintenanceLock = Any()
    private val cleanupScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "staging-item-cleanup").apply { isDaemon = true }
    }

    private class Metadata(val name: String?, val size: Long?)

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME).apply {
        if (!isDirectory) mkdirs()
    }

    /**
     * 主动清理超过 [StagingFiles.STALE_PART_MS] 的隐藏 `.part`/`.pending` 残留。
     * 默认节流执行，分享页启动时传 [force] 立即清一次；不依赖下一次大文件复制才触发。
     */
    fun maintain(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force) {
            if (now - lastMaintenanceMs.get() < MAINTENANCE_INTERVAL_MS) return
            synchronized(maintenanceLock) {
                val last = lastMaintenanceMs.get()
                if (now - last < MAINTENANCE_INTERVAL_MS) return
                lastMaintenanceMs.set(now)
            }
        } else {
            lastMaintenanceMs.set(now)
        }
        try {
            StagingFiles.purgeStaleParts(dir(context))
        } catch (_: Exception) {
            // 清理失败不影响列表读取。
        }
    }

    fun list(context: Context): List<File> {
        maintain(context)
        return StagingFiles.listManagedFiles(dir(context)).sortedByDescending { it.lastModified() }
    }

    fun totalSize(files: List<File>): Long = files.sumOf { it.length() }

    /** 中转站已占用字节：可见文件 + 未过期的隐藏暂存（排除本批另计的 pending）。 */
    fun occupiedBytes(context: Context, excludeBatchId: String? = null): Long =
        StagingFiles.occupiedBytes(dir(context), excludeBatchId)

    fun delete(context: Context, file: File): Boolean =
        StagingFiles.deleteManaged(dir(context), file).also {
            if (it) StagingGroups.forget(context, listOf(file))
        }

    fun clear(context: Context, files: List<File>? = null): StagingClearResult {
        val before = files ?: list(context)
        val result = StagingFiles.clearManaged(dir(context), files)
        StagingGroups.forget(context, before.filterNot { it.exists() })
        return result
    }

    /** 交给 WebView 上传的 content:// URI；文件已不在/越界时返回 null */
    fun uriFor(context: Context, file: File): Uri? = try {
        StagingProvider.uriFor(context, file)
    } catch (_: Exception) {
        null
    }

    /**
     * 复制一个附件或将分享正文写入中转站。阻塞调用，必须在工作线程执行。
     * 外部 Provider 的 query/open/read 有 deadline，close 走有界异步关闭；
     * 来源失效、超时、空间不足、取消等都以明确结果返回，不抛出给界面。
     */
    fun importItem(
        context: Context,
        item: SharedItem,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long?) -> Unit,
        totalRemainingBytes: Long = StagingFiles.MAX_TOTAL_BYTES,
        batchId: String? = null,
        onSourceOpened: (InputStream) -> Unit = {},
        timeouts: StagingTimeouts = StagingTimeouts(),
    ): StagingImportResult {
        var displayName = when (item) {
            is SharedItem.Body -> item.name
            is SharedItem.Attachment -> sourceLabel(item.uri)
        }
        if (isCancelled()) return StagingImportResult.Cancelled
        maintain(context)
        return try {
            val input: InputStream
            val size: Long?
            when (item) {
                is SharedItem.Body -> {
                    val bytes = item.text.toByteArray(Charsets.UTF_8)
                    size = bytes.size.toLong()
                    input = bytes.inputStream()
                }
                is SharedItem.Attachment -> {
                    val uri = item.uri
                    if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
                        return StagingImportResult.Failure(displayName, "不支持的分享地址")
                    }
                    val metadata = readMetadata(context, uri, isCancelled, timeouts)
                    if (isCancelled()) throw StagingCancelledException()
                    displayName = withMimeExtension(context, uri, metadata.name ?: fallbackName(context, uri, isCancelled, timeouts), isCancelled, timeouts)
                    size = metadata.size
                    input = openAttachment(context, uri, displayName, isCancelled, timeouts)
                        ?: return StagingImportResult.Failure(displayName, "无法读取来源文件")
                }
            }
            val targetDir = dir(context)
            val itemBatchId = batchId?.let { "$it-${UUID.randomUUID()}" }
            val closeTriggered = AtomicBoolean(false)
            val managedInput = if (item is SharedItem.Attachment) {
                ioRunner.nonBlockingCloseStream(input, closeTriggered)
            } else {
                input
            }
            onSourceOpened(managedInput)
            try {
                val file = if (item is SharedItem.Body) {
                    StagingFiles.copyAtomically(
                        input = managedInput,
                        dir = targetDir,
                        desiredName = displayName,
                        expectedSize = size,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                        limits = StagingCopyLimits(totalRemainingBytes = totalRemainingBytes),
                        batchId = itemBatchId,
                    )
                } else {
                    val copied = copyAttachmentWithStallTimeout(
                        input = managedInput,
                        targetDir = targetDir,
                        itemBatchId = itemBatchId,
                        displayName = displayName,
                        size = size,
                        totalRemainingBytes = totalRemainingBytes,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                        timeouts = timeouts,
                    ) ?: run {
                        cleanupTimedOutItem(targetDir, itemBatchId)
                        return StagingImportResult.Failure(displayName, "读取超时：来源长时间无数据")
                    }
                    copied
                }
                StagingImportResult.Success(file, displayName)
            } finally {
                // managedInput 对附件是非阻塞包装：close 只触发异步关闭，不会卡住落位或失败返回。
                try {
                    managedInput.close()
                } catch (_: Exception) {
                    // 忽略
                }
            }
        } catch (_: StagingCancelledException) {
            StagingImportResult.Cancelled
        } catch (_: StagingTimeoutException) {
            StagingImportResult.Failure(displayName, "来源响应超时，请稍后重试")
        } catch (_: StagingNoSpaceException) {
            StagingImportResult.Failure(displayName, "存储空间不足")
        } catch (_: StagingTooLargeException) {
            StagingImportResult.Failure(
                displayName,
                "超过单文件 ${Ui.formatSize(StagingFiles.MAX_FILE_BYTES)} 或中转站总容量 ${Ui.formatSize(StagingFiles.MAX_TOTAL_BYTES)} 上限",
            )
        } catch (_: SecurityException) {
            StagingImportResult.Failure(displayName, "来源文件已失效或无权读取")
        } catch (_: FileNotFoundException) {
            StagingImportResult.Failure(displayName, "来源文件已失效或不存在")
        } catch (e: IOException) {
            if (isCancelled()) StagingImportResult.Cancelled
            else {
                val reason = if (StagingFiles.isNoSpace(e)) "存储空间不足"
                else "保存失败：${e.message?.take(120) ?: "读取中断"}"
                StagingImportResult.Failure(displayName, reason)
            }
        } catch (_: IllegalArgumentException) {
            StagingImportResult.Failure(displayName, "来源地址无效")
        }
    }

    private fun cleanupTimedOutItem(targetDir: File, itemBatchId: String?) {
        if (itemBatchId == null) return
        StagingFiles.deleteBatch(targetDir, itemBatchId)
        try {
            cleanupScheduler.schedule({
                StagingFiles.deleteBatch(targetDir, itemBatchId)
            }, 3, TimeUnit.SECONDS)
        } catch (_: Exception) {
            // 调度器不可用时已做过即时清理。
        }
    }

    private fun copyAttachmentWithStallTimeout(
        input: InputStream,
        targetDir: File,
        itemBatchId: String?,
        displayName: String,
        size: Long?,
        totalRemainingBytes: Long,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long?) -> Unit,
        timeouts: StagingTimeouts,
    ): File? {
        val itemAborted = AtomicBoolean(false)
        return try {
            ioRunner.call(
                timeoutMs = timeouts.readStallMs,
                pollMs = timeouts.pollMs,
                stallBased = true,
                isCancelled = isCancelled,
                onAbort = {
                    itemAborted.set(true)
                    try { input.close() } catch (_: Exception) { }
                },
            ) { tick ->
                val copiedFile = StagingFiles.copyAtomically(
                    input = input,
                    dir = targetDir,
                    desiredName = displayName,
                    expectedSize = size,
                    isCancelled = { isCancelled() || itemAborted.get() },
                    onProgress = { copied, total ->
                        tick()
                        onProgress(copied, total)
                    },
                    limits = StagingCopyLimits(totalRemainingBytes = totalRemainingBytes),
                    batchId = itemBatchId,
                )
                // 超时返回后 worker 才醒来的极端情况：本 item 产出的文件绝不留下来。
                if (itemAborted.get()) try { copiedFile.delete() } catch (_: Exception) { }
                copiedFile
            }
        } catch (e: StagingTimeoutException) {
            cleanupTimedOutItem(targetDir, itemBatchId)
            null
        }
    }

    private fun openAttachment(
        context: Context,
        uri: Uri,
        displayName: String,
        isCancelled: () -> Boolean,
        timeouts: StagingTimeouts,
    ): InputStream? {
        val openLock = Any()
        val openAborted = AtomicBoolean(false)
        val holder = AtomicReference<InputStream?>(null)
        return ioRunner.call(
            timeoutMs = timeouts.openMs,
            pollMs = timeouts.pollMs,
            isCancelled = isCancelled,
            onAbort = {
                synchronized(openLock) {
                    openAborted.set(true)
                    val pending = holder.getAndSet(null)
                    if (pending != null) ioRunner.closeAsync(pending)
                }
            },
        ) { _ ->
            val opened = context.contentResolver.openInputStream(uri)
                ?: throw FileNotFoundException("无法读取来源文件")
            synchronized(openLock) {
                if (openAborted.get() || isCancelled()) {
                    ioRunner.closeAsync(opened)
                    throw FileNotFoundException("来源打开已取消或超时")
                }
                holder.set(opened)
            }
            opened
        }
    }

    // ── 元数据 ──────────────────────────────────────────────

    private fun readMetadata(
        context: Context,
        uri: Uri,
        isCancelled: () -> Boolean,
        timeouts: StagingTimeouts,
    ): Metadata {
        var name: String? = null
        var size: Long? = null
        val signal = CancellationSignal()
        try {
            ioRunner.call(
                timeoutMs = timeouts.queryMs,
                pollMs = timeouts.pollMs,
                isCancelled = isCancelled,
                onAbort = { try { signal.cancel() } catch (_: Exception) { } },
            ) { _ ->
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null, null, null, signal,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                            name = cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }
                        }
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            size = cursor.getLong(sizeIndex).takeIf { it >= 0 }
                        }
                    }
                }
            }
        } catch (e: StagingCancelledException) {
            throw e
        } catch (_: Exception) {
            // 名字和大小只是辅助信息；query 超时/失败用兜底名，是否可读交给 openInputStream。
        }
        return Metadata(name, size)
    }

    private fun queryMimeType(
        context: Context,
        uri: Uri,
        isCancelled: () -> Boolean,
        timeouts: StagingTimeouts,
    ): String? {
        return try {
            ioRunner.call(
                timeoutMs = timeouts.getTypeMs,
                pollMs = timeouts.pollMs,
                isCancelled = isCancelled,
            ) { _ -> context.contentResolver.getType(uri) }
        } catch (e: StagingCancelledException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun fallbackName(
        context: Context,
        uri: Uri,
        isCancelled: () -> Boolean,
        timeouts: StagingTimeouts,
    ): String {
        val leaf = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        // 纯数字的最后一段（如媒体库的 /12345）没有可读性，改用带扩展名的兜底名
        if (leaf != null && leaf.any { !it.isDigit() }) return leaf
        val extension = queryMimeType(context, uri, isCancelled, timeouts)
            ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        return "shared_${System.currentTimeMillis()}" + (extension?.let { ".$it" } ?: "")
    }

    private fun withMimeExtension(
        context: Context,
        uri: Uri,
        name: String,
        isCancelled: () -> Boolean,
        timeouts: StagingTimeouts,
    ): String {
        if (name.lastIndexOf('.') > 0) return name
        val extension = queryMimeType(context, uri, isCancelled, timeouts)
            ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        return name + (extension?.let { ".$it" } ?: "")
    }

    private fun sourceLabel(uri: Uri): String =
        uri.toString().take(120).ifBlank { "分享的文件" }
}
