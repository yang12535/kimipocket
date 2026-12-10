package com.kimbox

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 系统分享接收页：把其他 App 分享来的文件复制到「文件中转站」，复制完成即结束。
 *
 * 只保存，不自动选会话、不自动上传、不把内容交给模型；也不申请任何存储权限。
 * 来源 App 的临时 `content://` 授权只在这里、复制期间有效，不持久化 URI。
 *
 * 每个文件都先写隐藏临时文件再原子落位；取消时回滚本次已完成的文件，
 * 空间不足/来源失效/写入中断都会给出明确提示，不会留下看起来可用的半截文件。
 */
class ShareReceiveActivity : Activity() {

    companion object {
        private const val MAX_FILES = 200
        private const val PROGRESS_MAX = 1000
        private const val PROGRESS_INTERVAL_MS = 80L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val cancelRequested = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private var busy = false
    private var palette: Ui.Palette = Ui.LIGHT

    private var sheet: Ui.Sheet? = null
    private var statusText: TextView? = null
    private var detailText: TextView? = null
    private var progressBar: ProgressBar? = null
    private var lastProgressPost = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = if (isSystemDark()) Ui.DARK else Ui.LIGHT

        val uris = collectStreamUris(intent)
        if (uris.isEmpty()) {
            toast("没有收到可保存的文件")
            finish()
            return
        }
        if (uris.size > MAX_FILES) {
            toast("一次最多保存 $MAX_FILES 个文件")
            finish()
            return
        }

        val sheet = Ui.Sheet(
            this, palette, "保存到文件中转站",
            "文件只保存在本机，不会自动发送给 Kimi",
        )
        val status = TextView(this).apply {
            text = "准备保存 ${uris.size} 个文件…"
            textSize = 14f
            setTextColor(palette.text)
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = PROGRESS_MAX
            progressTintList = ColorStateList.valueOf(palette.accent)
            indeterminateTintList = ColorStateList.valueOf(palette.accent)
        }
        val detail = TextView(this).apply {
            text = ""
            textSize = 12.5f
            setTextColor(palette.sub)
        }
        sheet.add(status, topMarginDp = 8)
        sheet.add(bar, topMarginDp = 12)
        sheet.add(detail, topMarginDp = 6)
        sheet.addFooter(Ui.button(this, palette, "取消", primary = false) { requestCancel() })
        sheet.dialog.setCanceledOnTouchOutside(false)
        sheet.dialog.setOnCancelListener { requestCancel() }
        sheet.dialog.setOnDismissListener { if (this.sheet === sheet) this.sheet = null }
        this.sheet = sheet
        statusText = status
        detailText = detail
        progressBar = bar
        try {
            sheet.show()
        } catch (_: Exception) {
            toast("无法显示保存进度")
            finish()
            return
        }
        busy = true
        Thread { importAll(uris) }.start()
    }

    private fun importAll(uris: List<Uri>) {
        val results = mutableListOf<StagingImportResult>()
        val created = mutableListOf<File>()
        var cancelled = false
        for ((index, uri) in uris.withIndex()) {
            if (shouldStop()) {
                cancelled = true
                break
            }
            postStatus("正在保存 ${index + 1}/${uris.size}")
            val result = try {
                StagingArea.importUri(
                    this, uri,
                    isCancelled = { shouldStop() },
                    onProgress = { copied, total -> postProgress(copied, total) },
                )
            } catch (e: Exception) {
                StagingImportResult.Failure("文件 ${index + 1}", "保存失败：${e.message?.take(120) ?: "未知错误"}")
            }
            when (result) {
                is StagingImportResult.Success -> {
                    created.add(result.file)
                    results.add(result)
                }
                is StagingImportResult.Failure -> results.add(result)
                StagingImportResult.Cancelled -> {
                    cancelled = true
                    break
                }
            }
        }

        // 最后一个文件完成后没有下一轮循环；落位期间收到取消也必须回滚整批文件。
        if (shouldStop()) cancelled = true
        var leftovers = 0
        if (cancelled) {
            leftovers = rollback(created)
        }
        handler.post {
            // 工作线程检查完成后、这个回调执行前仍可能收到取消或销毁。
            // 主线程事件不会交错：这里若看到取消，先回滚；否则本次保存就在这里提交完成。
            if (!cancelled && shouldStop()) {
                Thread {
                    val lateLeftovers = rollback(created)
                    handler.post { finishImport(results, true, lateLeftovers) }
                }.start()
            } else {
                finishImport(results, cancelled, leftovers)
            }
        }
    }

    private fun rollback(created: List<File>): Int {
        var leftovers = 0
        // 取消/页面销毁：本次分享已经完成的文件也回滚，避免用户以为什么都没保存
        for (file in created) {
            val deleted = StagingArea.delete(this, file)
            if (!deleted && file.exists()) leftovers++
        }
        return leftovers
    }

    private fun finishImport(results: List<StagingImportResult>, cancelled: Boolean, leftovers: Int) {
        if (isFinishing || isDestroyed) return
        busy = false
        sheet?.dismiss()
        sheet = null
        statusText = null
        detailText = null
        progressBar = null

        if (cancelled) {
            val message = if (leftovers > 0) "已取消，但有 $leftovers 个文件仍留在中转站"
            else "已取消本次保存"
            toast(message)
            finish()
            return
        }

        val succeeded = results.filterIsInstance<StagingImportResult.Success>()
        val failed = results.filterIsInstance<StagingImportResult.Failure>()
        if (failed.isEmpty()) {
            val bytes = succeeded.sumOf { it.file.length() }
            toast("已存入文件中转站：${succeeded.size} 个文件（${Ui.formatSize(bytes)}）")
            finish()
            return
        }

        val message = buildString {
            if (succeeded.isNotEmpty()) append("已保存 ${succeeded.size} 个文件。\n\n")
            append("以下文件未保存：\n")
            failed.take(8).forEach { append("• ${it.name.take(80)}：${it.reason}\n") }
            if (failed.size > 8) append("…另有 ${failed.size - 8} 个未列出\n")
            if (succeeded.isEmpty()) append("\n中转站原有内容未改变。")
        }.trim()
        AlertDialog.Builder(this)
            .setTitle(if (succeeded.isEmpty()) "未能保存文件" else "部分文件未保存")
            .setMessage(message)
            .setPositiveButton("知道了") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun shouldStop(): Boolean =
        cancelRequested.get() || stopped.get() || isFinishing || isDestroyed

    private fun postStatus(text: String) {
        handler.post {
            if (!isFinishing && !isDestroyed) statusText?.text = text
        }
    }

    private fun postProgress(copied: Long, total: Long?) {
        val now = SystemClock.uptimeMillis()
        if (now - lastProgressPost < PROGRESS_INTERVAL_MS && (total == null || copied < total)) return
        lastProgressPost = now
        handler.post {
            if (isFinishing || isDestroyed) return@post
            val bar = progressBar ?: return@post
            if (total != null && total > 0) {
                bar.isIndeterminate = false
                bar.progress = ((copied.coerceAtMost(total) * PROGRESS_MAX) / total).toInt()
                detailText?.text = "${Ui.formatSize(copied)} / ${Ui.formatSize(total)}"
            } else {
                bar.isIndeterminate = true
                detailText?.text = "已保存 ${Ui.formatSize(copied)}"
            }
        }
    }

    private fun requestCancel() {
        cancelRequested.set(true)
        statusText?.text = "正在取消…"
        detailText?.text = "本次分享已完成的文件也会一并清理"
        progressBar?.isIndeterminate = true
        if (!busy) finish()
    }

    private fun collectStreamUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val out = LinkedHashSet<Uri>()
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { out.add(it) }
        }
        @Suppress("DEPRECATION")
        try {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { out.add(it) }
        } catch (_: Exception) {
            // 个别 App 会把 EXTRA_STREAM 放成非 Parcelable 类型，忽略即可
        }
        @Suppress("DEPRECATION")
        try {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach { out.add(it) }
        } catch (_: Exception) {
            // 同上：单文件分享时这里会类型不符
        }
        return out.toList()
    }

    private fun isSystemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (busy) requestCancel() else finish()
    }

    override fun onDestroy() {
        stopped.set(true)
        sheet = null
        statusText = null
        detailText = null
        progressBar = null
        super.onDestroy()
    }
}
