package com.kimbox

import android.content.Context
import android.net.Uri
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.function.Supplier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** StagingIoRunner 关闭必达与取消许可精确归还的确定性回归 + 压力测试（纯 JVM）。 */
class StagingIoRunnerRaceTest {

    private class TrackingStream(private val onClosed: () -> Unit) : ByteArrayInputStream(ByteArray(1)) {
        private val closedOnce = AtomicBoolean(false)
        val closeCalls = AtomicInteger(0)
        override fun close() {
            closeCalls.incrementAndGet()
            if (closedOnce.compareAndSet(false, true)) onClosed()
        }
    }

    @Test
    fun reviewProbeCloseSaturationDoesNotLoseThirdClose() {
        val runner = StagingIoRunner()
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val done = CountDownLatch(3)
        val thirdCloseCalls = AtomicInteger(0)
        try {
            repeat(2) {
                runner.closeAsync(object : ByteArrayInputStream(byteArrayOf()) {
                    override fun close() {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        done.countDown()
                    }
                })
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val wrapped = runner.nonBlockingCloseStream(object : ByteArrayInputStream(byteArrayOf()) {
                override fun close() {
                    thirdCloseCalls.incrementAndGet()
                    done.countDown()
                }
            }, AtomicBoolean(false))
            wrapped.close()
            release.countDown()
            Thread.sleep(150)
            wrapped.close()
            assertTrue("unclosed count=" + done.count, done.await(2, TimeUnit.SECONDS))
            assertEquals("底层第三个流必须恰好关闭一次", 1, thirdCloseCalls.get())
            assertEquals(2, runner.closeThreadsCreated.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun saturatedCloseWorkersAcceptHundredsOfConcurrentClosesAndCloseAllExactlyOnce() {
        val runner = StagingIoRunner(maxConcurrent = 4, closeWorkerCount = 2, maxCloseBacklog = 256)
        val slowStarted = CountDownLatch(2)
        val releaseSlow = CountDownLatch(1)
        val slowClosed = CountDownLatch(2)
        val slowCalls = AtomicInteger(0)
        val fastClosed = CountDownLatch(200)
        val streams = java.util.Collections.synchronizedList(mutableListOf<TrackingStream>())
        fun newStream(): TrackingStream {
            val s = TrackingStream { fastClosed.countDown() }
            streams.add(s)
            return s
        }

        repeat(2) {
            runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                override fun close() {
                    slowStarted.countDown()
                    releaseSlow.await(5, TimeUnit.SECONDS)
                    slowCalls.incrementAndGet()
                    slowClosed.countDown()
                }
            })
        }
        assertTrue(slowStarted.await(2, TimeUnit.SECONDS))

        val submitErrors = AtomicReference<Throwable?>(null)
        val submitDone = CountDownLatch(8)
        val startNs = System.nanoTime()
        repeat(8) { t ->
            Thread {
                try {
                    repeat(25) { i ->
                        if ((t + i) % 2 == 0) {
                            val s = newStream()
                            val wrapped = runner.nonBlockingCloseStream(s, AtomicBoolean(false))
                            wrapped.close()
                            wrapped.close()
                        } else {
                            runner.closeAsync(newStream())
                        }
                    }
                } catch (e: Throwable) {
                    submitErrors.compareAndSet(null, e)
                } finally {
                    submitDone.countDown()
                }
            }.apply { isDaemon = true; start() }
        }
        assertTrue("提交关闭不应被繁忙 close worker 阻塞", submitDone.await(3, TimeUnit.SECONDS))
        val submitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertNull(submitErrors.get())
        assertTrue("提交耗时 $submitMs ms 过长", submitMs < 2_000L)
        assertEquals("每个 runner 固定只创建 2 个关闭线程", 2, runner.closeThreadsCreated.get())
        assertEquals("200 个流已入队但未完成", 200, streams.size)
        // 慢 close 释放前，200 个已提交流一个都不应被提前关闭，且底层流都还没有被调用 close。
        assertEquals(200L, fastClosed.count)
        assertEquals(0, slowCalls.get())

        releaseSlow.countDown()
        assertTrue("慢关闭必须完成", slowClosed.await(5, TimeUnit.SECONDS))
        assertTrue("释放后 200 个排队关闭必须在有界时间内完成", fastClosed.await(5, TimeUnit.SECONDS))
        assertEquals(2, slowCalls.get())
        for (s in streams) assertEquals(1, s.closeCalls.get())

        // 多轮饱和/恢复后许可不泄漏：再次阻塞 2 个 worker 并关闭 20 个快流，释放后全部各关闭一次。
        repeat(3) {
            val roundStart = CountDownLatch(2)
            val roundRelease = CountDownLatch(1)
            val slowDone = CountDownLatch(2)
            val fastDone = CountDownLatch(20)
            val roundCalls = java.util.Collections.synchronizedList(mutableListOf<TrackingStream>())
            repeat(2) {
                runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                    override fun close() {
                        roundStart.countDown()
                        roundRelease.await(5, TimeUnit.SECONDS)
                        slowDone.countDown()
                    }
                })
            }
            assertTrue(roundStart.await(2, TimeUnit.SECONDS))
            repeat(20) {
                val s = TrackingStream { fastDone.countDown() }
                roundCalls.add(s)
                runner.nonBlockingCloseStream(s, AtomicBoolean(false)).close()
            }
            roundRelease.countDown()
            assertTrue(slowDone.await(5, TimeUnit.SECONDS))
            assertTrue(fastDone.await(5, TimeUnit.SECONDS))
            for (s in roundCalls) assertEquals(1, s.closeCalls.get())
        }
        assertEquals(2, runner.closeThreadsCreated.get())
    }

    @Test
    fun deterministicCancelBeforeFutureRunReleasesPermitOnlyWhenWorkerExits() {
        val gates = AtomicReference<Pair<CountDownLatch, CountDownLatch>>()
        val currentRoundWorkers = AtomicReference<MutableList<Thread>>()
        val runner = StagingIoRunner(
            maxConcurrent = 4,
            ioThreadFactory = { r, name ->
                val pair = gates.get()
                val t = Thread({
                    pair.first.countDown()
                    pair.second.await()
                    r.run()
                }, name).apply { isDaemon = true }
                currentRoundWorkers.get().add(t)
                t
            },
        )

        repeat(3) {
            val roundWorkers = java.util.Collections.synchronizedList(mutableListOf<Thread>())
            currentRoundWorkers.set(roundWorkers)
            val beforeRun = CountDownLatch(4)
            val go = CountDownLatch(1)
            gates.set(beforeRun to go)
            val cancelled = AtomicBoolean(false)
            val bodyEntered = AtomicInteger(0)
            val errors = AtomicReference<Throwable?>(null)
            val callers = CountDownLatch(4)

            repeat(4) {
                Thread {
                    try {
                        runner.call(timeoutMs = 5_000, pollMs = 10, isCancelled = { cancelled.get() }) {
                            bodyEntered.incrementAndGet()
                            true
                        }
                        errors.compareAndSet(null, AssertionError("被取消调用不应返回成功"))
                    } catch (_: StagingCancelledException) {
                    } catch (t: Throwable) {
                        errors.compareAndSet(null, t)
                    } finally {
                        callers.countDown()
                    }
                }.apply { isDaemon = true; start() }
            }

            assertTrue(beforeRun.await(3, TimeUnit.SECONDS))
            cancelled.set(true)
            assertTrue(callers.await(3, TimeUnit.SECONDS))
            assertNull(errors.get())
            assertEquals("future.run() 未进入前 callable 体绝不可执行", 0, bodyEntered.get())

            // 线程仍存活但未进 future.run()：取消绝不能提前归还许可，第 5 个请求必须立即快速失败。
            val fifthBodyRan = AtomicBoolean(false)
            assertThrows(StagingTimeoutException::class.java) {
                runner.call(timeoutMs = 2_000, pollMs = 10, isCancelled = { false }) {
                    fifthBodyRan.set(true)
                    true
                }
            }
            assertFalse(fifthBodyRan.get())
            assertEquals("被拒的第 5 个请求不得创建额外线程", 4, roundWorkers.size)

            go.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            for (t in roundWorkers) {
                val remainMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1L)
                t.join(remainMs)
                assertFalse(t.isAlive)
            }
            assertEquals(0, bodyEntered.get())

            // 恰好归还 4 个许可：4 个正常任务可同时进入，不多不少。
            val allEntered = CountDownLatch(4)
            val results = AtomicInteger(0)
            val normalThreads = (1..4).map {
                Thread {
                    val r = runner.call(timeoutMs = 3_000, pollMs = 10, isCancelled = { false }) {
                        allEntered.countDown()
                        allEntered.await(2, TimeUnit.SECONDS)
                        1
                    }
                    results.addAndGet(r)
                }
            }
            normalThreads.forEach { it.start() }
            normalThreads.forEach { it.join(4_000) }
            assertEquals(4, results.get())
        }
        // 3 轮共创建 4*3 取消线程 + 4*3 恢复线程 = 24 个，全部由工厂显式创建。
    }

    @Test
    fun rapidCancellationStressMatchesReviewProbeAndRecoversPermits() {
        val runner = StagingIoRunner(4)
        repeat(100) {
            val checks = AtomicInteger()
            try {
                runner.call(1000, isCancelled = { checks.incrementAndGet() > 1 }) { true }
            } catch (_: StagingCancelledException) {
            } catch (_: StagingTimeoutException) {
            }
        }
        // 等待被中止的 worker 线程退出（卡死时许可不提前释放），随后普通请求恢复。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var recovered = false
        while (System.nanoTime() < deadline && !recovered) {
            try {
                recovered = runner.call(500, pollMs = 10, isCancelled = { false }) { true }
            } catch (_: StagingTimeoutException) {
                Thread.sleep(20)
            }
        }
        assertTrue("评审 100 次快速取消后普通请求必须恢复", recovered)
    }

    @Test
    fun threadStartFailureReleasesPermitOnceAndCancelsCallable() {
        var failStarts = true
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            ioThreadFactory = { r, name ->
                if (!failStarts) return@StagingIoRunner Thread(r, name).apply { isDaemon = true }
                object : Thread(r, name) {
                    override fun start() {
                        throw OutOfMemoryError("synthetic native thread start failure")
                    }
                }
            },
        )
        val bodyRan = AtomicBoolean(false)
        assertThrows(OutOfMemoryError::class.java) {
            runner.call(timeoutMs = 1_000, isCancelled = { false }) {
                bodyRan.set(true)
                true
            }
        }
        assertFalse(bodyRan.get())

        failStarts = false
        assertEquals(7, runner.call(timeoutMs = 1_000, pollMs = 10, isCancelled = { false }) { 7 })
    }

    @Test
    fun addendumCounterexampleRawCloseAsyncAndWrapperNeverHangCallerOnFullSlots() {
        for (capacity in listOf(2, 4)) {
            val workers = 2.coerceAtMost(capacity)
            val runner = StagingIoRunner(maxConcurrent = 4, closeWorkerCount = workers, maxCloseBacklog = capacity)
            val stuckStarted = CountDownLatch(workers)
            val releaseStuck = CountDownLatch(1)
            val stuckDone = CountDownLatch(workers)
            repeat(capacity) { i ->
                runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                    override fun close() {
                        if (i < workers) stuckStarted.countDown()
                        releaseStuck.await(5, TimeUnit.SECONDS)
                        stuckDone.countDown()
                    }
                })
            }
            assertTrue(stuckStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(100)

            val extraRawClosed = AtomicInteger(0)
            val extraWrappedClosed = AtomicInteger(0)
            val callerFinished = CountDownLatch(1)
            val callerError = AtomicReference<Throwable?>(null)
            val caller = Thread({
                try {
                    runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                        override fun close() { extraRawClosed.incrementAndGet() }
                    })
                    val wrapped = runner.nonBlockingCloseStream(object : ByteArrayInputStream(ByteArray(1)) {
                        override fun close() { extraWrappedClosed.incrementAndGet() }
                    }, AtomicBoolean(false))
                    wrapped.close()
                } catch (t: Throwable) {
                    callerError.set(t)
                } finally {
                    callerFinished.countDown()
                }
            }, "addendum-counterexample-caller").apply { isDaemon = true; start() }

            val finished = callerFinished.await(500, TimeUnit.MILLISECONDS)
            releaseStuck.countDown()
            assertTrue("maxCloseBacklog=$capacity 时名额占满后调用线程不得卡住", finished)
            assertNull(callerError.get())
            assertTrue(stuckDone.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && (extraRawClosed.get() != 1 || extraWrappedClosed.get() != 1)) {
                Thread.sleep(20)
            }
            assertEquals(1, extraRawClosed.get())
            assertEquals(1, extraWrappedClosed.get())
            assertEquals(workers, runner.closeThreadsCreated.get())
        }
    }

    @Test
    fun beyondCapacityUnreservedOverflowHasBoundedQueueThreadsAndRecovers() {
        val runner = StagingIoRunner(maxConcurrent = 4, closeWorkerCount = 2, maxCloseBacklog = 4)
        val stuckStarted = CountDownLatch(2)
        val releaseStuck = CountDownLatch(1)
        val stuckClosed = AtomicInteger(0)
        repeat(4) { i ->
            runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                override fun close() {
                    if (i < 2) {
                        stuckStarted.countDown()
                        releaseStuck.await(5, TimeUnit.SECONDS)
                    }
                    stuckClosed.incrementAndGet()
                }
            })
        }
        assertTrue(stuckStarted.await(2, TimeUnit.SECONDS))
        val settleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < settleDeadline && (runner.availableCloseSlots != 0 || runner.queuedCloseCount != 2)) {
            Thread.sleep(10)
        }
        // 4 个许可全占用：2 个 running 在 worker 上，2 个在专用预留队列。
        assertEquals(0, runner.availableCloseSlots)
        assertEquals(2, runner.queuedCloseCount)

        // 未预留溢出不占许可、只进独立的未预留队列（独立硬容量 4），绝不占用预留队列槽位。
        val unreservedClosed = AtomicInteger(0)
        val startNs = System.nanoTime()
        repeat(4) {
            runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                override fun close() { unreservedClosed.incrementAndGet() }
            })
        }
        assertEquals(0, runner.availableCloseSlots)
        assertEquals(2 + 4, runner.queuedCloseCount)
        assertEquals("预留队列内容不得被未预留任务改变", 2, runner.queuedCloseCount - 4)
        assertEquals("两个 worker 仍卡死时未预留任务不得被提前关闭", 0, unreservedClosed.get())
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs) < 200L)

        // 未预留队列与许可同时 100% 满：额外未预留 closeAsync 与包装 close 快速失败且不内联 close、不静默吞流。
        val rejected = TrackingStream { }
        val rejectStart = System.nanoTime()
        assertThrows(StagingTimeoutException::class.java) { runner.closeAsync(rejected) }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - rejectStart) < 100L)
        assertEquals(0, rejected.closeCalls.get())

        val rawW = TrackingStream { }
        val wrappedW = runner.nonBlockingCloseStream(rawW, AtomicBoolean(false))
        assertThrows(StagingTimeoutException::class.java) { wrappedW.close() }
        assertEquals(0, rawW.closeCalls.get())
        assertEquals(6, runner.queuedCloseCount)
        assertEquals(2, runner.closeThreadsCreated.get())

        // 释放卡死 close 后精确等待恢复不变量（不使用永假条件空转）。
        releaseStuck.countDown()
        val targetSlots = 4
        val targetStuck = 4
        val targetUnreserved = 4
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (System.nanoTime() < deadline) {
            val recovered = runner.availableCloseSlots == targetSlots &&
                runner.queuedCloseCount == 0 &&
                stuckClosed.get() == targetStuck &&
                unreservedClosed.get() == targetUnreserved
            if (recovered) break
            Thread.sleep(20)
        }
        assertEquals(4, stuckClosed.get())
        assertEquals(4, unreservedClosed.get())
        assertEquals(0, runner.queuedCloseCount)
        assertEquals(4, runner.availableCloseSlots)
        assertEquals(2, runner.closeThreadsCreated.get())

        // 此前首次 close 失败的包装流重试必须成功且只关一次。
        wrappedW.close()
        val retryEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < retryEnd && (rawW.closeCalls.get() != 1 || runner.availableCloseSlots != 4)) Thread.sleep(10)
        assertEquals(1, rawW.closeCalls.get())
        assertEquals(4, runner.availableCloseSlots)

        // 恢复后正常预占开流/关流不受影响。
        val recoveredRaw = TrackingStream { }
        val recovered = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) {
            recoveredRaw
        }!!
        recovered.close()
        val drainEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < drainEnd && (recoveredRaw.closeCalls.get() != 1 || runner.availableCloseSlots != 4)) Thread.sleep(10)
        assertEquals(1, recoveredRaw.closeCalls.get())
        assertEquals(4, runner.availableCloseSlots)
    }

    @Test
    fun preOpenCloseSlotBackpressureIsCancellableBoundedAndRecoversWithoutOpeningStream() {
        val runner = StagingIoRunner(maxConcurrent = 4, closeWorkerCount = 2, maxCloseBacklog = 4)
        val stuckStarted = CountDownLatch(2)
        val releaseStuck = CountDownLatch(1)
        val stuckDone = CountDownLatch(2)
        repeat(4) { i ->
            runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                override fun close() {
                    if (i < 2) {
                        stuckStarted.countDown()
                        releaseStuck.await(5, TimeUnit.SECONDS)
                        stuckDone.countDown()
                    }
                }
            })
        }
        assertTrue(stuckStarted.await(2, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(0, runner.availableCloseSlots)

        val openCalls = AtomicInteger(0)
        val t0 = System.nanoTime()
        assertThrows(StagingTimeoutException::class.java) {
            runner.openWithReservedClose(timeoutMs = 5_000, slotWaitMs = 250, pollMs = 20, isCancelled = { false }) {
                openCalls.incrementAndGet()
                ByteArrayInputStream(ByteArray(4))
            }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("打开前名额背压应在有界超时内返回，实际 ${elapsedMs}ms", elapsedMs in 200L..2_000L)
        assertEquals("名额耗尽时背压必须发生在打开 Provider 流之前", 0, openCalls.get())
        assertEquals(0, runner.availableCloseSlots)
        assertEquals(2, runner.closeThreadsCreated.get())

        // 长名额等待可被 isCancelled 在远小于 slotWaitMs 的时间内打断，且不打开流。
        val cancelFlag = AtomicBoolean(false)
        val cancelledError = AtomicReference<Throwable?>(null)
        val cancelCaller = Thread({
            try {
                runner.openWithReservedClose(timeoutMs = 5_000, slotWaitMs = 15_000, pollMs = 20, isCancelled = { cancelFlag.get() }) {
                    openCalls.incrementAndGet()
                    ByteArrayInputStream(ByteArray(4))
                }
                cancelledError.set(AssertionError("取消路径不应返回流"))
            } catch (e: StagingCancelledException) {
                cancelledError.set(e)
            } catch (t: Throwable) {
                cancelledError.set(t)
            }
        }, "pre-open-slot-cancel-caller").apply { isDaemon = true; start() }
        Thread.sleep(150)
        val cancelAt = System.nanoTime()
        cancelFlag.set(true)
        cancelCaller.join(1_000)
        assertFalse("取消后预占名额等待线程必须立即退出", cancelCaller.isAlive)
        assertTrue(cancelledError.get() is StagingCancelledException)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelAt) < 500L)
        assertEquals(0, openCalls.get())

        assertThrows(StagingCancelledException::class.java) {
            runner.openWithReservedClose(timeoutMs = 5_000, slotWaitMs = 5_000, pollMs = 20, isCancelled = { true }) {
                openCalls.incrementAndGet()
                ByteArrayInputStream(ByteArray(4))
            }
        }
        assertEquals(0, openCalls.get())

        // 释放卡死 close 后名额恢复，后续正常开流/关流可反复进行且每次恰好关闭一次。
        releaseStuck.countDown()
        assertTrue(stuckDone.await(3, TimeUnit.SECONDS))
        val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < drainDeadline && runner.availableCloseSlots != 4) Thread.sleep(20)
        assertEquals(4, runner.availableCloseSlots)

        repeat(3) {
            val raw = TrackingStream { }
            val stream = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) {
                raw
            }!!
            assertEquals(0, raw.closeCalls.get())
            stream.close()
            stream.close()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < end && (raw.closeCalls.get() != 1 || runner.availableCloseSlots != 4)) Thread.sleep(10)
            assertEquals(1, raw.closeCalls.get())
            assertEquals(4, runner.availableCloseSlots)
        }
        assertEquals(2, runner.closeThreadsCreated.get())
    }

    @Test
    fun lateOpenStreamAfterTimeoutIsClosedAndSlotPermitReleasedExactlyOnce() {
        val runner = StagingIoRunner(maxConcurrent = 4, closeWorkerCount = 2, maxCloseBacklog = 4)
        val openGate = CountDownLatch(1)
        val openEntered = CountDownLatch(1)
        val lateRaw = TrackingStream { }
        assertThrows(StagingTimeoutException::class.java) {
            runner.openWithReservedClose(timeoutMs = 250, slotWaitMs = 1_000, pollMs = 10, isCancelled = { false }) {
                openEntered.countDown()
                while (openGate.count != 0L) {
                    try { openGate.await() } catch (_: InterruptedException) { }
                }
                lateRaw
            }
        }
        assertEquals(0L, openEntered.count)
        // 打开 worker 尚未退出，迟到流仍可能返回：预占的关闭名额在 worker 存活期间不得提前释放。
        assertEquals(3, runner.availableCloseSlots)
        assertEquals(0, lateRaw.closeCalls.get())

        openGate.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline && (lateRaw.closeCalls.get() != 1 || runner.availableCloseSlots != 4)) Thread.sleep(20)
        assertEquals(1, lateRaw.closeCalls.get())
        assertEquals(4, runner.availableCloseSlots)

        // IO 并发许可也必须已恢复：连续正常打开 4 个（maxConcurrent=4）全部成功并关闭。
        val raws = (1..4).map { TrackingStream { } }
        val streams = raws.map {
            runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { it }!!
        }
        streams.forEach { it.close() }
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < end && (runner.availableCloseSlots != 4 || raws.any { it.closeCalls.get() != 1 })) Thread.sleep(20)
        for (r in raws) assertEquals(1, r.closeCalls.get())
        assertEquals(4, runner.availableCloseSlots)
    }

    @Test
    fun openTimeoutRaceNeverLeaksOrDoubleClosesStreamsAndRecoversSlots() {
        val total = 40
        val runner = StagingIoRunner(maxConcurrent = total, closeWorkerCount = 2, maxCloseBacklog = 64)
        val produced = java.util.Collections.synchronizedList(mutableListOf<TrackingStream>())
        val openBodyRuns = AtomicInteger(0)
        val returnedOk = AtomicInteger(0)
        val timedOut = AtomicInteger(0)
        val cancelled = AtomicInteger(0)
        val unexpected = AtomicReference<Throwable?>(null)
        val ready = CountDownLatch(total)
        val startGun = CountDownLatch(1)
        val callersDone = CountDownLatch(total)

        val callers = (1..total).map { idx ->
            Thread({
                ready.countDown()
                try { startGun.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                try {
                    val s = runner.openWithReservedClose(timeoutMs = 400, slotWaitMs = 2_000, pollMs = 5, isCancelled = { false }) {
                        openBodyRuns.incrementAndGet()
                        // 偶数索引快速完成（<timeoutMs），奇数索引超时后才返回迟到流（>timeoutMs）
                        val sleepUntil = System.currentTimeMillis() + (if (idx % 2 == 0) 15L else 650L)
                        while (true) {
                            val remain = sleepUntil - System.currentTimeMillis()
                            if (remain <= 0L) break
                            try { Thread.sleep(remain) } catch (_: InterruptedException) { }
                        }
                        TrackingStream { }.also { produced.add(it) }
                    }
                    s?.close()
                    returnedOk.incrementAndGet()
                } catch (_: StagingTimeoutException) {
                    timedOut.incrementAndGet()
                } catch (_: StagingCancelledException) {
                    cancelled.incrementAndGet()
                } catch (t: Throwable) {
                    unexpected.compareAndSet(null, t)
                } finally {
                    callersDone.countDown()
                }
            }, "open-race-caller-$idx").apply { isDaemon = true; start() }
        }

        assertTrue(ready.await(2, TimeUnit.SECONDS))
        startGun.countDown()
        assertTrue("40 个并发调用线程必须全部结束等待", callersDone.await(5, TimeUnit.SECONDS))

        // 等待全部 worker 产流完毕（奇数分支 650ms 后产出）并关闭完成。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val allClosed = produced.size == total && produced.all { it.closeCalls.get() == 1 }
            if (allClosed && runner.availableCloseSlots == 64 && runner.queuedCloseCount == 0) break
            Thread.sleep(20)
        }

        assertNull("不应出现未分类异常", unexpected.get())
        assertEquals("全部 40 个线程都必须真实进入 openBlock（不得在门口被 IO 许可秒拒）", total, openBodyRuns.get())
        assertEquals("20 个快速 open 应正常返回", 20, returnedOk.get())
        assertEquals("20 个慢 open 应超时返回", 20, timedOut.get())
        assertEquals("本测试未触发主动取消", 0, cancelled.get())
        assertEquals("每个 openBlock 都必须产出一个流", total, produced.size)
        for (p in produced) assertEquals("每个打开的正常/迟到流都必须恰好关闭一次", 1, p.closeCalls.get())
        assertEquals(64, runner.availableCloseSlots)
        assertEquals(0, runner.queuedCloseCount)

        val finalRaw = TrackingStream { }
        val finalStream = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { finalRaw }!!
        finalStream.close()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < end && (finalRaw.closeCalls.get() != 1 || runner.availableCloseSlots != 64)) Thread.sleep(10)
        assertEquals(1, finalRaw.closeCalls.get())
        assertEquals(64, runner.availableCloseSlots)
    }

    @Test
    fun openWithReservedCloseCancelledBeforeWorkerRunReleasesCloseSlotOnlyOnWorkerExit() {
        val beforeRun = CountDownLatch(1)
        val workerGate = CountDownLatch(1)
        val runner = StagingIoRunner(
            maxConcurrent = 2,
            closeWorkerCount = 2,
            maxCloseBacklog = 2,
            ioThreadFactory = { r, name ->
                Thread({
                    beforeRun.countDown()
                    workerGate.await(5, TimeUnit.SECONDS)
                    r.run()
                }, name).apply { isDaemon = true }
            },
        )
        val cancelFlag = AtomicBoolean(false)
        val openCalls = AtomicInteger(0)
        val callerErr = AtomicReference<Throwable?>(null)
        val callerDone = CountDownLatch(1)
        Thread({
            try {
                runner.openWithReservedClose(timeoutMs = 5_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { cancelFlag.get() }) {
                    openCalls.incrementAndGet()
                    ByteArrayInputStream(ByteArray(1))
                }
                callerErr.set(AssertionError("取消调用不应成功"))
            } catch (e: StagingCancelledException) {
                // 预期取消
            } catch (t: Throwable) {
                callerErr.set(t)
            } finally {
                callerDone.countDown()
            }
        }, "pre-run-cancel-open-caller").apply { isDaemon = true; start() }

        assertTrue(beforeRun.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        cancelFlag.set(true)
        assertTrue(callerDone.await(2, TimeUnit.SECONDS))
        assertNull(callerErr.get())
        assertEquals("future.run() 前取消时 openBlock 不得执行", 0, openCalls.get())
        // worker 线程仍卡在 future.run() 前：IO 许可与关闭名额都不得提前释放。
        assertEquals(1, runner.availableCloseSlots)

        workerGate.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline && runner.availableCloseSlots != 2) Thread.sleep(20)
        assertEquals(2, runner.availableCloseSlots)
        assertEquals(0, openCalls.get())

        val raw = TrackingStream { }
        val s = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { raw }!!
        s.close()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < end && raw.closeCalls.get() != 1) Thread.sleep(10)
        assertEquals(1, raw.closeCalls.get())
        assertEquals(2, runner.availableCloseSlots)
    }

    @Test
    fun unreservedOverflowQueueNeverStealsReservedCloseCapacity() {
        // 与复审探针同构：未预留任务把独立未预留队列填满后，已预占许可的预留流关闭仍必达且不抛错。
        val runner = StagingIoRunner(maxConcurrent = 4, closeWorkerCount = 2, maxCloseBacklog = 2)
        val sEntered = CountDownLatch(2)
        val releaseS0 = CountDownLatch(1)
        val releaseS1 = CountDownLatch(1)
        val u0Entered = CountDownLatch(1)
        val releaseU0 = CountDownLatch(1)
        val releaseROpen = CountDownLatch(1)
        val rOpenEntered = CountDownLatch(1)
        val rDone = CountDownLatch(1)
        val rResult = AtomicReference<String>("not-finished")
        val rawR = TrackingStream { }

        val s0 = object : ByteArrayInputStream(ByteArray(1)) {
            override fun close() { sEntered.countDown(); releaseS0.await(5, TimeUnit.SECONDS) }
        }
        val s1 = object : ByteArrayInputStream(ByteArray(1)) {
            override fun close() { sEntered.countDown(); releaseS1.await(5, TimeUnit.SECONDS) }
        }
        val u0 = object : ByteArrayInputStream(ByteArray(1)) {
            override fun close() { u0Entered.countDown(); releaseU0.await(5, TimeUnit.SECONDS) }
        }
        try {
            runner.closeAsync(s0)
            runner.closeAsync(s1)
            assertTrue(sEntered.await(2, TimeUnit.SECONDS))
            assertEquals(0, runner.availableCloseSlots)
            runner.closeAsync(u0)
            runner.closeAsync(ByteArrayInputStream(ByteArray(1)))
            assertEquals(2, runner.queuedCloseCount)

            releaseS0.countDown()
            assertTrue(u0Entered.await(2, TimeUnit.SECONDS))
            assertEquals(1, runner.queuedCloseCount)
            assertEquals(1, runner.availableCloseSlots)

            Thread({
                try {
                    val st = runner.openWithReservedClose(timeoutMs = 10_000, slotWaitMs = 5_000, pollMs = 10, isCancelled = { false }) {
                        rOpenEntered.countDown()
                        releaseROpen.await(5, TimeUnit.SECONDS)
                        rawR
                    }
                    rResult.set(st?.let { s ->
                        try { s.close(); "closed-ok" } catch (t: Throwable) { t.javaClass.name + ": " + t.message }
                    } ?: "null-stream")
                } catch (t: Throwable) {
                    rResult.set("open-threw: " + t.javaClass.name + ": " + t.message)
                } finally {
                    rDone.countDown()
                }
            }, "regression-reserved-open-r").apply { isDaemon = true; start() }

            assertTrue(rOpenEntered.await(3, TimeUnit.SECONDS))
            val slotDeadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < slotDeadline && runner.availableCloseSlots != 0) Thread.sleep(5)
            assertEquals(0, runner.availableCloseSlots)
            runner.closeAsync(ByteArrayInputStream(ByteArray(1))) // U2 进未预留队列，不影响预留队列
            assertEquals(2, runner.queuedCloseCount)
            releaseROpen.countDown()
            assertTrue(rDone.await(3, TimeUnit.SECONDS))
        } finally {
            releaseS0.countDown()
            releaseS1.countDown()
            releaseU0.countDown()
            releaseROpen.countDown()
        }
        val drainDeadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < drainDeadline && (rawR.closeCalls.get() != 1 || runner.availableCloseSlots != 2)) Thread.sleep(10)
        assertEquals("closed-ok", rResult.get())
        assertEquals(1, rawR.closeCalls.get())
        assertEquals(2, runner.availableCloseSlots)
    }

    @Test
    fun unreservedWrapperCloseFailureIsRetryableAndConcurrentClosesCloseOnce() {
        val runner = StagingIoRunner(maxConcurrent = 4, closeWorkerCount = 2, maxCloseBacklog = 2)
        val sEntered = CountDownLatch(2)
        val releaseS = CountDownLatch(1)
        repeat(2) {
            runner.closeAsync(object : ByteArrayInputStream(ByteArray(1)) {
                override fun close() { sEntered.countDown(); releaseS.await(5, TimeUnit.SECONDS) }
            })
        }
        try {
            assertTrue(sEntered.await(2, TimeUnit.SECONDS))
            runner.closeAsync(ByteArrayInputStream(ByteArray(1)))
            runner.closeAsync(ByteArrayInputStream(ByteArray(1)))
            assertEquals(2, runner.queuedCloseCount)
            assertEquals(0, runner.availableCloseSlots)

            val rawW = TrackingStream { }
            val closedFlag = AtomicBoolean(false)
            val wrapped = runner.nonBlockingCloseStream(rawW, closedFlag)
            assertThrows(StagingTimeoutException::class.java) { wrapped.close() }
            assertFalse("首次入队失败不得把 closed 标志置 true", closedFlag.get())
            assertEquals(0, rawW.closeCalls.get())

            releaseS.countDown()
            val drainDeadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < drainDeadline && (runner.availableCloseSlots != 2 || runner.queuedCloseCount != 0)) Thread.sleep(10)
            assertEquals(2, runner.availableCloseSlots)
            assertEquals(0, runner.queuedCloseCount)

            // 重试时 8 个线程并发重复 close：全部正常返回且底层只关一次
            val startGate = CountDownLatch(1)
            val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
            val threads = (1..8).map {
                Thread({
                    try { startGate.await(2, TimeUnit.SECONDS); wrapped.close() } catch (t: Throwable) { errors.add(t) }
                }, "retry-close-$it").apply { isDaemon = true; start() }
            }
            startGate.countDown()
            threads.forEach { it.join(2_000) }
            assertEquals(emptyList<Throwable>(), errors)
            val closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < closeDeadline && rawW.closeCalls.get() != 1) Thread.sleep(10)
            assertEquals(1, rawW.closeCalls.get())
            assertTrue(closedFlag.get())

            // 包装时拿到许可（permitHeld=true）的流并发 close 也只关一次且不泄名额
            val rawP = TrackingStream { }
            val wrappedP = runner.nonBlockingCloseStream(rawP, AtomicBoolean(false))
            val ps = (1..8).map { Thread { wrappedP.close() }.apply { start() } }
            ps.forEach { it.join(2_000) }
            val pDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < pDeadline && (rawP.closeCalls.get() != 1 || runner.availableCloseSlots != 2)) Thread.sleep(10)
            assertEquals(1, rawP.closeCalls.get())
            assertEquals(2, runner.availableCloseSlots)
        } finally {
            releaseS.countDown()
        }
    }

    @Test
    fun ioThreadFactoryThrowingReleasesIoPermitAndCloseLeaseOnce() {
        var failFactory = true
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 2,
            maxCloseBacklog = 2,
            ioThreadFactory = { r, name ->
                if (failFactory) throw OutOfMemoryError("injected factory failure before returning Thread")
                Thread(r, name).apply { isDaemon = true }
            },
        )
        assertThrows(OutOfMemoryError::class.java) {
            runner.call(timeoutMs = 1_000, pollMs = 10, isCancelled = { false }) { true }
        }
        // openWithReservedClose 在 ioThreadFactory 抛错时也必须同时归还 IO 许可与预占关闭名额租约
        val openCalls = AtomicInteger(0)
        assertThrows(OutOfMemoryError::class.java) {
            runner.openWithReservedClose(timeoutMs = 1_000, slotWaitMs = 1_000, pollMs = 10, isCancelled = { false }) {
                openCalls.incrementAndGet()
                ByteArrayInputStream(ByteArray(1))
            }
        }
        assertEquals(0, openCalls.get())
        assertEquals(2, runner.availableCloseSlots)

        failFactory = false
        assertEquals(42, runner.call(timeoutMs = 1_000, pollMs = 10, isCancelled = { false }) { 42 })
        val raw = TrackingStream { }
        val s = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { raw }!!
        s.close()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && (raw.closeCalls.get() != 1 || runner.availableCloseSlots != 2)) Thread.sleep(10)
        assertEquals(1, raw.closeCalls.get())
        assertEquals(2, runner.availableCloseSlots)
    }

    private fun partialCloseOneFactory(failCloseOne: AtomicBoolean): (Runnable, String) -> Thread =
        { r, name ->
            object : Thread(r, name) {
                override fun start() {
                    if (failCloseOne.get() && name == "staging-stream-close-1") {
                        throw OutOfMemoryError("injected close-1 start failure")
                    }
                    super.start()
                }
            }
        }

    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        while (latch.count != 0L) {
            try { latch.await(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
        }
    }

    @Test
    fun lateOpenPartialCloseWorkerFailureUsesLiveWorkerZeroAndRecoversWorkerOne() {
        val failCloseOne = AtomicBoolean(true)
        val workerRef = AtomicReference<Thread?>()
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 2,
            maxCloseBacklog = 2,
            ioThreadFactory = { r, name -> Thread(r, name).apply { isDaemon = true; workerRef.set(this) } },
            closeThreadFactory = partialCloseOneFactory(failCloseOne),
        )
        val openEntered = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val lateRaw = TrackingStream { }
        try {
            assertThrows(StagingTimeoutException::class.java) {
                runner.openWithReservedClose(timeoutMs = 200, slotWaitMs = 1_000, pollMs = 10, isCancelled = { false }) {
                    openEntered.countDown()
                    awaitIgnoringInterrupts(releaseOpen)
                    lateRaw
                }
            }
            assertTrue(openEntered.await(1, TimeUnit.SECONDS))
            assertEquals("超时返回时在途 open 仍持预占名额", 1, runner.availableCloseSlots)
            assertEquals(0, runner.closeThreadsCreated.get())
            releaseOpen.countDown()
            val ioThread = workerRef.get()!!
            ioThread.join(3_000)
            assertFalse(ioThread.isAlive)
            assertEquals("worker 0 已存活时必须接管内部兜底关闭", 1, lateRaw.closeCalls.get())
            assertEquals(2, runner.availableCloseSlots)
            assertEquals(1, runner.closeThreadsCreated.get())

            failCloseOne.set(false)
            val recoveredRaw = TrackingStream { }
            val recovered = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { recoveredRaw }!!
            recovered.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && (recoveredRaw.closeCalls.get() != 1 || runner.closeThreadsCreated.get() != 2)) Thread.sleep(10)
            assertEquals(1, recoveredRaw.closeCalls.get())
            assertEquals(2, runner.closeThreadsCreated.get())
            assertEquals(2, runner.availableCloseSlots)
        } finally {
            releaseOpen.countDown()
        }
    }

    @Test
    fun cancelledInFlightOpenWithPartialCloseWorkerFailureClosesLateRawAndReleasesSlot() {
        val failCloseOne = AtomicBoolean(true)
        val cancelled = AtomicBoolean(false)
        val workerRef = AtomicReference<Thread?>()
        val callerError = AtomicReference<Throwable?>(null)
        val callerDone = CountDownLatch(1)
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 2,
            maxCloseBacklog = 2,
            ioThreadFactory = { r, name -> Thread(r, name).apply { isDaemon = true; workerRef.set(this) } },
            closeThreadFactory = partialCloseOneFactory(failCloseOne),
        )
        val openEntered = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val lateRaw = TrackingStream { }
        val caller = Thread({
            try {
                runner.openWithReservedClose(timeoutMs = 10_000, slotWaitMs = 1_000, pollMs = 10, isCancelled = { cancelled.get() }) {
                    openEntered.countDown()
                    awaitIgnoringInterrupts(releaseOpen)
                    lateRaw
                }
            } catch (t: Throwable) {
                callerError.set(t)
            } finally {
                callerDone.countDown()
            }
        }, "test-cancel-caller").apply { isDaemon = true; start() }
        try {
            assertTrue(openEntered.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)
            cancelled.set(true)
            assertTrue(callerDone.await(3, TimeUnit.SECONDS))
            assertTrue("取消应抛 StagingCancelledException，实际=${callerError.get()}", callerError.get() is StagingCancelledException)
            assertEquals("取消后在途 open 未退出前名额仍由租约持有", 1, runner.availableCloseSlots)
            releaseOpen.countDown()
            val ioThread = workerRef.get()!!
            ioThread.join(3_000)
            assertFalse(ioThread.isAlive)
            assertEquals(1, lateRaw.closeCalls.get())
            assertEquals(2, runner.availableCloseSlots)
            assertEquals(1, runner.closeThreadsCreated.get())

            failCloseOne.set(false)
            val next = TrackingStream { }
            runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { next }!!.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && (next.closeCalls.get() != 1 || runner.closeThreadsCreated.get() != 2)) Thread.sleep(10)
            assertEquals(1, next.closeCalls.get())
            assertEquals(2, runner.closeThreadsCreated.get())
            assertEquals(2, runner.availableCloseSlots)
        } finally {
            releaseOpen.countDown()
            cancelled.set(true)
        }
    }

    @Test
    fun zeroCloseWorkersStartableOnInternalAbortClosesOnIoWorkerAndReleasesSlot() {
        val failAllCloseWorkers = AtomicBoolean(true)
        val ioThreadName = AtomicReference<String?>(null)
        val closedOnThread = AtomicReference<String?>(null)
        val workerRef = AtomicReference<Thread?>()
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 2,
            maxCloseBacklog = 2,
            ioThreadFactory = { r, name ->
                ioThreadName.set(name)
                Thread(r, name).apply { isDaemon = true; workerRef.set(this) }
            },
            closeThreadFactory = { r, name ->
                if (failAllCloseWorkers.get()) throw OutOfMemoryError("injected all close worker factory failure: $name")
                Thread(r, name).apply { isDaemon = true }
            },
        )
        val releaseOpen = CountDownLatch(1)
        val lateRaw = TrackingStream { closedOnThread.set(Thread.currentThread().name) }
        try {
            assertThrows(StagingTimeoutException::class.java) {
                runner.openWithReservedClose(timeoutMs = 150, slotWaitMs = 1_000, pollMs = 10, isCancelled = { false }) {
                    awaitIgnoringInterrupts(releaseOpen)
                    lateRaw
                }
            }
            assertEquals(1, runner.availableCloseSlots)
            releaseOpen.countDown()
            val ioThread = workerRef.get()!!
            ioThread.join(3_000)
            assertFalse(ioThread.isAlive)
            assertEquals(1, lateRaw.closeCalls.get())
            assertEquals("0 个 close worker 可用时内部兜底应在后台 IO worker 上执行 close，而非调用方线程", ioThreadName.get(), closedOnThread.get())
            assertEquals(2, runner.availableCloseSlots)
            assertEquals(0, runner.closeThreadsCreated.get())
            assertEquals(0, runner.queuedCloseCount)

            failAllCloseWorkers.set(false)
            val normal = TrackingStream { }
            runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { normal }!!.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && (normal.closeCalls.get() != 1 || runner.closeThreadsCreated.get() != 2)) Thread.sleep(10)
            assertEquals(1, normal.closeCalls.get())
            assertEquals(2, runner.closeThreadsCreated.get())
            assertEquals(2, runner.availableCloseSlots)
        } finally {
            releaseOpen.countDown()
        }
    }

    @Test
    fun onAbortWithPendingHolderAndPartialCloseWorkerFailureStillClosesRawOnce() {
        val failCloseOne = AtomicBoolean(true)
        val cancelFlag = AtomicBoolean(false)
        val releaseCallerCancel = CountDownLatch(1)
        val workerCheckedCancel = CountDownLatch(1)
        val openEntered = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val callerDone = CountDownLatch(1)
        val callerError = AtomicReference<Throwable?>(null)
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 2,
            maxCloseBacklog = 2,
            closeThreadFactory = partialCloseOneFactory(failCloseOne),
        )
        val raw = TrackingStream { }
        val caller = Thread({
            try {
                runner.openWithReservedClose(
                    timeoutMs = 5_000,
                    slotWaitMs = 1_000,
                    pollMs = 10,
                    isCancelled = {
                        if (Thread.currentThread().name == "staging-provider-io") {
                            workerCheckedCancel.countDown()
                            false
                        } else if (workerCheckedCancel.count == 0L && !cancelFlag.get()) {
                            try { releaseCallerCancel.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                            cancelFlag.get()
                        } else {
                            cancelFlag.get()
                        }
                    },
                ) {
                    openEntered.countDown()
                    awaitIgnoringInterrupts(releaseOpen)
                    raw
                }
            } catch (t: Throwable) {
                callerError.set(t)
            } finally {
                callerDone.countDown()
            }
        }, "r3-onabort-caller").apply { isDaemon = true; start() }
        try {
            assertTrue(openEntered.await(2, TimeUnit.SECONDS))
            releaseOpen.countDown()
            assertTrue(workerCheckedCancel.await(2, TimeUnit.SECONDS))
            // worker 的 isCancelled 返回 false 后紧接 holder.set(wrapped)，50ms 足够完成赋值且 caller 仍阻塞在取消门闩上
            Thread.sleep(50)
            cancelFlag.set(true)
            releaseCallerCancel.countDown()
            assertTrue(callerDone.await(3, TimeUnit.SECONDS))
            assertTrue("期望 StagingCancelledException，实际=${callerError.get()}", callerError.get() is StagingCancelledException)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && (raw.closeCalls.get() != 1 || runner.availableCloseSlots != 2)) Thread.sleep(10)
            assertEquals(1, raw.closeCalls.get())
            assertEquals(2, runner.availableCloseSlots)
            assertEquals(0, runner.queuedCloseCount)
            assertEquals(1, runner.closeThreadsCreated.get())
        } finally {
            releaseOpen.countDown()
            cancelFlag.set(true)
            releaseCallerCancel.countDown()
        }
    }

    @Test
    fun concurrentOpenAbortStressWithPartialCloseWorkerFailureConservesAllRawsAndSlots() {
        val failCloseOne = AtomicBoolean(true)
        val ioExited = CountDownLatch(8)
        val runner = StagingIoRunner(
            maxConcurrent = 8,
            closeWorkerCount = 2,
            maxCloseBacklog = 64,
            ioThreadFactory = { r, name ->
                Thread({ try { r.run() } finally { ioExited.countDown() } }, name).apply { isDaemon = true }
            },
            closeThreadFactory = partialCloseOneFactory(failCloseOne),
        )
        val produced = java.util.Collections.synchronizedList(mutableListOf<TrackingStream>())
        val openEntered = CountDownLatch(8)
        val releaseLateOpen = CountDownLatch(1)
        val wave1OpenTimedOut = AtomicInteger(0)
        val wave1Done = CountDownLatch(40)
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val threads = (0 until 40).map {
            Thread({
                try {
                    val result = runner.openWithReservedClose(
                        timeoutMs = 200,
                        slotWaitMs = 2_000,
                        pollMs = 5,
                        isCancelled = { false },
                    ) {
                        openEntered.countDown()
                        awaitIgnoringInterrupts(releaseLateOpen)
                        TrackingStream { }.also { produced.add(it) }
                    }
                    if (result != null) result.close()
                } catch (e: StagingTimeoutException) {
                    if (e.message != "来源并发请求过多") wave1OpenTimedOut.incrementAndGet()
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    wave1Done.countDown()
                }
            }, "r3-stress-open-$it").apply { isDaemon = true; start() }
        }
        assertTrue(openEntered.await(3, TimeUnit.SECONDS))
        val timeoutDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < timeoutDeadline && wave1OpenTimedOut.get() < 8) Thread.sleep(5)
        assertEquals("8 个在途 open 应先全部超时", 8, wave1OpenTimedOut.get())
        releaseLateOpen.countDown()
        assertTrue(wave1Done.await(5, TimeUnit.SECONDS))
        threads.forEach { it.join(2_000) }
        assertTrue("非预期异常: $errors", errors.isEmpty())
        assertTrue("所有在途 IO worker 必须退出", ioExited.await(3, TimeUnit.SECONDS))
        assertEquals(8, produced.size)
        assertEquals("迟到内部流在 IO worker 退出前必须全部关闭一次", 8, produced.count { it.closeCalls.get() == 1 })
        assertEquals("故障期只有 worker 0 启动成功", 1, runner.closeThreadsCreated.get())

        // 故障持续期间外部持有者拿到流：公开 close() 仍按外部契约抛 OOME 且保持可重试
        val externalWrappersLocal = mutableListOf<InputStream>()
        val externalRaws = (0 until 8).map {
            TrackingStream { }.also { raw ->
                val w = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { raw }!!
                assertThrows(OutOfMemoryError::class.java) { w.close() }
                externalWrappersLocal.add(w)
            }
        }
        assertEquals(8, externalRaws.size)

        // 故障解除后：外部持有者重试 close 全部成功，并补齐启动 worker 1
        failCloseOne.set(false)
        externalWrappersLocal.forEach { it.close() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline &&
            (externalRaws.any { it.closeCalls.get() != 1 } || runner.availableCloseSlots != 64 || runner.queuedCloseCount != 0)
        ) {
            Thread.sleep(10)
        }
        externalRaws.forEach { assertEquals(1, it.closeCalls.get()) }
        produced.forEach { assertEquals("内部流仍保持恰好关闭一次", 1, it.closeCalls.get()) }
        assertEquals(64, runner.availableCloseSlots)
        assertEquals(0, runner.queuedCloseCount)
        assertEquals(2, runner.closeThreadsCreated.get())
    }


    private fun deadOnArrivalThread(r: Runnable, name: String): Thread =
        object : Thread(r, name) {
            override fun run() {
                // 模拟 start 返回后尚未消费任何任务就死亡，不执行 runner 循环
            }
            override fun start() {
                super.start()
                try { join(2_000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        }.apply { isDaemon = true }

    @Test
    fun startThenImmediatelyDieWorkerIsReplacedAndAllRawsCloseOnce() {
        val deadFirst = AtomicBoolean(true)
        val createdWorkers = java.util.Collections.synchronizedList(mutableListOf<Thread>())
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 1,
            maxCloseBacklog = 2,
            closeThreadFactory = { r, name ->
                val w = if (deadFirst.compareAndSet(true, false)) deadOnArrivalThread(r, name) else Thread(r, name).apply { isDaemon = true }
                createdWorkers.add(w)
                w
            },
        )
        val raw1 = TrackingStream { }
        val w1 = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 1_000, pollMs = 10, isCancelled = { false }) { raw1 }!!
        w1.close()
        val d1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < d1 && (raw1.closeCalls.get() != 1 || runner.availableCloseSlots != 2 || runner.queuedCloseCount != 0)) Thread.sleep(10)
        assertEquals(1, raw1.closeCalls.get())
        assertEquals(2, runner.availableCloseSlots)
        assertEquals(0, runner.queuedCloseCount)

        val openBlockRan = AtomicBoolean(false)
        val third = runner.openWithReservedClose(timeoutMs = 500, slotWaitMs = 200, pollMs = 10, isCancelled = { false }) {
            openBlockRan.set(true)
            TrackingStream { }
        }
        assertTrue(openBlockRan.get())
        third?.close()
        val d2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < d2 && runner.availableCloseSlots != 2) Thread.sleep(10)
        assertEquals(2, runner.availableCloseSlots)
        assertTrue("累计创建线程必须有界（即死替换而非无限刷线程）", createdWorkers.size <= 4)
    }

    @Test
    fun deadWorkerZeroAndFailingWorkerOneInternalAbortClosesRawFastWithoutQueueResidue() {
        val failZero = AtomicBoolean(true)
        val failOne = AtomicBoolean(true)
        val ioRef = AtomicReference<Thread?>()
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 2,
            maxCloseBacklog = 2,
            ioThreadFactory = { r, name -> Thread(r, name).apply { isDaemon = true; ioRef.set(this) } },
            closeThreadFactory = { r, name ->
                when {
                    name == "staging-stream-close-0" && failZero.get() -> deadOnArrivalThread(r, name)
                    name == "staging-stream-close-1" && failOne.get() -> throw OutOfMemoryError("injected close-1 failure")
                    else -> Thread(r, name).apply { isDaemon = true }
                }
            },
        )
        val releaseOpen = CountDownLatch(1)
        val lateRaw = TrackingStream { }
        try {
            assertThrows(StagingTimeoutException::class.java) {
                runner.openWithReservedClose(timeoutMs = 150, slotWaitMs = 1_000, pollMs = 10, isCancelled = { false }) {
                    awaitIgnoringInterrupts(releaseOpen)
                    lateRaw
                }
            }
            val t0 = System.nanoTime()
            releaseOpen.countDown()
            val io = ioRef.get()!!
            io.join(3_000)
            assertFalse(io.isAlive)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("零存活 worker 时不得空等超时 latch，实际 ${elapsedMs}ms", elapsedMs < 1_500L)
            assertEquals(1, lateRaw.closeCalls.get())
            assertEquals(2, runner.availableCloseSlots)
            assertEquals(0, runner.queuedCloseCount)

            failZero.set(false)
            failOne.set(false)
            val nextRaw = TrackingStream { }
            runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 2_000, pollMs = 10, isCancelled = { false }) { nextRaw }!!.close()
            val d = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < d && (nextRaw.closeCalls.get() != 1 || runner.availableCloseSlots != 2)) Thread.sleep(10)
            assertEquals(1, nextRaw.closeCalls.get())
            assertEquals(2, runner.availableCloseSlots)
        } finally {
            releaseOpen.countDown()
        }
    }

    @Test
    fun zeroWorkerQueueFullRecoveryDriverRestartsWorkersAndDrainsExactlyOnce() {
        val failAll = AtomicBoolean(true)
        val currentIoDone = AtomicReference<CountDownLatch>()
        val runner = StagingIoRunner(
            maxConcurrent = 1,
            closeWorkerCount = 2,
            maxCloseBacklog = 3,
            ioThreadFactory = { r, name ->
                val done = currentIoDone.get()
                Thread({ try { r.run() } finally { done?.countDown() } }, name).apply { isDaemon = true }
            },
            closeThreadFactory = { r, name ->
                if (failAll.get()) throw OutOfMemoryError("injected all-worker failure: $name")
                Thread(r, name).apply { isDaemon = true }
            },
        )
        val raws = (0 until 3).map { TrackingStream { } }
        for (raw in raws) {
            val cancelFlag = AtomicBoolean(false)
            val releaseCallerCancel = CountDownLatch(1)
            val workerCheckedCancel = CountDownLatch(1)
            val callerDone = CountDownLatch(1)
            val callerError = AtomicReference<Throwable?>(null)
            val ioDone = CountDownLatch(1)
            currentIoDone.set(ioDone)
            val caller = Thread({
                try {
                    runner.openWithReservedClose(
                        timeoutMs = 5_000, slotWaitMs = 2_000, pollMs = 5,
                        isCancelled = {
                            if (Thread.currentThread().name.startsWith("staging-provider-io")) {
                                workerCheckedCancel.countDown()
                                false
                            } else if (workerCheckedCancel.count == 0L) {
                                awaitIgnoringInterrupts(releaseCallerCancel)
                                cancelFlag.get()
                            } else false
                        },
                    ) { raw }
                } catch (t: Throwable) {
                    callerError.set(t)
                } finally {
                    callerDone.countDown()
                }
            }, "r4-abort-caller").apply { isDaemon = true; start() }
            assertTrue(workerCheckedCancel.await(3, TimeUnit.SECONDS))
            assertTrue(ioDone.await(3, TimeUnit.SECONDS))
            cancelFlag.set(true)
            releaseCallerCancel.countDown()
            assertTrue(callerDone.await(3, TimeUnit.SECONDS))
            assertTrue(callerError.get() is StagingCancelledException)
        }
        assertEquals(0, runner.availableCloseSlots)
        assertEquals(3, runner.queuedCloseCount)
        assertTrue(raws.all { it.closeCalls.get() == 0 })

        failAll.set(false)
        val fourthRaw = TrackingStream { }
        val fourth = runner.openWithReservedClose(timeoutMs = 1_000, slotWaitMs = 500, pollMs = 10, isCancelled = { false }) { fourthRaw }
        assertNotNull(fourth)
        fourth?.close()
        val d = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < d &&
            (raws.any { it.closeCalls.get() != 1 } || fourthRaw.closeCalls.get() != 1 || runner.availableCloseSlots != 3 || runner.queuedCloseCount != 0)
        ) Thread.sleep(10)
        assertTrue(raws.all { it.closeCalls.get() == 1 })
        assertEquals(1, fourthRaw.closeCalls.get())
        assertEquals(3, runner.availableCloseSlots)
        assertEquals(0, runner.queuedCloseCount)
        assertTrue(runner.aliveCloseWorkerCount <= 2)
        assertTrue(runner.closeThreadsCreated.get() <= 4)
    }

    @Test
    fun finalOwnerManagedCloseAndCopyAtomicallySurviveCloseWorkerStartFailure() {
        for (useOome in booleanArrayOf(false, true)) {
            val failOne = AtomicBoolean(true)
            val runner = StagingIoRunner(
                maxConcurrent = 2,
                closeWorkerCount = 2,
                maxCloseBacklog = 8,
                closeThreadFactory = { r, name ->
                    if (failOne.get() && name == "staging-stream-close-1") {
                        if (useOome) throw OutOfMemoryError("injected close-1 OOME") else throw IllegalStateException("injected close-1 ISE")
                    }
                    Thread(r, name).apply { isDaemon = true }
                },
            )
            // 1) closeByFinalOwner 直接调用不抛错且关闭底层流一次
            val rawA = TrackingStream { }
            val wrappedA = runner.openWithReservedClose(timeoutMs = 2_000, slotWaitMs = 1_000, pollMs = 10, isCancelled = { false }) { rawA }!!
            (wrappedA as StagingRunnerManagedStream).closeByFinalOwner()
            val d1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < d1 && (rawA.closeCalls.get() != 1 || runner.availableCloseSlots != 8)) Thread.sleep(10)
            assertEquals("useOome=$useOome rawA 必须关闭一次", 1, rawA.closeCalls.get())
            assertEquals(8, runner.availableCloseSlots)

            // 2) copyAtomically 传入受管流：即使 close worker 1 启动抛 OOME/ISE，也不向外抛调度异常、不丢流
            val dir = java.nio.file.Files.createTempDirectory("r4-managed-copy").toFile()
            try {
                val payload = ByteArray(4096) { (it % 251).toByte() }
                val rawB = TrackingStream { }
                val rawWrapper = object : ByteArrayInputStream(payload) {
                    override fun close() = rawB.close()
                }
                val managed = runner.nonBlockingCloseStream(rawWrapper, AtomicBoolean(false))
                // nonBlockingCloseStream 对未预占流 tryAcquire 拿名额；此处 slots 已满额可用故 permitHeld=true
                val out = StagingFiles.copyAtomically(managed, dir, "managed-$useOome.bin", payload.size.toLong(), { false }, { _, _ -> })
                assertArrayEquals(payload, out.readBytes())
                val d2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (System.nanoTime() < d2 && rawB.closeCalls.get() != 1) Thread.sleep(10)
                assertEquals("copyAtomically 受管流 raw 必须关闭一次 useOome=$useOome", 1, rawB.closeCalls.get())
                failOne.set(false)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StagingAreaSourceOpenedCallbackTest {
    companion object {
        private const val AUTHORITY = "com.kimbox.test.r3.callback.provider"
    }

    private class CallbackBoom : RuntimeException("injected onSourceOpened failure")

    private class CallbackStream : ByteArrayInputStream(ByteArray(128) { 7 }) {
        val closeCalls = AtomicInteger(0)
        override fun close() {
            closeCalls.incrementAndGet()
            super.close()
        }
    }

    private var fakeProvider: ShareImportFakeProvider? = null

    private fun fake(): ShareImportFakeProvider {
        fakeProvider?.let { return it }
        val created = Robolectric.setupContentProvider(ShareImportFakeProvider::class.java, AUTHORITY)
        fakeProvider = created
        return created
    }

    @After
    fun cleanup() {
        val dir = StagingArea.dir(RuntimeEnvironment.getApplication())
        dir.listFiles()?.forEach { if (it.isFile) it.delete() }
    }

    private fun timeouts() = StagingTimeouts(
        queryMs = 2_000,
        getTypeMs = 1_000,
        openMs = 2_000,
        readStallMs = 2_000,
        pollMs = 20,
    )

    private fun awaitClosed(raw: CallbackStream): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline && raw.closeCalls.get() == 0) {
            shadowOf(RuntimeEnvironment.getApplication().mainLooper).idle()
            Thread.sleep(15)
        }
        return raw.closeCalls.get() == 1
    }

    @Test
    fun callbackThrowingRuntimeExceptionStillClosesManagedSource() {
        fake().payloads["content://$AUTHORITY/callback-boom.bin"] = ByteArray(128) { 7 }
        val uri = Uri.parse("content://$AUTHORITY/callback-boom.bin")
        val raw = CallbackStream()
        val app: Context = RuntimeEnvironment.getApplication()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri, Supplier<InputStream> { raw })
        var received: InputStream? = null

        assertThrows(CallbackBoom::class.java) {
            StagingArea.importItem(
                context = app,
                item = SharedItem.Attachment(uri),
                isCancelled = { false },
                onProgress = { _, _ -> },
                onSourceOpened = { stream ->
                    received = stream
                    throw CallbackBoom()
                },
                timeouts = timeouts(),
            )
        }
        assertNotNull(received)
        assertTrue("onSourceOpened 抛 RuntimeException 时 finally 仍必须关闭底层来源流", awaitClosed(raw))
        assertEquals(1, raw.closeCalls.get())
        received!!.close()
        Thread.sleep(100)
        assertEquals("重复 close 幂等，不得二次关闭底层流", 1, raw.closeCalls.get())
        assertEquals(0, StagingArea.dir(app).listFiles().orEmpty().count { it.isFile })
    }

    @Test
    fun callbackThrowingCancelledStillClosesManagedSourceAndReturnsCancelled() {
        fake().payloads["content://$AUTHORITY/callback-cancel.bin"] = ByteArray(128) { 3 }
        val uri = Uri.parse("content://$AUTHORITY/callback-cancel.bin")
        val raw = CallbackStream()
        val app: Context = RuntimeEnvironment.getApplication()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri, Supplier<InputStream> { raw })

        val result = StagingArea.importItem(
            context = app,
            item = SharedItem.Attachment(uri),
            isCancelled = { false },
            onProgress = { _, _ -> },
            onSourceOpened = { throw StagingCancelledException() },
            timeouts = timeouts(),
        )
        assertTrue(result is StagingImportResult.Cancelled)
        assertTrue("回调抛 StagingCancelledException 时同样必须关流", awaitClosed(raw))
        assertEquals(1, raw.closeCalls.get())
        assertEquals(0, StagingArea.dir(app).listFiles().orEmpty().count { it.isFile })
    }


    private class CallbackOnlyError : Error("injected callback Error")

    @Test
    fun callbackThrowingErrorStillClosesManagedSourceAndPropagates() {
        fake().payloads["content://$AUTHORITY/callback-error.bin"] = ByteArray(128) { 3 }
        val uri = Uri.parse("content://$AUTHORITY/callback-error.bin")
        val raw = CallbackStream()
        val app: Context = RuntimeEnvironment.getApplication()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri, Supplier<InputStream> { raw })
        assertThrows(CallbackOnlyError::class.java) {
            StagingArea.importItem(
                context = app,
                item = SharedItem.Attachment(uri),
                isCancelled = { false },
                onProgress = { _, _ -> },
                onSourceOpened = { throw CallbackOnlyError() },
                timeouts = timeouts(),
            )
        }
        assertTrue(awaitClosed(raw))
        assertEquals(1, raw.closeCalls.get())
        assertEquals(0, StagingArea.dir(app).listFiles().orEmpty().count { it.isFile })
    }

    @Test
    fun callbackThrowingTimeoutKeepsFailureMappingAndClosesManagedSource() {
        fake().payloads["content://$AUTHORITY/callback-timeout.bin"] = ByteArray(128) { 3 }
        val uri = Uri.parse("content://$AUTHORITY/callback-timeout.bin")
        val raw = CallbackStream()
        val app: Context = RuntimeEnvironment.getApplication()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri, Supplier<InputStream> { raw })
        val result = StagingArea.importItem(
            context = app,
            item = SharedItem.Attachment(uri),
            isCancelled = { false },
            onProgress = { _, _ -> },
            onSourceOpened = { throw StagingTimeoutException("callback timeout") },
            timeouts = timeouts(),
        )
        assertTrue(result is StagingImportResult.Failure)
        assertEquals("来源响应超时，请稍后重试", (result as StagingImportResult.Failure).reason)
        assertTrue(awaitClosed(raw))
        assertEquals(1, raw.closeCalls.get())
        assertEquals(0, StagingArea.dir(app).listFiles().orEmpty().count { it.isFile })
    }
}
