package com.kimbox

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * 「文件中转站」文件的只读出口，形如
 * `content://<包名>.staging/files/<文件名>`，供 WebView 的 `<input type=file>` 上传使用；
 * 另提供 `exports`（整组微信 ZIP）与 `texts`（文本合并 TXT）两个只读缓存出口。
 *
 * 边界：
 * - manifest 注册为 exported=false，其他 App 默认打不开；
 * - 仅允许中转站普通文件、专用缓存目录的成品 ZIP 与文本合并 TXT，三个入口分开校验；
 * - 符号链接、隐藏临时文件、目录、`..` 越界一律拒绝；
 * - 只支持只读打开，不提供 insert/update/delete。
 */
class StagingProvider : ContentProvider() {

    companion object {
        /** 与 AndroidManifest.xml 里的 `android:authorities="${applicationId}.staging"` 对应 */
        private const val AUTHORITY_SUFFIX = ".staging"
        private const val DIR = "files"
        private const val EXPORT = "exports"
        private const val TEXT = "texts"

        fun archiveUri(context: Context, file: File): Uri {
            require(ChatArchive.isArchive(context, file))
            return Uri.Builder().scheme("content").authority(authority(context))
                .appendPath(EXPORT).appendPath(file.name).build()
        }

        fun textPackageUri(context: Context, file: File): Uri {
            require(TextPackage.isPackage(context, file))
            return Uri.Builder().scheme("content").authority(authority(context))
                .appendPath(TEXT).appendPath(file.name).build()
        }

        fun authority(context: Context): String = context.packageName + AUTHORITY_SUFFIX

        fun uriFor(context: Context, file: File): Uri {
            require(StagingFiles.isManaged(StagingArea.dir(context), file)) {
                "不是中转站文件：${file.name}"
            }
            return Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(DIR)
                .appendPath(file.name)
                .build()
        }

        private fun fileFor(context: Context, uri: Uri): File? {
            if (uri.scheme != "content" || uri.authority != authority(context)) return null
            val segments = uri.pathSegments
            if (segments.size != 2) return null
            if (segments[0] == EXPORT) {
                val file = File(ChatArchive.dir(context), segments[1])
                return file.takeIf { ChatArchive.isArchive(context, it) }
            }
            if (segments[0] == TEXT) {
                val file = File(TextPackage.dir(context), segments[1])
                return file.takeIf { TextPackage.isPackage(context, it) }
            }
            if (segments[0] != DIR) return null
            val file = File(StagingArea.dir(context), segments[1])
            return if (StagingFiles.isManaged(StagingArea.dir(context), file)) file else null
        }
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
        val ctx = context ?: return null
        val file = fileFor(ctx, uri) ?: return null
        if (uri.pathSegments.first() == EXPORT) return "application/zip"
        if (uri.pathSegments.first() == TEXT) return "text/plain"
        val extension = file.extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? {
        val ctx = context ?: return null
        val file = fileFor(ctx, uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columns, 1)
        val row = cursor.newRow()
        for (column in columns) {
            when (column) {
                OpenableColumns.DISPLAY_NAME -> row.add(file.name)
                OpenableColumns.SIZE -> row.add(file.length())
                else -> row.add(null)
            }
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: throw FileNotFoundException("没有 context")
        val file = fileFor(ctx, uri) ?: throw FileNotFoundException("未授权的中转站 URI")
        if (mode != "r") throw FileNotFoundException("中转站文件只读")
        if (!file.isFile) throw FileNotFoundException("文件不存在：${file.name}")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("中转站文件不支持 insert")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = throw UnsupportedOperationException("中转站文件不支持 update")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
        throw UnsupportedOperationException("中转站文件不支持 delete")
}
