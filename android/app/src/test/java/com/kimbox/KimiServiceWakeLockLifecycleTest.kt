package com.kimbox

import android.content.Intent
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KimiServiceWakeLockLifecycleTest {
    private var oldRunning = false
    private var oldEngineThreadActive = false

    @Before fun saveState() {
        oldRunning = KimiState.running
        oldEngineThreadActive = KimiState.engineThreadActive
        KimiState.running = false
        KimiState.engineThreadActive = false
    }

    @After fun restoreState() {
        KimiState.running = oldRunning
        KimiState.engineThreadActive = oldEngineThreadActive
    }

    private fun controllerOf(svc: KimiService): EngineWakeLockController {
        val m = KimiService::class.java.getDeclaredMethod("wakeController").apply { isAccessible = true }
        return m.invoke(svc) as EngineWakeLockController
    }

    @Test fun startupIdleActiveAndDestroyManageRealAndroidWakeLocks() {
        val app = RuntimeEnvironment.getApplication()
        val c = Robolectric.buildService(KimiService::class.java, Intent(app, KimiService::class.java)).create()
        val svc = c.get()
        val wlController = controllerOf(svc)

        wlController.beginStartupProtection()
        assertTrue(wlController.snapshot().isHolding)

        wlController.onWsConnected()
        wlController.onActiveTurnsChanged(emptySet())
        wlController.onRestSnapshotApplied(itemCount = 70, totalCount = 70)
        assertFalse("first all-idle REST snapshot must release Android partial wakelock", wlController.snapshot().isHolding)

        wlController.onActiveTurnsChanged(setOf("session_turn"))
        assertTrue(wlController.snapshot().isHolding)
        c.destroy()
        assertFalse("onDestroy must close and release main wakelock immediately", wlController.snapshot().isHolding)
        assertTrue(wlController.snapshot().isClosed)
        assertFalse(KimiState.running)
    }

    @Test fun selfHealFailureReleasesItsBoundedProtectionInFinally() {
        val app = RuntimeEnvironment.getApplication()
        val c = Robolectric.buildService(KimiService::class.java, Intent(app, KimiService::class.java)).create()
        val svc = c.get()
        val wlController = controllerOf(svc)
        val ok = svc.performSelfHeal(availableBytes = 0L)
        assertFalse(ok)
        assertFalse("self-heal bounded protection must release in finally even on failure", wlController.snapshot().isHolding)
        c.destroy()
    }

    @Test fun onDestroyUsesIndependentBoundedShutdownLockUntilProcessExitAndReleasesFinally() {
        val app = RuntimeEnvironment.getApplication()
        val c = Robolectric.buildService(KimiService::class.java, Intent(app, KimiService::class.java)).create()
        val svc = c.get()
        val wlController = controllerOf(svc)
        val p = ProcessBuilder("sleep", "1").start()
        try {
            val f = KimiService::class.java.getDeclaredField("process").apply { isAccessible = true }
            f.set(svc, p)
            wlController.beginStartupProtection()
            assertTrue(wlController.snapshot().isHolding)

            c.destroy()
            assertFalse("main wakelock released immediately on destroy", wlController.snapshot().isHolding)

            assertTrue(p.waitFor(3, TimeUnit.SECONDS))
            val deadline2 = System.currentTimeMillis() + 3_000L
            val sf = KimiService::class.java.getDeclaredField("shutdownWakeLock").apply { isAccessible = true }
            while (System.currentTimeMillis() < deadline2) {
                val swl = sf.get(svc) as android.os.PowerManager.WakeLock?
                if (swl == null || !swl.isHeld) break
                Thread.sleep(30)
            }
            val swl = sf.get(svc) as android.os.PowerManager.WakeLock?
            assertTrue("shutdown lock must be released in finally after child exits", swl == null || !swl.isHeld)
        } finally {
            if (p.isAlive) p.destroyForcibly()
        }
    }
}
