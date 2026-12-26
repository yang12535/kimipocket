package com.kimbox

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UpdateCachePolicyIssue36Test {
    // 按被测安装包生成候选版本，正式版与 spdev 构建都能复用这些缓存用例。
    private val installed by lazy {
        val app = RuntimeEnvironment.getApplication()
        val version = requireNotNull(app.packageManager.getPackageInfo(app.packageName, 0).versionName)
        requireNotNull(SemVersion.parse(version)) { "Invalid versionName: $version" }
    }
    private val nextVersion: String
        get() = listOf(installed.major, installed.minor, installed.patch + 1).joinToString(".")

    private fun textViews(root: View): List<TextView> {
        val out = ArrayList<TextView>()
        fun walk(view: View) {
            if (view is TextView) out.add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun currentDialogTexts(): List<String> {
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("expected a dialog to be showing", dialog)
        assertTrue("expected latest dialog to be showing", dialog!!.isShowing)
        return textViews(dialog.window!!.decorView).mapNotNull { it.text?.toString() }
    }

    private fun loadCachedUpdateAvailable(latestVersion: String, latestPrerelease: Boolean?): Pair<Boolean, String?> {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val prefs = activity.getPreferences(android.content.Context.MODE_PRIVATE)
            val edit = prefs.edit().clear().putString("latestVersion", latestVersion)
            if (latestPrerelease != null) edit.putBoolean("latestPrerelease", latestPrerelease)
            edit.commit()
            MainActivity::class.java.getDeclaredMethod("loadCachedRelease").apply { isAccessible = true }.invoke(activity)
            val updateAvailable = MainActivity::class.java.getDeclaredField("updateAvailable").apply { isAccessible = true }.getBoolean(activity)
            val info = MainActivity::class.java.getDeclaredField("latestRelease").apply { isAccessible = true }.get(activity)
            val versionText = info?.let {
                it.javaClass.getDeclaredField("version").apply { isAccessible = true }.get(it) as String
            }
            return updateAvailable to versionText
        } finally {
            activityPrefsCleanup(controller.get())
            controller.destroy()
        }
    }

    private fun activityPrefsCleanup(activity: MainActivity) {
        activity.getPreferences(android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun cachedGithubPrereleaseIsNotOfferedAfterRestore() {
        // 正式标签若在 GitHub 标为预发布，不自动提示升级。
        assertFalse(loadCachedUpdateAvailable(nextVersion, latestPrerelease = true).first)
        // 只有 spdev 用户接收更高的 spdev，所有通道都能收到更新的正式版。
        assertEquals(installed.channel == "spdev",
            loadCachedUpdateAvailable("$nextVersion-spdev.1", latestPrerelease = true).first)
        assertTrue(loadCachedUpdateAvailable(nextVersion, latestPrerelease = false).first)
    }

    @Test
    fun legacyCacheWithoutPrereleaseFieldIsFailClosedUntilRefreshed() {
        // 旧 2830de7 缓存缺 latestPrerelease：即便版本号看似更高也不能直接亮红点，信息仅作只读展示
        val (legacyAvailable, legacyVersion) = loadCachedUpdateAvailable(nextVersion, latestPrerelease = null)
        assertFalse("legacy cache without latestPrerelease must fail-closed", legacyAvailable)
        assertEquals(nextVersion, legacyVersion)
        // 模拟成功刷新写回带标志的新缓存后恢复正常提示
        assertTrue(loadCachedUpdateAvailable(nextVersion, latestPrerelease = false).first)
    }

    @Test
    fun legacyCacheMissingPrereleaseIsFailClosedInDotMaintenanceAndDialogUntilFullRefresh() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val prefs = activity.getPreferences(android.content.Context.MODE_PRIVATE)
        val load = MainActivity::class.java.getDeclaredMethod("loadCachedRelease").apply { isAccessible = true }
        val refreshDot = MainActivity::class.java.getDeclaredMethod("refreshDot").apply { isAccessible = true }
        val settings = MainActivity::class.java.getDeclaredMethod("showSettingsDialog").apply { isAccessible = true }
        val dialogMethod = MainActivity::class.java.getDeclaredMethod("showUpdateDialog").apply { isAccessible = true }
        val updateAvailableF = MainActivity::class.java.getDeclaredField("updateAvailable").apply { isAccessible = true }
        val updateUnseenF = MainActivity::class.java.getDeclaredField("updateUnseen").apply { isAccessible = true }
        try {
            prefs.edit().clear()
                .putString("latestVersion", nextVersion)
                .putString("latestUrl", "https://example.invalid/release")
                .putString("latestNotes", "cached notes")
                .commit()
            load.invoke(activity)
            refreshDot.invoke(activity)

            assertFalse(updateAvailableF.getBoolean(activity))
            assertFalse("unseen dot must stay off for channel-unknown cache", updateUnseenF.getBoolean(activity))

            settings.invoke(activity)
            val maintenanceTexts = currentDialogTexts()
            assertTrue(maintenanceTexts.contains("本地缓存缺少渠道信息，请重新检查更新"))
            assertFalse(maintenanceTexts.any { it.contains("有新版本") || it.contains("比线上") })
            ShadowDialog.getLatestDialog().dismiss()

            dialogMethod.invoke(activity)
            val dialogTexts = currentDialogTexts()
            assertFalse("dialog must not claim new version: $dialogTexts", dialogTexts.any { it.contains("发现新版本") })
            assertFalse("dialog must not offer download: $dialogTexts", dialogTexts.any { it.contains("前往下载") })
            assertFalse("dialog must not claim device ahead: $dialogTexts", dialogTexts.any { it.contains("比线上") || it.contains("本机版本比线上") })
            assertTrue("dialog should still offer live recheck: $dialogTexts", dialogTexts.any { it.contains("重新检查") })
            ShadowDialog.getLatestDialog().dismiss()

            // 完整字段成功写回后红点、维护页、弹窗恢复
            prefs.edit().clear()
                .putString("latestVersion", nextVersion)
                .putString("latestUrl", "https://example.invalid/release")
                .putString("latestNotes", "full notes")
                .putBoolean("latestPrerelease", false)
                .commit()
            load.invoke(activity)
            refreshDot.invoke(activity)
            assertTrue(updateAvailableF.getBoolean(activity))
            assertTrue(updateUnseenF.getBoolean(activity))
            settings.invoke(activity)
            assertTrue(currentDialogTexts().contains("有新版本 $nextVersion"))
            ShadowDialog.getLatestDialog().dismiss()
            dialogMethod.invoke(activity)
            val refreshedDialog = currentDialogTexts()
            assertTrue(refreshedDialog.any { it.contains("发现新版本 $nextVersion") })
            assertTrue(refreshedDialog.any { it.contains("前往下载") })
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            prefs.edit().clear().commit()
            controller.destroy()
        }
    }

    @Test
    fun corruptCacheValueTypesFailClosedAndRecoverAfterValidRewrite() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val prefs = activity.getPreferences(android.content.Context.MODE_PRIVATE)
        val load = MainActivity::class.java.getDeclaredMethod("loadCachedRelease").apply { isAccessible = true }
        val updateAvailableF = MainActivity::class.java.getDeclaredField("updateAvailable").apply { isAccessible = true }
        val latestReleaseF = MainActivity::class.java.getDeclaredField("latestRelease").apply { isAccessible = true }
        try {
            // latestVersion 类型损坏
            prefs.edit().clear().putInt("latestVersion", 600).commit()
            load.invoke(activity)
            assertFalse(updateAvailableF.getBoolean(activity))
            assertNull(latestReleaseF.get(activity))

            // latestPrerelease 类型损坏
            prefs.edit().clear().putString("latestVersion", nextVersion).putString("latestPrerelease", "not-a-bool").commit()
            load.invoke(activity)
            assertFalse(updateAvailableF.getBoolean(activity))
            assertNull(latestReleaseF.get(activity))

            // latestTags 类型损坏
            prefs.edit().clear().putString("latestVersion", nextVersion)
                .putBoolean("latestPrerelease", false).putBoolean("latestTags", true).commit()
            load.invoke(activity)
            assertFalse(updateAvailableF.getBoolean(activity))
            assertNull(latestReleaseF.get(activity))

            // 完整正常缓存恢复
            prefs.edit().clear().putString("latestVersion", nextVersion).putBoolean("latestPrerelease", false).commit()
            load.invoke(activity)
            assertTrue(updateAvailableF.getBoolean(activity))
            assertNotNull(latestReleaseF.get(activity))
        } finally {
            prefs.edit().clear().commit()
            controller.destroy()
        }
    }
}
