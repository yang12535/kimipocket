package com.kimbox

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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OfflineRevocationNativeIssue36Test {
    @Test
    fun serviceOfflineRevokePersistsOptOutAndPendingSynchronously() {
        val app = RuntimeEnvironment.getApplication()
        UpstreamCompat.setAutoTrustEnabled(app, true)
        KimiState.port = null
        KimiState.running = false
        val svc = Robolectric.buildService(KimiService::class.java).create().get()
        KimiService::class.java.getDeclaredMethod("revokeDefaultWorkspaceTrust").apply { isAccessible = true }.invoke(svc)

        assertTrue("offline revocation must persist userOptOut before returning", UpstreamCompat.isUserOptOut(app))
        assertTrue("offline revocation must persist pendingRevocation before returning", UpstreamCompat.isPendingRevocation(app))
        val ui = UpstreamCompat.getTrustUiState(app)
        assertTrue(ui.userOptOut)
        assertTrue(ui.pendingRevocation)
        assertTrue("offline revoke alone must not need spurious trust POST", ui.revokeStatus.name != "CONFIRMED_REVOKED")
    }

    @Test
    fun uiReEnableAfterOfflineRevokeClearsPendingAndSendsTrustIntent() {
        val app = RuntimeEnvironment.getApplication()
        UpstreamCompat.setAutoTrustEnabled(app, false)
        UpstreamCompat.revokeDefaultWorkspace(app, null, null)
        assertTrue(UpstreamCompat.isPendingRevocation(app))

        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = c.get()
        while (shadowOf(app).nextStartedService != null) { /* drain startup intents */ }

        MainActivity::class.java.getDeclaredMethod("showWorkspaceTrustDialog").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
        assertEquals("重试撤销信任", dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).text.toString())
        val msgText = dialog.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
        assertTrue(msgText.contains("等待引擎就绪") || msgText.contains("下次引擎启动") || msgText.contains("优先"))

        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(UpstreamCompat.isUserOptOut(app))
        assertFalse("re-enable must cancel queued offline revocation", UpstreamCompat.isPendingRevocation(app))

        val started = mutableListOf<Intent>()
        while (true) {
            val next = shadowOf(app).nextStartedService ?: break
            started.add(next)
        }
        assertNotNull(
            "expected ACTION_TRUST_WORKSPACE intent, got $started",
            started.lastOrNull { it.action == KimiService.ACTION_TRUST_WORKSPACE },
        )
        c.destroy()
    }
}
