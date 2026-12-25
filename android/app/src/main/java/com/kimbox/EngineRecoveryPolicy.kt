package com.kimbox

/** 回前台自动恢复引擎的纯节流决策，避免 onNewIntent + onResume 同次回调双触发或崩溃循环。 */
object EngineRecoveryPolicy {
    const val AUTO_RECOVER_MIN_INTERVAL_MS = 10_000L

    fun shouldAutoRecover(
        engineThreadActive: Boolean,
        engineRunning: Boolean,
        lastAutoRecoverAtMs: Long?,
        nowMs: Long,
        minIntervalMs: Long = AUTO_RECOVER_MIN_INTERVAL_MS,
    ): Boolean {
        if (engineThreadActive || engineRunning) return false
        val last = lastAutoRecoverAtMs ?: return true
        if (nowMs < last) return true // 系统时间回拨不卡死恢复
        return nowMs - last >= minIntervalMs
    }
}
