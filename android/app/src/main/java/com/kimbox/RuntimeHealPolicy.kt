package com.kimbox

/**
 * 变砖自愈判定：只在「非 0 退出 + 连续多次启动后短时间失败 + 明确命中引擎自身加载错误」时才重建 usr/，
 * 避免用户在工作区脚本里 import 缺失模块、或长跑后业务报错退出时误清用户 apt 环境。
 */
object RuntimeHealPolicy {
    const val MIN_CONSECUTIVE_FAILURES = 2
    const val MAX_UPTIME_MS = 120_000L

    private const val ENGINE_PKG_MARKER = "/node_modules/@moonshot-ai/kimi-code/"

    fun shouldSelfHeal(
        exitCode: Int,
        consecutiveFastFailures: Int,
        uptimeMs: Long,
        logTail: String?,
        minConsecutiveFailures: Int = MIN_CONSECUTIVE_FAILURES,
        maxUptimeMs: Long = MAX_UPTIME_MS,
    ): Boolean {
        if (exitCode == 0) return false
        if (consecutiveFastFailures < minConsecutiveFailures) return false
        if (uptimeMs >= maxUptimeMs) return false
        return isEngineLoadError(logTail)
    }

    fun isEngineLoadError(logTail: String?): Boolean {
        if (logTail.isNullOrBlank()) return false
        // 原生链接器报错只可能来自运行时二进制/共享库加载，不来自 JS import
        if (logTail.contains("CANNOT LINK EXECUTABLE") || logTail.contains("cannot locate symbol")) return true
        if (!logTail.contains("MODULE_NOT_FOUND") && !logTail.contains("Cannot find module")) return false
        // JS 模块缺失必须看到栈帧/requireStack 落在 kimi-code 引擎包目录内，排除工作区用户脚本路径
        val lines = logTail.lines()
        val stackLines = lines.filter { line ->
            val t = line.trimStart()
            t.startsWith("at ") || t.contains("requireStack") || t.startsWith("'") || t.startsWith("/")
        }
        val inEngine = stackLines.any { it.contains(ENGINE_PKG_MARKER) } ||
            logTail.contains("Error: Cannot find module '@moonshot-ai/kimi-code")
        return inEngine
    }

    /** 从 dpkg status 读出当前已安装包名，自愈前落盘留档方便用户事后恢复 apt 环境 */
    fun installedPackages(dpkgStatusText: String): List<String> {
        val out = mutableListOf<String>()
        var name: String? = null
        var installed = false
        for (line in dpkgStatusText.lines()) {
            when {
                line.startsWith("Package:") -> name = line.substringAfter(':').trim().ifEmpty { null }
                line.startsWith("Status:") -> installed = line.substringAfter(':').trim() == "install ok installed"
                line.isBlank() -> {
                    if (installed && name != null) out.add(name)
                    name = null
                    installed = false
                }
            }
        }
        if (installed && name != null) out.add(name)
        return out.distinct().sorted()
    }
}
