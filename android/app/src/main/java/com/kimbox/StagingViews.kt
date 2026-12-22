package com.kimbox

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.kimbox.Ui.dp
import java.io.File
import java.util.concurrent.Executors

/** 管理页和上传选择器共用批次入口、正文排版和文件分区。 */
internal object StagingViews {
    private val reader = Executors.newSingleThreadExecutor()

    private fun palette(p: Ui.Palette, wechat: Boolean): Ui.Palette = when {
        !wechat -> p
        p.dark -> p.copy(surface = Color.rgb(30, 62, 48), sub = Color.rgb(162, 205, 179))
        else -> p.copy(surface = Color.rgb(224, 248, 231), sub = Color.rgb(49, 102, 73))
    }

    fun groupRow(
        sheet: Ui.Sheet, group: StagingGroup, files: List<File>,
        selected: Set<File>? = null, selectAll: ((Boolean) -> Unit)? = null,
        open: () -> Unit,
    ) {
        val a = sheet.activity
        val p = palette(sheet.p, group.wechat)
        val count = files.count { selected?.contains(it) == true }
        val summary = "${group.date} · ${files.size} 个文件 · ${Ui.formatSize(StagingArea.totalSize(files))}"
        val trailing = TextView(a).apply { setTextColor(p.sub) }
        fun showCount(n: Int) {
            trailing.text = if (n == 0) "›" else "已选 $n  ›"
            trailing.textSize = if (n == 0) 22f else 13f
        }
        showCount(count)
        val icon = when { group.wechat -> "聊"; group.body != null -> "文"; else -> "▤" }
        val row = Ui.row(a, p, icon, group.title, summary,
            inCard = true, trailingView = trailing, onClick = open)
        if (selectAll != null) {
            val box = CheckBox(a).apply {
                contentDescription = "全选或取消全选${group.title}"
                isChecked = count == files.size
                buttonTintList = ColorStateList.valueOf(p.text)
                setOnCheckedChangeListener { _, checked ->
                    selectAll(checked)
                    showCount(if (checked) files.size else 0)
                }
            }
            val line = LinearLayout(a).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(box)
                addView(row, LinearLayout.LayoutParams(0, -2, 1f))
            }
            sheet.add(Ui.card(a, p, line), 6)
        } else sheet.add(Ui.card(a, p, row), 6)
    }

    fun detail(sheet: Ui.Sheet, group: StagingGroup, files: List<File>, addFile: (File) -> Unit) {
        sheet.maxBodyHeight(0.68f)
        val a = sheet.activity
        val p = sheet.p
        val body = group.body
        val fileLabel = TextView(a).apply {
            text = "文件 · ${files.size}"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.text)
        }
        if (body != null) {
            val link = Ui.button(a, p, "查看文件 (${files.size}) ↓", false) {
                sheet.scrollTo(fileLabel)
            }.apply { textSize = 13f; setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8)) }
            sheet.add(LinearLayout(a).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(a).apply {
                    text = if (group.wechat) "微信聊天记录" else "分享正文"
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(p.text)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(link)
            })
            val preview = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            preview.addView(Ui.footnote(a, p, "正在读取正文…"))
            sheet.add(preview, 6)
            val gallery = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            sheet.add(gallery)
            reader.execute {
                val lines = runCatching {
                    require(StagingFiles.isManaged(StagingArea.dir(a), body))
                    // 正文来自系统 Intent。限制预览读取量，防止外部替换为超大文件。
                    require(body.length() <= 2 * 1024 * 1024)
                    ChatTranscript.parse(body.readText())
                }.getOrNull()
                val pictures = if (group.wechat) runCatching {
                    ChatPictures.inspect(a, group, lines.orEmpty())
                }.getOrNull() else null
                a.runOnUiThread {
                    if (!sheet.dialog.isShowing || a.isDestroyed) return@runOnUiThread
                    preview.removeAllViews()
                    if (lines.isNullOrEmpty()) preview.addView(Ui.footnote(a, p, "无法预览，请查看正文文件"))
                    else render(sheet, preview, lines, group.wechat, pictures, gallery)
                    if (pictures != null && pictures.gallery.isNotEmpty()) {
                        gallery.addView(Ui.footnote(a, p, "图片附件（${pictures.gallery.size}）· 未标明对应消息"),
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = a.dp(14) })
                        val strip = LinearLayout(a)
                        for (file in pictures.gallery) {
                            strip.addView(pictures.preview(sheet, file),
                                LinearLayout.LayoutParams(a.dp(148), a.dp(130)).apply { marginEnd = a.dp(8) })
                        }
                        gallery.addView(HorizontalScrollView(a).apply { addView(strip) })
                    }
                }
            }
        }
        sheet.add(fileLabel, if (body == null) 0 else 18)
        files.forEach(addFile)
    }

    private fun render(
        sheet: Ui.Sheet, preview: LinearLayout, lines: List<ChatLine>, wechat: Boolean,
        pictures: ChatPictures?, gallery: View,
    ) {
        val a = sheet.activity
        val p = palette(sheet.p, wechat)
        fun label(value: String, size: Float, color: Int) = TextView(a).apply {
            text = value
            textSize = size
            setTextColor(color)
        }
        fun append(view: View, margin: Int) {
            preview.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = a.dp(margin) })
        }
        var next = 0
        fun more() {
            val end = minOf(next + 12, lines.size)
            while (next < end) {
                when (val line = lines[next++]) {
                    is ChatLine.Day -> append(label(line.date, 12f, p.sub).apply {
                        gravity = Gravity.CENTER
                    }, 10)
                    is ChatLine.Plain -> append(label(line.text, 14f, p.text).apply {
                        setTextIsSelectable(true)
                        setLineSpacing(a.dp(3).toFloat(), 1f)
                    }, 6)
                    is ChatLine.Message -> {
                        val color = if (wechat) p.sub else if (p.dark) Color.rgb(131, 184, 255) else Color.rgb(33, 92, 161)
                        append(LinearLayout(a).apply {
                            orientation = LinearLayout.VERTICAL
                            background = Ui.rounded(p.surface, a.dp(14).toFloat())
                            setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(12))
                            addView(LinearLayout(a).apply {
                                gravity = Gravity.CENTER_VERTICAL
                                addView(label(line.sender, 13f, color).apply {
                                    setTypeface(typeface, Typeface.BOLD)
                                }, LinearLayout.LayoutParams(0, -2, 1f))
                                addView(label(line.time, 12f, p.sub))
                            })
                            val file = pictures?.inline?.get(line)
                            if (pictures != null && file != null) {
                                val image = pictures.preview(sheet, file)
                                addView(image, LinearLayout.LayoutParams(-1, a.dp(188)).apply { topMargin = a.dp(8) })
                                val caption = if (ChatTranscript.isImageMarker(line.text)) "本组唯一图片" else file.name
                                addView(label("$caption · 点按放大", 12f, p.sub).apply {
                                    setPadding(0, a.dp(6), 0, 0)
                                    setOnClickListener { image.performClick() }
                                })
                            } else if (pictures != null && pictures.gallery.isNotEmpty() &&
                                ChatTranscript.isImageMarker(line.text)) {
                                addView(label("查看本组图片（${pictures.gallery.size}）↓", 15f, color).apply {
                                    setPadding(0, a.dp(8), 0, a.dp(4))
                                    setOnClickListener { sheet.scrollTo(gallery) }
                                })
                            } else {
                                addView(label(line.text, 15f, p.text).apply {
                                    setTextIsSelectable(true)
                                    setPadding(0, a.dp(4), 0, 0)
                                    setLineSpacing(a.dp(3).toFloat(), 1f)
                                })
                            }
                        }, 8)
                    }
                }
            }
            if (next < lines.size) append(Ui.button(a, p, "展开更多记录", false) {
                preview.removeViewAt(preview.childCount - 1)
                more()
            }, 8)
        }
        more()
    }
}
