package com.kimbox

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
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

    private fun cardBorder(p: Ui.Palette, tinted: Boolean): Int = if (!tinted) p.divider else
        Color.argb(
            if (p.dark) 88 else 68,
            Color.red(p.sub),
            Color.green(p.sub),
            Color.blue(p.sub),
        )

    private fun feedbackRipple(p: Ui.Palette, radius: Float): RippleDrawable {
        val pressed = if (p.dark) Color.argb(40, 255, 255, 255) else Color.argb(24, 0, 0, 0)
        return RippleDrawable(
            ColorStateList.valueOf(pressed),
            null,
            Ui.rounded(Color.WHITE, radius),
        )
    }

    private fun actionButton(
        a: Activity, p: Ui.Palette, label: String, onClick: () -> Unit,
    ): TextView = Ui.button(a, p, label, false, onClick).apply {
        minimumHeight = a.dp(48)
        gravity = Gravity.CENTER
        setLineSpacing(a.dp(2).toFloat(), 1f)
        setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
    }

    private fun useStackedLayout(a: Activity, maxWidthDp: Int, maxFontScale: Float): Boolean {
        val config = a.resources.configuration
        return config.screenWidthDp <= maxWidthDp || config.fontScale > maxFontScale
    }

    fun groupRow(
        sheet: Ui.Sheet, group: StagingGroup, files: List<File>,
        selected: Set<File>? = null, selectAll: ((Boolean) -> Unit)? = null,
        open: () -> Unit,
    ) {
        val a = sheet.activity
        val p = palette(sheet.p, group.wechat)
        val count = files.count { selected?.contains(it) == true }
        val sizeText = Ui.formatSize(StagingArea.totalSize(files))
        val selectedBadge = TextView(a).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.bg)
            background = Ui.rounded(p.text, a.dp(12).toFloat())
            setPadding(a.dp(9), a.dp(3), a.dp(9), a.dp(4))
            setLineSpacing(a.dp(2).toFloat(), 1f)
        }
        fun showCount(n: Int) {
            selectedBadge.text = a.resources.getString(R.string.staging_selected, n)
            selectedBadge.visibility = if (n > 0) View.VISIBLE else View.GONE
        }
        showCount(count)

        val modeLabel = TextView(a).apply {
            text = when {
                group.wechat -> "微信聊天"
                group.body != null -> "分享正文"
                else -> "文件组"
            }
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.sub)
            background = Ui.rounded(p.bg, a.dp(12).toFloat())
            setPadding(a.dp(8), a.dp(3), a.dp(8), a.dp(4))
            setLineSpacing(a.dp(2).toFloat(), 1f)
        }
        val title = TextView(a).apply {
            text = group.title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.text)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(a.dp(2).toFloat(), 1.08f)
        }
        val meta = TextView(a).apply {
            text = resources.getString(R.string.staging_group_info, group.date, files.size, sizeText)
            textSize = 12.5f
            setTextColor(p.sub)
            setLineSpacing(a.dp(2).toFloat(), 1.05f)
        }
        val textColumn = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(a).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(modeLabel, LinearLayout.LayoutParams(-2, -2))
                addView(selectedBadge, LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = a.dp(6)
                })
            })
            addView(title, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = a.dp(6) })
            addView(meta, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = a.dp(5) })
        }
        val chevron = TextView(a).apply {
            text = "›"
            textSize = 22f
            setTextColor(p.sub)
            gravity = Gravity.CENTER
            minimumWidth = a.dp(20)
            setPadding(a.dp(4), 0, 0, 0)
        }
        val openArea = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = a.dp(88)
            setPadding(a.dp(12), a.dp(11), a.dp(10), a.dp(11))
            background = feedbackRipple(p, 0f)
            isClickable = true
            isFocusable = true
            setOnClickListener { open() }
        }
        openArea.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        openArea.addView(chevron, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = a.dp(6) })

        val border = maxOf(1, a.dp(1))
        val card = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            minimumHeight = a.dp(88)
            background = Ui.rounded(p.surface, a.dp(14).toFloat(), cardBorder(p, group.wechat), border)
            clipToOutline = true
            setPadding(border, border, border, border)
        }
        if (selectAll != null) {
            val indicator = TextView(a).apply {
                gravity = Gravity.CENTER
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val box = CheckBox(a).apply {
                isChecked = count == files.size
                buttonDrawable = null
                setPadding(0, 0, 0, 0)
                minimumWidth = 0
                minimumHeight = 0
                background = feedbackRipple(p, 0f)
            }
            fun paintIndicator(n: Int) {
                val all = box.isChecked
                val partial = !all && n > 0 && n < files.size
                indicator.text = when {
                    all -> "✓"
                    partial -> "–"
                    else -> ""
                }
                indicator.setTextColor(if (all) p.bg else p.text)
                indicator.background = Ui.rounded(
                    if (all) p.text else p.bg,
                    a.dp(6).toFloat(),
                    if (all || partial) p.text else p.sub,
                    maxOf(1, a.dp(1)),
                )
                box.contentDescription =
                    "${if (all) "取消全选" else "全选"}${group.title}，已选 $n 个，共 ${files.size} 个"
            }
            paintIndicator(count)
            box.setOnCheckedChangeListener { _, checked ->
                selectAll(checked)
                val n = if (checked) files.size else 0
                showCount(n)
                paintIndicator(n)
            }
            val selectWidth = a.dp(48)
            val selectZone = FrameLayout(a).apply {
                addView(indicator, FrameLayout.LayoutParams(a.dp(24), a.dp(24), Gravity.CENTER))
                addView(View(a).apply { setBackgroundColor(p.divider) },
                    FrameLayout.LayoutParams(
                        maxOf(1, a.dp(1) / 2),
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        Gravity.END,
                    ))
                addView(box, FrameLayout.LayoutParams(selectWidth, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            card.addView(selectZone, LinearLayout.LayoutParams(selectWidth, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        card.addView(openArea, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        sheet.add(card, 6)
    }

    fun detail(sheet: Ui.Sheet, group: StagingGroup, files: List<File>, addFile: (File) -> Unit) {
        sheet.maxBodyHeight(0.68f)
        val a = sheet.activity
        val p = sheet.p
        val gp = palette(p, group.wechat)
        val body = group.body
        val fileLabel = TextView(a).apply {
            text = resources.getString(R.string.staging_file_count, files.size)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.text)
            setLineSpacing(a.dp(2).toFloat(), 1f)
            setPadding(0, a.dp(2), 0, a.dp(2))
        }
        if (body != null) {
            val link = actionButton(a, gp, "查看文件 (${files.size}) ↓") {
                sheet.scrollTo(fileLabel)
            }.apply { textSize = 14f }
            val heading = TextView(a).apply {
                text = if (group.wechat) "微信聊天记录" else "分享正文"
                textSize = 15.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(p.text)
                setLineSpacing(a.dp(2).toFloat(), 1f)
            }
            val stacked = useStackedLayout(a, 340, 1.15f)
            val header = LinearLayout(a).apply {
                orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
            }
            if (stacked) {
                header.addView(heading, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                header.addView(link, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = a.dp(8) })
            } else {
                header.addView(heading, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ))
                header.addView(link, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = a.dp(10) })
            }
            sheet.add(header)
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
                    val rawText = body.readText(Charsets.UTF_8)
                    if (group.wechat) ChatTranscript.parse(rawText) else listOf(ChatLine.Plain(rawText))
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
                        gallery.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12))
                        gallery.background = Ui.rounded(
                            gp.surface,
                            a.dp(14).toFloat(),
                            cardBorder(gp, group.wechat),
                            maxOf(1, a.dp(1)),
                        )
                        (gallery.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                            lp.topMargin = a.dp(14)
                            gallery.layoutParams = lp
                        }
                        gallery.addView(TextView(a).apply {
                            text = resources.getString(R.string.staging_gallery, pictures.gallery.size)
                            textSize = 14f
                            setTypeface(typeface, Typeface.BOLD)
                            setTextColor(gp.text)
                            setLineSpacing(a.dp(2).toFloat(), 1f)
                        }, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ))
                        gallery.addView(TextView(a).apply {
                            text = "无法确定对应消息，点按图片可放大"
                            textSize = 12f
                            setTextColor(gp.sub)
                            setPadding(0, a.dp(2), 0, a.dp(10))
                            setLineSpacing(a.dp(2).toFloat(), 1f)
                        }, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ))
                        val strip = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
                        for (file in pictures.gallery) {
                            strip.addView(pictures.preview(sheet, file),
                                LinearLayout.LayoutParams(a.dp(156), a.dp(140)).apply { marginEnd = a.dp(10) })
                        }
                        gallery.addView(HorizontalScrollView(a).apply {
                            isHorizontalScrollBarEnabled = false
                            addView(strip)
                        }, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ))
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
        fun dayChip(value: String) = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(label(value, 12f, p.sub).apply {
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                setLineSpacing(a.dp(2).toFloat(), 1f)
                setPadding(a.dp(10), a.dp(5), a.dp(10), a.dp(5))
                background = Ui.rounded(
                    p.surface,
                    a.dp(12).toFloat(),
                    if (wechat) cardBorder(p, true) else null,
                    if (wechat) maxOf(1, a.dp(1)) else 0,
                )
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        fun messageHeader(sender: String, time: String): View {
            val senderColor = if (wechat) p.sub else p.text
            val stacked = useStackedLayout(a, 340, 1.3f)
            val box = LinearLayout(a).apply {
                orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
            }
            val senderView = label(sender, 14f, senderColor).apply {
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(a.dp(2).toFloat(), 1f)
            }
            val timeView = label(time, 12f, p.sub).apply {
                maxLines = 2
                setLineSpacing(a.dp(2).toFloat(), 1f)
            }
            if (stacked) {
                box.addView(senderView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                box.addView(timeView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = a.dp(2) })
            } else {
                box.addView(senderView, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ))
                box.addView(timeView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = a.dp(10) })
            }
            return box
        }
        var next = 0
        fun more() {
            val end = minOf(next + 12, lines.size)
            while (next < end) {
                when (val line = lines[next++]) {
                    is ChatLine.Day -> append(dayChip(line.date), 12)
                    is ChatLine.Plain -> append(label(line.text, 15f, p.text).apply {
                        setTextIsSelectable(true)
                        setLineSpacing(a.dp(4).toFloat(), 1.1f)
                        setPadding(a.dp(2), a.dp(2), a.dp(2), 0)
                    }, 8)
                    is ChatLine.Message -> {
                        append(LinearLayout(a).apply {
                            orientation = LinearLayout.VERTICAL
                            background = Ui.rounded(
                                p.surface,
                                a.dp(14).toFloat(),
                                cardBorder(p, wechat),
                                maxOf(1, a.dp(1)),
                            )
                            setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
                            addView(messageHeader(line.sender, line.time), LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ))
                            val file = pictures?.inline?.get(line)
                            if (pictures != null && file != null) {
                                val image = pictures.preview(sheet, file)
                                val frame = FrameLayout(a).apply {
                                    background = Ui.rounded(p.bg, a.dp(12).toFloat())
                                    clipToOutline = true
                                    addView(image, FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    ))
                                }
                                addView(frame, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, a.dp(188)
                                ).apply { topMargin = a.dp(8) })
                                val caption = if (ChatTranscript.isImageMarker(line.text)) "本组唯一图片" else file.name
                                addView(label("$caption · 点按放大", 12f, p.sub).apply {
                                    maxLines = 4
                                    ellipsize = TextUtils.TruncateAt.END
                                    setLineSpacing(a.dp(2).toFloat(), 1f)
                                    gravity = Gravity.CENTER_VERTICAL
                                    minimumHeight = a.dp(48)
                                    setPadding(a.dp(2), a.dp(6), a.dp(2), a.dp(4))
                                    background = feedbackRipple(p, a.dp(12).toFloat())
                                    setOnClickListener { image.performClick() }
                                }, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { topMargin = a.dp(4) })
                            } else if (pictures != null && pictures.gallery.isNotEmpty() &&
                                ChatTranscript.isImageMarker(line.text)) {
                                val jump = actionButton(
                                    a,
                                    p.copy(surface = p.bg),
                                    "查看其他图片 (${pictures.gallery.size}) ↓",
                                ) {
                                    sheet.scrollTo(gallery)
                                }.apply {
                                    textSize = 14f
                                    setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8))
                                }
                                addView(jump, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { topMargin = a.dp(10) })
                            } else {
                                addView(label(line.text, 15f, if (line.bodyMissing) p.sub else p.text).apply {
                                    setTextIsSelectable(true)
                                    setPadding(0, a.dp(6), 0, 0)
                                    setLineSpacing(a.dp(4).toFloat(), 1.1f)
                                }, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                                ))
                            }
                        }, 8)
                    }
                }
            }
            if (next < lines.size) append(actionButton(a, p, "展开更多记录") {
                preview.removeViewAt(preview.childCount - 1)
                more()
            }, 10)
        }
        more()
    }
}
