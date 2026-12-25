package com.kimbox

import java.io.File

/** 从 kimi.log 解析最近一次 OAuth 护栏加载事件（只匹配常量事件名，不外发任何日志内容）。 */
object OAuthGuardStatus {
    enum class State { ENABLED, ENABLED_NO_DIAG, UNSUPPORTED, UNKNOWN }

    private val EVENT_RE = Regex(""""event"\s*:\s*"(guard_enabled|guard_enabled_no_diag|unsupported_engine)"""")

    fun stateFromLog(logTail: String): State {
        val last = EVENT_RE.findAll(logTail).lastOrNull()?.groupValues?.get(1) ?: return State.UNKNOWN
        return when (last) {
            "guard_enabled" -> State.ENABLED
            "guard_enabled_no_diag" -> State.ENABLED_NO_DIAG
            else -> State.UNSUPPORTED
        }
    }

    fun stateFromFile(logFile: File, maxBytes: Int = 256 * 1024): State =
        stateFromLog(readTail(logFile, maxBytes))

    fun readTail(logFile: File, maxBytes: Int = 256 * 1024): String {
        if (!logFile.isFile) return ""
        return try {
            val len = logFile.length()
            val start = (len - maxBytes).coerceAtLeast(0L).toInt()
            java.io.FileInputStream(logFile).use { input ->
                input.channel.position(start.toLong())
                String(input.readBytes(), Charsets.UTF_8)
            }
        } catch (_: Throwable) { "" }
    }

    fun recentGuardLines(logTail: String, limit: Int = 30): List<String> =
        logTail.lines().filter { it.contains("[kimbox-oauth]") }.takeLast(limit)
}
