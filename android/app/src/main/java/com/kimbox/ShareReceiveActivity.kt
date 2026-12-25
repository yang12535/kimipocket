package com.kimbox

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.kimbox.Ui.dp
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 系统分享接收页。文件先完整写入隐藏批次，只有整批结束才在主线程一次性公开。
 * 取消/Home/页面销毁会立即关闭来源流并 finish；即使来源 read 永久阻塞，也没有可见的半截文件。
 */
class ShareReceiveActivity : Activity() {

    companion object {
        private const val MAX_FILES = 200
        private const val PROGRESS_MAX = 1000
        private const val PROGRESS_INTERVAL_MS = 80L
        private const val CANCEL_CLEANUP_TIMEOUT_MS = 5_000L
        private const val SS_IMPORT_STARTED = "com.kimbox.share.import_started"
        // 一个坏 Provider 永久阻塞时不能靠反复分享制造无限条工作线程。
        private val importExecutor = Executors.newSingleThreadExecutor()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val cancelRequested = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val source = AtomicReference<InputStream?>(null)
    private val batchId = UUID.randomUUID().toString()
    @Volatile private var busy = false
    @Volatile private var completed = false
    private var importStarted = false
    private var palette: Ui.Palette = Ui.LIGHT
    internal var importTimeouts: StagingTimeouts = StagingTimeouts()

    private var sheet: Ui.Sheet? = null
    private var statusText: TextView? = null
    private var detailText: TextView? = null
    private var progressBar: ProgressBar? = null
    private var lastProgressPost = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = if (isSystemDark()) Ui.DARK else Ui.LIGHT
        // 配置重建或进程恢复不能用原 SEND Intent 再导入一遍。已公开的子集留给用户检查。
        if (savedInstanceState?.getBoolean(SS_IMPORT_STARTED) == true) {
            toast("上次保存已中断，请检查中转站后重新分享")
            finish()
            return
        }

        val p = palette
        val sheet = Ui.Sheet(
            this, p, "保存到文件中转站",
            "文件先存本机，不会自动发送给 Kimi",
        )
        sheet.maxBodyHeight(0.6f)
        val progressCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = Ui.rounded(p.surface, dp(14).toFloat(), p.divider, dp(1))
        }
        val status = TextView(this).apply {
            text = "正在读取分享内容…"
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(p.text)
            setLineSpacing(dp(2).toFloat(), 1f)
            setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE)
        }
        progressCard.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = PROGRESS_MAX
            progressTintList = ColorStateList.valueOf(p.accent)
            indeterminateTintList = ColorStateList.valueOf(p.accent)
            minimumHeight = dp(6)
        }
        progressCard.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(8)
        ).apply { topMargin = dp(12) })
        val detail = TextView(this).apply {
            textSize = 12.5f
            setTextColor(p.sub)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(7), 0, 0)
        }
        progressCard.addView(detail, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) })
        sheet.add(progressCard, topMarginDp = 10)
        sheet.add(TextView(this).apply {
            text = resources.getString(R.string.staging_limits)
            textSize = 12f
            setTextColor(p.sub)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(11))
            background = Ui.rounded(p.surface, dp(12).toFloat())
        }, topMarginDp = 10)
        sheet.add(TextView(this).apply {
            text = if (Build.VERSION.SDK_INT < 28) {
                "Android 8 请在本机对话中使用文件中转站。"
            } else {
                "保存完成后，可在对话添加文件时选择「文件中转站」。"
            }
            textSize = 12f
            setTextColor(p.sub)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(4), dp(10), dp(4), 0)
        }, topMarginDp = 0)
        val cancel = Ui.button(this, p, "取消", primary = false) { requestCancel() }
        cancel.minimumHeight = dp(48)
        sheet.addFooter(cancel)
        sheet.dialog.setCanceledOnTouchOutside(false)
        // 返回键和按钮都走同一条立即退出路径，不允许框关了透明 Activity 还留着。
        sheet.dialog.setOnCancelListener { requestCancel() }
        sheet.dialog.setOnDismissListener { if (this.sheet === sheet) this.sheet = null }
        this.sheet = sheet
        statusText = status
        detailText = detail
        progressBar = bar
        busy = true
        try {
            sheet.show()
        } catch (_: Exception) {
            busy = false
            toast("无法显示保存进度")
            finish()
            return
        }
        importStarted = true
        val share = intent
        importExecutor.execute {
            StagingArea.maintain(applicationContext, force = true)
            importAll(share)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(SS_IMPORT_STARTED, importStarted)
        super.onSaveInstanceState(outState)
    }

    private fun importAll(share: Intent) {
        if (shouldStop()) return
        // 富文本转换也放在工作线程，避免长聊天记录阻塞取消操作。
        val items = try {
            SharedItem.collect(share)
        } catch (_: Exception) {
            rejectShare("无法读取分享内容")
            return
        }
        if (items.isEmpty()) {
            rejectShare("没有收到可保存的文件或文字")
            return
        }
        if (items.size > MAX_FILES) {
            rejectShare("一次最多保存 $MAX_FILES 个文件，分享正文计为一个文件")
            return
        }
        val subject = runCatching { share.getStringExtra(Intent.EXTRA_SUBJECT) }.getOrNull()
        val wechat = ChatTranscript.isWeChatExport(share.type, subject,
            (items.firstOrNull() as? SharedItem.Body)?.text)
        var body: File? = null
        val pending = mutableListOf<StagingImportResult.Success>()
        val failed = mutableListOf<StagingImportResult.Failure>()
        val app = applicationContext
        for ((index, item) in items.withIndex()) {
            if (shouldStop()) break
            postStatus("正在保存 ${index + 1}/${items.size}")
            val pendingBytes = pending.sumOf { it.file.length() }
            val existingBytes = try {
                StagingArea.occupiedBytes(app, excludeBatchId = batchId)
            } catch (_: Exception) {
                StagingFiles.MAX_TOTAL_BYTES
            }
            val remaining = (StagingFiles.MAX_TOTAL_BYTES - existingBytes - pendingBytes).coerceAtLeast(0L)
            val result = try {
                StagingArea.importItem(
                    app, item,
                    isCancelled = { shouldStop() },
                    onProgress = { copied, total -> postProgress(copied, total) },
                    totalRemainingBytes = remaining,
                    batchId = batchId,
                    timeouts = importTimeouts,
                    onSourceOpened = { opened ->
                        source.set(opened)
                        if (shouldStop()) closeSource()
                    },
                )
            } catch (e: Exception) {
                StagingImportResult.Failure("文件 ${index + 1}", "保存失败：${e.message?.take(120) ?: "未知错误"}")
            } finally {
                source.set(null)
            }
            when (result) {
                is StagingImportResult.Success -> {
                    pending.add(result)
                    if (item is SharedItem.Body) body = result.file
                }
                is StagingImportResult.Failure -> failed.add(result)
                StagingImportResult.Cancelled -> break
            }
        }

        if (shouldStop()) {
            cleanupBatch()
            return
        }
        handler.post {
            if (shouldStop()) {
                cleanupBatch()
            } else {
                publishBatch(pending, failed, body, subject, wechat)
            }
        }
    }

    /** 公开只发生在主线程：取消事件不会和一批文件的提交交叉执行。 */
    private fun publishBatch(
        pending: List<StagingImportResult.Success>,
        failed: List<StagingImportResult.Failure>,
        body: File?,
        subject: String?,
        wechat: Boolean,
    ) {
        val saved = mutableListOf<File>()
        val failures = failed.toMutableList()
        try {
            val existing = StagingArea.occupiedBytes(this, excludeBatchId = batchId)
            if (existing + pending.sumOf { it.file.length() } > StagingFiles.MAX_TOTAL_BYTES) {
                throw StagingTooLargeException(StagingFiles.MAX_TOTAL_BYTES)
            }
            var publishedBody: File? = null
            for (item in pending) {
                saved.add(StagingFiles.publishPending(StagingArea.dir(this), item.file, item.desiredName))
                if (item.file == body) publishedBody = saved.last()
            }
            StagingGroups.record(this, batchId, saved, publishedBody, subject, wechat,
                pending.map { it.desiredName }, complete = failures.isEmpty())
        } catch (e: Exception) {
            for (file in saved) StagingArea.delete(this, file)
            cleanupBatch()
            saved.clear()
            failures.add(StagingImportResult.Failure("本批文件", "保存失败：${e.message?.take(120) ?: "无法落位"}"))
        }
        finishImport(saved, failures)
    }

    private fun finishImport(saved: List<File>, failed: List<StagingImportResult.Failure>) {
        if (completed || isDestroyed) return
        busy = false
        completed = true
        dismissSheet()

        if (failed.isEmpty()) {
            val bytes = saved.sumOf { it.length() }
            toast("已存入文件中转站：${saved.size} 个文件（${Ui.formatSize(bytes)}）")
            finish()
            return
        }

        val p = palette
        val summary = if (saved.isEmpty()) "中转站原有内容未改变。"
            else "已保存 ${saved.size} 个文件，另有 ${failed.size} 个未保存。"
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(8))
            setBackgroundColor(p.bg)
            addView(TextView(this@ShareReceiveActivity).apply {
                text = summary
                textSize = 14f
                setTextColor(p.text)
                setPadding(0, dp(4), 0, dp(12))
            })
            failed.take(8).forEachIndexed { index, file ->
                if (index > 0) addView(View(this@ShareReceiveActivity).apply {
                    setBackgroundColor(p.divider)
                }, LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)))
                addView(TextView(this@ShareReceiveActivity).apply {
                    text = file.name.take(80)
                    textSize = 14f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(p.text)
                    setPadding(0, dp(10), 0, dp(3))
                })
                addView(TextView(this@ShareReceiveActivity).apply {
                    text = file.reason
                    textSize = 13f
                    setTextColor(if (p.dark) p.danger else android.graphics.Color.rgb(174, 35, 35))
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, 0, 0, dp(10))
                })
            }
            if (failed.size > 8) addView(Ui.footnote(this@ShareReceiveActivity, p,
                "另有 ${failed.size - 8} 个未列出"))
        }
        AlertDialog.Builder(this)
            .setTitle(if (saved.isEmpty()) "未能保存文件" else "部分文件未保存")
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setPositiveButton("知道了") { _, _ -> finish() }
            .setCancelable(true)
            .setOnCancelListener { finish() }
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
        if (completed) {
            finish()
            return
        }
        if (!cancelRequested.compareAndSet(false, true)) return
        statusText?.text = "正在取消…"
        closeSource()
        cleanupBatch()
        scheduleCleanup()
        toast("已取消；本次隐藏暂存不会加入中转站")
        // 不等阻塞 read、close、fsync 或 rollback，先撤掉透明页面，后台做可重入清理。
        busy = false
        finish()
    }

    private fun closeSource() {
        val input = source.getAndSet(null) ?: return
        Thread {
            try { input.close() } catch (_: Exception) { }
        }.start()
    }

    private fun cleanupBatch() {
        val dir = StagingArea.dir(applicationContext)
        Thread { StagingFiles.deleteBatch(dir, batchId) }.start()
    }

    private fun scheduleCleanup() {
        val dir = StagingArea.dir(applicationContext)
        handler.postDelayed({ StagingFiles.deleteBatch(dir, batchId) }, CANCEL_CLEANUP_TIMEOUT_MS)
    }

    private fun rejectShare(message: String) {
        handler.post {
            if (shouldStop()) return@post
            busy = false
            completed = true
            dismissSheet()
            toast(message)
            finish()
        }
    }

    private fun isSystemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (completed) finish() else requestCancel()
    }

    override fun onStop() {
        super.onStop()
        if (busy && !completed) requestCancel()
    }

    override fun onDestroy() {
        stopped.set(true)
        if (!completed) {
            cancelRequested.set(true)
            closeSource()
            cleanupBatch()
            scheduleCleanup()
        }
        dismissSheet()
        statusText = null
        detailText = null
        progressBar = null
        super.onDestroy()
    }

    private fun dismissSheet() {
        val current = sheet ?: return
        sheet = null
        current.dialog.setOnCancelListener(null)
        current.dialog.setOnDismissListener(null)
        try { current.dismiss() } catch (_: Exception) { }
    }
}
