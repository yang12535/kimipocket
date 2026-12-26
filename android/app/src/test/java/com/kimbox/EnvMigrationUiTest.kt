package com.kimbox

import android.app.Dialog
import android.content.Context
import android.os.Looper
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class EnvMigrationUiTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun cleanBackups() {
        RuntimeEnvBackup.backupDir(ctx).deleteRecursively()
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
        assertNotNull("expected clickable row '$text'", row)
        assertTrue(row!!.performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openSettings(activity: MainActivity): Dialog {
        MainActivity::class.java.getDeclaredMethod("showSettingsDialog")
            .apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        return ShadowDialog.getLatestDialog()
    }

    private fun seedBackup(unviewed: Boolean = true): RuntimeEnvBackup.BackupSummary {
        val usr = File(ctx.filesDir, "usr-test-src").apply { mkdirs() }
        File(usr, "var/lib/dpkg").mkdirs()
        File(usr, "var/lib/dpkg/status").writeText(
            "Package: openssh\nStatus: install ok installed\nVersion: 10.6p2-2\n\n" +
                "Package: bash\nStatus: install ok installed\nVersion: 5.3.9\n\n"
        )
        File(usr, "etc").mkdirs()
        File(usr, "etc/marker.conf").writeText("hello-conf")
        return RuntimeEnvBackup.backupBeforeReplace(
            ctx, usr, fromRuntimeVersion = 9, toRuntimeVersion = 10,
            reason = "runtime_upgrade", baselinePackages = mapOf("bash" to "5.3.9"),
            markUnviewed = unviewed,
        )
    }

    @Test
    fun floatingDotShowsAndClearsForUnviewedMigrationBackupWithoutTouchingUpdatePrefs() {
        cleanBackups()
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().resume()
        try {
            val activity = controller.get()
            assertFalse(RuntimeEnvBackup.hasUnviewedBackup(activity))
            val s = seedBackup(unviewed = true)
            assertTrue(RuntimeEnvBackup.hasUnviewedBackup(activity))
            assertTrue(activity.getPreferences(Context.MODE_PRIVATE).getString("seenVersion", null).isNullOrEmpty())

            val main = openSettings(activity)
            assertFalse(texts(main).contains("环境迁移与备份"))
            assertTrue(texts(main).contains("有新的环境备份待查看"))
            clickRow(main, "高级设置")
            val advanced = ShadowDialog.getLatestDialog()
            assertTrue(RuntimeEnvBackup.hasUnviewedBackup(activity))
            assertTrue(texts(advanced).contains("待处理"))
            assertTrue(texts(advanced).any { it.contains("openssh") })
            clickRow(advanced, "环境迁移与备份")

            assertFalse("opening migration dialog must mark backup as viewed", RuntimeEnvBackup.hasUnviewedBackup(activity))
            assertTrue("archive must NOT be auto-deleted when viewed", s.archiveFile.isFile)
            val detail = ShadowDialog.getLatestDialog()
            val labels = texts(detail)
            for (expected in listOf("环境迁移与备份", "复制迁移提示词", "查看提示词全文", "复制环境约定说明", "返回高级设置")) {
                assertTrue("dialog must show '$expected'", labels.contains(expected))
            }

            clickRow(detail, "复制迁移提示词")
            val cm = activity.getSystemService(android.content.ClipboardManager::class.java)
            val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            assertTrue(clipText.contains(s.archiveFile.absolutePath))
            assertTrue(clipText.contains("openssh"))
            assertTrue(clipText.contains("严禁直接解压覆盖"))
            clickRow(detail, "返回高级设置")
            val advanced2 = ShadowDialog.getLatestDialog()
            assertTrue(texts(advanced2).contains("环境迁移与备份"))
            assertFalse(texts(advanced2).contains("待处理"))
            clickRow(advanced2, "返回设置")
            val main2 = ShadowDialog.getLatestDialog()
            assertFalse(texts(main2).contains("有新的环境备份待查看"))
            assertTrue(texts(main2).contains("检查更新"))
            assertTrue(activity.getPreferences(Context.MODE_PRIVATE).getString("seenVersion", null).isNullOrEmpty())
            main2.dismiss()
        } finally {
            cleanBackups()
            File(ctx.filesDir, "usr-test-src").deleteRecursively()
            controller.destroy()
        }
    }

    @Test
    fun promptPreviewShowsFullPromptAndBackReturnsToMigrationSheet() {
        cleanBackups()
        val s = seedBackup(unviewed = true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            RuntimeEnvBackup.markLatestViewed(activity)
            clickRow(openSettings(activity), "高级设置")
            clickRow(ShadowDialog.getLatestDialog(), "环境迁移与备份")
            val detail = ShadowDialog.getLatestDialog()
            clickRow(detail, "查看提示词全文")
            val preview = ShadowDialog.getLatestDialog()
            val pLabels = texts(preview)
            assertTrue(pLabels.contains(s.prompt))
            assertTrue(pLabels.contains("复制提示词") && pLabels.contains("返回"))
            clickRow(preview, "返回")
            assertTrue(ShadowDialog.getLatestDialog().isShowing)
            assertTrue(texts(ShadowDialog.getLatestDialog()).contains("复制迁移提示词"))
        } finally {
            cleanBackups()
            File(ctx.filesDir, "usr-test-src").deleteRecursively()
            controller.destroy()
        }
    }
}
