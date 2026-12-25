package com.kimbox

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class StagingImportP2Test {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        var done = false
        while (!done) {
            try {
                latch.await()
                done = true
            } catch (_: InterruptedException) {
                // 模拟忽略中断、真正卡死的外部 Provider。
            }
        }
    }

    @Test
    fun stuckCallTimesOutAndLaterCallsUseFreshSlot() {
        val runner = StagingIoRunner(maxConcurrent = 2)
        val never = CountDownLatch(1)
        val started = System.nanoTime()
        assertThrows(StagingTimeoutException::class.java) {
            runner.call(timeoutMs = 250, pollMs = 20, isCancelled = { false }) { awaitIgnoringInterrupts(never) }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue("超时应在有界时间内返回，实际 ${elapsedMs}ms", elapsedMs < 2_000L)

        val secondStart = System.nanoTime()
        val value = runner.call(timeoutMs = 2_000, pollMs = 20, isCancelled = { false }) { 42 }
        assertEquals(42, value)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - secondStart) < 1_000L)
        never.countDown()
    }

    @Test
    fun stallTimeoutAllowsProgressingTransferButCatchesLaterSilence() {
        val runner = StagingIoRunner(maxConcurrent = 2)
        // 每次间隔 50ms 持续 tick，总耗时超过 250ms 也不应触发空闲超时。
        val result = runner.call(
            timeoutMs = 250,
            pollMs = 20,
            stallBased = true,
            isCancelled = { false },
        ) { tick ->
            repeat(6) {
                Thread.sleep(50)
                tick()
            }
            "done"
        }
        assertEquals("done", result)

        val aborted = AtomicBoolean(false)
        val never = CountDownLatch(1)
        val start = System.nanoTime()
        assertThrows(StagingTimeoutException::class.java) {
            runner.call(
                timeoutMs = 300,
                pollMs = 20,
                stallBased = true,
                isCancelled = { false },
                onAbort = { aborted.set(true) },
            ) { tick ->
                tick()
                awaitIgnoringInterrupts(never)
            }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("空闲超时应在 300ms 后合理触发，实际 ${elapsedMs}ms", elapsedMs in 250L..2_000L)
        assertTrue(aborted.get())
        never.countDown()
    }

    @Test
    fun userCancellationAbortsPromptlyAndNotifiesOnAbort() {
        val runner = StagingIoRunner(maxConcurrent = 2)
        val cancelled = AtomicBoolean(false)
        val aborted = AtomicBoolean(false)
        val blockEntered = CountDownLatch(1)
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val waiter = Thread {
            try {
                runner.call(
                    timeoutMs = 30_000,
                    pollMs = 20,
                    isCancelled = { cancelled.get() },
                    onAbort = { aborted.set(true) },
                ) {
                    blockEntered.countDown()
                    CountDownLatch(1).await()
                    Unit
                }
            } catch (t: Throwable) {
                error.set(t)
            }
        }.apply { start() }
        assertTrue(blockEntered.await(2, TimeUnit.SECONDS))
        val start = System.nanoTime()
        cancelled.set(true)
        waiter.join(3_000)
        assertFalse("取消后等待线程必须退出", waiter.isAlive)
        assertTrue(error.get() is StagingCancelledException)
        assertTrue(aborted.get())
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2_000L)
    }

    @Test
    fun permanentlyStuckWorkersAreCappedAndPermitsRecoverOnExit() {
        val maxThreads = 2
        val runner = StagingIoRunner(maxConcurrent = maxThreads)
        val latches = (1..maxThreads).map { CountDownLatch(1) }
        latches.forEach { latch ->
            assertThrows(StagingTimeoutException::class.java) {
                runner.call(timeoutMs = 400, pollMs = 20, isCancelled = { false }) {
                    awaitIgnoringInterrupts(latch)
                }
            }
        }
        val baselineStuckThreads = Thread.getAllStackTraces().keys.count {
            it.name == "staging-provider-io" && it.isAlive
        }
        assertTrue(baselineStuckThreads <= maxThreads)

        // 所有许可被卡死线程占住时：立即快速失败，绝不再创建新 worker 线程。
        val beforeCount = Thread.getAllStackTraces().keys.count { it.name == "staging-provider-io" }
        val start = System.nanoTime()
        assertThrows(StagingTimeoutException::class.java) {
            runner.call(timeoutMs = 5_000, isCancelled = { false }) { 1 }
        }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500L)
        val afterCount = Thread.getAllStackTraces().keys.count { it.name == "staging-provider-io" }
        assertEquals(beforeCount, afterCount)

        // 释放卡死源后 worker 真正退出，许可归还，后续任务恢复。
        latches.forEach { it.countDown() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var recovered = false
        while (System.nanoTime() < deadline && !recovered) {
            try {
                recovered = runner.call(timeoutMs = 500, pollMs = 20, isCancelled = { false }) { 7 } == 7
            } catch (_: StagingTimeoutException) {
                Thread.sleep(20)
            }
        }
        assertTrue(recovered)
    }

    @Test
    fun closeAsyncReturnsImmediatelyEvenWhenCloseNeverReturns() {
        val runner = StagingIoRunner(maxConcurrent = 2)
        val never = CountDownLatch(1)
        val stuckClose = object : ByteArrayInputStream(ByteArray(4)) {
            override fun close() {
                never.await()
            }
        }
        val start = System.nanoTime()
        repeat(4) { runner.closeAsync(stuckClose) }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 300L)
        never.countDown()
    }

    @Test
    fun nonBlockingCloseWrapperProtectsCopyFromStuckClose() {
        val dir = temp.newFolder("close-shield")
        val rawClosed = CountDownLatch(1)
        val never = CountDownLatch(1)
        val content = "完整正文内容".toByteArray()
        val raw = object : ByteArrayInputStream(content) {
            override fun close() {
                rawClosed.countDown()
                never.await()
            }
        }
        val runner = StagingIoRunner(maxConcurrent = 2)
        val wrapped = runner.nonBlockingCloseStream(raw, AtomicBoolean(false))
        val start = System.nanoTime()
        val out = StagingFiles.copyAtomically(wrapped, dir, "a.txt", content.size.toLong(), { false }, { _, _ -> })
        assertTrue("close 卡死不能拖慢 copyAtomically", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_500L)
        assertArrayEquals(content, out.readBytes())
        assertTrue(rawClosed.await(2, TimeUnit.SECONDS))
        never.countDown()
    }

    @Test
    fun occupiedBytesIncludesHiddenPartsAndAvoidsDoubleCountingOwnPending() {
        val dir = temp.newFolder("occupied")
        File(dir, "visible.bin").writeBytes(ByteArray(100))
        File(dir, ".part-current-batch-x.tmp").writeBytes(ByteArray(40))
        File(dir, ".pending-current-batch-1.tmp").writeBytes(ByteArray(70))
        File(dir, ".pending-other-batch-1.tmp").writeBytes(ByteArray(30))
        File(dir, ".placement.lock").writeBytes(ByteArray(999))
        File(dir, ".unrelated-hidden.tmp").writeBytes(ByteArray(555))

        // 可见 100 + 所有 part 40 + 其他批 pending 30 = 170；本批 pending 70 由调用方单独累加。
        assertEquals(170L, StagingFiles.occupiedBytes(dir, excludeBatchId = "current-batch"))
        assertEquals(100L, StagingFiles.listManagedFiles(dir).sumOf { it.length() })
        // 不排除时本批 pending 也计入。
        assertEquals(240L, StagingFiles.occupiedBytes(dir))
    }

    @Test
    fun purgeRemovesOldPartAndPendingWithoutTouchingFreshOrVisibleFiles() {
        val dir = temp.newFolder("purge")
        val now = System.currentTimeMillis()
        val oldMs = now - StagingFiles.STALE_PART_MS - 10_000L
        val oldPart = File(dir, ".part-old.tmp").apply { writeText("x"); assertTrue(setLastModified(oldMs)) }
        val oldPending = File(dir, ".pending-old-batch-uuid.tmp").apply { writeText("y"); assertTrue(setLastModified(oldMs)) }
        val freshPart = File(dir, ".part-fresh.tmp").apply { writeText("z"); assertTrue(setLastModified(now - 1_000)) }
        val visible = File(dir, "keep.txt").apply { writeText("keep") }
        val lock = File(dir, ".placement.lock").apply { writeText("") }

        val removed = StagingFiles.purgeStaleParts(dir, now = now)
        assertEquals(2, removed)
        assertFalse(oldPart.exists())
        assertFalse(oldPending.exists())
        assertTrue(freshPart.exists())
        assertTrue(visible.exists())
        assertTrue(lock.exists())
    }

}
