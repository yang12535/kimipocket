package com.kimbox

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WorkspaceTrustSettingsIssue36Test {
    @Test fun settingsToggleAndManualReenableClearOptOut() {
        val app = RuntimeEnvironment.getApplication()
        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = c.get()

        assertTrue(UpstreamCompat.isAutoTrustEnabled(app))
        assertFalse(UpstreamCompat.isUserOptOut(app))

        MainActivity::class.java.getDeclaredMethod("showSettingsDialog").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val row = findClickableRowWithText(ShadowDialog.getLatestDialog()!!.window!!.decorView, "自动信任默认工作区")
        assertNotNull(row)
        assertTrue(row!!.performClick())
        shadowOf(Looper.getMainLooper()).idle()
        (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(UpstreamCompat.isAutoTrustEnabled(app))

        MainActivity::class.java.getDeclaredMethod("showSettingsDialog").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val row2 = findClickableRowWithText(ShadowDialog.getLatestDialog()!!.window!!.decorView, "自动信任默认工作区")
        assertNotNull(row2)
        row2!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(UpstreamCompat.isAutoTrustEnabled(app))
        assertFalse(UpstreamCompat.isUserOptOut(app))

        val started = mutableListOf<Intent>()
        while (true) {
            val next = shadowOf(app).nextStartedService ?: break
            started.add(next)
        }
        val svcIntent = started.lastOrNull { it.action == KimiService.ACTION_TRUST_WORKSPACE }
        assertNotNull("expected manual ACTION_TRUST_WORKSPACE service intent, got $started", svcIntent)
        assertEquals(KimiService::class.java.name, svcIntent!!.component?.className)
        c.destroy()
    }

    @Test fun firstTrustNoticeShownOnceWhenPendingFlagSet() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("kimipocket_upstream_compat", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("workspace_trust.pending_first_trust_notice", true).commit()

        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertTrue("first-trust toast must be shown", ShadowToast.getTextOfLatestToast()?.contains("已自动信任默认工作目录") == true)
        assertFalse("pending flag must be consumed", prefs.getBoolean("workspace_trust.pending_first_trust_notice", true))
        assertFalse(UpstreamCompat.consumeFirstTrustNotice(app))
        c.destroy()
    }

    @Test fun offlineUntrustActionDisablesAutoTrustAndDoesNotCrash() {
        val app = RuntimeEnvironment.getApplication()
        UpstreamCompat.setAutoTrustEnabled(app, true)
        KimiState.port = null
        KimiState.running = false
        val svc = Robolectric.buildService(KimiService::class.java).create().get()
        KimiService::class.java.getDeclaredMethod("revokeDefaultWorkspaceTrust").apply { isAccessible = true }.invoke(svc)
        assertFalse(UpstreamCompat.isAutoTrustEnabled(app))

        KimiService::class.java.getDeclaredMethod("triggerDefaultWorkspaceTrust").apply { isAccessible = true }.invoke(svc)
        assertEquals("com.kimbox.action.UNTRUST_WORKSPACE", KimiService.ACTION_UNTRUST_WORKSPACE)
        assertEquals("com.kimbox.action.TRUST_WORKSPACE", KimiService.ACTION_TRUST_WORKSPACE)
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
                val r = findClickableRowWithText(view.getChildAt(i), text)
                if (r != null) return r
            }
        }
        return null
    }
}
