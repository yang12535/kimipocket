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

    @Test fun mainSettingsShowsShortcutsOnceAndHidesAdvancedActionsAndNativeProviderEditor() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val d = openSettings(controller.get())
            val labels = texts(d)
            assertTrue(labels.contains("外观"))
            for (title in listOf("远程控制", "文件中转站", "本机终端", "刷新页面",
                    "任务完成通知", "手机存储", "检查更新", "高级设置")) {
                assertEquals(title, 1, labels.count { it == title })
                assertNotNull(title, clickableRow(d, title))
            }
            for (hidden in listOf("调试", "供应商与模型", "导出文件", "环境迁移与备份",
                    "重启引擎", "发送使用遥测", "OAuth 续期护栏")) {
                assertFalse(hidden, labels.contains(hidden))
            }
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.destroy()
        }
    }

    @Test fun advancedEntryShowsGroupedSubmenuAndFooterBackReturnsToMain() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val main = openSettings(controller.get())
            clickRow(main, "高级设置")
            assertFalse("main sheet must dismiss when entering advanced", main.isShowing)
            val advanced = ShadowDialog.getLatestDialog()
            assertNotNull(advanced)
            assertTrue(advanced.isShowing)
            val labels = texts(advanced)
            for (expected in listOf("高级设置", "引擎", "隐私与权限", "登录诊断", "文件与环境", "返回设置")) {
                assertTrue(expected, labels.contains(expected))
            }
            for (title in listOf("重启引擎", "发送使用遥测", "记忆整理", "导出文件", "环境迁移与备份", "OAuth 续期护栏")) {
                assertNotNull(title, clickableRow(advanced, title))
            }
            for (hidden in listOf("本机终端", "刷新页面", "检查更新", "供应商与模型")) {
                assertFalse(hidden, labels.contains(hidden))
            }
            clickRow(advanced, "导出文件")
            assertTrue("empty export keeps advanced settings open", advanced.isShowing)
            val export = java.io.File(controller.get().filesDir, "home/exports/example.txt")
            export.parentFile!!.mkdirs()
            export.writeText("example")
            clickRow(advanced, "导出文件")
            val picker = ShadowDialog.getLatestDialog()
            assertTrue(texts(picker).contains("example.txt"))
            picker.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            val returned = ShadowDialog.getLatestDialog()
            assertTrue(texts(returned).contains("登录诊断"))
            export.delete()
            clickRow(returned, "返回设置")
            assertFalse(returned.isShowing)
            val backMain = ShadowDialog.getLatestDialog()
            assertNotSame(returned, backMain)
            assertTrue(backMain.isShowing)
            val backLabels = texts(backMain)
            assertTrue(backLabels.contains("检查更新"))
            assertTrue(backLabels.contains("高级设置"))
            assertTrue(backLabels.contains("刷新页面"))
            assertTrue(backLabels.contains("本机终端"))
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.destroy()
        }
    }

    @Test fun advancedSubmenuCancelReturnsToMainSettings() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val main = openSettings(controller.get())
            clickRow(main, "高级设置")
            val advanced = ShadowDialog.getLatestDialog()
            assertTrue(advanced.isShowing)
            advanced.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(advanced.isShowing)
            val backMain = ShadowDialog.getLatestDialog()
            assertNotSame(advanced, backMain)
            assertTrue(backMain.isShowing)
            assertTrue(texts(backMain).contains("任务完成通知"))
            backMain.dismiss()
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.destroy()
        }
    }

    @Test fun memoryConsolidationIsOptInAndExplainsDraftAndModelBoundaries() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            MemoryConsolidationSettings.setEnabled(activity, false)
            MemoryConsolidationSettings.setModelConfig(activity, "", "")
            val main = openSettings(activity)
            clickRow(main, "高级设置")
            val advanced = ShadowDialog.getLatestDialog()
            clickRow(advanced, "记忆整理")
            val memory = ShadowDialog.getLatestDialog()
            val labels = texts(memory)
            assertTrue(labels.contains("自动整理会话"))
            assertTrue(labels.contains("整理模型（可留空）"))
            assertTrue(labels.contains("思考档位（可留空）"))
            assertTrue(labels.any { "当前状态：已关闭" in it })
            assertTrue(labels.any { "稳定事实合并进 ~/memory/MEMORY.md" in it })
            assertTrue(labels.any { "曾整理但更新" in it })
            assertTrue(labels.any { "memory-recall" in it })
            assertTrue(labels.any { "5 个不同会话" in it })
            assertTrue(labels.any { "不是安全沙箱" in it })
            assertFalse(MemoryConsolidationSettings.isEnabled(activity))
            assertEquals("", MemoryConsolidationSettings.model(activity))
            assertEquals("", MemoryConsolidationSettings.thinking(activity))
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.destroy()
        }
    }

    @Test fun mainRefreshActionPreservesOriginalLoadAndNotReadyToast() {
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
            clickRow(main, "刷新页面")
            assertFalse(main.isShowing)
            assertEquals(base, loadedUrlField.get(activity))
            assertEquals(listOf(base), rw.loaded)
            assertEquals(View.GONE, overlay.visibility)

            ShadowToast.reset()
            KimiState.url = null
            val main2 = openSettings(activity)
            clickRow(main2, "刷新页面")
            assertEquals("引擎未就绪，暂无页面可刷新", ShadowToast.getTextOfLatestToast())
            assertEquals(listOf(base), rw.loaded)
        } finally {
            KimiState.url = oldUrl
            ShadowDialog.getLatestDialog()?.dismiss()
            c.destroy()
        }
    }

    @Test fun mainTerminalRowPreservesRunningStateDimAndLaunchBehavior() {
        val oldRunning = KimiState.running
        val app = RuntimeEnvironment.getApplication()
        val appShadow = shadowOf(app)
        val c = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = c.get()
            while (appShadow.nextStartedActivity != null) { /* drain */ }

            KimiState.running = false
            val main1 = openSettings(activity)
            val stoppedRow = clickableRow(main1, "本机终端")!!
            assertTrue(abs(stoppedRow.alpha - 0.55f) < 0.01f)
            ShadowToast.reset()
            assertTrue(stoppedRow.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("stopped engine must not launch terminal", appShadow.nextStartedActivity)
            assertEquals("请等待运行环境启动完成", ShadowToast.getTextOfLatestToast())

            KimiState.running = true
            val main2 = openSettings(activity)
            val runningRow = clickableRow(main2, "本机终端")!!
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
