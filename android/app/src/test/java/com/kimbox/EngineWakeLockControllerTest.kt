package com.kimbox

import org.junit.Assert.*
import org.junit.Test

class EngineWakeLockControllerTest {
    private class FakeClock(var nowMs: Long = 1_000_000L)

    private class FakeScheduler(private val clock: FakeClock) : EngineWakeLockController.Scheduler {
        private class Handle : EngineWakeLockController.ScheduledTask {
            var cancelled = false
            override fun cancel() { cancelled = true }
        }
        private class Entry(val dueAt: Long, val seq: Long, val handle: Handle, val action: () -> Unit)
        private val entries = ArrayList<Entry>()
        private var nextSeq = 0L

        override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
            val handle = Handle()
            synchronized(entries) {
                entries.add(Entry(clock.nowMs + delayMs.coerceAtLeast(0L), nextSeq++, handle, task))
            }
            return handle
        }

        fun advanceBy(deltaMs: Long) {
            val target = clock.nowMs + deltaMs
            while (true) {
                val next = synchronized(entries) {
                    entries.removeAll { it.handle.cancelled }
                    val n = entries.filter { !it.handle.cancelled && it.dueAt <= target }
                        .minWithOrNull(compareBy({ it.dueAt }, { it.seq }))
                    if (n != null) { entries.remove(n); n.handle.cancelled = true }
                    n
                } ?: break
                clock.nowMs = next.dueAt
                next.action()
            }
            clock.nowMs = target
        }

        fun runDue() {
            while (true) {
                val next = entries.filter { !it.handle.cancelled && it.dueAt <= clock.nowMs }
                    .minWithOrNull(compareBy({ it.dueAt }, { it.seq })) ?: break
                entries.remove(next)
                next.handle.cancelled = true
                next.action()
            }
        }
    }

    private class FakeWakeLock : EngineWakeLockController.WakeLockHandle {
        override var isHeld = false
            private set
        val acquireTimeouts = mutableListOf<Long>()
        var releaseCalls = 0

        override fun acquire(timeoutMs: Long) {
            assertTrue("every acquire must be bounded (>0)", timeoutMs > 0)
            isHeld = true
            acquireTimeouts.add(timeoutMs)
        }

        override fun release() {
            releaseCalls++
            isHeld = false
        }

        fun simulateSystemTimeoutRelease() {
            isHeld = false
        }
    }

    private class Rig(turnGraceMs: Long = 45_000L, disconnectGraceMs: Long = 45_000L, activeSafetyMaxMs: Long = 600_000L) {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val handle = FakeWakeLock()
        val diags = mutableListOf<String>()
        val controller = EngineWakeLockController(
            lockHandle = handle,
            clock = { clock.nowMs },
            scheduler = scheduler,
            turnGraceMs = turnGraceMs,
            disconnectGraceMs = disconnectGraceMs,
            activeSafetyMaxMs = activeSafetyMaxMs,
            onDiagnostic = { diags.add(it) },
        )
    }

    @Test fun allIdleFirstRestSnapshotReleasesStartupImmediately() {
        val r = Rig()
        r.controller.beginStartupProtection()
        assertTrue(r.handle.isHeld)
        assertEquals(120_000L, r.handle.acquireTimeouts.single())

        r.controller.onWsConnected()
        r.controller.onRestSnapshotApplied(itemCount = 70, totalCount = 70)
        assertFalse("all-idle complete snapshot must release startup lock immediately", r.handle.isHeld)
        assertEquals(1, r.handle.releaseCalls)
        assertEquals("idle", r.controller.snapshot().reason)

        r.controller.onRestSnapshotApplied(itemCount = 70, totalCount = 70)
        assertEquals("repeated idle snapshot must be idempotent", 1, r.handle.releaseCalls)
        assertEquals(1, r.handle.acquireTimeouts.size)
    }

    @Test fun startupProtectionAutoExpiresBoundedWithoutSnapshot() {
        val r = Rig()
        r.controller.beginStartupProtection(120_000L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(119_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse("startup hold must expire at its bound even without REST snapshot", r.handle.isHeld)
    }

    @Test fun activeTurnSurvivesStartupConvergenceAndEndsAfter45sGrace() {
        val r = Rig()
        r.controller.beginStartupProtection()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("session_a"))
        assertTrue(r.handle.isHeld)
        r.controller.onRestSnapshotApplied(70, 70)
        assertTrue("active turn keeps lock after startup converges", r.handle.isHeld)
        assertEquals(1, r.controller.snapshot().activeTurnCount)

        r.controller.onActiveTurnsChanged(emptySet())
        assertTrue("last turn ending enters grace rather than releasing immediately", r.handle.isHeld)
        assertTrue(r.controller.snapshot().graceHold)
        r.scheduler.advanceBy(44_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse(r.handle.isHeld)
        assertTrue("tightening OS timeout plus final release both use release()", r.handle.releaseCalls >= 1)
    }

    @Test fun multiSessionUnionDuplicateEventsAndGraceCancellation() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a", "b"))
        r.controller.onActiveTurnsChanged(setOf("b"))
        assertTrue(r.handle.isHeld)
        assertFalse(r.controller.snapshot().graceHold)
        r.scheduler.advanceBy(60_000L)
        assertTrue("b is still active well past a's end", r.handle.isHeld)

        r.controller.onActiveTurnsChanged(emptySet())
        r.scheduler.advanceBy(20_000L)
        assertTrue(r.handle.isHeld)
        r.controller.onActiveTurnsChanged(setOf("c"))
        assertFalse("new active turn must cancel pending grace", r.controller.snapshot().graceHold)
        r.scheduler.advanceBy(60_000L)
        assertTrue(r.handle.isHeld)

        r.controller.onActiveTurnsChanged(emptySet())
        r.scheduler.advanceBy(45_000L)
        assertFalse(r.handle.isHeld)
    }

    @Test fun duplicateIdleEventsDoNotExtendTurnGrace() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        r.controller.onActiveTurnsChanged(emptySet())
        r.scheduler.advanceBy(30_000L)
        r.controller.onActiveTurnsChanged(emptySet())
        r.scheduler.advanceBy(14_999L)
        assertTrue("duplicate idle must not reset grace clock", r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse(r.handle.isHeld)
    }

    @Test fun wsDisconnectHoldsOnlyBoundedDisconnectGraceAndDoesNotReacquireFromStaleSet() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        r.controller.onWsDisconnected()
        assertTrue(r.controller.snapshot().disconnectHold)
        r.scheduler.advanceBy(44_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse("disconnect grace expiry must release even if active set was not reconfirmed", r.handle.isHeld)
        assertTrue(r.diags.any { it.contains("disconnect_grace_expired") })

        r.controller.onActiveTurnsChanged(setOf("a"))
        assertFalse("stale unconfirmed active set while disconnected must not re-hold lock", r.handle.isHeld)
        r.scheduler.advanceBy(300_000L)
        assertFalse(r.handle.isHeld)
    }

    @Test fun duplicateWsDisconnectedDoesNotExtendDisconnectGrace() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        r.controller.onWsDisconnected()
        r.scheduler.advanceBy(20_000L)
        r.controller.onWsDisconnected()
        r.scheduler.advanceBy(24_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse("repeated disconnect callbacks must not push deadline forward", r.handle.isHeld)
    }

    @Test fun reconnectAndRestReevaluateConfirmedActiveAndIdle() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        r.controller.onWsDisconnected()
        r.scheduler.advanceBy(10_000L)
        assertTrue(r.handle.isHeld)

        r.controller.onWsConnected()
        assertFalse(r.controller.snapshot().disconnectHold)
        assertFalse("carried-over set on reconnect must not be treated as fresh confirmed liveActiveHold", r.controller.snapshot().liveActiveHold)
        assertTrue(r.controller.snapshot().revalidationHold)
        assertTrue(r.handle.isHeld)
        assertTrue("revalidation OS timeout must be bounded by revalidation window, got ${r.handle.acquireTimeouts.last()}",
            r.handle.acquireTimeouts.last() <= 45_000L)

        // 新鲜完整 REST 快照确认仍活跃后转为 liveActiveHold；重复 onWsConnected 不重推 revalidation 截止时间。
        r.scheduler.advanceBy(10_000L)
        r.controller.onWsConnected()
        r.controller.onRestSnapshotApplied(70, 70)
        assertFalse(r.controller.snapshot().revalidationHold)
        assertTrue(r.controller.snapshot().liveActiveHold)
        r.scheduler.advanceBy(60_000L)
        assertTrue("confirmed active turn keeps holding past old revalidation deadline", r.handle.isHeld)

        r.controller.onActiveTurnsChanged(emptySet())
        r.controller.onRestSnapshotApplied(70, 70)
        r.scheduler.advanceBy(45_000L)
        assertFalse(r.handle.isHeld)

        r.controller.onActiveTurnsChanged(setOf("b"))
        r.controller.onWsDisconnected()
        r.scheduler.advanceBy(45_000L)
        assertFalse(r.handle.isHeld)
        r.controller.onWsConnected()
        assertTrue("reconnect with still-active known session reacquires pending REST re-evaluation", r.handle.isHeld)
        r.controller.onActiveTurnsChanged(emptySet())
        r.controller.onRestSnapshotApplied(70, 70)
        r.scheduler.advanceBy(45_000L)
        assertFalse(r.handle.isHeld)
    }

    @Test fun reconnectUnconfirmedHoldExpiresOnceAndDuplicateCallbacksOrIncompleteSnapshotCannotExtend() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("old1"))
        r.controller.onWsDisconnected()
        r.scheduler.advanceBy(5_000L)
        r.controller.onWsConnected()
        assertTrue(r.controller.snapshot().revalidationHold)

        // 重连后反复 onWsConnected 与陈旧集合回显、以及分页不全快照，都不能后推一次性 revalidation 窗口。
        for (t in 1..4) {
            r.scheduler.advanceBy(10_000L)
            r.controller.onWsConnected()
            r.controller.onActiveTurnsChanged(setOf("old1"))
            r.controller.onRestSnapshotApplied(itemCount = 1, totalCount = 80)
        }
        assertTrue("must still hold only within original 45s window", r.handle.isHeld)
        r.scheduler.advanceBy(4_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse("revalidation window expired at 45s despite repeated callbacks and incomplete snapshots", r.handle.isHeld)

        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("old1"))
        r.scheduler.advanceBy(60_000L)
        assertFalse("exhausted unconfirmed set cannot reacquire on duplicate reconnect", r.handle.isHeld)
    }

    @Test fun osAcquireTimeoutNeverExceedsShortestRemainingWindowAcrossTransitions() {
        val r = Rig()
        r.controller.beginStartupProtection(120_000L)
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        assertTrue("active (600s) must not shorten existing startup (120s) OS deadline", r.handle.acquireTimeouts.last() <= 120_000L)

        r.scheduler.advanceBy(1_000L)
        r.controller.onWsDisconnected()
        assertTrue(r.handle.acquireTimeouts.last() <= 45_000L)
        assertTrue(r.handle.isHeld)

        r.scheduler.advanceBy(5_000L)
        r.controller.onWsConnected()
        assertTrue(r.handle.acquireTimeouts.last() <= 45_000L)

        r.controller.onActiveTurnsChanged(emptySet())
        assertTrue(r.controller.snapshot().graceHold)
        assertTrue(r.handle.acquireTimeouts.last() <= 45_000L)
    }

    @Test fun sequencedContextDropsLateEventsAndClosePreventsResurrection() {
        val r = Rig()
        try {
            WakeCallbackContext.sequence.set(100L)
            r.controller.onWsConnected()
            WakeCallbackContext.sequence.set(101L)
            r.controller.onActiveTurnsChanged(setOf("fresh"))
            assertTrue(r.handle.isHeld)

            // 模拟另一个线程先投递了 seq=103（idle），随后迟到的 seq=102（active）才到。
            WakeCallbackContext.sequence.set(103L)
            r.controller.onActiveTurnsChanged(emptySet())
            WakeCallbackContext.sequence.set(102L)
            r.controller.onActiveTurnsChanged(setOf("fresh"))
            assertEquals(0, r.controller.snapshot().activeTurnCount)

            r.controller.close()
            WakeCallbackContext.sequence.set(999L)
            r.controller.onWsConnected()
            r.controller.onActiveTurnsChanged(setOf("after_close"))
            assertFalse(r.handle.isHeld)
        } finally {
            WakeCallbackContext.sequence.remove()
            WakeCallbackContext.confirmedIds.remove()
        }
    }

    @Test fun incompleteSnapshotUsesBoundedFailSafeGraceNotImmediateIdleNorForeverHold() {
        val r = Rig()
        r.controller.beginStartupProtection()
        r.controller.onWsConnected()
        r.controller.onRestSnapshotApplied(itemCount = 100, totalCount = 150)
        assertFalse(r.controller.snapshot().startupHold)
        assertTrue("unknown off-page sessions must not be treated as confirmed all-idle immediately", r.handle.isHeld)
        assertTrue(r.controller.snapshot().graceHold)
        r.scheduler.advanceBy(44_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse("incomplete snapshot fail-safe hold must also be bounded", r.handle.isHeld)

        r.controller.beginStartupProtection()
        r.controller.onRestSnapshotApplied(itemCount = 100, totalCount = 200)
        r.scheduler.advanceBy(10_000L)
        r.controller.onActiveTurnsChanged(setOf("offpage_session"))
        r.scheduler.advanceBy(60_000L)
        assertTrue("WS-confirmed active turn during fail-safe grace keeps holding", r.handle.isHeld)
    }

    @Test fun processGoneAndBackoffReleaseAllOperationalHoldsAndAllowRestart() {
        val r = Rig()
        r.controller.beginStartupProtection()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        assertTrue(r.handle.isHeld)
        r.controller.onEngineProcessGone()
        r.controller.onWsDisconnected()
        assertFalse(r.handle.isHeld)
        assertEquals(0, r.controller.snapshot().activeTurnCount)

        r.controller.beginStartupProtection()
        assertTrue(r.handle.isHeld)
        r.controller.endStartupProtection()
        assertFalse(r.handle.isHeld)
    }

    @Test fun endStartupProtectionPreservesConfirmedActiveTurn() {
        val r = Rig()
        r.controller.beginStartupProtection()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        r.controller.endStartupProtection()
        assertFalse(r.controller.snapshot().startupHold)
        assertTrue(r.controller.snapshot().liveActiveHold)
        assertTrue(r.handle.isHeld)
    }

    @Test fun disconnectedRestSnapshotCannotConfirmAcrossReconnectAndFreshEvidenceConfirms() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("s1"))
        assertTrue(r.controller.snapshot().liveActiveHold)
        r.controller.onWsDisconnected()
        r.scheduler.advanceBy(5_000L)

        // 断线期间到达的完整 REST 快照与活跃集合回显绝不写确认。
        r.controller.onActiveTurnsChanged(setOf("s1"))
        r.controller.onRestSnapshotApplied(10, 10)
        assertFalse(r.controller.snapshot().liveActiveHold)
        assertFalse(r.controller.snapshot().revalidationHold)
        assertTrue(r.controller.snapshot().disconnectHold)

        r.scheduler.advanceBy(5_000L)
        r.controller.onWsConnected()
        assertFalse("断线期快照不得在重连后充当已确认活跃", r.controller.snapshot().liveActiveHold)
        assertTrue(r.controller.snapshot().revalidationHold)

        // 本连接内的新鲜完整 REST 快照确认后可转为 liveActiveHold。
        r.scheduler.advanceBy(5_000L)
        r.controller.onRestSnapshotApplied(10, 10)
        assertTrue(r.controller.snapshot().liveActiveHold)
        assertFalse(r.controller.snapshot().revalidationHold)
        r.scheduler.advanceBy(120_000L)
        assertTrue("本代新鲜确认后的活跃 turn 正常持锁", r.handle.isHeld)
    }

    @Test fun unconfirmedBudgetSurvivesFiveThousandFlapCyclesWithoutRenewal() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("s1"))
        r.controller.onWsDisconnected()

        var firstReleasedIteration = -1
        repeat(5_000) { iter ->
            r.scheduler.advanceBy(20_000L)
            r.controller.onWsDisconnected()
            r.scheduler.advanceBy(20_000L)
            r.controller.onWsConnected()
            if (!r.handle.isHeld && firstReleasedIteration < 0) firstReleasedIteration = iter
            if (iter >= 3) {
                assertFalse("绝对未确认预算耗尽后第 $iter 次抖动不得复活锁", r.handle.isHeld)
                assertFalse(r.controller.snapshot().disconnectHold)
                assertFalse(r.controller.snapshot().revalidationHold)
                assertTrue(r.handle.acquireTimeouts.isNotEmpty())
            }
        }
        assertTrue("预算应在 90s 绝对上限内释放而非撑到数天，实际 iter=$firstReleasedIteration",
            firstReleasedIteration in 0..3)
        // 释放后的每次断线 OS acquire 超时也绝不重拿 10 分钟窗口
        assertTrue(r.handle.acquireTimeouts.last() <= 45_000L)
    }

    @Test fun callbacksLinearizedBeforeCurrentConnectionCannotConfirmButFreshWsActiveCan() {
        try {
            val r = Rig()
            WakeCallbackContext.sequence.set(100L)
            WakeCallbackContext.confirmedIds.remove()
            r.controller.onWsConnected()
            WakeCallbackContext.sequence.set(101L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            assertTrue(r.controller.snapshot().liveActiveHold)

            WakeCallbackContext.sequence.remove()
            WakeCallbackContext.confirmedIds.remove()
            r.controller.onWsDisconnected()
            r.scheduler.advanceBy(5_000L)

            // 新连接建立：连接事件序号为 200，清空旧确认。
            WakeCallbackContext.sequence.set(200L)
            r.controller.onWsConnected()
            assertFalse(r.controller.snapshot().liveActiveHold)

            // 线性化早于本连接的迟到 active 回调（seq=150）与迟到 REST 快照（seq=160）不得确认。
            WakeCallbackContext.sequence.set(150L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            WakeCallbackContext.confirmedIds.remove()
            WakeCallbackContext.sequence.set(160L)
            r.controller.onRestSnapshotApplied(10, 10)
            assertFalse("早于本连接的迟到回调不得确认 liveActiveHold", r.controller.snapshot().liveActiveHold)
            assertTrue(r.controller.snapshot().revalidationHold)

            // 本连接内新鲜 WS active（seq=201）正常确认并持锁；close 后迟到回调不复活。
            WakeCallbackContext.sequence.set(201L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            assertTrue(r.controller.snapshot().liveActiveHold)
            assertTrue(r.handle.isHeld)

            r.controller.close()
            WakeCallbackContext.sequence.set(999L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onWsConnected()
            r.controller.onActiveTurnsChanged(setOf("s1"))
            r.controller.onRestSnapshotApplied(10, 10)
            r.scheduler.advanceBy(3_600_000L)
            assertFalse(r.handle.isHeld)
            assertTrue(r.controller.snapshot().isClosed)
        } finally {
            WakeCallbackContext.sequence.remove()
            WakeCallbackContext.confirmedIds.remove()
        }
    }

    @Test fun delayedCurrentConnectionRestConfirmationSurvivesNewerNonConfirmingCallback() {
        try {
            val r = Rig()
            WakeCallbackContext.sequence.set(100L)
            r.controller.onWsConnected()
            WakeCallbackContext.sequence.set(101L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            assertTrue(r.controller.snapshot().liveActiveHold)

            WakeCallbackContext.sequence.set(102L)
            WakeCallbackContext.confirmedIds.remove()
            r.controller.onWsDisconnected()
            r.scheduler.advanceBy(5_000L)
            WakeCallbackContext.sequence.set(103L)
            r.controller.onWsConnected()
            assertTrue(r.controller.snapshot().revalidationHold)
            assertFalse(r.controller.snapshot().liveActiveHold)

            // 旧连接代的确认即便迟到也不能确认重连后的未确认集合。
            WakeCallbackContext.sequence.set(99L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            assertFalse(r.controller.snapshot().liveActiveHold)

            // 本连接内更新的无关 idle 快照先到，携带原活跃集合但没有新增确认。
            WakeCallbackContext.sequence.set(105L)
            WakeCallbackContext.confirmedIds.set(emptySet())
            r.controller.onActiveTurnsChanged(setOf("s1"))
            assertFalse(r.controller.snapshot().liveActiveHold)

            // 本页 REST 明确确认该仍活跃 ID，虽被 seq=105 超过，仍须补回确认而不覆盖 activeIds。
            WakeCallbackContext.sequence.set(104L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            assertTrue("delayed same-connection REST confirmation must confirm still-active id",
                r.controller.snapshot().liveActiveHold)
            r.scheduler.advanceBy(60_000L)
            assertTrue(r.handle.isHeld)
        } finally {
            WakeCallbackContext.sequence.remove()
            WakeCallbackContext.confirmedIds.remove()
        }
    }

    @Test fun delayedCurrentConnectionConfirmationCannotResurrectNewerIdleTurn() {
        try {
            val r = Rig()
            WakeCallbackContext.sequence.set(100L)
            r.controller.onWsConnected()
            WakeCallbackContext.sequence.set(101L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            WakeCallbackContext.sequence.set(102L)
            WakeCallbackContext.confirmedIds.remove()
            r.controller.onWsDisconnected()
            r.scheduler.advanceBy(5_000L)
            WakeCallbackContext.sequence.set(103L)
            r.controller.onWsConnected()
            assertFalse(r.controller.snapshot().liveActiveHold)

            WakeCallbackContext.sequence.set(105L)
            WakeCallbackContext.confirmedIds.set(emptySet())
            r.controller.onActiveTurnsChanged(emptySet())
            assertFalse(r.controller.snapshot().liveActiveHold)
            r.scheduler.advanceBy(45_000L)
            assertFalse(r.handle.isHeld)

            WakeCallbackContext.sequence.set(104L)
            WakeCallbackContext.confirmedIds.set(setOf("s1"))
            r.controller.onActiveTurnsChanged(setOf("s1"))
            assertFalse("delayed REST confirmation must not resurrect an id removed by newer idle",
                r.handle.isHeld)
            assertEquals(0, r.controller.snapshot().activeTurnCount)
        } finally {
            WakeCallbackContext.sequence.remove()
            WakeCallbackContext.confirmedIds.remove()
        }
    }

    @Test fun closeIsIdempotentAndTerminal() {
        val r = Rig()
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        r.controller.close()
        r.controller.close()
        assertFalse(r.handle.isHeld)
        assertEquals(1, r.handle.releaseCalls)
        assertTrue(r.controller.snapshot().isClosed)

        r.controller.beginStartupProtection()
        r.controller.onActiveTurnsChanged(setOf("b"))
        r.controller.onWsConnected()
        r.scheduler.advanceBy(1_000_000L)
        assertFalse(r.handle.isHeld)
        assertEquals(1, r.handle.acquireTimeouts.size)
    }

    @Test fun activeSafetyCapRefreshesBoundedAcquireOnlyWhileStillActiveAndSystemTimeoutRecovers() {
        val r = Rig(activeSafetyMaxMs = 60_000L)
        r.controller.onWsConnected()
        r.controller.onActiveTurnsChanged(setOf("a"))
        assertEquals(listOf(60_000L), r.handle.acquireTimeouts)

        r.scheduler.advanceBy(60_000L)
        assertEquals("safety tick must refresh bounded timeout while still active", 2, r.handle.acquireTimeouts.size)
        assertEquals(60_000L, r.handle.acquireTimeouts.last())

        r.handle.simulateSystemTimeoutRelease()
        r.controller.onActiveTurnsChanged(setOf("a", "b"))
        assertTrue("controller notices underlying lock auto-expired and reacquires for confirmed active", r.handle.isHeld)

        r.controller.onActiveTurnsChanged(emptySet())
        r.scheduler.advanceBy(45_000L)
        assertFalse(r.handle.isHeld)
        val countAfterRelease = r.handle.acquireTimeouts.size
        r.scheduler.advanceBy(300_000L)
        assertEquals("no safety reacquire after release", countAfterRelease, r.handle.acquireTimeouts.size)
    }

    private fun Rig.wsConnected() {
        WakeCallbackContext.sequence.remove()
        WakeCallbackContext.confirmedIds.remove()
        controller.onWsConnected()
    }

    private fun Rig.wsDisconnected() {
        WakeCallbackContext.sequence.remove()
        WakeCallbackContext.confirmedIds.remove()
        controller.onWsDisconnected()
    }

    private val nextTestSeq = java.util.concurrent.atomic.AtomicLong(10_000L)

    private fun Rig.activeWithConfirmed(ids: Set<String>, confirmed: Set<String>) {
        WakeCallbackContext.sequence.set(nextTestSeq.incrementAndGet())
        WakeCallbackContext.confirmedIds.set(confirmed)
        controller.onActiveTurnsChanged(ids)
        WakeCallbackContext.confirmedIds.remove()
        WakeCallbackContext.sequence.remove()
    }

    private fun Rig.onConfirmedActiveTurn(id: String) {
        wsConnected()
        activeWithConfirmed(setOf(id), setOf(id))
        assertTrue(controller.snapshot().liveActiveHold)
    }

    private fun Rig.exhaustUnconfirmedBudget(oldId: String = "old1") {
        onConfirmedActiveTurn(oldId)
        wsDisconnected()
        scheduler.advanceBy(30_000L)
        assertTrue("still within initial 45s disconnect grace", handle.isHeld)
        // t=30s 重连进入 45s revalidation；t=45s 再次断线，disconnect 窗口被 t=90s 总预算截断。
        wsConnected()
        assertTrue("revalidation hold after t=30s reconnect", controller.snapshot().revalidationHold)
        scheduler.advanceBy(15_000L)
        wsDisconnected()
        assertTrue("second disconnect holds until shared cap", handle.isHeld)
        scheduler.advanceBy(44_999L)
        assertTrue("still held 1ms before t=90s cap", handle.isHeld)
        scheduler.advanceBy(1L)
        assertFalse("unconfirmed cap exhausted must release lock", handle.isHeld)
        assertTrue(diags.any { it.contains("unconfirmed_budget_exhausted") })
    }

    @Test fun exhaustedUnconfirmedBudgetBlocksSameSetRenewalButResetsWhenBatchEmpties() {
        val r = Rig()
        r.exhaustUnconfirmedBudget("old1")

        // 同一批未确认 old1：重连、断线、回显都不能恢复持锁或续期。
        r.wsDisconnected()
        r.scheduler.advanceBy(1_000L)
        r.wsConnected()
        r.activeWithConfirmed(setOf("old1"), emptySet())
        assertFalse("same unconfirmed batch must not renew budget after exhaustion", r.handle.isHeld)
        r.wsDisconnected()
        assertFalse("same unconfirmed batch disconnect must not hold after exhaustion", r.handle.isHeld)
        r.wsConnected()

        // 旧批次结束（清空）：结束 grace 45s 后释放，同时预算耗尽标记复位。
        r.activeWithConfirmed(emptySet(), emptySet())
        assertTrue(r.controller.snapshot().graceHold)
        r.scheduler.advanceBy(45_000L)
        assertFalse(r.handle.isHeld)

        // 全新任务 new2 获得新鲜确认后断线，必须重新获得完整 45s 断线宽限。
        r.onConfirmedActiveTurn("new2")
        r.controller.onRestSnapshotApplied(1, 1)
        r.wsDisconnected()
        assertTrue("new turn after old batch ended must get disconnect grace", r.controller.snapshot().disconnectHold)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(44_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse(r.handle.isHeld)
        assertTrue("must end with ordinary disconnect_grace_expired rather than budget exhaustion", r.diags.contains("disconnect_grace_expired"))
    }

    @Test fun exhaustedUnconfirmedBudgetResetsOnFreshCompleteSnapshotConfirmation() {
        val r = Rig()
        r.exhaustUnconfirmedBudget("s1")

        // 集合未变空，但本连接内新鲜完整 REST 快照明确确认 s1 仍活跃：旧未确认预算已了结。
        r.wsConnected()
        r.activeWithConfirmed(setOf("s1"), emptySet())
        assertFalse("unconfirmed carried-over turn must not hold before REST confirmation", r.handle.isHeld)
        r.controller.onRestSnapshotApplied(itemCount = 1, totalCount = 1)
        assertTrue("fresh complete snapshot confirms still-active turn", r.controller.snapshot().liveActiveHold)
        assertTrue(r.handle.isHeld)

        r.wsDisconnected()
        assertTrue("after fresh confirmation new disconnect must get 45s grace", r.controller.snapshot().disconnectHold)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(44_999L)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse(r.handle.isHeld)
    }

    @Test fun exhaustedUnconfirmedBudgetResetsOnEngineProcessGone() {
        val r = Rig()
        r.exhaustUnconfirmedBudget("old_proc_turn")
        r.controller.onEngineProcessGone()
        r.wsDisconnected()
        assertFalse(r.handle.isHeld)

        r.controller.beginStartupProtection()
        r.onConfirmedActiveTurn("new_proc_turn")
        r.controller.onRestSnapshotApplied(1, 1)
        r.controller.endStartupProtection()
        r.wsDisconnected()
        assertTrue("new engine lifecycle after process gone must get fresh disconnect grace", r.controller.snapshot().disconnectHold)
        assertTrue(r.handle.isHeld)
        r.scheduler.advanceBy(45_000L)
        assertFalse(r.handle.isHeld)
    }

    @Test fun partialConfirmationDoesNotResetUnconfirmedBudgetWhileSiblingUnconfirmed() {
        val r = Rig()
        r.wsConnected()
        r.activeWithConfirmed(setOf("a", "b"), emptySet())
        r.wsDisconnected()
        r.scheduler.advanceBy(30_000L)
        r.wsConnected()
        r.scheduler.advanceBy(15_000L)
        r.wsDisconnected()
        r.scheduler.advanceBy(44_999L)
        assertTrue("still held before shared t=90s cap", r.handle.isHeld)
        r.scheduler.advanceBy(1L)
        assertFalse("both unconfirmed budget exhausted at t=90s", r.handle.isHeld)
        assertTrue(r.diags.any { it.contains("unconfirmed_budget_exhausted") })

        // 只确认 a，b 仍未确认：预算不可因部分确认而复位。
        r.wsConnected()
        assertFalse("reconnect after budget exhaustion must not re-hold unconfirmed set", r.handle.isHeld)
        r.activeWithConfirmed(setOf("a", "b"), setOf("a"))
        assertTrue("confirmed sibling a holds liveActiveHold while online", r.handle.isHeld)

        r.wsDisconnected()
        assertFalse("unconfirmed sibling b budget remains exhausted across disconnect", r.handle.isHeld)
        assertFalse(r.controller.snapshot().disconnectHold)
    }
}
