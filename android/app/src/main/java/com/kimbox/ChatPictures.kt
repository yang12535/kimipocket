package com.kimbox

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.kimbox.Ui.dp
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.sqrt

/** 仅解码本批次的本地附件。聊天正文中的 URL 和路径不能触发读取。 */
internal class ChatPictures private constructor(
    private val root: File,
    private val sources: Map<File, StagingFileSnapshot>,
    val inline: Map<ChatLine.Message, File>,
) {
    companion object {
        private val decoder = Executors.newSingleThreadExecutor()

        /** 工作线程只读图像头，无扩展名的微信附件也能识别。 */
        fun inspect(context: Context, group: StagingGroup, lines: List<ChatLine>): ChatPictures {
            val root = StagingArea.dir(context)
            val files = StagingGroups.list(context, group.files).firstOrNull { it.id == group.id }?.files.orEmpty()
            val images = StagingFiles.snapshot(files.filter { it != group.body }).filter { source ->
                runCatching {
                    if (!StagingFiles.isManaged(root, source.file)) return@runCatching false
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(source.file.path, opts)
                    opts.outWidth > 0 && opts.outHeight > 0
                }.getOrDefault(false)
            }.associateBy { it.file }
            val names = images.keys.associateWith { group.sourceNames[it] ?: it.name }
            return ChatPictures(root, images, ChatTranscript.inlineImages(lines, names))
        }
    }

    val gallery = sources.keys - inline.values.toSet()
    // 限制整页缩略图的总像素数。同一图片在多条消息中重复出现时共享位图。
    private val edge = minOf(720, sqrt(3_000_000.0 / sources.size.coerceAtLeast(1)).toInt())
    private val thumbnails = mutableMapOf<File, Bitmap>()

    private fun decode(file: File, limit: Int): Bitmap? {
        val source = sources.getValue(file)
        if (!StagingFiles.isManaged(root, file) || !StagingFiles.matchesSnapshot(file, source)) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        val longest = maxOf(opts.outWidth, opts.outHeight)
        if (longest <= 0) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 1
        while (longest / opts.inSampleSize > limit) opts.inSampleSize *= 2
        val bitmap = BitmapFactory.decodeFile(file.path, opts) ?: return null
        val orientation = runCatching {
            ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        }.getOrDefault(1)
        val transform = Matrix().apply {
            when (orientation) {
                2 -> setScale(-1f, 1f)
                3 -> setRotate(180f)
                4 -> setScale(1f, -1f)
                5 -> { setRotate(90f); postScale(-1f, 1f) }
                6 -> setRotate(90f)
                7 -> { setRotate(270f); postScale(-1f, 1f) }
                8 -> setRotate(270f)
                else -> return bitmap
            }
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
    }

    fun preview(sheet: Ui.Sheet, file: File, large: Boolean = false): View {
        val a = sheet.activity
        val frame = FrameLayout(a)
        val status = TextView(a).apply {
            text = "正在加载图片…"
            gravity = Gravity.CENTER
            setTextColor(if (large) Color.WHITE else sheet.p.sub)
            textSize = 13f
        }
        frame.addView(status, FrameLayout.LayoutParams(-1, -1))
        val picture = object : ImageView(a) {
            @Volatile private var detached = false
            private var requested = false

            override fun onDetachedFromWindow() {
                detached = true
                super.onDetachedFromWindow()
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (requested) return
                requested = true
                decoder.execute {
                    if (detached) return@execute
                    val bitmap = runCatching {
                        if (large) decode(file, 2048)
                        else thumbnails[file] ?: decode(file, edge)?.also { thumbnails[file] = it }
                    }.getOrNull()
                    a.runOnUiThread {
                        if (!isAttachedToWindow || a.isDestroyed) return@runOnUiThread
                        if (bitmap == null) status.text = "无法预览图片"
                        else {
                            status.visibility = View.GONE
                            setImageBitmap(bitmap)
                            if (!large) frame.setOnClickListener { enlarge(sheet, file) }
                        }
                    }
                }
            }
        }
        picture.scaleType = ImageView.ScaleType.FIT_CENTER
        frame.addView(picture, FrameLayout.LayoutParams(-1, -1))
        frame.contentDescription = if (large) "关闭大图" else "查看大图，${file.name}"
        if (!large) {
            frame.background = Ui.rounded(sheet.p.bg, a.dp(10).toFloat())
            frame.clipToOutline = true
        }
        return frame
    }

    private fun enlarge(sheet: Ui.Sheet, file: File) {
        val a = sheet.activity
        if (a.isFinishing || a.isDestroyed || !sheet.dialog.isShowing) return
        val dialog = Dialog(a, android.R.style.Theme_Black_NoTitleBar)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = preview(sheet, file, large = true)
        view.setOnClickListener { dialog.dismiss() }
        dialog.setContentView(view)
        val owner = sheet.body
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = dialog.dismiss()
        }
        owner.addOnAttachStateChangeListener(listener)
        dialog.setOnDismissListener { owner.removeOnAttachStateChangeListener(listener) }
        dialog.show()
    }
}
