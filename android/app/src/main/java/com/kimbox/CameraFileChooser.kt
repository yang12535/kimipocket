package com.kimbox

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.kimbox.Ui.dp
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * 接管 `<input type=file>`：先问用户「拍照 / 选择文件」，拍照走系统相机 ACTION_IMAGE_CAPTURE，
 * 照片经 [CameraCaptureProvider] 的受限 content:// URI 交给相机写满整张 JPEG，再交给 WebView 上传。
 *
 * 宿主（MainActivity / RemoteControlActivity）要做的四件事：
 * ```
 * onShowFileChooser: fileChooser?.release(); fileChooser = CameraFileChooser(this, palette, cb)
 *                    .also { it.show(params) }
 * onActivityResult:  if (fileChooser?.onActivityResult(code, resultCode, data) == true) { fileChooser = null; return }
 * onSaveInstanceState / onCreate: saveState(outState) / discardRestored(this, savedInstanceState)
 * onDestroy:         fileChooser?.release(); fileChooser = null
 * ```
 *
 * 不申请 CAMERA 权限（action 交给系统相机，省掉运行时授权），也不引 androidx。
 */
class CameraFileChooser(
    private val activity: Activity,
    private val palette: Ui.Palette,
    private var callback: ValueCallback<Array<Uri>>?,
) {

    companion object {
        private val archiveWorker = Executors.newSingleThreadExecutor()
        /** 两个请求码要避开宿主自己的 42 / 43 / 100 */
        const val REQ_CAMERA = 19280
        const val REQ_FILES = 19281
        private const val SS_PENDING = "com.kimbox.camera.pending"

        /** accept 里常见扩展名到 MIME 的映射，只用于把选择器的类型限制带过去 */
        private val EXT_MIME = mapOf(
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png",
            "gif" to "image/gif", "webp" to "image/webp", "heic" to "image/heic", "heif" to "image/heif",
            "zip" to "application/zip", "pdf" to "application/pdf", "txt" to "text/plain", "csv" to "text/csv",
            "json" to "application/json", "mp4" to "video/mp4", "mov" to "video/quicktime",
        )

        /**
         * Activity 重建（进程被系统杀掉、相机还在前台）时，上次没交付的临时照片没人认领，
         * 在 onCreate 里顺手删掉；只删专用目录里符合条件的文件，别的路径一律不碰。
         */
        @JvmStatic
        fun discardRestored(ctx: Context, state: Bundle?) {
            val path = state?.getString(SS_PENDING) ?: return
            state.remove(SS_PENDING)
            try {
                val f = File(path)
                if (CameraCaptureProvider.isManaged(ctx, f)) f.delete()
            } catch (_: Exception) {
                // 删不掉就留给定期清理
            }
        }
    }

    private var pendingFile: File? = null
    private var pendingUri: Uri? = null
    private var sheet: Ui.Sheet? = null
    @Volatile private var done = false
    private val acceptsZip: Boolean get() = anyType || "zip" in extensions ||
        "application/zip" in mimes || "application/x-zip-compressed" in mimes || "application/*" in mimes
    private val acceptsTxt: Boolean get() = anyType || "txt" in extensions ||
        "text/plain" in mimes || "text/*" in mimes
    private val selection = StagingSelection()

    /** 面板取消或启动失败也会结束选择，不一定产生 onActivityResult。 */
    val isPending: Boolean get() = !done

    // 由 FileChooserParams 解析出来的约束
    private var mimes: List<String> = emptyList()
    private var extensions: Set<String> = emptySet()
    private var anyType = false
    private var multiple = false
    private var allowCamera = false
    private var captureOnly = false

    /** 入口：弹出「拍照 / 选择文件」或在 capture 属性下直接开相机 */
    fun show(params: FileChooserParams) {
        if (done) return
        parse(params)
        val app = activity.applicationContext
        archiveWorker.execute { runCatching { ChatArchive.purge(app) } }
        archiveWorker.execute { runCatching { TextPackage.purge(app) } }
        try {
            CameraCaptureProvider.purge(activity)
        } catch (_: Exception) {
            // 清理失败不影响选择
        }
        when {
            captureOnly -> startCamera()
            // 中转站有文件时也要给用户入口；否则保持原来的「直接开系统选择器」行为
            allowCamera || eligibleStagedFiles().isNotEmpty() -> showChoiceSheet()
            else -> startFilePicker()
        }
    }

    /** 返回 true 表示这个 requestCode 归本类管 */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        when (requestCode) {
            REQ_CAMERA -> onCameraResult(resultCode)
            REQ_FILES -> if (resultCode == Activity.RESULT_OK) {
                deliver(collectUris(data))
            } else {
                finish(null)
            }
            else -> return false
        }
        return true
    }

    /** 用户/宿主主动取消：释放 callback，删掉还没交付的临时照片 */
    fun cancel() {
        dismissSheet()
        discardPending()
        finish(null)
    }

    /** Activity 销毁时调用：关掉面板、清掉未交付的照片，并结束这次 file chooser */
    fun release() {
        dismissSheet()
        discardPending()
        finish(null)
    }

    fun saveState(outState: Bundle) {
        val pending = pendingFile
        if (pending != null) outState.putString(SS_PENDING, pending.absolutePath)
        else outState.remove(SS_PENDING)
    }

    // ── 意图构造 ────────────────────────────────────────────

    private fun parse(params: FileChooserParams) {
        val accepts = params.acceptTypes.orEmpty()
            .flatMap { it.split(',') }
            .map { it.substringBefore(';').trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        // 先把 accept 归一到 MIME：.jpg/.jpeg 之类别名才有机会被后面的相机判断认出
        anyType = accepts.isEmpty() || accepts.contains("*/*")
        extensions = accepts.filter { it.startsWith(".") && it.length > 1 }
            .map { it.substring(1) }.toSet()
        mimes = mutableListOf<String>().apply {
            for (a in accepts) {
                when {
                    a.contains('/') -> add(a)
                    a.startsWith(".") && a.length > 1 -> EXT_MIME[a.substring(1)]?.let { add(it) }
                }
            }
        }.distinct()
        multiple = params.mode == FileChooserParams.MODE_OPEN_MULTIPLE
        // 相机只会产出 JPEG：accept 不限类型，或归一后含 image/*、image/jpeg 时才让「拍照」出现
        allowCamera = anyType || mimes.any { it == "image/*" || it == "image/jpeg" }
        captureOnly = params.isCaptureEnabled && allowCamera
    }

    private fun showChoiceSheet() {
        val imageOnly = !anyType && mimes.isNotEmpty() &&
            mimes.all { it == "image/*" || it.startsWith("image/") }
        val staged = eligibleStagedFiles()
        val canCamera = allowCamera && hasCameraApp()
        val subtitle = when {
            staged.isNotEmpty() && canCamera -> "拍照、从手机选择，或使用文件中转站"
            staged.isNotEmpty() -> "从手机选择，或使用文件中转站"
            canCamera -> "拍照会直接上传整张照片，也可以从手机上选文件"
            else -> "从手机上选择文件"
        }
        val s = Ui.Sheet(
            activity, palette,
            if (imageOnly) "发送图片" else "添加文件",
            subtitle,
        )
        if (canCamera) {
            s.add(Ui.row(
                a = activity, p = palette, icon = "◉", title = "拍照",
                subtitle = "用系统相机拍一张", trailing = null,
                onClick = { dismissSheet(); startCamera() },
            ))
        }
        if (staged.isNotEmpty()) {
            val entryRadius = activity.dp(14).toFloat()
            val entryBg = if (palette.dark) Color.rgb(34, 61, 44)
                else Color.rgb(235, 247, 238)
            val entryLine = if (palette.dark) Color.rgb(62, 108, 76)
                else Color.rgb(179, 222, 190)
            val entrySecondary = if (palette.dark) Color.rgb(205, 230, 213)
                else Color.rgb(64, 105, 77)
            val entryAction = if (palette.dark) Color.rgb(146, 224, 172)
                else Color.rgb(22, 101, 52)
            val entryBgDrawable = Ui.rounded(entryBg, entryRadius, entryLine, activity.dp(1))
            val entryMask = Ui.rounded(Color.WHITE, entryRadius)
            val entryPressed = if (palette.dark) Color.argb(40, 255, 255, 255)
                else Color.argb(24, 0, 0, 0)
            val entryCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = activity.dp(68)
                setPadding(activity.dp(12), activity.dp(12), activity.dp(12), activity.dp(12))
                background = RippleDrawable(
                    ColorStateList.valueOf(entryPressed),
                    entryBgDrawable,
                    entryMask,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { dismissSheet(); showStagingPicker() }
            }
            val entryIcon = TextView(activity).apply {
                text = "↑"
                textSize = 19f
                gravity = Gravity.CENTER
                setTextColor(palette.text)
                background = Ui.rounded(
                    if (palette.dark) palette.surface else Color.WHITE,
                    activity.dp(12).toFloat(),
                )
            }
            entryCard.addView(entryIcon, LinearLayout.LayoutParams(
                activity.dp(40), activity.dp(40)
            ))
            val entryTexts = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(activity.dp(12), 0, 0, 0)
            }
            entryTexts.addView(TextView(activity).apply {
                text = "文件中转站"
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.text)
                setLineSpacing(0f, 1.15f)
            })
            entryTexts.addView(TextView(activity).apply {
                text = resources.getString(R.string.staging_available, staged.size, Ui.formatSize(StagingArea.totalSize(staged)))
                textSize = 12.5f
                setTextColor(entrySecondary)
                setPadding(0, activity.dp(2), 0, 0)
                setLineSpacing(0f, 1.2f)
            })
            entryTexts.addView(TextView(activity).apply {
                text = "从中转站选择 ›"
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(entryAction)
                setPadding(0, activity.dp(2), 0, 0)
            })
            entryCard.addView(entryTexts, LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ))
            s.add(entryCard, topMarginDp = 6)
        }
        s.add(Ui.row(
            a = activity, p = palette, icon = "▤", title = "选择文件",
            subtitle = if (multiple) "可多选" else null, trailing = null,
            onClick = { dismissSheet(); startFilePicker() },
        ), topMarginDp = 6)
        s.addFooter(Ui.buttonRow(activity,
            Ui.button(activity, palette, "取消", primary = false,
                onClick = { dismissSheet(); finish(null) })))
        // 返回键 / 点面板外 = 取消，必须把 callback 结束掉，否则网页的输入框一直转圈
        s.dialog.setOnCancelListener { finish(null) }
        s.dialog.setOnDismissListener { if (sheet === s) sheet = null }
        sheet = s
        try {
            s.show()
        } catch (_: Exception) {
            // Activity 已经不可见时弹不出来（BadToken 等），直接按取消处理
            dismissSheet()
            finish(null)
        }
    }

    /**
     * 中转站选文件：单文件直接点选；输入框允许多选时用勾选 + 「上传 (N)」。
     * 交付的是 StagingProvider 的 content:// URI，后续完全走 WebView 原有的附件上传流程。
     */
    private fun showStagingPicker(request: StagingGroup? = null) {
        if (done || activity.isFinishing || activity.isDestroyed) return
        val staged = stagedFiles()
        val renderSnapshots = StagingFiles.snapshot(staged).associateBy { it.file.absolutePath }
        val stagingDir = StagingArea.dir(activity)
        val prunedCount = selection.prune(stagingDir)
        val groups = StagingGroups.list(activity, staged)
        val detail = request?.let { old -> groups.find { it.id == old.id } }
        // 只有完整导入且一个成员未少的多文件组才可整组 ZIP/TXT；单文件或残缺组只提供符合 accept 的散件。
        val packable = if (acceptsZip) groups.filter {
            it.wechat && it.body != null && it.completeBatch && it.files.size > 1
        } else emptyList()
        // 组内全部为 .txt 的纯文本组：整组选齐可安全合并为一个 TXT，不会漏掉图片等二进制附件。
        val textPackable = if (acceptsTxt) groups.filter { group ->
            !group.wechat && group.body != null && group.files.size > 1 && group.completeBatch &&
                group.files.all(TextPackage::isTextFile)
        } else emptyList()
        val packableFiles = packable.flatMap { it.files }.toSet()
        val eligible = staged.filter { it in packableFiles || matchesAccept(it) }.toSet()
        val canPack = detail != null && detail in packable
        val canPackText = detail != null && detail in textPackable
        fun packages() = packable.filter { group -> group.files.all { it in selection } }
        fun textPackages() = textPackable.filter { group -> group.files.all { it in selection } }
        fun trimSelection() {
            // 限定格式的输入框只可接收整个 ZIP 或符合 accept 的散件。
            selection.retainOnly(eligible + packages().flatMap { it.files } + textPackages().flatMap { it.files })
        }
        trimSelection()
        if (prunedCount > 0) toast("部分已选文件已变化，已取消勾选")
        fun reloadPicker(message: String? = null) {
            dismissSheet()
            showStagingPicker()
            if (message != null) toast(message)
        }
        val s = Ui.Sheet(
            activity, palette, detail?.title ?: "文件中转站",
            when {
                canPack && multiple -> "选齐整组会打包成一个 ZIP，也可单独选文件"
                canPack -> "可上传整组 ZIP，或点选单个文件直接上传"
                detail != null && detail.wechat && !acceptsZip -> "此处不支持 ZIP，请单独选择文件"
                canPackText && multiple -> "选齐纯文本会合并打包成一个 TXT，也可单独选文件"
                canPackText -> "可将纯文本整组打包为 1 个 TXT 上传"
                detail != null -> "${detail.date} · ${if (multiple) "可多选" else "点选一个文件上传"}"
                packable.isNotEmpty() && multiple -> "勾选整组微信记录可打包为 ZIP，点标题可选单个文件"
                textPackable.isNotEmpty() && multiple -> "勾选纯文本组可打包为 1 个 TXT，点标题可单选"
                !acceptsZip && groups.any { it.wechat } -> "此处不支持 ZIP，请点开微信记录选择单个文件"
                groups.none { it.grouped } -> if (multiple) "选择要上传的文件（可多选）" else "点选一个文件上传"
                multiple -> "勾选整组，或点标题查看并选择文件"
                else -> "点开记录选择文件，或直接点选单个文件"
            },
        )
        s.maxBodyHeight(0.65f)
        if (!anyType && mimes.isNotEmpty()) {
            s.add(Ui.footnote(activity, palette, "仅显示当前输入框允许的文件类型"), 2)
        }
        fun back() {
            dismissSheet()
            if (detail == null) finish(null) else showStagingPicker()
        }
        val stagingRadius = activity.dp(14).toFloat()
        val upload = Ui.button(activity, palette, "上传", primary = true) {
            if (selection.isNotEmpty) {
                val files = selection.files
                deliverStaged(files, packages(), textPackages(), selection.snapshotMapFor(files))
            }
        }
        upload.minimumHeight = activity.dp(48)

        val selectionCard = TextView(activity).apply {
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.text)
            setLineSpacing(0f, 1.15f)
            background = Ui.rounded(palette.surface, stagingRadius)
            setPadding(activity.dp(12), activity.dp(9), activity.dp(12), activity.dp(9))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        fun refreshUpload() {
            val unsupported = !acceptsZip && groups.any { group ->
                group.wechat && group.files.size > 1 && selection.containsAll(group.files)
            }
            upload.isEnabled = selection.isNotEmpty && !unsupported
            val archives = packages()
            val texts = textPackages()
            val packCount = archives.size + texts.size
            val count = selection.size - (archives + texts).sumOf { it.files.size } + packCount
            upload.contentDescription = when {
                unsupported -> "暂不能上传，整组需支持 ZIP"
                selection.isEmpty -> "上传，尚未选择文件"
                packCount == 0 -> "上传 $count 项"
                texts.isEmpty() && count == 1 -> "上传 1 个 ZIP"
                texts.isEmpty() && count == archives.size -> "上传 $count 个 ZIP"
                texts.isEmpty() -> "上传 $count 项，含 ${archives.size} 个 ZIP"
                archives.isEmpty() && texts.size == 1 && count == 1 -> "上传 1 个 TXT"
                archives.isEmpty() && count == texts.size -> "上传 $count 个 TXT"
                else -> "上传 $count 项（含 $packCount 个打包文件）"
            }
            upload.alpha = if (upload.isEnabled) 1f else 0.55f
            selectionCard.visibility = if (selection.isEmpty) View.GONE else View.VISIBLE
            selectionCard.setTextColor(if (unsupported && !palette.dark) Color.rgb(174, 35, 35)
                else if (unsupported) palette.danger else palette.text)
            selectionCard.text = when {
                unsupported -> "不支持整组 ZIP，请取消勾选组内的部分文件"
                packCount == 0 -> "已选 $count 个文件"
                texts.isEmpty() && count > archives.size ->
                    "已选 $count 项 · ${archives.size} 个 ZIP 和 ${count - archives.size} 个文件"
                texts.isEmpty() && count == 1 -> "已选 1 个 ZIP"
                texts.isEmpty() -> "已选 $count 个 ZIP"
                archives.isEmpty() && texts.size == 1 && count == 1 -> "已选 1 个 TXT（合并 ${texts.single().files.size} 段文本）"
                archives.isEmpty() && count == texts.size -> "已选 $count 个 TXT"
                archives.isEmpty() -> "已选 $count 项，含 ${texts.size} 个 TXT"
                else -> "已选 $count 项（含 ${archives.size} 个 ZIP、${texts.size} 个 TXT）"
            }
        }

        fun addFile(file: File, titleOverride: String? = null) {
            val size = Ui.formatSize(file.length())
            val title = titleOverride ?: file.name
            if (multiple) {
                val fileRow = Ui.checkRow(activity, palette, title, size, file in selection, true) { checked ->
                    if (checked) {
                        if (!selection.select(listOf(file), renderSnapshots, stagingDir)) {
                            reloadPicker("文件已变化，请重新勾选")
                            return@checkRow
                        }
                    } else {
                        selection.deselect(listOf(file))
                        trimSelection()
                    }
                    refreshUpload()
                }
                fileRow.minimumHeight = activity.dp(56)
                val fileCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = Ui.rounded(palette.surface, stagingRadius)
                    clipToOutline = true
                    setPadding(activity.dp(8), activity.dp(2), activity.dp(4), activity.dp(2))
                    addView(fileRow, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                }
                s.add(fileCard, 6)
            } else {
                val filePressed = if (palette.dark) Color.argb(40, 255, 255, 255)
                    else Color.argb(24, 0, 0, 0)
                val fileCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = activity.dp(60)
                    setPadding(activity.dp(14), activity.dp(10), activity.dp(12), activity.dp(10))
                    background = RippleDrawable(
                        ColorStateList.valueOf(filePressed),
                        Ui.rounded(palette.surface, stagingRadius),
                        Ui.rounded(Color.WHITE, stagingRadius),
                    )
                    clipToOutline = true
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { deliverStaged(listOf(file), expectedSnapshots = renderSnapshots) }
                }
                fileCard.addView(TextView(activity).apply {
                    text = "▤"
                    textSize = 17f
                    gravity = Gravity.CENTER
                    setTextColor(palette.text)
                    background = Ui.rounded(
                        if (palette.dark) Color.rgb(58, 58, 64) else Color.WHITE,
                        activity.dp(10).toFloat(),
                    )
                }, LinearLayout.LayoutParams(
                    activity.dp(38), activity.dp(38)
                ))
                val fileTexts = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(activity.dp(12), 0, activity.dp(8), 0)
                }
                fileTexts.addView(TextView(activity).apply {
                    text = title
                    textSize = 15.5f
                    setTextColor(palette.text)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setLineSpacing(0f, 1.15f)
                })
                fileTexts.addView(TextView(activity).apply {
                    text = size
                    textSize = 12.5f
                    setTextColor(palette.sub)
                    setPadding(0, activity.dp(2), 0, 0)
                })
                fileCard.addView(fileTexts, LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ))
                s.add(fileCard, 6)
            }
        }

        if (detail != null) {
            if (canPack) {
                val wholeGroupButton = Ui.button(activity, palette,
                    if (multiple) "选择整组（ZIP）" else "整组上传 ZIP", false) {
                    if (multiple) {
                        if (selection.select(detail.files, renderSnapshots, stagingDir)) {
                            back()
                        } else {
                            reloadPicker("文件已变化，请重新选择")
                        }
                    } else deliverStaged(detail.files, listOf(detail), expectedSnapshots = renderSnapshots)
                }
                wholeGroupButton.minimumHeight = activity.dp(48)
                s.add(wholeGroupButton, 4)
            }
            if (canPackText) {
                val wholeTextButton = Ui.button(activity, palette,
                    if (multiple) "选择整组（打包为 TXT）" else "整组打包为 TXT 上传", false) {
                    if (multiple) {
                        if (selection.select(detail.files, renderSnapshots, stagingDir)) {
                            back()
                        } else {
                            reloadPicker("文件已变化，请重新选择")
                        }
                    } else deliverStaged(detail.files, emptyList(), listOf(detail), renderSnapshots)
                }
                wholeTextButton.minimumHeight = activity.dp(48)
                s.add(wholeTextButton, 4)
            }
            StagingViews.detail(s, detail, detail.files.filter { it in eligible }, ::addFile)
        } else {
            for (group in groups) {
                // 单段纯文本分享在列表里直接点一下即可作为 .txt 上传，不必再进详情页找文件。
                if (group.files.size == 1 && group.body != null && !group.wechat) {
                    val single = group.files.single()
                    if (single in eligible) {
                        addFile(single, group.title)
                        continue
                    }
                }
                val files = if (group in packable || group in textPackable) group.files
                    else group.files.filter { it in eligible }
                if (files.isEmpty()) continue
                if (!group.grouped) {
                    addFile(files.single())
                    continue
                }
                val canZipGroup = group in packable
                val toggle: ((Boolean) -> Unit)? = if (!multiple || (group.wechat && !canZipGroup)) null else toggle@{ checked ->
                    if (checked) {
                        if (!selection.select(files, renderSnapshots, stagingDir)) {
                            reloadPicker("文件已变化，请重新选择")
                            return@toggle
                        }
                    } else {
                        selection.deselect(files)
                    }
                    refreshUpload()
                }
                StagingViews.groupRow(s, group, files, selection.files.toSet(), toggle) {
                    dismissSheet()
                    showStagingPicker(group)
                }
            }
        }
        val close = Ui.button(activity, palette, if (detail == null) "取消" else "返回", false, ::back)
        close.minimumHeight = activity.dp(48)
        refreshUpload()
        if (multiple) {
            s.addFooter(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(selectionCard, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = activity.dp(10)
                })
                addView(Ui.buttonRow(activity, close, upload))
            })
        } else s.addFooter(close)
        s.dialog.setOnCancelListener { if (sheet === s) back() }
        s.dialog.setOnDismissListener { if (sheet === s) sheet = null }
        sheet = s
        try {
            s.show()
        } catch (_: Exception) {
            dismissSheet()
            finish(null)
        }
    }

    private fun stagedFiles(): List<File> = try {
        StagingArea.list(activity)
    } catch (_: Exception) {
        emptyList()
    }

    private fun eligibleStagedFiles(): List<File> {
        val all = stagedFiles()
        if (anyType) return all
        val zipPackFiles = if (acceptsZip) {
            StagingGroups.list(activity, all).filter {
                it.wechat && it.body != null && it.completeBatch && it.files.size > 1
            }.flatMap { it.files }.toSet()
        } else emptySet()
        return all.filter { it in zipPackFiles || matchesAccept(it) }
    }

    private fun matchesAccept(file: File): Boolean {
        if (anyType) return true
        val extension = file.extension.lowercase()
        if (extensions.contains(extension)) return true
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: return false
        return mimes.any { accepted ->
            accepted == mime || (accepted.endsWith("/*") && mime.startsWith(accepted.dropLast(1)))
        }
    }

    /** 交付中转站文件（纯文本组打包为 TXT、微信整组打包为 ZIP、散件原样交付）；失败留在面板里让用户重选 */
    private fun deliverStaged(
        files: List<File>,
        archives: List<StagingGroup> = emptyList(),
        textArchives: List<StagingGroup> = emptyList(),
        expectedSnapshots: Map<String, StagingFileSnapshot>? = null,
    ) {
        if (files.isEmpty() || done) return
        val stagingDir = StagingArea.dir(activity)
        val snapshotsByPath = expectedSnapshots ?: StagingFiles.snapshot(files).associateBy { it.file.absolutePath }
        val sourcesIntact = files.all { file ->
            val snap = snapshotsByPath[file.absolutePath]
            snap != null && StagingFiles.isManaged(stagingDir, file) && StagingFiles.matchesSnapshot(file, snap)
        }
        if (!sourcesIntact) {
            toast("所选文件已变化，请重新选择")
            selection.clear()
            dismissSheet()
            showStagingPicker()
            return
        }
        if (archives.isNotEmpty() || textArchives.isNotEmpty()) {
            packAndDeliver(files, archives, textArchives, snapshotsByPath)
            return
        }
        if (files.any { !matchesAccept(it) }) {
            toast("所选文件不符合当前格式要求，请重新选择")
            selection.clear()
            dismissSheet()
            showStagingPicker()
            return
        }
        val uris = files.mapNotNull { StagingArea.uriFor(activity, it) }
        if (uris.size != files.size || uris.isEmpty()) {
            toast("部分文件已不存在，请重新选择")
            selection.clear()
            dismissSheet()
            showStagingPicker()
            return
        }
        dismissSheet()
        finish(uris.toTypedArray())
    }

    /** 在工作线程生成临时包，取消或任一组失败都不交付零散附件。 */
    private fun packAndDeliver(
        files: List<File>,
        archives: List<StagingGroup>,
        textArchives: List<StagingGroup>,
        snapshotsByPath: Map<String, StagingFileSnapshot>,
    ) {
        val app = activity.applicationContext
        dismissSheet()
        val packingRadius = activity.dp(14).toFloat()
        val packingBg = if (palette.dark) Color.rgb(34, 61, 44)
            else Color.rgb(235, 247, 238)
        val packingLine = if (palette.dark) Color.rgb(62, 108, 76)
            else Color.rgb(179, 222, 190)
        val packingNote = if (palette.dark) Color.rgb(205, 230, 213)
            else Color.rgb(64, 105, 77)
        val packingAccent = if (palette.dark) Color.rgb(146, 224, 172)
            else Color.rgb(7, 153, 86)
        val progressTitle = when {
            textArchives.isEmpty() -> "正在打包微信记录"
            archives.isEmpty() -> "正在生成 TXT"
            else -> "正在打包"
        }
        val progress = Ui.Sheet(activity, palette, progressTitle,
            when {
                textArchives.isEmpty() -> "文件中转站 · 每组 1 个 ZIP"
                archives.isEmpty() -> "文件中转站 · 文本组打包为 1 个 TXT"
                else -> "文件中转站 · 每组 1 个 ZIP / TXT"
            })
        val packingCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.rounded(packingBg, packingRadius, packingLine, activity.dp(1))
            setPadding(activity.dp(14), activity.dp(14), activity.dp(14), activity.dp(14))
            addView(ProgressBar(activity, null, android.R.attr.progressBarStyleSmall).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(packingAccent)
            }, LinearLayout.LayoutParams(
                activity.dp(28), activity.dp(28)
            ))
            addView(TextView(activity).apply {
                text = if (textArchives.isEmpty()) resources.getString(R.string.staging_packing)
                    else if (archives.isEmpty()) "正在生成 TXT" else "正在生成 ZIP / TXT"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.text)
                gravity = Gravity.CENTER_HORIZONTAL
                setLineSpacing(0f, 1.15f)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(10) })
            addView(TextView(activity).apply {
                text = if (textArchives.isEmpty()) resources.getString(R.string.staging_packing_hint)
                    else "合并所选纯文本为一个 TXT 文件，请稍候。\n完成前可点下方取消。"
                textSize = 13f
                setTextColor(packingNote)
                gravity = Gravity.CENTER_HORIZONTAL
                setLineSpacing(0f, 1.2f)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(6) })
        }
        progress.add(packingCard)
        val cancelButton = Ui.button(activity, palette, "取消", false) { cancel() }
        cancelButton.minimumHeight = activity.dp(48)
        progress.addFooter(cancelButton)
        progress.dialog.setOnCancelListener { cancel() }
        sheet = progress
        try {
            progress.show()
        } catch (_: Exception) {
            cancel()
            return
        }
        archiveWorker.execute {
            val created = mutableListOf<File>()
            val result = runCatching {
                val byFile = archives.flatMap { g -> g.files.map { it to g } }.toMap()
                val textByFile = textArchives.flatMap { g -> g.files.map { it to g } }.toMap()
                val packed = mutableSetOf<String>()
                val textPacked = mutableSetOf<String>()
                files.mapNotNull { file ->
                    val group = byFile[file]
                    val textGroup = textByFile[file]
                    when {
                        group != null -> when {
                            !packed.add(group.id) -> null
                            else -> {
                                val zip = ChatArchive.create(
                                    app, group,
                                    expectedSnapshots = group.files.map { snapshotsByPath.getValue(it.absolutePath) },
                                ) { done }
                                created.add(zip)
                                StagingProvider.archiveUri(app, zip)
                            }
                        }
                        textGroup != null -> when {
                            !textPacked.add(textGroup.id) -> null
                            else -> {
                                val ordered = textGroup.textPackFiles()
                                val txt = TextPackage.create(
                                    app, ordered,
                                    expectedSnapshots = ordered.map { snapshotsByPath.getValue(it.absolutePath) },
                                    expectedGroupId = textGroup.id,
                                    expectedBody = textGroup.body,
                                ) { done }
                                created.add(txt)
                                StagingProvider.textPackageUri(app, txt)
                            }
                        }
                        else -> {
                            require(matchesAccept(file))
                            val snap = snapshotsByPath[file.absolutePath]
                            if (snap == null || !StagingFiles.matchesSnapshot(file, snap)) {
                                throw IOException("文件已变化")
                            }
                            StagingProvider.uriFor(app, file)
                        }
                    }
                }.toTypedArray()
            }
            activity.runOnUiThread {
                val stopped = done || activity.isFinishing || activity.isDestroyed
                if (stopped || result.isFailure) created.forEach { it.delete() }
                dismissSheet()
                when {
                    stopped -> finish(null)
                    result.isSuccess -> finish(result.getOrThrow())
                    else -> {
                        val error = result.exceptionOrNull()
                        toast(when {
                            error is StagingTooLargeException -> "超过 ${Ui.formatSize(error.limit)} 上限，请分次上传"
                            error is TextEncodingException -> "所选文本不是 UTF-8 编码，请单独上传散件"
                            error is StagingNoSpaceException || (error != null && StagingFiles.isNoSpace(error)) -> "空间不足，未上传"
                            else -> "打包失败或文件已变化，请重新选择"
                        })
                        selection.clear()
                        dismissSheet()
                        showStagingPicker()
                    }
                }
            }
        }
    }

    private fun startCamera() {
        val file = try {
            CameraCaptureProvider.newPhotoFile(activity)
        } catch (e: IOException) {
            toast("无法创建临时照片：${e.message}")
            finish(null)
            return
        }
        val uri = CameraCaptureProvider.uriFor(activity, file)
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            // EXTRA_OUTPUT 里的 URI 不算 intent 的 data，必须靠 ClipData 才能拿到一次性写授权
            clipData = ClipData.newRawUri("photo", uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pendingFile = file
        pendingUri = uri
        try {
            activity.startActivityForResult(intent, REQ_CAMERA)
        } catch (e: ActivityNotFoundException) {
            discardPending()
            toast("没有可用的相机应用，改为选择文件")
            startFilePicker()
        } catch (e: Exception) {
            discardPending()
            toast("无法打开相机：${e.message}")
            finish(null)
        }
    }

    private fun startFilePicker() {
        if (!openPicker(Intent.ACTION_OPEN_DOCUMENT) && !openPicker(Intent.ACTION_GET_CONTENT)) {
            toast("没有文件选择器")
            finish(null)
        }
    }

    private fun openPicker(action: String): Boolean {
        // anyType 时用 */*；其余情况带上归一后的 MIME 限制
        val types: List<String> = if (anyType) emptyList() else mimes
        val intent = Intent(action).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (types.size == 1) types[0] else "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        return try {
            activity.startActivityForResult(intent, REQ_FILES)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    // ── 结果处理 ────────────────────────────────────────────

    private fun onCameraResult(resultCode: Int) {
        val file = pendingFile
        val uri = pendingUri
        pendingFile = null
        pendingUri = null
        // 相机已经结束，撤掉它的写/读授权；自家读不看授权，WebView 后面照常能读到
        if (uri != null) CameraCaptureProvider.revokeGrants(activity, uri)
        if (resultCode != Activity.RESULT_OK) {
            file?.delete()
            finish(null)
            return
        }
        if (file == null || !file.isFile || file.length() == 0L) {
            file?.delete()
            toast("拍照没有成功：相机没有写入照片")
            finish(null)
            return
        }
        // 临时照片保留到 WebView 读完为止，回收交给 CameraCaptureProvider.purge
        finish(arrayOf(CameraCaptureProvider.uriFor(activity, file)))
    }

    private fun collectUris(data: Intent?): List<Uri> {
        if (data == null) return emptyList()
        val out = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { out.add(it) }
        } else {
            data.data?.let { out.add(it) }
        }
        if (!multiple && out.size > 1) return listOf(out[0])
        return out
    }

    private fun deliver(uris: List<Uri>) {
        if (uris.isEmpty()) finish(null) else finish(uris.toTypedArray())
    }

    /** 只会生效一次；之后任何迟到的结果都不会二次回调 WebView */
    private fun finish(result: Array<Uri>?) {
        if (done) return
        done = true
        val cb = callback
        callback = null
        if (cb != null) {
            try {
                cb.onReceiveValue(result)
            } catch (_: Exception) {
                // WebView 已经丢掉这次选择（页面跳走等），忽略
            }
        }
    }

    private fun discardPending() {
        val file = pendingFile
        val uri = pendingUri
        pendingFile = null
        pendingUri = null
        if (uri != null) CameraCaptureProvider.revokeGrants(activity, uri)
        file?.delete()
    }

    private fun dismissSheet() {
        val s = sheet ?: return
        sheet = null
        try {
            s.dismiss()
        } catch (_: Exception) {
            // 已经关掉了
        }
    }

    private fun hasCameraApp(): Boolean = try {
        activity.packageManager.resolveActivity(
            Intent(MediaStore.ACTION_IMAGE_CAPTURE),
            PackageManager.MATCH_DEFAULT_ONLY,
        ) != null
    } catch (_: Exception) {
        false
    }

    private fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }
}
