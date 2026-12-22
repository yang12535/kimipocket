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
