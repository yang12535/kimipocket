package com.kimbox

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 用户取消导入，或页面销毁时中断；调用方据此回滚本批已保存的文件。 */
internal class StagingCancelledException : IOException("已取消")

/** 目标分区空间不足（写入前预检或写入过程中 ENOSPC）。 */
internal class StagingNoSpaceException : IOException("存储空间不足")

/** 文件或中转站总量达到上限；不能用来源自报的 SIZE 代替这个运行时限制。 */
internal class StagingTooLargeException(val limit: Long) : IOException("文件超过中转站上限")

/** 外部 Provider 的 query/open/read 超过有界时间未响应。 */
internal class StagingTimeoutException(message: String = "来源响应超时") : IOException(message)

internal data class StagingTimeouts(
    val queryMs: Long = 5_000L,
    val getTypeMs: Long = 3_000L,
    val openMs: Long = 15_000L,
    val readStallMs: Long = 20_000L,
    val pollMs: Long = 50L,
)

internal class StagingClearResult(
    val deleted: Int,
    val bytes: Long,
    val failed: Int,
    val skippedDirectories: Int,
)

internal data class StagingCopyLimits(
    val maxFileBytes: Long = StagingFiles.MAX_FILE_BYTES,
    val totalRemainingBytes: Long = StagingFiles.MAX_TOTAL_BYTES,
    val minFreeReserve: Long = StagingFiles.MIN_FREE_RESERVE,
)

internal interface StagingRunnerManagedStream {
    /** 最终所有者关闭：非阻塞交给内部必达收口路径，不靠外部持有者重试，也不向外抛调度异常。 */
    fun closeByFinalOwner()
}

/**
 * 外部 ContentProvider 阻塞调用的有界执行器。
 * - query/open/read 超时或取消立即放弃等待并回调关流，不让卡死的 worker 拖住调用线程；
 *   每个 IO worker 只有在线程体真正退出时才归还信号量许可（精确一次，卡死线程存活期间不提前释放）。
 * - 关闭路径：固定 [closeWorkerCount] 个守护 worker 消费固定容量 [maxCloseBacklog] 的有界队列，不随关闭次数创建线程。
 * - 关闭背压只发生在打开外部 Provider 流之前：[openWithReservedClose] 以有超时、可取消的等待预占关闭名额；
 *   名额一经绑定到流，就只在固定 worker 完成底层 close() 后释放。因此打开后 closeAsync / 包装层 close()
 *   永远只做 tryAcquire 与非阻塞 offer；预占名额的流进入物理隔离的专用预留队列，offer 恒成功，绝不与未预留溢出混排。
 */
internal class StagingIoRunner(
    private val maxConcurrent: Int = 4,
    private val closeWorkerCount: Int = 2,
    private val maxCloseBacklog: Int = 256,
    private val ioThreadFactory: (Runnable, String) -> Thread = { r, name ->
        Thread(r, name).apply { isDaemon = true }
    },
    private val closeThreadFactory: (Runnable, String) -> Thread = { r, name ->
        Thread(r, name).apply { isDaemon = true }
    },
) {
    init {
        require(maxConcurrent > 0)
        require(closeWorkerCount > 0)
        require(maxCloseBacklog >= closeWorkerCount)
    }

    private data class CloseTask(
        val input: InputStream,
        val permitHeld: Boolean,
        val done: CountDownLatch? = null,
        val state: AtomicInteger = AtomicInteger(TASK_PENDING),
    )

    private class CloseWorkerSlot(val index: Int) {
        var thread: Thread? = null
        var state: Int = SLOT_IDLE
        var readyLatch: CountDownLatch = CountDownLatch(1)
        var currentTask: CloseTask? = null
    }

    private class InternalHandoff(val handedOff: Boolean, val task: CloseTask?) {
        companion object {
            val FAILED = InternalHandoff(false, null)
        }
    }

    companion object {
        private const val TASK_PENDING = 0
        private const val TASK_CLAIMED = 1
        private const val TASK_DONE = 2
        private const val SLOT_IDLE = 0
        private const val SLOT_STARTING = 1
        private const val SLOT_RUNNING = 2
    }

    private val permits = Semaphore(maxConcurrent)
    private val closeSlots = Semaphore(maxCloseBacklog)
    // 物理隔离：预留队列只放持有 closeSlots 许可的任务；未预留溢出只进独立有界队列，绝不抢占预留容量。
    private val reservedCloseQueue = ArrayBlockingQueue<CloseTask>(maxCloseBacklog)
    private val unreservedCloseQueue = ArrayBlockingQueue<CloseTask>(maxCloseBacklog)
    private val closeLifecycleLock = Any()
    private val closeWorkerSlots = Array(closeWorkerCount) { CloseWorkerSlot(it) }
    internal val closeThreadsCreated = AtomicInteger(0)
    internal val queuedCloseCount: Int get() = reservedCloseQueue.size + unreservedCloseQueue.size
    internal val availableCloseSlots: Int get() = closeSlots.availablePermits()
    internal val aliveCloseWorkerCount: Int get() = liveCloseWorkerCount()

    private fun isSlotLiveLocked(slot: CloseWorkerSlot): Boolean =
        slot.state == SLOT_RUNNING && slot.thread?.isAlive == true

    private fun hasAnyLiveWorkerLocked(): Boolean {
        for (slot in closeWorkerSlots) if (isSlotLiveLocked(slot)) return true
        return false
    }

    private fun liveCloseWorkerCount(): Int = synchronized(closeLifecycleLock) {
        var count = 0
        for (slot in closeWorkerSlots) if (isSlotLiveLocked(slot)) count++
        count
    }

    /** 只允许 CAS 认领成功的唯一执行方调用；关闭与许可释放在同一 finally 完成，done 在还许可之后才放行。 */
    private fun runClaimedCloseTask(task: CloseTask) {
        try {
            task.input.close()
        } catch (_: Throwable) {
            // 单个异常流不能拖死关闭执行方或漏掉名额释放。
        } finally {
            if (task.permitHeld) closeSlots.release()
            task.state.set(TASK_DONE)
            task.done?.countDown()
        }
    }

    private fun tryClaimAndCloseInline(task: CloseTask): Boolean {
        if (!task.state.compareAndSet(TASK_PENDING, TASK_CLAIMED)) return false
        runClaimedCloseTask(task)
        return true
    }

    private fun closeWorkerRunnable(slot: CloseWorkerSlot, attemptLatch: CountDownLatch): Runnable = Runnable {
        val current = Thread.currentThread()
        val entered = synchronized(closeLifecycleLock) {
            if (slot.thread === current && slot.state == SLOT_STARTING) {
                slot.state = SLOT_RUNNING
                true
            } else {
                false
            }
        }
        attemptLatch.countDown()
        if (!entered) return@Runnable
        try {
            while (true) {
                // 预留关闭队列优先；两队列皆空时以 25ms 超时等待，避免忙等且新到预留流最多 25ms 内被取出
                val task: CloseTask? = reservedCloseQueue.poll() ?: unreservedCloseQueue.poll()
                    ?: try { unreservedCloseQueue.poll(25, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null }
                if (task == null) continue
                // 已被内联兜底关闭的陈旧队列项 CAS 失败直接丢弃，绝不二次 close 或二次还许可。
                if (!task.state.compareAndSet(TASK_PENDING, TASK_CLAIMED)) continue
                slot.currentTask = task
                try {
                    runClaimedCloseTask(task)
                } finally {
                    slot.currentTask = null
                }
            }
        } catch (_: Throwable) {
            // 任何顶层 Throwable 退出都进入 finally 注销槽位；当前已认领任务在 runClaimedCloseTask 内已 settle。
        } finally {
            synchronized(closeLifecycleLock) {
                if (slot.thread === current) {
                    slot.state = SLOT_IDLE
                    slot.thread = null
                    slot.currentTask = null
                }
            }
            attemptLatch.countDown()
        }
    }

    private fun tryEnsureCloseWorkersStarted() {
        try { ensureCloseWorkersStarted() } catch (_: Throwable) { }
    }

    /**
     * 确保槽位处于真实 RUNNING 且线程存活：以 readyLatch 握手确认 runnable 已进入循环，
     * start() 返回即死（或工厂返回未运行本循环的线程）不视为存活消费者，单轮每个槽位最多尝试 2 次避免无限刷线程。
     */
    private fun ensureCloseWorkersStarted() {
        var hardStartFailure: Throwable? = null
        for (slot in closeWorkerSlots) {
            var slotReady = synchronized(closeLifecycleLock) { isSlotLiveLocked(slot) }
            if (slotReady) continue
            var attempts = 0
            var slotStartThrew: Throwable? = null
            while (attempts < 2 && !slotReady && slotStartThrew == null) {
                attempts++
                val attemptLatch = CountDownLatch(1)
                var startedThisTurn: Thread? = null
                var existingLatch: CountDownLatch? = null
                synchronized(closeLifecycleLock) {
                    if (isSlotLiveLocked(slot)) {
                        slotReady = true
                    } else if (slot.state == SLOT_STARTING && slot.thread?.isAlive == true) {
                        existingLatch = slot.readyLatch
                    } else {
                        try {
                            val worker = closeThreadFactory(
                                closeWorkerRunnable(slot, attemptLatch),
                                "staging-stream-close-${slot.index}",
                            ).apply { isDaemon = true }
                            slot.thread = worker
                            slot.state = SLOT_STARTING
                            slot.readyLatch = attemptLatch
                            worker.start()
                            closeThreadsCreated.incrementAndGet()
                            startedThisTurn = worker
                        } catch (t: Throwable) {
                            if (slot.thread === startedThisTurn || slot.state == SLOT_STARTING) {
                                slot.thread = null
                                slot.state = SLOT_IDLE
                            }
                            slot.currentTask = null
                            attemptLatch.countDown()
                            slotStartThrew = t
                        }
                    }
                }
                val toAwait = existingLatch ?: if (startedThisTurn != null) attemptLatch else null
                if (toAwait != null) {
                    val st = startedThisTurn
                    if (existingLatch != null || (st != null && st.isAlive)) {
                        try { toAwait.await(150, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    }
                }
                slotReady = synchronized(closeLifecycleLock) { isSlotLiveLocked(slot) }
                if (slotStartThrew != null) {
                    hardStartFailure = slotStartThrew
                    break
                }
                if (!slotReady && startedThisTurn != null) {
                    synchronized(closeLifecycleLock) {
                        if (slot.thread === startedThisTurn && slot.state == SLOT_STARTING) {
                            slot.thread = null
                            slot.state = SLOT_IDLE
                        }
                    }
                }
            }
            // 保持旧公开语义：start() 一旦抛出异常立即向上抛出（不再启动后续索引），入队前失败由调用方决定重试或兜底。
            if (hardStartFailure != null) throw hardStartFailure!!
        }
        if (liveCloseWorkerCount() == 0) {
            throw StagingTimeoutException("来源关闭通道无存活 worker")
        }
    }

    /**
     * 把 1 个已持有 closeSlots 许可的任务投递到专用预留队列。本方法自身不释放许可：
     * offer 返回 false 表示任务未入队（调用方仍持有许可，可自行决定重试或释放）；offer 成功后不再有任何代码抛错。
     */
    private fun enqueueReservedTask(input: InputStream) {
        ensureCloseWorkersStarted()
        check(reservedCloseQueue.offer(CloseTask(input, permitHeld = true))) { "预留关闭队列容量不变量被破坏" }
    }

    /**
     * 未预占名额的关闭调度：只用非阻塞 tryAcquire + 非阻塞 offer，绝不内联执行 close() 或等待名额。
     * 若本次临时 tryAcquire 拿到许可但投递失败（异常在入队前发生，任务未入队），精确归还这一次临时许可。
     */
    private fun closeUnreserved(input: InputStream) {
        if (closeSlots.tryAcquire()) {
            try {
                enqueueReservedTask(input)
            } catch (t: Throwable) {
                closeSlots.release()
                throw t
            }
            return
        }
        ensureCloseWorkersStarted()
        if (!unreservedCloseQueue.offer(CloseTask(input, permitHeld = false))) {
            throw StagingTimeoutException("来源关闭通道繁忙，请稍后重试")
        }
    }

    /** 非阻塞调度关闭：不在调用线程执行 close，已持有或能立即 tryAcquire 名额的流进专用预留队列必达关闭。 */
    fun closeAsync(input: InputStream?) {
        if (input == null) return
        closeUnreserved(input)
    }

    /**
     * 非阻塞关闭包装：对已包装流幂等返回同一实例。未预留名额时仅在包装时 tryAcquire（不阻塞）。
     * 公开 close() 保持“入队前失败可重试”契约；内部最终所有者请使用 StagingRunnerManagedStream.closeByFinalOwner()。
     */
    fun nonBlockingCloseStream(input: InputStream, closed: AtomicBoolean): InputStream {
        if (input is CloseShieldInputStream) return input
        val held = closeSlots.tryAcquire()
        return CloseShieldInputStream(input, closed, held)
    }

    private inner class CloseShieldInputStream(
        private val raw: InputStream,
        private val closedFlag: AtomicBoolean,
        private val permitHeld: Boolean,
    ) : FilterInputStream(raw), StagingRunnerManagedStream {
        private val closeLock = Any()
        private var enqueued = false // 仅在 closeLock 内读写；true 表示底层关闭与名额释放已有明确接管方

        private fun enqueueByPermitKind() {
            if (permitHeld) {
                // 包装层已持有预占名额；若极端异常入队失败，名额仍归本包装层持有，重试复用同一名额不会双释放。
                enqueueReservedTask(raw)
            } else {
                closeUnreserved(raw)
            }
        }

        override fun close() {
            synchronized(closeLock) {
                if (enqueued) return
                enqueueByPermitKind()
                enqueued = true
                closedFlag.set(true)
            }
        }

        override fun closeByFinalOwner() {
            // 不在调用线程内联执行可能阻塞的 raw.close；若极端 OOME 分配失败返回 false，做有限次非阻塞重试且自身绝不抛出。
            for (attempt in 0 until 3) {
                val ok = try { closeInternalFromRunner(onWorkerThread = false) } catch (_: Throwable) { false }
                if (ok) return
            }
        }

        /**
         * 内部最终所有者清理专用：此处包装器不会返回给外部调用方，不能依赖外部重试。
         * 返回 true 表示已入队/已移交/已关闭（引用可安全摘除）；返回 false 表示尚未建立所有权，调用方必须保留引用重试。
         */
        fun closeInternalFromRunner(onWorkerThread: Boolean): Boolean {
            var ownedTask: CloseTask? = null
            var shouldEnsureAfterQueue = false
            val ok: Boolean
            synchronized(closeLock) {
                if (enqueued) return true
                try {
                    enqueueByPermitKind()
                    enqueued = true
                    closedFlag.set(true)
                    return true
                } catch (_: Throwable) {
                    val fb = closeRawWithInternalFallback(raw, permitHeld, onWorkerThread)
                    if (fb.handedOff) {
                        enqueued = true
                        closedFlag.set(true)
                        ownedTask = fb.task
                        shouldEnsureAfterQueue = !onWorkerThread
                    }
                    ok = fb.handedOff
                }
            }
            if (onWorkerThread && ownedTask != null) {
                awaitAndSettleInternalTask(ownedTask!!)
            } else if (shouldEnsureAfterQueue) {
                // 调用方线程上入队后若 worker 仍未启动，顺手再触发一次非阻塞补启驱动（不在此等待）。
                tryEnsureCloseWorkersStarted()
            }
            return ok
        }
    }

    /** 后台 IO worker 专用：有界等待 close worker 完成；超时且任务仍未被认领时 CAS 内联接管（防双关/双还）。 */
    private fun awaitAndSettleInternalTask(task: CloseTask) {
        val done = task.done ?: return
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_000L)
        while (task.state.get() != TASK_DONE) {
            val remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            if (remainMs <= 0L) {
                if (tryClaimAndCloseInline(task)) return
                // CAS 失败说明已被 close worker 认领，交由其 inner finally 收口，不阻塞无限等 native close。
                return
            }
            try {
                done.await(minOf(50L, remainMs), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }

    /**
     * 内部清理的未入队兜底（调用时已持许可但确认尚未入队；绝不抛出 Throwable）：
     * - 有真实存活 RUNNING worker：投递预留队列，由存活 worker CAS 认领关闭；后台 IO worker 还会在锁外有界等 done 并在超时且未认领时 CAS 兜底。
     * - 0 个存活 worker 且在后台 IO worker 上：任务未入队，直接在本 IO worker 受控 close 并在 finally 精确还一次名额（native close 卡死会占住该 IO worker）。
     * - 0 个存活 worker 且在调用方线程上：绝不内联阻塞 close，任务保留在有界队列中，由补启驱动排空；返回 true 表示队列已接管所有权。
     */
    private fun closeRawWithInternalFallback(
        raw: InputStream,
        permitHeld: Boolean,
        onWorkerThread: Boolean,
    ): InternalHandoff {
        return try {
            if (liveCloseWorkerCount() == 0) tryEnsureCloseWorkersStarted()
            if (liveCloseWorkerCount() > 0 || !onWorkerThread) {
                val task = cachedOrNewTask(raw, permitHeld, onWorkerThread)
                val targetQueue = if (permitHeld) reservedCloseQueue else unreservedCloseQueue
                if (targetQueue.offer(task)) return InternalHandoff(true, task)
            }
            if (onWorkerThread) {
                val inlineTask = cachedOrNewTask(raw, permitHeld, onWorkerThread, forUnqueuedInline = true)
                runClaimedCloseTask(inlineTask)
                return InternalHandoff(true, inlineTask)
            }
            InternalHandoff.FAILED
        } catch (_: Throwable) {
            InternalHandoff.FAILED
        }
    }

    private fun cachedOrNewTask(
        raw: InputStream,
        permitHeld: Boolean,
        onWorkerThread: Boolean,
        forUnqueuedInline: Boolean = false,
    ): CloseTask {
        val task = CloseTask(raw, permitHeld, if (onWorkerThread && !forUnqueuedInline) CountDownLatch(1) else null)
        return task
    }

    /** 打开前预留的关闭名额租约：绑定到流（关闭 worker 归还）与未使用归还（open 失败/未执行）互斥且精确一次。 */
    private inner class CloseSlotLease {
        private val settled = AtomicBoolean(false)
        fun claimForStream() {
            check(settled.compareAndSet(false, true)) { "关闭名额租约已结算" }
        }
        fun releaseUnused() {
            if (settled.compareAndSet(false, true)) closeSlots.release()
        }
    }

    private fun acquireCloseSlotBeforeOpen(slotWaitMs: Long, pollMs: Long, isCancelled: () -> Boolean) {
        val timeoutNs = slotWaitMs.coerceAtLeast(1L) * 1_000_000L
        val startNs = System.nanoTime()
        val waitMs = pollMs.coerceIn(5L, 200L)
        var lastRecoveryAttemptNs = startNs - 30_000_000L
        while (true) {
            if (isCancelled()) throw StagingCancelledException()
            // 恢复驱动：预留队列有积压且当前无存活 worker 时主动补启，防止零 worker onAbort 占满名额后永久楔死。
            if (reservedCloseQueue.isNotEmpty() && liveCloseWorkerCount() == 0) {
                val now = System.nanoTime()
                if (now - lastRecoveryAttemptNs >= 25_000_000L) {
                    lastRecoveryAttemptNs = now
                    tryEnsureCloseWorkersStarted()
                }
            }
            if (closeSlots.tryAcquire()) {
                if (isCancelled()) {
                    closeSlots.release()
                    throw StagingCancelledException()
                }
                return
            }
            val elapsedNs = System.nanoTime() - startNs
            if (elapsedNs >= timeoutNs) throw StagingTimeoutException("来源关闭通道繁忙，请稍后重试")
            val remainMs = TimeUnit.NANOSECONDS.toMillis(timeoutNs - elapsedNs).coerceAtLeast(1L)
            try {
                Thread.sleep(minOf(waitMs, remainMs))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw StagingCancelledException()
            }
        }
    }

    /**
     * 打开外部 Provider 流的安全入口：先在 [slotWaitMs] 超时与 [isCancelled] 取消约束下预占关闭名额（背压只在打开前），
     * 再在受控 worker 中执行 [openBlock]。返回流已绑定预占名额，公开 close() 保持可重试契约；
     * open 超时/取消后的迟到流、已入 holder 的流与失败路径由 onAbort 与 onWorkerExit 内部必达收口。
     */
    fun openWithReservedClose(
        timeoutMs: Long,
        slotWaitMs: Long = timeoutMs,
        pollMs: Long = 50L,
        isCancelled: () -> Boolean,
        openBlock: () -> InputStream?,
    ): InputStream? {
        acquireCloseSlotBeforeOpen(slotWaitMs, pollMs, isCancelled)
        val lease = CloseSlotLease()
        val openLock = Any()
        val openAborted = AtomicBoolean(false)
        val holder = AtomicReference<CloseShieldInputStream?>(null)
        return call<InputStream?>(
            timeoutMs = timeoutMs,
            pollMs = pollMs,
            isCancelled = isCancelled,
            onAbort = {
                val pending: CloseShieldInputStream?
                synchronized(openLock) {
                    openAborted.set(true)
                    pending = holder.get()
                }
                if (pending != null) {
                    // 只有确认兜底已接管所有权后才摘除 holder；否则保留引用给 onWorkerExit 的后台兜底继续重试。
                    val handedOff = try { pending.closeInternalFromRunner(onWorkerThread = false) } catch (_: Throwable) { false }
                    if (handedOff) synchronized(openLock) { holder.compareAndSet(pending, null) }
                }
            },
            onWorkerExit = {
                lease.releaseUnused()
                if (openAborted.get()) {
                    val pending = holder.get()
                    if (pending != null) {
                        val handedOff = try { pending.closeInternalFromRunner(onWorkerThread = true) } catch (_: Throwable) { false }
                        if (handedOff) holder.compareAndSet(pending, null)
                    }
                }
            },
        ) { _ ->
            val raw = openBlock()
            if (raw == null) {
                null
            } else {
                val wrapped = CloseShieldInputStream(raw, AtomicBoolean(false), permitHeld = true)
                lease.claimForStream()
                val cancelledNow = isCancelled()
                var shouldAbort = false
                synchronized(openLock) {
                    if (openAborted.get() || cancelledNow) {
                        shouldAbort = true
                    } else {
                        holder.set(wrapped)
                    }
                }
                if (shouldAbort) {
                    val handedOff = try { wrapped.closeInternalFromRunner(onWorkerThread = true) } catch (_: Throwable) { false }
                    if (!handedOff) {
                        // 当前就在后台 IO worker 上且尚未移交所有权：最后兜底直接受控关闭并精确还许可。
                        try { raw.close() } catch (_: Throwable) { } finally { closeSlots.release() }
                    }
                    throw if (cancelledNow) StagingCancelledException() else StagingTimeoutException("来源打开已超时或取消")
                }
                wrapped
            }
        }
    }

    /**
     * 在受控 worker 上执行 [block] 并等待结果。
     * [stallBased] 为 true 时按「距上次 tick 的空闲时长」判超时（适合大文件慢速但在持续传输的 read），
     * 否则按任务总时长判超时（适合 query/open/getType）。取消与超时都会调用一次 [onAbort]。
     * [onWorkerExit] 在线程体退出时精确触发一次（覆盖 future.run 前取消导致 Callable 未执行的路径），供资源租约收尾。
     */
    fun <T> call(
        timeoutMs: Long,
        pollMs: Long = 50L,
        stallBased: Boolean = false,
        isCancelled: () -> Boolean,
        onAbort: () -> Unit = {},
        onWorkerExit: () -> Unit = {},
        block: (tick: () -> Unit) -> T,
    ): T {
        val workerExitCalled = AtomicBoolean(false)
        fun runWorkerExitOnce() {
            if (workerExitCalled.compareAndSet(false, true)) {
                try { onWorkerExit() } catch (_: Throwable) { }
            }
        }
        var workerStarted = false
        try {
            if (isCancelled()) throw StagingCancelledException()
            if (!permits.tryAcquire()) throw StagingTimeoutException("来源并发请求过多")
            val startNs = System.nanoTime()
            val lastActivity = AtomicLong(startNs)
            val permitReleased = AtomicBoolean(false)
            fun releasePermitOnce() {
                if (permitReleased.compareAndSet(false, true)) permits.release()
            }
            val future = FutureTask<T>(Callable<T> {
                block { lastActivity.set(System.nanoTime()) }
            })
            val workerRunnable = Runnable {
                try {
                    future.run()
                } finally {
                    releasePermitOnce()
                    runWorkerExitOnce()
                }
            }
            try {
                val worker = ioThreadFactory(workerRunnable, "staging-provider-io").apply { isDaemon = true }
                worker.start()
                workerStarted = true
            } catch (t: Throwable) {
                future.cancel(true)
                releasePermitOnce()
                throw t
            }
            val timeoutNs = timeoutMs.coerceAtLeast(1L) * 1_000_000L
            val waitMs = pollMs.coerceIn(5L, 200L)
            var aborted = false
            fun abort() {
                if (aborted) return
                aborted = true
                future.cancel(true)
                try { onAbort() } catch (_: Throwable) { }
            }
            try {
                while (true) {
                    if (isCancelled()) {
                        abort()
                        throw StagingCancelledException()
                    }
                    try {
                        val value = future.get(waitMs, TimeUnit.MILLISECONDS)
                        if (isCancelled()) {
                            abort()
                            throw StagingCancelledException()
                        }
                        return value
                    } catch (_: TimeoutException) {
                        val now = System.nanoTime()
                        val expired = if (stallBased) now - lastActivity.get() >= timeoutNs
                        else now - startNs >= timeoutNs
                        if (expired) {
                            abort()
                            throw StagingTimeoutException("来源响应超时")
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                abort()
                throw StagingCancelledException()
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is StagingCancelledException) throw cause
                if (cause is IOException) throw cause
                if (cause is RuntimeException) throw cause
                if (cause is Error) throw cause
                throw IOException("来源读取失败", cause)
            }
        } finally {
            if (!workerStarted) runWorkerExitOnce()
        }
    }
}

/** 确认框展示时的不可变元数据；File 本身只是路径，不能把 File.length() 当作历史快照。 */
internal data class StagingFileSnapshot(
    val file: File,
    val size: Long,
    val modified: FileTime,
    val fileKey: String?,
)

/**
 * 「文件中转站」的纯文件系统实现，不依赖 Android，方便 JVM 单元测试。
 *
 * 列表只返回目录直属、非隐藏、非符号链接的普通文件。删除不跟随链接，也不递归。
 * 导入先写隐藏 part 并 fsync；批次模式再把完整文件藏为 pending，整批确认后才公开。
 * 因而取消、进程被杀以及硬链接不可用的 Android 设备都不会露出 0 字节或半截正式文件。
 */
internal object StagingFiles {

    const val FALLBACK_NAME = "shared_file"
    const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024
    const val MIN_FREE_RESERVE = 512L * 1024 * 1024
    const val PART_PREFIX = ".part-"
    const val PENDING_PREFIX = ".pending-"
    private const val PART_SUFFIX = ".tmp"
    internal const val STALE_PART_MS = 24L * 60 * 60 * 1000
    private const val MAX_NAME_BYTES = 180
    private const val COPY_BUFFER = 64 * 1024
    private const val MAX_NAME_ATTEMPTS = 100_000
    private val LOCK = Any()
    private val CONTROL_CHARS = Regex("[\\u0000-\\u001f\\u007f]")

    fun sanitizeName(raw: String?): String {
        val leaf = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        var name = leaf.replace(CONTROL_CHARS, "_").trim()
        if (name.isEmpty() || name == "." || name == "..") name = FALLBACK_NAME
        while (name.startsWith(".")) name = "_$name"
        name = limitNameBytes(name)
        return if (name.isBlank()) FALLBACK_NAME else name
    }

    fun numberedName(desired: String, index: Int): String {
        if (index <= 0) return desired
        val dot = desired.lastIndexOf('.')
        val hasExtension = dot in 1 until desired.length - 1
        val stem = if (hasExtension) desired.substring(0, dot) else desired
        val extension = if (hasExtension) desired.substring(dot) else ""
        return "$stem ($index)$extension"
    }

    /** listFiles 已保证是直属子项，无需为每个文件再做一次 canonicalFile。 */
    fun listManagedFiles(dir: File): List<File> {
        if (!isRealDirectory(dir)) return emptyList()
        return dir.listFiles()?.filter { entry ->
            !entry.name.startsWith(".") && try {
                Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
        } ?: emptyList()
    }

    fun isManaged(dir: File, file: File): Boolean {
        if (file.name.isEmpty() || file.name.startsWith(".") || !isRealDirectory(dir)) return false
        return try {
            file.absoluteFile.parentFile?.canonicalFile == dir.canonicalFile &&
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        }
    }

    fun deleteManaged(dir: File, file: File): Boolean = try {
        isManaged(dir, file) && Files.deleteIfExists(file.toPath())
    } catch (_: Exception) {
        false
    }

    fun snapshot(files: List<File>): List<StagingFileSnapshot> = files.map { file ->
        val attrs = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            null
        }
        StagingFileSnapshot(
            file = file,
            size = attrs?.size() ?: file.length(),
            modified = attrs?.lastModifiedTime() ?: FileTime.fromMillis(file.lastModified()),
            fileKey = attrs?.fileKey()?.toString(),
        )
    }

    fun matchesSnapshot(file: File, snapshot: StagingFileSnapshot): Boolean {
        if (file.absolutePath != snapshot.file.absolutePath) return false
        val attrs = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            null
        } ?: return false
        return attrs.size() == snapshot.size &&
            attrs.lastModifiedTime() == snapshot.modified &&
            attrs.fileKey()?.toString() == snapshot.fileKey
    }

    /**
     * 清空默认目录项；传入 [targets] 时只删确认框展示过的快照，不误删随后新分享的文件。
     * 子目录始终保留并计数，调用方不能在有 skippedDirectories 时声称已经完全清空。
     */
    fun clearManaged(dir: File, targets: Collection<File>? = null): StagingClearResult {
        if (!isRealDirectory(dir)) {
            val exists = try { Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { false }
            return StagingClearResult(0, 0, if (exists) 1 else 0, 0)
        }
        val entries = dir.listFiles() ?: return StagingClearResult(0, 0, 0, 0)
        val skippedDirectories = entries.count { entry ->
            !entry.name.startsWith(".") && try {
                Files.isDirectory(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
        }
        val selected = targets ?: entries.filterNot { it.name.startsWith(".") }
        var deleted = 0
        var bytes = 0L
        var failed = 0
        for (entry in selected) {
            if (entry.name.startsWith(".")) continue
            try {
                val path = entry.toPath()
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue
                val size = if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) entry.length() else 0L
                if (targets != null) {
                    if (deleteManaged(dir, entry)) {
                        deleted++
                        bytes += size
                    } else if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                        failed++
                    }
                } else if (Files.deleteIfExists(path)) {
                    deleted++
                    bytes += size
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return StagingClearResult(deleted, bytes, failed, skippedDirectories)
    }

    private fun isTemporaryPartName(name: String): Boolean =
        (name.startsWith(PART_PREFIX) || name.startsWith(PENDING_PREFIX)) && name.endsWith(PART_SUFFIX)

    private fun listTemporaryParts(dir: File): List<File> {
        if (!isRealDirectory(dir)) return emptyList()
        return dir.listFiles()?.filter { entry ->
            isTemporaryPartName(entry.name) && try {
                Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
        } ?: emptyList()
    }

    /**
     * 统计未公开文件占用的磁盘字节：可见文件 + 隐藏 `.part` + 隐藏 `.pending`。
     * [excludeBatchId] 用于配额循环时仅排除本批另由调用方累加的 `.pending` 前缀，避免重复计算；
     * 本批仍在写的 `.part` 也计入占用。
     */
    fun occupiedBytes(dir: File, excludeBatchId: String? = null): Long {
        if (!isRealDirectory(dir)) return 0L
        val excludedPending = excludeBatchId?.let { "$PENDING_PREFIX$it-" }
        var bytes = 0L
        for (file in listManagedFiles(dir)) bytes += file.length()
        for (file in listTemporaryParts(dir)) {
            if (excludedPending != null && file.name.startsWith(excludedPending)) continue
            bytes += file.length()
        }
        return bytes
    }

    fun purgeStaleParts(dir: File, now: Long = System.currentTimeMillis(), maxAgeMs: Long = STALE_PART_MS): Int {
        if (!isRealDirectory(dir)) return 0
        var deleted = 0
        for (entry in listTemporaryParts(dir)) {
            try {
                if (entry.lastModified() < now - maxAgeMs && entry.delete()) deleted++
            } catch (_: Exception) {
                // 隐藏临时文件清理失败不影响导入，也不会被列表或上传选中。
            }
        }
        return deleted
    }

    /** 按批次删除隐藏文件；可重复调用，用来兜底来源流永久阻塞时的取消清理。 */
    fun deleteBatch(dir: File, batchId: String) {
        if (!isRealDirectory(dir)) return
        val partPrefix = "$PART_PREFIX$batchId-"
        val pendingPrefix = "$PENDING_PREFIX$batchId-"
        for (entry in dir.listFiles() ?: return) {
            if (!entry.name.startsWith(partPrefix) && !entry.name.startsWith(pendingPrefix)) continue
            try {
                if (!Files.isDirectory(entry.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(entry.toPath())
                }
            } catch (_: Exception) {
                // 稍后的 worker finally 和超时清理还会再试。
            }
        }
    }

    /**
     * 保存一个流。[expectedSize] 仅用于进度和明显截断检测，绝不用于信任来源的空间声明。
     * 每块写入前都按已写字节检查单文件/总量上限以及真实可用空间，未知 SIZE 也受限。
     * [batchId] 非空时返回隐藏 pending，必须由 [publishPending] 才会公开到中转站。
     */
    fun copyAtomically(
        input: InputStream,
        dir: File,
        desiredName: String,
        expectedSize: Long?,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long?) -> Unit,
        limits: StagingCopyLimits = StagingCopyLimits(),
        usableSpace: () -> Long = { dir.usableSpace },
        batchId: String? = null,
    ): File {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("无法创建中转站目录")
        if (!isRealDirectory(dir)) throw IOException("中转站目录异常")
        purgeStaleParts(dir)
        val allowed = minOf(limits.maxFileBytes, limits.totalRemainingBytes)
        if (allowed <= 0L) throw StagingTooLargeException(allowed)
        val prefix = if (batchId == null) PART_PREFIX else "$PART_PREFIX$batchId-"
        val part = File.createTempFile(prefix, PART_SUFFIX, dir)
        try {
            var copied = 0L
            try {
                FileOutputStream(part).use { out ->
                    val src = if (input is BufferedInputStream) input else BufferedInputStream(input)
                    val buffer = ByteArray(COPY_BUFFER)
                    while (true) {
                        if (isCancelled()) throw StagingCancelledException()
                        val n = src.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        val required = copied + n
                        if (required > allowed) throw StagingTooLargeException(allowed)
                        val usable = usableSpace()
                        // usableSpace == 0 视为查询失败，真正的 ENOSPC 由写入异常兜底。
                        // usableSpace 已扣掉之前写入的块，所以这里只检查本块，避免重复累计。
                        if (usable > 0 && n > usable - limits.minFreeReserve) {
                            throw StagingNoSpaceException()
                        }
                        out.write(buffer, 0, n)
                        copied = required
                        onProgress(copied, expectedSize)
                    }
                    // 某些云盘在 EOF 后 close 才报错；完整字节已拿到，不能因此丢弃文件。
                    // runner 受管流统一走最终所有者内部收口：入队失败由 runner 接管，不把公开 close 的调度 OOME/ISE 漏成另一条泄漏路径。
                    try {
                        val managed = input as? StagingRunnerManagedStream
                        if (managed != null) managed.closeByFinalOwner() else src.close()
                    } catch (_: Exception) { }
                    out.fd.sync()
                }
            } catch (e: IOException) {
                if (e is StagingCancelledException || e is StagingNoSpaceException || e is StagingTooLargeException) throw e
                if (isNoSpace(e)) throw StagingNoSpaceException()
                throw e
            }
            if (isCancelled()) throw StagingCancelledException()
            // SIZE 经常不准，所以不要求完全相等；但正常 EOF 连声明的一半都不到，明显是截断。
            if (expectedSize != null && expectedSize > 0 && copied < expectedSize / 2) {
                throw IOException("来源文件提前结束：声明 $expectedSize 字节，实际 $copied 字节")
            }
            return if (batchId == null) {
                placeAtomically(dir, part, desiredName)
            } else {
                val pending = File(dir, "$PENDING_PREFIX$batchId-${UUID.randomUUID()}$PART_SUFFIX")
                if (!part.renameTo(pending)) throw IOException("无法暂存中转文件")
                pending
            }
        } catch (t: Throwable) {
            try { part.delete() } catch (_: Exception) { }
            throw t
        }
    }

    /** 只在整批提交时公开完整文件；重名仍自动编号，不覆盖已有文件。 */
    fun publishPending(dir: File, pending: File, desiredName: String): File {
        if (!pending.name.startsWith(PENDING_PREFIX) || !isRealDirectory(dir)) throw IOException("无效的待提交文件")
        try {
            if (pending.absoluteFile.parentFile?.canonicalFile != dir.canonicalFile ||
                !Files.isRegularFile(pending.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) throw IOException("待提交文件不存在")
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("无法检查待提交文件", e)
        }
        return placeAtomically(dir, pending, desiredName)
    }

    fun isNoSpace(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            val message = (current.message ?: "").lowercase()
            if (message.contains("enospc") || message.contains("no space left")) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun isRealDirectory(dir: File): Boolean = try {
        val path = dir.toPath()
        !Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
    } catch (_: Exception) {
        false
    }

    private fun limitNameBytes(name: String): String {
        if (name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return name
        val dot = name.lastIndexOf('.')
        val extension = if (dot in 1 until name.length - 1) name.substring(dot).take(32) else ""
        var stem = if (extension.isEmpty()) name else name.substring(0, dot)
        while (stem.isNotEmpty() && (stem + extension).toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) {
            stem = stem.dropLast(1)
        }
        val result = (stem.ifEmpty { FALLBACK_NAME } + extension).trim()
        return result.ifEmpty { FALLBACK_NAME }
    }

    /** 文件锁同时覆盖普通/远程进程，保证不支持硬链接时也不会互相改名覆盖。 */
    private fun <T> withPlacementLock(dir: File, block: () -> T): T {
        val lockFile = File(dir, ".placement.lock")
        return synchronized(LOCK) {
            FileOutputStream(lockFile, true).channel.use { channel ->
                channel.lock().use { block() }
            }
        }
    }

    private fun placeAtomically(dir: File, part: File, desiredName: String): File = withPlacementLock(dir) {
        val base = sanitizeName(desiredName)
        var index = 0
        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, numberedName(base, index))
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createLink(candidate.toPath(), part.toPath())
                    try { Files.deleteIfExists(part.toPath()) } catch (_: Exception) { }
                    return@withPlacementLock candidate
                } catch (_: FileAlreadyExistsException) {
                    // 另一个进程刚占了这个名字。
                } catch (_: UnsupportedOperationException) {
                    return@withPlacementLock placeByRenameLocked(dir, part, base)
                } catch (_: IOException) {
                    // Android 的 app_data_file SELinux 策略通常在这里拒绝硬链接。
                    return@withPlacementLock placeByRenameLocked(dir, part, base)
                }
            }
            index++
        }
        throw IOException("无法为中转文件分配文件名")
    }

    /** 不创建可见的 0 字节占位；完整隐藏文件在锁内直接 rename 到最终名字。 */
    private fun placeByRenameLocked(dir: File, part: File, base: String): File {
        var index = 0
        while (index < MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, numberedName(base, index))
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (part.renameTo(candidate)) return candidate
                if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("无法保存中转文件")
                }
            }
            index++
        }
        throw IOException("无法为中转文件分配文件名")
    }
}
