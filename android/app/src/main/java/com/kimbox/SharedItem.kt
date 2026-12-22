package com.kimbox

import android.content.Intent
import android.net.Uri
import android.text.Html

/** 一次系统分享最多生成一份正文，附件仍按 URI 去重。 */
internal sealed class SharedItem {
    class Attachment(val uri: Uri) : SharedItem()
    class Body(val text: String) : SharedItem() {
        // 不把邮件主题、联系人或聊天内容放进文件名。重名由中转站自动编号。
        val name = "分享正文.txt"
    }

    companion object {
        fun collect(intent: Intent): List<SharedItem> {
            val uris = linkedSetOf<Uri>()
            val clipText = mutableListOf<String>()
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    val item = clip.getItemAt(i) ?: continue
                    item.uri?.let { uris.add(it) }
                    // 不用 coerceToText，避免把附件 URI 当成正文或额外打开来源流。
                    val text = item.text?.toString()?.takeIf { it.isNotBlank() }
                        ?: item.htmlText?.let { fromHtml(it) }
                    if (!text.isNullOrBlank()) clipText.add(text)
                }
            }
            val extras = try { intent.extras } catch (_: Exception) { null }
            @Suppress("DEPRECATION")
            fun extra(key: String): Any? = try { extras?.get(key) } catch (_: Exception) { null }

            values(extra(Intent.EXTRA_STREAM)).filterIsInstanceTo(uris)
            // 部分来源只调用 setDataAndType。
            intent.data?.let { uris.add(it) }

            val body = shareBody(extra(Intent.EXTRA_TEXT), extra(Intent.EXTRA_HTML_TEXT), clipText, ::fromHtml)
            return buildList {
                if (body != null) add(Body(body))
                uris.forEach { add(Attachment(it)) }
            }
        }

        private fun fromHtml(html: String): String = try {
            Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString()
        } catch (_: Exception) {
            html
        }
    }
}

// 邮件发送即使使用 SEND_MULTIPLE，也可能只附一段正文。
private fun values(value: Any?): List<*> = when (value) {
    is List<*> -> value
    is Array<*> -> value.asList()
    else -> listOf(value)
}

internal fun shareBody(
    plain: Any?,
    html: Any?,
    clipText: List<String>,
    fromHtml: (String) -> String,
): String? {
    val texts = values(plain)
    val alternatives = values(html)
    val parts = mutableListOf<String>()
    for (i in 0 until maxOf(texts.size, alternatives.size)) {
        val text = (texts.getOrNull(i) as? CharSequence)?.toString()?.takeIf { it.isNotBlank() }
            ?: (alternatives.getOrNull(i) as? CharSequence)?.let { fromHtml(it.toString()) }
        if (!text.isNullOrBlank()) parts.add(text)
    }
    // Android 会把 extras 镜像到 ClipData。只排除跨来源的副本，保留聊天内重复的消息。
    val mirrored = parts.toHashSet()
    parts.addAll(clipText.filterNot { it in mirrored })
    return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
}
