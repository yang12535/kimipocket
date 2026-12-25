package com.kimbox

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.TextView
import com.kimbox.upstreamcompat.UpstreamCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsBridgeIssue36Test {
    private class StubWebView(context: Context) : WebView(context) {
        val evaluated = mutableListOf<String>()
        var responder: (String) -> String? = { null }
        var lastCallback: ValueCallback<String>? = null

        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            evaluated.add(script)
            lastCallback = resultCallback
            val r = responder(script)
            if (r != null) resultCallback?.onReceiveValue(r)
        }
    }

    private fun attachStub(activity: Activity): StubWebView {
        val wv = StubWebView(activity)
        activity.setContentView(wv)
        return wv
    }

    @Test fun onPageFinishedLoadsBothGuardAssetsFromApkAssets() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val wv = attachStub(activity)
        UpstreamCompat.onPageFinished(wv, "http://127.0.0.1:17234/")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertTrue("keyboard guard asset must be readable", wv.evaluated.any { "__kimboxImeArrowGuardV1" in it })
        assertTrue("desktop settings Ctrl+, guard asset must be readable", wv.evaluated.any { "__kimboxDesktopSettingsGuard" in it })
    }

    @Test fun openOfficialSettingsRetriesNotReadyAndToastsOnUnsupported() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val wv = attachStub(activity)
        var openCalls = 0
        wv.responder = { script ->
            if ("Symbol(internal-page)" in script || "internal-page" in script) {
                openCalls++
                if (openCalls < 3) "\"not-ready\"" else "\"opened\""
            } else null
        }
        UpstreamCompat.openOfficialSettings(activity, wv)
        assertEquals(1, openCalls)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(499))
        assertEquals(1, openCalls)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2))
        assertEquals(2, openCalls)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals(3, openCalls)
        assertNull(ShadowToast.getTextOfLatestToast())

        // unsupported -> explicit Toast, never silent failure
        wv.responder = { "\"unsupported\"" }
        ShadowToast.reset()
        UpstreamCompat.openOfficialSettings(activity, wv)
        assertEquals("当前引擎版本不支持官方完整设置页", ShadowToast.getTextOfLatestToast())
    }

    @Test fun backBridgeMapsEmptyVsNonEmptyTokens() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val wv = attachStub(activity)
        for ((ret, expected) in listOf("\"close-settings\"" to true, "\"subdialog\"" to true, "\"\"" to false)) {
            wv.responder = { ret }
            var got: Boolean? = null
            val before = System.currentTimeMillis()
            UpstreamCompat.handleBackPressed(wv) { got = it }
            assertEquals(ret, expected, got)
            val m = Regex("""window\.__kpBackDeadlineMs = (\d+);""").find(wv.evaluated.last())
            assertNotNull("native wrapper must inject back deadline before script", m)
            val deadline = m!!.groupValues[1].toLong()
            assertTrue("single deadline must be ~600ms ahead (delta=${deadline - before})", deadline - before in 595L..605L)
        }
    }

    @Test fun backBridgeFallsBackOnceOnTimeoutAndIgnoresLateCallback() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val wv = attachStub(activity)

        wv.responder = { null }
        val results = mutableListOf<Boolean>()
        UpstreamCompat.handleBackPressed(wv) { results.add(it) }
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        assertEquals(listOf(false), results)
        wv.lastCallback?.onReceiveValue("\"close-settings\"")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))
        assertEquals(listOf(false), results)

        wv.responder = { "\"close-settings\"" }
        val early = mutableListOf<Boolean>()
        UpstreamCompat.handleBackPressed(wv) { early.add(it) }
        assertEquals(listOf(true), early)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        assertEquals(listOf(true), early)
    }

    @Test @Config(sdk = [28]) fun mainActivityNativeSettingsSheetContainsOfficialSettingsEntryAndDismisses() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        val m = MainActivity::class.java.getDeclaredMethod("showSettingsDialog").apply { isAccessible = true }
        m.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        val root = dialog.window!!.decorView
        val row = findClickableRowWithText(root, "官方完整设置")
        assertNotNull("native settings menu must contain 官方完整设置 row", row)
        assertTrue(row!!.performClick())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("native sheet must dismiss before opening web settings", dialog.isShowing)
        controller.destroy()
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
                val found = findClickableRowWithText(view.getChildAt(i), text)
                if (found != null) return found
            }
        }
        return null
    }
}
