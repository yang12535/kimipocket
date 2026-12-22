package com.kimbox

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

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

    private class Metadata(val name: String?, val size: Long?)

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME).apply {
        if (!isDirectory) mkdirs()
    }

    fun list(context: Context): List<File> =
        StagingFiles.listManagedFiles(dir(context)).sortedByDescending { it.lastModified() }

    fun totalSize(files: List<File>): Long = files.sumOf { it.length() }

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
     * 来源失效、空间不足、取消等都以明确结果返回，不抛出给界面。
     */
    fun importItem(
        context: Context,
        item: SharedItem,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long?) -> Unit,
        totalRemainingBytes: Long = StagingFiles.MAX_TOTAL_BYTES,
        batchId: String? = null,
        onSourceOpened: (InputStream) -> Unit = {},
    ): StagingImportResult {
        var displayName = when (item) {
            is SharedItem.Body -> item.name
            is SharedItem.Attachment -> sourceLabel(item.uri)
        }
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
                    val metadata = readMetadata(context, uri)
                    displayName = withMimeExtension(context, uri, metadata.name ?: fallbackName(context, uri))
                    size = metadata.size
                    input = context.contentResolver.openInputStream(uri)
                        ?: return StagingImportResult.Failure(displayName, "无法读取来源文件")
                }
            }
            onSourceOpened(input)
            try {
                val file = StagingFiles.copyAtomically(
                    input = input,
                    dir = dir(context),
                    desiredName = displayName,
                    expectedSize = size,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                    limits = StagingCopyLimits(totalRemainingBytes = totalRemainingBytes),
                    batchId = batchId,
                )
                StagingImportResult.Success(file, displayName)
            } finally {
                // 数据已原子落盘后，来源流 close 再报错也不能把成功改成失败
                try {
                    input.close()
                } catch (_: Exception) {
                    // 忽略
                }
            }
        } catch (_: StagingCancelledException) {
            StagingImportResult.Cancelled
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

    // ── 元数据 ──────────────────────────────────────────────

    private fun readMetadata(context: Context, uri: Uri): Metadata {
        var name: String? = null
        var size: Long? = null
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null,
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
        } catch (_: Exception) {
            // 名字和大小只是辅助信息；拿不到就用兜底名，是否可读交给 openInputStream
        }
        return Metadata(name, size)
    }

    private fun fallbackName(context: Context, uri: Uri): String {
        val leaf = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        // 纯数字的最后一段（如媒体库的 /12345）没有可读性，改用带扩展名的兜底名
        if (leaf != null && leaf.any { !it.isDigit() }) return leaf
        val extension = try {
            context.contentResolver.getType(uri)
                ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        } catch (_: Exception) {
            null
        }
        return "shared_${System.currentTimeMillis()}" + (extension?.let { ".$it" } ?: "")
    }

    private fun withMimeExtension(context: Context, uri: Uri, name: String): String {
        if (name.lastIndexOf('.') > 0) return name
        val extension = try {
            context.contentResolver.getType(uri)
                ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        } catch (_: Exception) {
            null
        }
        return name + (extension?.let { ".$it" } ?: "")
    }

    private fun sourceLabel(uri: Uri): String =
        uri.toString().take(120).ifBlank { "分享的文件" }
}
