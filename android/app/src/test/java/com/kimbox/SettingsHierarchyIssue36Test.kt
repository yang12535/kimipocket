package com.kimbox

import android.app.Dialog
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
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
import org.robolectric.shadows.ShadowToast
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class SettingsHierarchyIssue36Test {
    private class RecordingWebView(context: Context) : WebView(context) {
        val loaded = mutableListOf<String>()
        override fun loadUrl(url: String) {
            loaded.add(url)
        }
    }

    private fun openSettings(activity: MainActivity): Dialog {
        MainActivity::class.java.getDeclaredMethod("showSettingsDialog")
            .apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val d = ShadowDialog.getLatestDialog()
        assertNotNull(d)
        assertTrue(d.isShowing)
        return d
    }

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun texts(d: Dialog): List<String> =
        views(d.window!!.decorView).filterIsInstance<TextView>().map { it.text.toString() }

    private fun clickableRow(d: Dialog, text: String): View? {
        for (tv in views(d.window!!.decorView).filterIsInstance<TextView>()) {
            if (tv.text.toString() != text) continue
            if (tv.isClickable) return tv
            var p = tv.parent
            while (p is View) {
                if (p.isClickable) return p
                p = p.parent
            }
        }
        return null
    }

    private fun clickRow(d: Dialog, text: String) {
        val row = clickableRow(d, text)
        assertNotNull("expected clickable row '$text' in dialog", row)
        assertTrue(row!!.performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun defaultSettingsKeepsOrdinaryFeaturesAndSingleDebugEntryWithoutFoldedLabels() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val d = openSettings(controller.get())
            val labels = texts(d)
            for (ordinary in listOf("外观", "供应商与模型", "远程控制", "文件中转站", "导出文件",
                    "任务完成通知", "手机存储", "重启引擎", "发送使用遥测",
                    "检查更新")) {
                assertTrue("main settings must keep '$ordinary'", labels.contains(ordinary))
            }
            assertFalse(labels.any { it.contains("OAuth") })
            assertFalse("main settings must not show 本机终端 row", labels.contains("本机终端"))
            assertFalse("main settings must not show 刷新页面 row", labels.contains("刷新页面"))
            assertEquals(1, clickableRowsWithTitle(d, "调试").size)
            assertEquals(1, labels.count { it == "调试" })
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.destroy()
        }
    }

    private fun clickableRowsWithTitle(d: Dialog, title: String): List<View> {
        val found = mutableListOf<View>()
        for (tv in views(d.window!!.decorView).filterIsInstance<TextView>()) {
            if (tv.text.toString() != title) continue
            var p = tv.parent
            while (p is View) {
                if (p.isClickable && !found.contains(p)) { found.add(p); break }
                p = p.parent
            }
        }
        return found
    }

    @Test fun debugEntryShowsGroupedSubmenuAndFooterBackReturnsToMain() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val main = openSettings(controller.get())
            clickRow(main, "调试")
            assertFalse("main sheet must dismiss when entering debug", main.isShowing)
            val debug = ShadowDialog.getLatestDialog()
            assertNotNull(debug)
            assertTrue(debug.isShowing)
            val labels = texts(debug)
            for (expected in listOf("调试", "页面与连接", "登录诊断", "OAuth 续期护栏", "开发与终端", "刷新页面", "本机终端", "返回设置")) {
                assertTrue("debug submenu must show '$expected'", labels.contains(expected))
            }
            assertTrue(labels.any { it.contains("排查与开发工具") })

            clickRow(debug, "返回设置")
            assertFalse(debug.isShowing)
            val backMain = ShadowDialog.getLatestDialog()
            assertNotSame(debug, backMain)
            assertTrue(backMain.isShowing)
            val backLabels = texts(backMain)
            assertTrue(backLabels.contains("检查更新"))
            assertTrue(backLabels.contains("调试"))
            assertFalse(backLabels.contains("刷新页面"))
            assertFalse(backLabels.contains("本机终端"))
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.destroy()
        }
    }

    @Test fun debugSubmenuCancelReturnsToMainSettings() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val main = openSettings(controller.get())
            clickRow(main, "调试")
            val debug = ShadowDialog.getLatestDialog()
            assertTrue(debug.isShowing)
            debug.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(debug.isShowing)
            val backMain = ShadowDialog.getLatestDialog()
            assertNotSame(debug, backMain)
            assertTrue(backMain.isShowing)
            assertTrue(texts(backMain).contains("任务完成通知"))
            backMain.dismiss()
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.destroy()
        }
    }

    @Test fun debugSubmenuRefreshActionPreservesOriginalLoadAndNotReadyToast() {
        val oldUrl = KimiState.url
        val c = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = c.get()
            val rw = RecordingWebView(activity)
            MainActivity::class.java.getDeclaredField("web").apply { isAccessible = true }.set(activity, rw)
            val overlay = MainActivity::class.java.getDeclaredField("overlay").apply { isAccessible = true }
                .get(activity) as View
            val loadedUrlField = MainActivity::class.java.getDeclaredField("loadedUrl").apply { isAccessible = true }

            val base = "http://127.0.0.1:17955/#token=debug-menu"
            KimiState.url = base
            loadedUrlField.set(activity, base)
            shadowOf(Looper.getMainLooper()).idle()
            rw.loaded.clear()
            overlay.visibility = View.VISIBLE

            val main = openSettings(activity)
            clickRow(main, "调试")
            val debug = ShadowDialog.getLatestDialog()
            clickRow(debug, "刷新页面")
            assertFalse(debug.isShowing)
            assertEquals(base, loadedUrlField.get(activity))
            assertEquals(listOf(base), rw.loaded)
            assertEquals(View.GONE, overlay.visibility)

            ShadowToast.reset()
            KimiState.url = null
            val main2 = openSettings(activity)
            clickRow(main2, "调试")
            clickRow(ShadowDialog.getLatestDialog(), "刷新页面")
            assertEquals("引擎未就绪，暂无页面可刷新", ShadowToast.getTextOfLatestToast())
            assertEquals(listOf(base), rw.loaded)
        } finally {
            KimiState.url = oldUrl
            ShadowDialog.getLatestDialog()?.dismiss()
            c.destroy()
        }
    }

    @Test fun debugSubmenuTerminalRowPreservesRunningStateDimAndLaunchBehavior() {
        val oldRunning = KimiState.running
        val app = RuntimeEnvironment.getApplication()
        val appShadow = shadowOf(app)
        val c = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = c.get()
            while (appShadow.nextStartedActivity != null) { /* drain */ }

            KimiState.running = false
            val main1 = openSettings(activity)
            assertNull(clickableRow(main1, "本机终端"))
            clickRow(main1, "调试")
            val debug1 = ShadowDialog.getLatestDialog()
            val stoppedRow = clickableRow(debug1, "本机终端")!!
            assertTrue(abs(stoppedRow.alpha - 0.55f) < 0.01f)
            ShadowToast.reset()
            assertTrue(stoppedRow.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("stopped engine must not launch terminal", appShadow.nextStartedActivity)
            assertEquals("请等待运行环境启动完成", ShadowToast.getTextOfLatestToast())

            KimiState.running = true
            val main2 = openSettings(activity)
            clickRow(main2, "调试")
            val runningRow = clickableRow(ShadowDialog.getLatestDialog(), "本机终端")!!
            assertTrue(abs(runningRow.alpha - 1.0f) < 0.01f)
            assertTrue(runningRow.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val started = appShadow.nextStartedActivity
            assertNotNull(started)
            assertEquals(TerminalActivity::class.java.name, started!!.component?.className)
        } finally {
            KimiState.running = oldRunning
            ShadowDialog.getLatestDialog()?.dismiss()
            c.destroy()
        }
    }
}
