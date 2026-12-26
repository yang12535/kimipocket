package com.kimbox

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EngineRecoveryIssue36Test {
    private var oldActive = false
    private var oldRunning = false
    private var oldUrl: String? = null
    private var oldPort: Int? = null

    @Before fun saveState() {
        oldActive = KimiState.engineThreadActive
        oldRunning = KimiState.running
        oldUrl = KimiState.url
        oldPort = KimiState.port
    }

    @After fun restoreState() {
        KimiState.engineThreadActive = oldActive
        KimiState.running = oldRunning
        KimiState.url = oldUrl
        KimiState.port = oldPort
    }

    private fun appShadow() = shadowOf(RuntimeEnvironment.getApplication() as Application)

    private fun drainServiceStarts(): Int {
        var n = 0
        while (n < 50) {
            shadowOf(Looper.getMainLooper()).idle()
            val next = appShadow().nextStartedService ?: break
            n++
        }
        return n
    }

    @Test fun onNewIntentAndOnResumeRecoverStoppedEngineOnlyWhenStopped() {
        KimiState.engineThreadActive = false
        KimiState.running = false
        KimiState.url = null
        val c1 = Robolectric.buildActivity(MainActivity::class.java, Intent(RuntimeEnvironment.getApplication(), MainActivity::class.java)).create().start()
        drainServiceStarts()
        // 模拟桌面图标再次点击：Activity 已存活（singleTask），只走 onNewIntent
        c1.newIntent(Intent(RuntimeEnvironment.getApplication(), MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        shadowOf(Looper.getMainLooper()).idle()
        val started = appShadow().nextStartedService
        assertNotNull("stopped engine must be started again on onNewIntent", started)
        assertEquals(KimiService::class.java.name, started!!.component?.className)
        assertNotEquals(KimiService.ACTION_RESTART, started.action) // 自动恢复走普通启动而非强制打断

        // 紧接着 onResume 在 10s 节流窗口内不应重复拉起
        c1.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("throttled onResume must not double-start", appShadow().nextStartedService)
        drainServiceStarts()
        c1.destroy()

        // 引擎主线程仍在启动/重试中：onNewIntent/onResume 不应重复拉服务
        KimiState.engineThreadActive = true
        KimiState.running = false
        val c2 = Robolectric.buildActivity(MainActivity::class.java, Intent(RuntimeEnvironment.getApplication(), MainActivity::class.java)).create()
        drainServiceStarts()
        c2.newIntent(Intent(RuntimeEnvironment.getApplication(), MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        c2.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("active engine thread must not be auto-restarted", appShadow().nextStartedService)
        drainServiceStarts()
        c2.destroy()
    }

    @Test fun settingsRestartRowAndOverlayButtonSendActionRestart() {
        KimiState.engineThreadActive = false
        KimiState.running = false
        val c = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = c.get()
        shadowOf(Looper.getMainLooper()).idle()

        val m = MainActivity::class.java.getDeclaredMethod("showAdvancedSettingsDialog").apply { isAccessible = true }
        m.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        val row = findClickableRowWithText(dialog!!.window!!.decorView, "重启引擎")
        assertNotNull("settings sheet must have 重启引擎 row", row)
        drainServiceStarts()
        assertTrue(row!!.performClick())
        shadowOf(Looper.getMainLooper()).idle()
        val fromRow = appShadow().nextStartedService
        assertNotNull(fromRow)
        assertEquals(KimiService::class.java.name, fromRow!!.component?.className)
        assertEquals(KimiService.ACTION_RESTART, fromRow.action)
        drainServiceStarts()

        val btn = MainActivity::class.java.getDeclaredField("overlayRestartButton").apply { isAccessible = true }
            .get(activity) as View
        assertTrue(btn.performClick())
        shadowOf(Looper.getMainLooper()).idle()
        val fromOverlay = appShadow().nextStartedService
        assertNotNull(fromOverlay)
        assertEquals(KimiService.ACTION_RESTART, fromOverlay!!.action)
        drainServiceStarts()
        c.destroy()
    }

    private fun findClickableRowWithText(view: View, text: String): View? {
        if (view is TextView && view.text.toString() == text) {
            var p = view.parent
            while (p is View) {
                if (p.isClickable) return p
                p = p.parent
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findClickableRowWithText(view.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }
}
