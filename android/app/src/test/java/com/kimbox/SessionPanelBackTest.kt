package com.kimbox

import android.app.Activity
import android.webkit.ValueCallback
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The DOM probe is tested in scripts/test-session-panel-back.cjs. Check both native callbacks here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionPanelBackTest {
    private class ChatWebView(activity: Activity) : WebView(activity) {
        var panelOpen = true
        var historyBacks = 0
        var probes = 0

        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
            // Leave any higher priority settings bridge unconsumed.
            if (script != MainActivity.CLOSE_WEB_OVERLAY_JS) {
                callback?.onReceiveValue("\"\"")
                return
            }
            probes++
            val result = if (panelOpen) "\"session-panel\"" else "\"\""
            panelOpen = false
            callback?.onReceiveValue(result)
        }

        override fun canGoBack() = true
        override fun goBack() { historyBacks++ }
    }

    @Suppress("DEPRECATION")
    private fun checkBack(activity: Activity) {
        val web = ChatWebView(activity)
        activity.javaClass.getDeclaredField("web").apply { isAccessible = true }.set(activity, web)
        activity.onBackPressed()
        assertEquals(1, web.probes)
        assertFalse(web.panelOpen)
        assertFalse(activity.isFinishing)
        assertEquals(0, web.historyBacks)
        activity.onBackPressed()
        assertEquals(2, web.probes)
        assertEquals(1, web.historyBacks)
        web.destroy()
    }

    @Test fun localPanelThenHistory() = checkBack(Robolectric.buildActivity(MainActivity::class.java).get())
    @Test fun remotePanelThenHistory() = checkBack(Robolectric.buildActivity(RemoteControlActivity::class.java).get())
}
