package com.kimbox

/**
 * 回调投递顺序上下文：由通知客户端在调用外部回调前写入当前线程（finally 恢复），
 * 控制器据此忽略跨线程迟到的旧状态快照；同一连接内仍活跃 ID 的迟到明确确认可安全补合并。
 * 客户端因此不需要持锁调用外部回调。
 */
internal object WakeCallbackContext {
    val sequence = ThreadLocal<Long?>()
    val confirmedIds = ThreadLocal<Set<String>?>()
}

/**
 * 串行管理单个非引用计数 WakeLock 的状态机（纯 JVM，无 Android 依赖，方便 fake clock/scheduler 单测）。
 *
 * 持有来源合并：有界启动/自愈保护、fresh 已确认活跃主 turn（WS 在线）、重连后旧活跃集合的有界 revalidation 窗口、
 * WS 断线有界宽限、回合结束/分页不全有界宽限。所有底层 acquire 都带 timeoutMs，且 OS 超时不超过当前各持有窗口剩余时间的下界。
 */
class EngineWakeLockController(
    private val lockHandle: WakeLockHandle,
    private val clock: () -> Long,
    private val scheduler: Scheduler,
    private val turnGraceMs: Long = DEFAULT_TURN_GRACE_MS,
    private val disconnectGraceMs: Long = DEFAULT_DISCONNECT_GRACE_MS,
    private val defaultStartupMaxHoldMs: Long = DEFAULT_STARTUP_MAX_HOLD_MS,
    private val activeSafetyMaxMs: Long = DEFAULT_ACTIVE_SAFETY_MAX_MS,
    private val onDiagnostic: (String) -> Unit = {},
    private val revalidationGraceMs: Long = disconnectGraceMs,
) {
    interface WakeLockHandle {
        val isHeld: Boolean
        fun acquire(timeoutMs: Long)
        fun release()
    }

    fun interface ScheduledTask {
        fun cancel()
    }

    interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): ScheduledTask
    }

    data class Snapshot(
        val isHolding: Boolean,
        val isClosed: Boolean,
        val startupHold: Boolean,
        val liveActiveHold: Boolean,
        val disconnectHold: Boolean,
        val graceHold: Boolean,
        val activeTurnCount: Int,
        val wsConnected: Boolean,
        val reason: String,
        val revalidationHold: Boolean = false,
    )

    private val lock = Any()
    private var closed = false
    private var lastConnSeq = 0L
    private var lastActiveSeq = 0L
    private var lastRestSeq = 0L

    private var startupDeadline: Long? = null
    private var startupTimer: ScheduledTask? = null
    private var startupGen = 0L

    private var activeIds: Set<String> = emptySet()
    private var confirmedIds: Set<String> = emptySet()
    private var wsConnected = false

    private var disconnectDeadline: Long? = null
    private var disconnectTimer: ScheduledTask? = null
    private var disconnectGen = 0L
    private var disconnectExhausted = false

    private var revalidationDeadline: Long? = null
    private var revalidationTimer: ScheduledTask? = null
    private var revalidationGen = 0L
    private var revalidationAllowed = true

    // 同一批未确认活跃集合跨断线/重连共享的绝对预算截止点：不因 WS 抖动重置或后推。
    private var unconfirmedCapDeadline: Long? = null
    private var unconfirmedCapTimer: ScheduledTask? = null
    private var unconfirmedCapGen = 0L
    private var unconfirmedCapExhausted = false

    private var graceDeadline: Long? = null
    private var graceTimer: ScheduledTask? = null
    private var graceGen = 0L

    private var safetyTimer: ScheduledTask? = null
    private var lockTimeoutDeadline: Long? = null
    private var lastReason = "idle"

    fun beginStartupProtection(maxHoldMs: Long = defaultStartupMaxHoldMs) = synchronized(lock) {
        if (closed) return@synchronized
        val bounded = maxHoldMs.coerceAtLeast(1_000L)
        startupDeadline = clock() + bounded
        startupTimer?.cancel()
        val gen = ++startupGen
        startupTimer = scheduler.schedule(bounded) {
            synchronized(lock) {
                if (closed || gen != startupGen) return@synchronized
                startupTimer = null
                startupDeadline = null
                evaluateLocked()
            }
        }
        evaluateLocked()
    }

    /** 结束启动保护，但保留已确认的活跃主 turn / 活跃 grace。 */
    fun endStartupProtection() = synchronized(lock) {
        if (closed) return@synchronized
        clearStartupLocked()
        evaluateLocked()
    }

    /** 引擎进程退出、进入退避或放弃重启：清掉全部运行期持有来源并立即释放主锁（之后仍可再次启动）。 */
    fun onEngineProcessGone() = synchronized(lock) {
        if (closed) return@synchronized
        clearStartupLocked()
        clearGraceLocked()
        clearDisconnectLocked()
        clearRevalidationLocked()
        activeIds = emptySet()
        confirmedIds = emptySet()
        disconnectExhausted = false
        revalidationAllowed = true
        clearUnconfirmedCapLocked(markExhausted = false)
        evaluateLocked()
    }

    fun onActiveTurnsChanged(ids: Set<String>) = synchronized(lock) {
        if (closed) return@synchronized
        val seq = WakeCallbackContext.sequence.get()
        val ctxConfirmed = WakeCallbackContext.confirmedIds.get()
        if (isStaleSeqLocked()) {
            mergeLateConfirmedEvidenceLocked(seq, ctxConfirmed)
            return@synchronized
        }
        val hadActive = activeIds.isNotEmpty()
        val oldIds = activeIds
        activeIds = ids.toSet()
        confirmedIds = confirmedIds.intersect(activeIds)

        if (wsConnected && (seq == null || seq >= lastConnSeq)) {
            if (ctxConfirmed != null) {
                confirmedIds = confirmedIds + ctxConfirmed.filter { it in activeIds }
            } else {
                confirmedIds = confirmedIds + (activeIds - oldIds)
            }
        }
        confirmedIds = confirmedIds.intersect(activeIds)

        if (activeIds.isEmpty()) {
            confirmedIds = emptySet()
            clearRevalidationLocked()
            revalidationAllowed = true
            clearUnconfirmedCapLocked(markExhausted = false)
            if (hadActive && wsConnected) scheduleGraceLocked(turnGraceMs)
        } else if (wsConnected) {
            clearGraceLocked()
            if (hasUnconfirmedActive()) {
                ensureUnconfirmedCapLocked()
                if (revalidationDeadline == null && revalidationAllowed && !unconfirmedCapExhausted) {
                    scheduleRevalidationLocked(revalidationGraceMs)
                }
            } else {
                clearRevalidationLocked()
                clearUnconfirmedCapLocked(markExhausted = false)
            }
        } else {
            // 断线期间到达的活跃集合绝不写入 confirmedIds，只受当前未确认绝对预算与单次断线窗口约束。
            clearGraceLocked()
            clearRevalidationLocked()
            if (disconnectDeadline == null && !disconnectExhausted && !unconfirmedCapExhausted) {
                ensureUnconfirmedCapLocked()
                scheduleDisconnectLocked()
            }
        }
        evaluateLocked()
    }

    fun onWsConnected() = synchronized(lock) {
        if (closed || isStaleSeqLocked()) return@synchronized
        wsConnected = true
        // 新 WS 连接隔离所有跨连接旧确认；confirmedIds 只能由本连接内的新鲜 WS/REST 证据重建。
        confirmedIds = emptySet()
        clearDisconnectLocked()
        disconnectExhausted = false
        if (hasUnconfirmedActive()) {
            ensureUnconfirmedCapLocked()
            if (revalidationDeadline == null && revalidationAllowed && !unconfirmedCapExhausted) {
                scheduleRevalidationLocked(revalidationGraceMs)
            }
        } else {
            clearRevalidationLocked()
        }
        evaluateLocked()
    }

    fun onWsDisconnected() = synchronized(lock) {
        if (closed || isStaleSeqLocked()) return@synchronized
        val wasConnected = wsConnected
        wsConnected = false
        confirmedIds = emptySet()
        clearGraceLocked()
        clearRevalidationLocked()
        revalidationAllowed = true
        if (wasConnected) disconnectExhausted = false
        if (activeIds.isNotEmpty() && !disconnectExhausted) {
            ensureUnconfirmedCapLocked()
            if (disconnectDeadline == null && !unconfirmedCapExhausted) {
                scheduleDisconnectLocked()
            }
        }
        evaluateLocked()
    }

    /**
     * REST 快照成功解析后回调（调用方须先完成活跃集合更新）。
     * 完整快照（total <= itemCount）：确认当前活跃集合，收敛 startup，全 idle 立即释放主锁（回合结束 grace 除外）。
     * 分页不全（total > itemCount）：不把未知会话当已确认，保留有界 revalidation/grace 后释放。
     */
    fun onRestSnapshotApplied(itemCount: Int, totalCount: Int) = synchronized(lock) {
        if (closed) return@synchronized
        val seq = WakeCallbackContext.sequence.get()
        val stale = seq != null && (seq <= lastRestSeq || seq < lastActiveSeq || seq < lastConnSeq)
        if (seq != null) lastRestSeq = maxOf(lastRestSeq, seq)
        // wsConnected=false（断线中）或早于当前连接代的 REST 快照绝不写入确认。
        if (!stale && wsConnected) {
            clearStartupLocked()
            if (totalCount <= itemCount) {
                confirmedIds = activeIds.toSet()
                clearRevalidationLocked()
                clearUnconfirmedCapLocked(markExhausted = false)
            } else if (activeIds.isEmpty() && graceDeadline == null) {
                diag("incomplete_snapshot_grace itemCount=$itemCount total=$totalCount")
                scheduleGraceLocked(turnGraceMs)
            }
        }
        evaluateLocked()
    }

    fun close() = synchronized(lock) {
        if (closed) return@synchronized
        closed = true
        clearStartupLocked()
        clearGraceLocked()
        clearDisconnectLocked()
        clearRevalidationLocked()
        clearUnconfirmedCapLocked(markExhausted = false)
        safetyTimer?.cancel()
        safetyTimer = null
        activeIds = emptySet()
        confirmedIds = emptySet()
        releaseMainLocked()
        diag("wakelock_controller_closed")
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        val now = clock()
        Snapshot(
            isHolding = lockHandle.isHeld,
            isClosed = closed,
            startupHold = startupDeadline != null && now < startupDeadline!!,
            liveActiveHold = wsConnected && confirmedIds.isNotEmpty() && activeIds.isNotEmpty(),
            disconnectHold = !wsConnected && activeIds.isNotEmpty() && disconnectDeadline != null && now < disconnectDeadline!! &&
                !disconnectExhausted && !unconfirmedCapExhausted,
            graceHold = graceDeadline != null && now < graceDeadline!!,
            activeTurnCount = activeIds.size,
            wsConnected = wsConnected,
            reason = lastReason,
            revalidationHold = wsConnected && hasUnconfirmedActive() && revalidationDeadline != null && now < revalidationDeadline!! &&
                !unconfirmedCapExhausted,
        )
    }

    private fun isStaleSeqLocked(): Boolean {
        val seq = WakeCallbackContext.sequence.get() ?: return false
        val activeDomain = WakeCallbackContext.confirmedIds.get() != null
        val last = if (activeDomain) lastActiveSeq else lastConnSeq
        if (seq <= last) return true
        if (activeDomain) lastActiveSeq = seq else lastConnSeq = seq
        return false
    }

    private fun hasUnconfirmedActive(): Boolean = activeIds.any { it !in confirmedIds }

    /**
     * 同一连接内，较新的无关会话回调可能带着空确认集合先到，使分页 REST 的明确确认被序号判旧。
     * 此时只补合并仍存在于当前 activeIds 的确认集合，绝不回放迟到的 full active snapshot。
     * 若该 ID 已被更新的 idle 事件移除，则不会复活；跨连接旧代证据也不得确认新连接。
     */
    private fun mergeLateConfirmedEvidenceLocked(seq: Long?, ctxConfirmed: Set<String>?) {
        if (!wsConnected || seq == null || seq < lastConnSeq || ctxConfirmed.isNullOrEmpty()) return
        val stillActive = ctxConfirmed.filterTo(LinkedHashSet()) { it in activeIds }
        if (stillActive.isEmpty()) return
        val merged = confirmedIds + stillActive
        if (merged == confirmedIds) return
        confirmedIds = merged
        if (!hasUnconfirmedActive()) {
            clearRevalidationLocked()
            clearUnconfirmedCapLocked(markExhausted = false)
        }
        evaluateLocked()
    }

    private fun evaluateLocked() {
        if (closed) {
            releaseMainLocked()
            return
        }
        val now = clock()
        if (startupDeadline != null && now >= startupDeadline!!) clearStartupLocked()
        if (graceDeadline != null && now >= graceDeadline!!) clearGraceLocked()
        if (disconnectDeadline != null && now >= disconnectDeadline!!) {
            clearDisconnectLocked()
            disconnectExhausted = true
        }
        if (revalidationDeadline != null && now >= revalidationDeadline!!) {
            clearRevalidationLocked()
            revalidationAllowed = false
            diag("revalidation_expired")
        }
        if (unconfirmedCapDeadline != null && now >= unconfirmedCapDeadline!!) {
            clearUnconfirmedCapLocked(markExhausted = true)
            clearDisconnectLocked()
            clearRevalidationLocked()
            diag("unconfirmed_budget_exhausted")
        }

        val startupHold = startupDeadline != null
        val liveActiveHold = wsConnected && activeIds.any { it in confirmedIds }
        val revalidationHold = wsConnected && hasUnconfirmedActive() && revalidationDeadline != null &&
            !unconfirmedCapExhausted && (unconfirmedCapDeadline == null || now < unconfirmedCapDeadline!!)
        val disconnectHold = !wsConnected && activeIds.isNotEmpty() && disconnectDeadline != null &&
            !disconnectExhausted && !unconfirmedCapExhausted &&
            (unconfirmedCapDeadline == null || now < unconfirmedCapDeadline!!)
        val graceHold = graceDeadline != null
        val wantHold = startupHold || liveActiveHold || revalidationHold || disconnectHold || graceHold

        val reason = when {
            !wantHold -> "idle"
            liveActiveHold -> "active_turn"
            revalidationHold -> "revalidation"
            disconnectHold -> "disconnect_grace"
            graceHold -> "grace"
            else -> "startup"
        }
        if (reason != lastReason) {
            lastReason = reason
            diag("wakelock_state=$reason active=${activeIds.size} ws=$wsConnected")
        }

        if (!wantHold) {
            safetyTimer?.cancel()
            safetyTimer = null
            releaseMainLocked()
            return
        }

        val deadlines = ArrayList<Long>(4)
        if (startupHold) deadlines.add(startupDeadline!!)
        if (liveActiveHold) deadlines.add(now + activeSafetyMaxMs)
        if (revalidationHold) deadlines.add(revalidationDeadline!!)
        if (disconnectHold) deadlines.add(disconnectDeadline!!)
        if (graceHold) deadlines.add(graceDeadline!!)
        val minDeadline = deadlines.min()
        val acquireTimeoutMs = (minDeadline - now).coerceAtLeast(1_000L)

        val currentDeadline = lockTimeoutDeadline
        if (!lockHandle.isHeld || currentDeadline == null) {
            lockHandle.acquire(acquireTimeoutMs)
            lockTimeoutDeadline = now + acquireTimeoutMs
        } else {
            val diff = (now + acquireTimeoutMs) - currentDeadline
            if (diff > 1_000L) {
                lockHandle.acquire(acquireTimeoutMs)
                lockTimeoutDeadline = now + acquireTimeoutMs
            } else if (diff < -1_000L) {
                // 收紧 OS 超时上限：非引用计数锁先 release 再按剩余窗口 acquire，保证最后兜底超时也不超窗口。
                try { if (lockHandle.isHeld) lockHandle.release() } catch (_: Throwable) {}
                lockHandle.acquire(acquireTimeoutMs)
                lockTimeoutDeadline = now + acquireTimeoutMs
            }
        }

        if (liveActiveHold && safetyTimer == null) {
            safetyTimer = scheduler.schedule(activeSafetyMaxMs) {
                synchronized(lock) {
                    if (closed) return@synchronized
                    safetyTimer = null
                    evaluateLocked()
                }
            }
        } else if (!liveActiveHold) {
            safetyTimer?.cancel()
            safetyTimer = null
        }
    }

    private fun scheduleDisconnectLocked() {
        val now = clock()
        val requestedEnd = now + disconnectGraceMs.coerceAtLeast(1L)
        val cap = unconfirmedCapDeadline
        val end = if (cap != null) minOf(requestedEnd, cap) else requestedEnd
        val duration = (end - now).coerceAtLeast(1L)
        disconnectTimer?.cancel()
        val gen = ++disconnectGen
        disconnectDeadline = end
        disconnectTimer = scheduler.schedule(duration) {
            synchronized(lock) {
                if (closed || gen != disconnectGen) return@synchronized
                disconnectTimer = null
                disconnectDeadline = null
                disconnectExhausted = true
                if (end >= (unconfirmedCapDeadline ?: Long.MAX_VALUE)) {
                    diag("unconfirmed_budget_exhausted")
                } else {
                    diag("disconnect_grace_expired")
                }
                evaluateLocked()
            }
        }
    }

    private fun scheduleRevalidationLocked(durationMs: Long) {
        val now = clock()
        val requestedEnd = now + durationMs.coerceAtLeast(1L)
        val cap = unconfirmedCapDeadline
        val end = if (cap != null) minOf(requestedEnd, cap) else requestedEnd
        val duration = (end - now).coerceAtLeast(1L)
        revalidationTimer?.cancel()
        val gen = ++revalidationGen
        revalidationDeadline = end
        revalidationTimer = scheduler.schedule(duration) {
            synchronized(lock) {
                if (closed || gen != revalidationGen) return@synchronized
                revalidationTimer = null
                revalidationDeadline = null
                revalidationAllowed = false
                diag(if (end >= (unconfirmedCapDeadline ?: Long.MAX_VALUE)) "unconfirmed_budget_exhausted" else "revalidation_grace_expired")
                evaluateLocked()
            }
        }
    }

    private fun ensureUnconfirmedCapLocked() {
        if (unconfirmedCapDeadline != null || unconfirmedCapExhausted) return
        val duration = (disconnectGraceMs + revalidationGraceMs).coerceAtLeast(1L)
        unconfirmedCapDeadline = clock() + duration
        unconfirmedCapTimer?.cancel()
        val gen = ++unconfirmedCapGen
        unconfirmedCapTimer = scheduler.schedule(duration) {
            synchronized(lock) {
                if (closed || gen != unconfirmedCapGen) return@synchronized
                unconfirmedCapTimer = null
                clearUnconfirmedCapLocked(markExhausted = true)
                clearDisconnectLocked()
                clearRevalidationLocked()
                diag("unconfirmed_budget_exhausted")
                evaluateLocked()
            }
        }
    }

    private fun clearUnconfirmedCapLocked(markExhausted: Boolean) {
        unconfirmedCapTimer?.cancel()
        unconfirmedCapTimer = null
        ++unconfirmedCapGen
        unconfirmedCapDeadline = null
        if (markExhausted) unconfirmedCapExhausted = true
    }

    private fun scheduleGraceLocked(durationMs: Long) {
        val bounded = durationMs.coerceAtLeast(1L)
        graceTimer?.cancel()
        val gen = ++graceGen
        graceDeadline = clock() + bounded
        graceTimer = scheduler.schedule(bounded) {
            synchronized(lock) {
                if (closed || gen != graceGen) return@synchronized
                graceTimer = null
                graceDeadline = null
                evaluateLocked()
            }
        }
    }

    private fun clearStartupLocked() {
        startupTimer?.cancel()
        startupTimer = null
        startupDeadline = null
        ++startupGen
    }

    private fun clearGraceLocked() {
        graceTimer?.cancel()
        graceTimer = null
        graceDeadline = null
        ++graceGen
    }

    private fun clearDisconnectLocked() {
        disconnectTimer?.cancel()
        disconnectTimer = null
        disconnectDeadline = null
        ++disconnectGen
    }

    private fun clearRevalidationLocked() {
        revalidationTimer?.cancel()
        revalidationTimer = null
        revalidationDeadline = null
        ++revalidationGen
    }

    private fun releaseMainLocked() {
        try {
            if (lockHandle.isHeld) lockHandle.release()
        } catch (t: Throwable) {
            diag("wakelock_release_error type=${t.javaClass.simpleName}")
        }
        lockTimeoutDeadline = null
    }

    private fun diag(msg: String) {
        try { onDiagnostic(msg) } catch (_: Throwable) {}
    }

    companion object {
        const val DEFAULT_TURN_GRACE_MS = 45_000L
        const val DEFAULT_DISCONNECT_GRACE_MS = 45_000L
        const val DEFAULT_STARTUP_MAX_HOLD_MS = 120_000L
        const val DEFAULT_ACTIVE_SAFETY_MAX_MS = 10 * 60_000L
    }
}
