package com.kimbox

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TelemetryAndGuardIssue36Test {
    @Test fun telemetryRowWritesConfigTomlWithoutOverwritingOtherKeys() {
        val app = RuntimeEnvironment.getApplication()
        val cfg = File(app.filesDir, "home/.kimi-code/config.toml")
        cfg.parentFile!!.mkdirs()
        cfg.writeText("default_model = \"keep-me\"\n\n[providers.x]\napi_key = \"sk-keep\"\n")

        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = c.get()
        MainActivity::class.java.getDeclaredMethod("showAdvancedSettingsDialog").apply { isAccessible = true }.invoke(activity)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        val row = findClickableRowWithText(dialog!!.window!!.decorView, "发送使用遥测")
        assertNotNull(row)
        assertTrue(row!!.performClick())
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertFalse(TelemetryConfig.isEnabled(cfg.readText()))
        val parsed = ConfigToml.parse(cfg.readText())
        assertEquals("keep-me", parsed.get(emptyList(), "default_model"))
        assertEquals("sk-keep", parsed.get(listOf("providers", "x"), "api_key"))
        val latest = ShadowDialog.getLatestDialog()
        assertNotNull("restart prompt dialog must appear after toggle", latest)
        assertTrue(latest!!.isShowing)
        c.destroy()
    }

    @Test fun unsupportedEngineGuardShowsBannerAndOpensDetailDialog() {
        val app = RuntimeEnvironment.getApplication()
        val logFile = File(app.filesDir, "logs/kimi.log")
        logFile.parentFile!!.mkdirs()
        logFile.writeText("[kimbox-oauth] {\"time\":\"2026-12-25T00:00:00Z\",\"event\":\"unsupported_engine\"}\n")

        val c = Robolectric.buildActivity(MainActivity::class.java).create()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        val banner = MainActivity::class.java.getDeclaredField("guardBanner").apply { isAccessible = true }
            .get(c.get()) as TextView
        assertEquals(View.VISIBLE, banner.visibility)
        assertTrue(banner.performClick())
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog!!.isShowing)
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

    private class RecordingWebView(ctx: android.content.Context) : android.webkit.WebView(ctx) {
        val loaded = mutableListOf<String>()
        override fun loadUrl(url: String) { loaded.add(url) }
    }

    @Test fun engineDowntimeLoadsAboutBlankAndReloadsOriginalUrlOnRecovery() {
        val oldUrl = KimiState.url
        val oldPort = KimiState.port
        try {
            KimiState.url = null
            val c = Robolectric.buildActivity(MainActivity::class.java).create()
            val activity = c.get()
            val rw = RecordingWebView(activity)
            MainActivity::class.java.getDeclaredField("web").apply { isAccessible = true }.set(activity, rw)
            val poller = MainActivity::class.java.getDeclaredField("poller").apply { isAccessible = true }
                .get(activity) as Runnable

            val base = "http://127.0.0.1:17955/#token=synthetic"
            KimiState.port = 17955
            KimiState.url = base
            poller.run()
            assertEquals(base, rw.loaded.last())

            KimiState.url = null
            poller.run()
            assertEquals("about:blank", rw.loaded.last())

            // 恢复时即使 URL 字符串与之前完全相同也必须重新 loadUrl
            KimiState.url = base
            poller.run()
            assertEquals(base, rw.loaded.last())
            assertEquals(listOf(base, "about:blank", base), rw.loaded)
            c.destroy()
        } finally {
            KimiState.url = oldUrl
            KimiState.port = oldPort
        }
    }
}
