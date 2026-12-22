package com.kimbox

internal sealed class ChatLine {
    class Day(val date: String) : ChatLine()
    class Message(val sender: String, val time: String, val text: String) : ChatLine()
    class Plain(val text: String) : ChatLine()
}

/** 微信「邮件发送」按日期分隔，昵称和时间同一行，正文可跨段。只解析展示副本。 */
internal object ChatTranscript {
    private val day = Regex("""[—–-]{2,}\s*(\d{4}[-/.]\d{1,2}[-/.]\d{1,2})\s*[—–-]{2,}""")
    private const val TIME = """(?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d)?"""
    private val senderFirst = Regex("""(.{1,100}?)\s+($TIME)""")
    private val timeFirst = Regex("""($TIME)\s+(.{1,100})""")

    // 只关联显式文件名，不能据附件顺序猜测 [图片] 是谁发送的。
    private val fileMarker = Regex("""\[(?:文件|图片|视频|File|Image|Video)[:：]\s*([^\r\n]{1,300})]""",
        RegexOption.IGNORE_CASE)

    private val mailHint = Regex("""\s*[(（]请在附件中查看[)）]$""")
    private val sizeHint = Regex("""\s*[(（]\d+(?:\.\d+)?\s*[KMGT]?B[)）]$""", RegexOption.IGNORE_CASE)
    private val appMarker = Regex("""\[应用消息[:：]\s*[^\r\n]{1,300}[(（]请在附件中查看[)）]]""")

    fun isAppAttachment(text: String) = appMarker.matches(text.trim())

    fun isFileMarker(text: String) = fileMarker.matches(text.trim()) || isImageMarker(text)

    fun <T> attachment(text: String, names: Map<String, T>): T? {
        val label = fileMarker.matchEntire(text.trim())?.groupValues?.get(1)?.trim() ?: return null
        // 优先完整原名，微信「邮件发送」还可能给文件名追加括号提示。
        if (label in names) return names[label]
        val name = label.replace(mailHint, "").trimEnd()
        if (name in names) return names[name]
        return names[name.replace(sizeHint, "")]
    }

    private val imageMarker = Regex("""\[(?:图片|圖片|Image|Photo)]""", RegexOption.IGNORE_CASE)

    fun isImageMarker(text: String) = imageMarker.matches(text.trim())

    /** 仅用于界面展示。无文件名时只提示本组唯一图片，不把推测写入导出记录。 */
    fun <T> inlineImages(lines: List<ChatLine>, images: Map<T, String>): Map<ChatLine.Message, T> {
        val unique = images.keys.groupBy { images.getValue(it) }
            .filterValues { it.size == 1 }.mapValues { it.value.single() }
        val messages = lines.filterIsInstance<ChatLine.Message>()
        val linked = mutableMapOf<ChatLine.Message, T>()
        for (line in messages) attachment(line.text, unique)?.let { linked[line] = it }
        if (linked.isEmpty() && images.size == 1) {
            messages.singleOrNull { isImageMarker(it.text) }?.let { linked[it] = images.keys.single() }
        }
        return linked
    }

    fun isChatTitle(title: String): Boolean =
        "聊天记录" in title || "聊天記錄" in title || title.contains("chat history", ignoreCase = true)

    // “邮件发送”同时携带正文和附件。不能把所有邮件或所有带正文的分享都当作微信。
    fun isWeChatExport(mime: String?, subject: String?, body: String?): Boolean {
        if (body.isNullOrBlank()) return false
        val mail = mime?.substringBefore(';')?.trim().equals("message/rfc822", ignoreCase = true)
        val title = isChatTitle(subject.orEmpty())
        if (mail && title) return true
        if (!mail && !title) return false
        val lines = parse(body)
        return lines.any { it is ChatLine.Message } && (title || lines.any { it is ChatLine.Day })
    }

    fun parse(raw: String): List<ChatLine> {
        val lines = mutableListOf<ChatLine>()
        val buffer = StringBuilder()
        var sender: String? = null
        var time = ""
        var header = ""
        fun flush() {
            val text = buffer.toString().trim('\n')
            val name = sender
            if (name != null && text.isNotBlank()) lines.add(ChatLine.Message(name, time, text))
            else if (name != null) lines.add(ChatLine.Plain(header))
            else if (text.isNotBlank()) lines.add(ChatLine.Plain(text))
            buffer.setLength(0)
            sender = null
        }
        var boundary = true
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            val date = day.matchEntire(trimmed)
            // 昵称下面第一段本身可能是“明天 10:00”，不能误认成下一位发言人。
            val canStart = boundary && trimmed.length <= 120 && (sender == null || buffer.isNotBlank())
            val head = if (canStart) senderFirst.matchEntire(trimmed) else null
            val reversed = if (head == null && canStart) {
                timeFirst.matchEntire(trimmed)
            } else null
            when {
                date != null -> {
                    flush()
                    lines.add(ChatLine.Day(date.groupValues[1]))
                }
                head != null -> {
                    flush()
                    header = line
                    sender = head.groupValues[1]
                    time = head.groupValues[2]
                }
                reversed != null -> {
                    flush()
                    header = line
                    sender = reversed.groupValues[2]
                    time = reversed.groupValues[1]
                }
                else -> buffer.append(line).append('\n')
            }
            boundary = trimmed.isEmpty() || date != null
        }
        flush()
        return lines
    }
}
