package com.kimbox

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.kimbox.upstreamcompat.WorkspaceTrustCompat
import com.kimbox.upstreamcompat.WorkspaceTrustCore
import com.kimbox.upstreamcompat.UpstreamCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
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

    @After
    fun restorePrefsDirAndStoreAfterEachTest() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        runCatching {
            val f = backingFileOf(prefs)
            f.parentFile?.setWritable(true, true)
        }
        // 若本测试触发过 commit=false poison，目录恢复可写后做一次成功的完整 commit 解除 poison。
        UpstreamCompat.setAutoTrustEnabled(app, true)
        prefs.edit().clear().commit()
        UpstreamCompat.setAutoTrustEnabled(app, true)
    }
    @Test fun settingsToggleAndManualReenableClearOptOut() {
        val app = RuntimeEnvironment.getApplication()
        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = c.get()

        assertTrue(UpstreamCompat.isAutoTrustEnabled(app))
        assertFalse(UpstreamCompat.isUserOptOut(app))

        MainActivity::class.java.getDeclaredMethod("showAdvancedSettingsDialog").apply { isAccessible = true }.invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val row = findClickableRowWithText(ShadowDialog.getLatestDialog()!!.window!!.decorView, "自动信任默认工作区")
        assertNotNull(row)
        assertTrue(row!!.performClick())
        shadowOf(Looper.getMainLooper()).idle()
        (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(UpstreamCompat.isAutoTrustEnabled(app))

        MainActivity::class.java.getDeclaredMethod("showAdvancedSettingsDialog").apply { isAccessible = true }.invoke(activity)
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

    @Test fun offlineUntrustPersistsOptOutAndPendingWithoutConflatingToggle() {
        val app = RuntimeEnvironment.getApplication()
        UpstreamCompat.setAutoTrustEnabled(app, true)
        KimiState.port = null
        KimiState.running = false
        val svc = Robolectric.buildService(KimiService::class.java).create().get()
        KimiService::class.java.getDeclaredMethod("revokeDefaultWorkspaceTrust").apply { isAccessible = true }.invoke(svc)
        assertTrue(UpstreamCompat.isUserOptOut(app))
        assertTrue(UpstreamCompat.isPendingRevocation(app))
        assertEquals("WAITING_ENGINE", UpstreamCompat.getTrustUiState(app).revokeStatus.name)

        // 显式关闭自动开关只影响 autoTrustEnabled，不清掉已提交的撤销意图。
        UpstreamCompat.setAutoTrustEnabled(app, false)
        assertFalse(UpstreamCompat.isAutoTrustEnabled(app))
        assertTrue(UpstreamCompat.isUserOptOut(app))
        assertTrue(UpstreamCompat.isPendingRevocation(app))

        KimiService::class.java.getDeclaredMethod("triggerDefaultWorkspaceTrust").apply { isAccessible = true }.invoke(svc)
        assertEquals("com.kimbox.action.UNTRUST_WORKSPACE", KimiService.ACTION_UNTRUST_WORKSPACE)
        assertEquals("com.kimbox.action.TRUST_WORKSPACE", KimiService.ACTION_TRUST_WORKSPACE)
    }

    @Test fun pendingRevocationSurvivesSharedPrefsReloadAndMapsUiStates() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("kimipocket_upstream_compat", Context.MODE_PRIVATE)
        assertFalse(UpstreamCompat.revokeDefaultWorkspace(app, null, null))
        assertTrue(prefs.getBoolean("workspace_trust.user_opt_out", false))
        assertTrue(prefs.getBoolean("workspace_trust.pending_revocation", false))
        assertTrue(UpstreamCompat.getTrustUiState(app).userOptOut)

        prefs.edit().putString("workspace_trust.last_outcome", "failed").putString("workspace_trust.last_detail", "HttpRequestFailed").commit()
        val failedUi = UpstreamCompat.getTrustUiState(app)
        assertEquals("FAILED_RETRYABLE", failedUi.revokeStatus.name)
        assertEquals("HttpRequestFailed", failedUi.lastDetail)

        prefs.edit().putBoolean("workspace_trust.pending_revocation", false).putString("workspace_trust.last_outcome", "revoked").commit()
        assertEquals("CONFIRMED_REVOKED", UpstreamCompat.getTrustUiState(app).revokeStatus.name)
        assertFalse(UpstreamCompat.isPendingRevocation(app))

        UpstreamCompat.setAutoTrustEnabled(app, true)
        assertEquals("NONE", UpstreamCompat.getTrustUiState(app).revokeStatus.name)
        assertFalse(UpstreamCompat.isUserOptOut(app))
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

    private class CommitFailingSharedPreferences(
        initial: Map<String, Any>,
        @Volatile var failCommit: Boolean,
        private val sharedDisk: ConcurrentHashMap<String, Any>? = null,
    ) : SharedPreferences {
        val disk = sharedDisk ?: ConcurrentHashMap<String, Any>(initial)
        private val mem = ConcurrentHashMap<String, Any>().apply {
            if (sharedDisk != null) putAll(sharedDisk) else putAll(initial)
        }

        override fun getAll(): MutableMap<String, *> = HashMap(mem)
        override fun getString(key: String, defValue: String?): String? = mem[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            mem[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = mem[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = mem[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = mem[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = mem[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = mem.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = mutableMapOf<String, Any?>()
            private val removes = mutableSetOf<String>()
            private var clear = false
            override fun putString(key: String, value: String?) = apply { puts[key] = value; removes.remove(key) }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { puts[key] = values; removes.remove(key) }
            override fun putInt(key: String, value: Int) = apply { puts[key] = value; removes.remove(key) }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value; removes.remove(key) }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value; removes.remove(key) }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value; removes.remove(key) }
            override fun remove(key: String) = apply { removes.add(key); puts.remove(key) }
            override fun clear() = apply { clear = true }
            override fun commit(): Boolean {
                synchronized(mem) {
                    if (clear) mem.clear()
                    for (k in removes) mem.remove(k)
                    for ((k, v) in puts) { if (v == null) mem.remove(k) else mem[k] = v }
                }
                if (failCommit) return false
                synchronized(disk) {
                    if (clear) disk.clear()
                    for (k in removes) disk.remove(k)
                    for ((k, v) in puts) { if (v == null) disk.remove(k) else disk[k] = v }
                }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private fun contextForPrefs(base: Context, prefs: SharedPreferences): ContextWrapper =
        object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == PREFS_NAME) prefs else super.getSharedPreferences(name, mode)
        }

    private fun backingFileOf(prefs: SharedPreferences): File {
        var cls: Class<*>? = prefs.javaClass
        while (cls != null) {
            val f = cls.declaredFields.firstOrNull { it.name == "mFile" && it.type == File::class.java }
                ?: cls.declaredFields.firstOrNull { it.type == File::class.java }
            if (f != null) {
                f.isAccessible = true
                return f.get(prefs) as File
            }
            cls = cls.superclass
        }
        throw AssertionError("no backing mFile in ${prefs.javaClass.name}")
    }

    private fun openTrustDialog(activity: MainActivity) {
        MainActivity::class.java.getDeclaredMethod("showWorkspaceTrustDialog").apply { isAccessible = true }
            .invoke(activity)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun drainStartedServices(app: android.app.Application): List<Intent> {
        val out = mutableListOf<Intent>()
        while (true) {
            val next = shadowOf(app).nextStartedService ?: break
            out.add(next)
        }
        return out
    }

    @Test fun queuedOnlineRevokeCancelledWhileWaitingIoLockDoesNotResurrect() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val wsDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "workspace")
        wsDir.mkdirs()
        val wsRoot = wsDir.absolutePath
        val untrustCount = AtomicInteger()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    request.method == "GET" && p == "/api/v1/workspaces" ->
                        MockResponse().setBody(
                            "{\"code\":0,\"data\":{\"items\":[{\"id\":\"abc\",\"root\":${JSONObject.quote(wsRoot)}}]}}"
                        )
                    request.method == "POST" && p == "/api/v1/workspaces/abc/untrust" -> {
                        untrustCount.incrementAndGet()
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":false}}")
                    }
                    request.method == "GET" && p == "/api/v1/workspaces/abc/trust" ->
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":false}}")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val lockField = WorkspaceTrustCompat::class.java.getDeclaredField("ioLock").apply { isAccessible = true }
        val ioLockObj = lockField.get(WorkspaceTrustCompat)
        var revokeResult: Boolean? = null
        var worker: Thread? = null
        try {
            synchronized(ioLockObj) {
                worker = thread {
                    revokeResult = WorkspaceTrustCompat.revokeDefaultWorkspace(context, server.port, "tok") { true }
                }
                val deadline = System.currentTimeMillis() + 5_000
                var blockedOnIo = false
                while (System.currentTimeMillis() < deadline) {
                    val t = worker!!
                    if (WorkspaceTrustCompat.isPendingRevocation(context) &&
                        t.state == Thread.State.BLOCKED &&
                        t.stackTrace.any { it.methodName == "revokeDefaultWorkspace" }
                    ) {
                        blockedOnIo = true
                        break
                    }
                    Thread.sleep(20)
                }
                assertTrue("revoke worker did not reach ioLock wait with pending persisted", blockedOnIo)
                assertTrue(WorkspaceTrustCompat.setAutoTrustEnabled(context, true))
                assertFalse(WorkspaceTrustCompat.isPendingRevocation(context))
                assertFalse(WorkspaceTrustCompat.isUserOptOut(context))
            }
            worker!!.join(15_000)
            assertFalse("revoke worker stuck", worker!!.isAlive)
            assertFalse(revokeResult == true)
            assertEquals(0, untrustCount.get())
            assertFalse(WorkspaceTrustCompat.isUserOptOut(context))
            assertFalse(WorkspaceTrustCompat.isPendingRevocation(context))
        } finally {
            worker?.let { it.join(1000) }
            server.shutdown()
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun failedCommitPoisonsStoreBlocksTrustPostAndRecoversOnlyAfterRealCommit() {
        val base = RuntimeEnvironment.getApplication()
        base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val disk = ConcurrentHashMap<String, Any>(
            mapOf("workspace_trust.auto_enabled" to true, "workspace_trust.user_opt_out" to true),
        )
        val failingPrefs = CommitFailingSharedPreferences(emptyMap(), failCommit = true, sharedDisk = disk)
        val ctx = contextForPrefs(base, failingPrefs)
        val wsDir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "workspace")
        wsDir.mkdirs()
        val wsRoot = wsDir.absolutePath
        val trustPostCount = AtomicInteger()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    request.method == "GET" && p == "/api/v1/workspaces" ->
                        MockResponse().setBody(
                            "{\"code\":0,\"data\":{\"items\":[{\"id\":\"abc\",\"root\":${JSONObject.quote(wsRoot)}}]}}"
                        )
                    request.method == "GET" && p == "/api/v1/workspaces/abc/trust" ->
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":false}}")
                    request.method == "POST" && p == "/api/v1/workspaces/abc/trust" -> {
                        trustPostCount.incrementAndGet()
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":true}}")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            assertFalse(WorkspaceTrustCompat.setAutoTrustEnabled(ctx, true))
            assertEquals(true, failingPrefs.disk["workspace_trust.user_opt_out"])
            assertFalse(failingPrefs.getBoolean("workspace_trust.user_opt_out", true))
            // poison 期间读取 fail-closed，绝不暴露未落盘的内存 false。
            assertFalse(WorkspaceTrustCompat.isAutoTrustEnabled(ctx))
            assertFalse(WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(ctx, server.port, "tok") { true })
            assertEquals(0, trustPostCount.get())
            assertEquals("poison 状态应在 listWorkspaces 之前就短路，0 次 HTTP", 0, server.requestCount)

            // 模拟新进程：全新 SharedPreferences 实例读取同一磁盘 map，仍按磁盘 userOptOut=true 拒绝写信任。
            val newProcessPrefs = CommitFailingSharedPreferences(emptyMap(), failCommit = false, sharedDisk = disk)
            val newProcessCtx = contextForPrefs(base, newProcessPrefs)
            assertFalse(WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(newProcessCtx, server.port, "tok") { true })
            assertEquals(0, trustPostCount.get())

            // 模拟磁盘恢复后用户再次点击重试：基于已知一致基线完整 commit 成功 → 解除 poison 并生效。
            failingPrefs.failCommit = false
            assertTrue(WorkspaceTrustCompat.setAutoTrustEnabled(ctx, true))
            assertEquals(false, failingPrefs.disk["workspace_trust.user_opt_out"])
            assertFalse(failingPrefs.getBoolean("workspace_trust.user_opt_out", true))
            assertTrue(WorkspaceTrustCompat.isAutoTrustEnabled(ctx))

            // 再次失败仍 fail-closed，不允许基于内存污染态写信任。
            failingPrefs.failCommit = true
            assertFalse(WorkspaceTrustCompat.setAutoTrustEnabled(ctx, false))
            assertTrue(WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(ctx, server.port, "tok") { true }.not())
            assertEquals(0, trustPostCount.get())
        } finally {
            failingPrefs.failCommit = false
            server.shutdown()
        }
    }

    @Test fun uiToggleOffFailedCommitShowsErrorToastAndLeavesDiskUnchanged() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(UpstreamCompat.setAutoTrustEnabled(app, true))
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val file = backingFileOf(prefs)
        assertTrue("prefs XML must exist before locking dir", file.isFile)
        val dir = file.parentFile!!
        val diskBefore = file.readText()
        dir.setWritable(false, true)
        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val activity = c.get()
            openTrustDialog(activity)
            val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val toast = ShadowToast.getTextOfLatestToast().orEmpty()
            assertTrue("expected failure toast, got '$toast'", toast.contains("本地偏好保存失败"))
            assertFalse(toast.contains("已关闭"))
            assertEquals("commit=false 时磁盘 XML 不得变化", diskBefore, file.readText())
        } finally {
            c.destroy()
            dir.setWritable(true, true)
        }
    }

    @Test fun uiToggleOnFailedCommitShowsErrorToastAndDoesNotSendTrustAction() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear()
            .putBoolean("workspace_trust.auto_enabled", false)
            .putBoolean("workspace_trust.user_opt_out", true)
            .putBoolean("workspace_trust.pending_revocation", false)
            .commit()
        assertFalse(UpstreamCompat.getTrustUiState(app).autoTrustEnabled)
        assertTrue(UpstreamCompat.getTrustUiState(app).userOptOut)
        val file = backingFileOf(prefs)
        val dir = file.parentFile!!
        val diskBefore = file.readText()
        dir.setWritable(false, true)
        drainStartedServices(app)
        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val activity = c.get()
            drainStartedServices(app)
            openTrustDialog(activity)
            val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            assertEquals("开启并恢复信任", dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).text.toString())
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val toast = ShadowToast.getTextOfLatestToast().orEmpty()
            assertTrue("expected failure toast, got '$toast'", toast.contains("本地偏好保存失败"))
            assertFalse(toast.contains("已恢复自动信任"))
            assertEquals(diskBefore, file.readText())
            val trustIntents = drainStartedServices(app).filter { it.action == KimiService.ACTION_TRUST_WORKSPACE }
            assertTrue("commit 失败不得发 ACTION_TRUST_WORKSPACE: $trustIntents", trustIntents.isEmpty())
        } finally {
            c.destroy()
            dir.setWritable(true, true)
        }
    }

    @Test fun uiRevokeFailedPersistShowsErrorToastAndDoesNotSendUntrustAction() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(UpstreamCompat.setAutoTrustEnabled(app, true))
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("workspace_trust.pending_revocation", false).commit()
        val file = backingFileOf(prefs)
        val dir = file.parentFile!!
        val diskBefore = file.readText()
        dir.setWritable(false, true)
        drainStartedServices(app)
        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val activity = c.get()
            drainStartedServices(app)
            openTrustDialog(activity)
            val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val confirm = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            confirm.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val toast = ShadowToast.getTextOfLatestToast().orEmpty()
            assertTrue("expected revoke persist failure toast, got '$toast'", toast.contains("本地撤销意图保存失败"))
            assertFalse(toast.contains("已提交"))
            assertEquals(diskBefore, file.readText())
            val untrustIntents = drainStartedServices(app).filter { it.action == KimiService.ACTION_UNTRUST_WORKSPACE }
            assertTrue("落盘失败不得发 ACTION_UNTRUST_WORKSPACE: $untrustIntents", untrustIntents.isEmpty())
        } finally {
            c.destroy()
            dir.setWritable(true, true)
        }
    }

    @Test fun uiRevokeNormalPathPersistsIntentBeforeDispatchAndReportsPersistedToast() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(UpstreamCompat.setAutoTrustEnabled(app, true))
        KimiState.running = false
        KimiState.port = null
        drainStartedServices(app)
        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val activity = c.get()
            drainStartedServices(app)
            openTrustDialog(activity)
            val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val confirm = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            confirm.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(UpstreamCompat.isUserOptOut(app))
            assertTrue(UpstreamCompat.isPendingRevocation(app))
            val toast = ShadowToast.getTextOfLatestToast().orEmpty()
            assertTrue("expected persisted revoke toast, got '$toast'", toast.contains("撤销意图已持久化"))
            assertTrue(toast.contains("引擎就绪") || toast.contains("优先撤销"))
            val untrustIntents = drainStartedServices(app).filter { it.action == KimiService.ACTION_UNTRUST_WORKSPACE }
            assertEquals(1, untrustIntents.size)
            assertTrue(
                "UI 预落盘的撤销服务请求必须携带 EXTRA_PENDING_ONLY_REVOKE=true",
                untrustIntents.first().getBooleanExtra(KimiService.EXTRA_PENDING_ONLY_REVOKE, false),
            )
        } finally {
            c.destroy()
        }
    }

    @Test fun delayedOnlineRevokeWorkerPausedBeforePersistDoesNotResurrectAndEnsureRecovers() {
        val base = RuntimeEnvironment.getApplication()
        repeat(3) { round ->
            base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
            val wsDir = File(base.getExternalFilesDir(null) ?: base.filesDir, "workspace")
            wsDir.mkdirs()
            val wsRoot = wsDir.absolutePath
            val serverTrusted = AtomicBoolean(true)
            val untrustCount = AtomicInteger()
            val trustPostCount = AtomicInteger()
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val p = request.path.orEmpty()
                    return when {
                        request.method == "GET" && p == "/api/v1/workspaces" ->
                            MockResponse().setBody(
                                "{\"code\":0,\"data\":{\"items\":[{\"id\":\"abc\",\"root\":${JSONObject.quote(wsRoot)}}]}}"
                            )
                        request.method == "GET" && p == "/api/v1/workspaces/abc/trust" ->
                            MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":${serverTrusted.get()}}}")
                        request.method == "POST" && p == "/api/v1/workspaces/abc/trust" -> {
                            trustPostCount.incrementAndGet()
                            serverTrusted.set(true)
                            MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":true}}")
                        }
                        request.method == "POST" && p == "/api/v1/workspaces/abc/untrust" -> {
                            untrustCount.incrementAndGet()
                            serverTrusted.set(false)
                            MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":false}}")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val enteredDir = CountDownLatch(1)
            val releaseWorker = CountDownLatch(1)
            val pauseOnce = AtomicBoolean(true)
            val workerCtx = object : ContextWrapper(base) {
                override fun getExternalFilesDir(type: String?): File? {
                    if (pauseOnce.compareAndSet(true, false)) {
                        enteredDir.countDown()
                        releaseWorker.await(10, TimeUnit.SECONDS)
                    }
                    return super.getExternalFilesDir(type)
                }
            }
            var workerResult: Boolean? = null
            var workerThread: Thread? = null
            try {
                // T1：与 MainActivity 撤销按钮一致，先离线同步落盘撤销意图。
                UpstreamCompat.revokeDefaultWorkspace(base, null, null)
                assertTrue(UpstreamCompat.isPendingRevocation(base))
                // 真实 UI/服务后台 worker 走 pending-only 入口，调度挂起点仍为同一 getExternalFilesDir。
                workerThread = thread(name = "delayed-revoke-worker-$round") {
                    workerResult = UpstreamCompat.revokePendingWorkspace(workerCtx, server.port, "tok") { true }
                }
                assertTrue(enteredDir.await(5, TimeUnit.SECONDS))
                // T2：worker 尚未执行到首次在线 store.update 时，用户最后点击开启并恢复信任。
                assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
                assertFalse(UpstreamCompat.isUserOptOut(base))
                assertFalse(UpstreamCompat.isPendingRevocation(base))
                releaseWorker.countDown()
                workerThread.join(20_000)
                assertFalse(workerThread!!.isAlive)
                assertFalse("round $round stale worker must not revoke: result=$workerResult", workerResult == true)
                assertEquals(0, untrustCount.get())
                assertEquals("pending-only worker cancelled after re-enable must issue 0 HTTP requests", 0, server.requestCount)
                assertFalse(UpstreamCompat.isUserOptOut(base))
                assertFalse(UpstreamCompat.isPendingRevocation(base))

                if (round == 2) {
                    // 最后一轮再验证后续 ensure 可按最新恢复意图重新信任。
                    serverTrusted.set(false)
                    assertTrue(WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(base, server.port, "tok") { true })
                    assertTrue(trustPostCount.get() >= 1)
                    assertTrue(serverTrusted.get())
                    assertFalse(UpstreamCompat.isUserOptOut(base))
                }
            } finally {
                releaseWorker.countDown()
                workerThread?.join(1000)
                server.shutdown()
                base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }
    }

    @Test fun freshRevokeAfterPriorCancellationStillPersistsAndUntrustsOnline() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        // 先制造一次“撤销后被取消”的状态（lastRevokeCancelled=true）。
        UpstreamCompat.revokeDefaultWorkspace(app, null, null)
        assertTrue(UpstreamCompat.setAutoTrustEnabled(app, true))
        assertFalse(UpstreamCompat.isPendingRevocation(app))

        val wsDir = File(app.getExternalFilesDir(null) ?: app.filesDir, "workspace")
        wsDir.mkdirs()
        val wsRoot = wsDir.absolutePath
        val untrustCount = AtomicInteger()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    request.method == "GET" && p == "/api/v1/workspaces" ->
                        MockResponse().setBody(
                            "{\"code\":0,\"data\":{\"items\":[{\"id\":\"abc\",\"root\":${JSONObject.quote(wsRoot)}}]}}"
                        )
                    request.method == "GET" && p == "/api/v1/workspaces/abc/trust" ->
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":false}}")
                    request.method == "POST" && p == "/api/v1/workspaces/abc/untrust" -> {
                        untrustCount.incrementAndGet()
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":false}}")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            // 新一轮显式撤销：离线同步入口创建新意图（清掉旧的 lastRevokeCancelled），随后在线 worker 正常执行撤销。
            UpstreamCompat.revokeDefaultWorkspace(app, null, null)
            assertTrue(UpstreamCompat.isPendingRevocation(app))
            assertTrue(WorkspaceTrustCompat.revokeDefaultWorkspace(app, server.port, "tok") { true })
            assertEquals(1, untrustCount.get())
            assertTrue(UpstreamCompat.isUserOptOut(app))
            assertFalse(UpstreamCompat.isPendingRevocation(app))
        } finally {
            server.shutdown()
        }
    }

    @Test fun saveFailedCommitCapturesPreCommitBaselineBeforeMemoryMutation() {
        val base = RuntimeEnvironment.getApplication()
        val initial = mapOf<String, Any>(
            "workspace_trust.auto_enabled" to false,
            "workspace_trust.user_opt_out" to true,
        )
        val prefs = CommitFailingSharedPreferences(initial, failCommit = true)
        val ctx = contextForPrefs(base, prefs)
        val storeFor = WorkspaceTrustCompat::class.java.getDeclaredMethod("storeFor", Context::class.java)
            .apply { isAccessible = true }
        val store = storeFor.invoke(WorkspaceTrustCompat, ctx) as WorkspaceTrustCore.PolicyStore

        // 在 commit 前先污染 3 个可空字段的内存但失败：save() 接口返回 false 且必须记录提交前基线（无这些可空 key）。
        val ok = store.save(
            WorkspaceTrustCore.PolicyState(
                autoTrustEnabled = true, userOptOut = false,
                observedRoot = "/polluted_by_save", observedWorkspaceId = "ws_bad", lastDetail = "bad_save",
            ),
        )
        assertFalse(ok)
        assertEquals(true, prefs.disk["workspace_trust.user_opt_out"])
        assertFalse(prefs.getBoolean("workspace_trust.user_opt_out", true))

        prefs.failCommit = false
        // 磁盘恢复后一次无关开关写入：只能写回提交前基线的 userOptOut=true，且不能把失败 save 的可空值写进磁盘。
        assertTrue(WorkspaceTrustCompat.setAutoTrustEnabled(ctx, false))
        assertEquals(true, prefs.disk["workspace_trust.user_opt_out"])
        assertFalse(prefs.disk.containsKey("workspace_trust.observed_root"))
        assertFalse(prefs.disk.containsKey("workspace_trust.observed_ws_id"))
        assertEquals(false, prefs.disk["workspace_trust.auto_enabled"])
        assertTrue(store.load().userOptOut)
    }

    @Test fun uiPoisonStateTextReportsStoreUnavailableInsteadOfDisabled() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(UpstreamCompat.setAutoTrustEnabled(app, true))
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val file = backingFileOf(prefs)
        val dir = file.parentFile!!
        dir.setWritable(false, true)
        var c: org.robolectric.android.controller.ActivityController<MainActivity>? = null
        try {
            assertFalse(UpstreamCompat.setAutoTrustEnabled(app, false))
            assertEquals("store_unavailable", UpstreamCompat.getTrustUiState(app).lastOutcome)
            c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
            openTrustDialog(c.get())
            val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            val msg = dialog.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
            assertTrue("poison 弹窗应说明偏好读取失败/状态不可用: $msg", msg.contains("本地偏好读取失败/状态不可用"))
            assertTrue(msg.contains("fail-closed"))
            assertFalse(msg.contains("当前状态：已关闭后续自动信任"))
        } finally {
            c?.destroy()
            dir.setWritable(true, true)
        }
    }

    private fun startTrustServer(
        trusted: AtomicBoolean,
        untrustCount: AtomicInteger,
        trustCount: AtomicInteger,
        wsRoot: String,
        untrustDelayMs: Long = 0L,
    ): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    request.method == "GET" && p == "/api/v1/workspaces" ->
                        MockResponse().setBody("{\"code\":0,\"data\":{\"items\":[{\"id\":\"abc\",\"root\":${JSONObject.quote(wsRoot)}}]}}")
                    request.method == "GET" && p == "/api/v1/workspaces/abc/trust" ->
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":${trusted.get()}}}")
                    request.method == "POST" && p == "/api/v1/workspaces/abc/trust" -> {
                        trustCount.incrementAndGet()
                        trusted.set(true)
                        MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":true}}")
                    }
                    request.method == "POST" && p == "/api/v1/workspaces/abc/untrust" -> {
                        untrustCount.incrementAndGet()
                        trusted.set(false)
                        val resp = MockResponse().setBody("{\"code\":0,\"data\":{\"trusted\":false}}")
                        if (untrustDelayMs > 0) resp.setBodyDelay(untrustDelayMs, TimeUnit.MILLISECONDS)
                        resp
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        return server
    }

    @Test fun freshDirectRevokeAfterRevokeThenReEnableMustUntrustOnline() {
        val base = RuntimeEnvironment.getApplication()
        base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
        val wsDir = File(base.getExternalFilesDir(null) ?: base.filesDir, "workspace")
        wsDir.mkdirs()
        val trusted = AtomicBoolean(true)
        val untrustCount = AtomicInteger()
        val trustCount = AtomicInteger()
        val server = startTrustServer(trusted, untrustCount, trustCount, wsDir.absolutePath)
        try {
            assertFalse(UpstreamCompat.revokeDefaultWorkspace(base, null, null))
            assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
            assertFalse(UpstreamCompat.isUserOptOut(base))

            var returned: Boolean? = null
            val t = thread { returned = UpstreamCompat.revokeDefaultWorkspace(base, server.port, "tok") { true } }
            t.join(15_000)
            assertFalse(t.isAlive)
            assertEquals(true, returned)
            assertEquals(1, untrustCount.get())
            assertFalse(trusted.get())
            assertTrue(UpstreamCompat.isUserOptOut(base))
            assertFalse(UpstreamCompat.isPendingRevocation(base))
        } finally {
            server.shutdown()
            base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun freshUntrustDirectAfterOnlyToggleOnMustUntrustOnline() {
        val base = RuntimeEnvironment.getApplication()
        base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val wsDir = File(base.getExternalFilesDir(null) ?: base.filesDir, "workspace")
        wsDir.mkdirs()
        val trusted = AtomicBoolean(true)
        val untrustCount = AtomicInteger()
        val trustCount = AtomicInteger()
        val server = startTrustServer(trusted, untrustCount, trustCount, wsDir.absolutePath)
        try {
            assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
            var returned: Boolean? = null
            val t = thread { returned = UpstreamCompat.untrustDefaultWorkspace(base, server.port, "tok") { true } }
            t.join(15_000)
            assertFalse(t.isAlive)
            assertEquals(true, returned)
            assertEquals(1, untrustCount.get())
            assertFalse(trusted.get())
            assertTrue(UpstreamCompat.isUserOptOut(base))
        } finally {
            server.shutdown()
            base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun freshDirectRevokeAfterSimulatedProcessRestartIgnoresLegacyTombstone() {
        val base = RuntimeEnvironment.getApplication()
        val realPrefs = base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        realPrefs.edit().clear().commit()
        val wsDir = File(base.getExternalFilesDir(null) ?: base.filesDir, "workspace")
        wsDir.mkdirs()
        val trusted = AtomicBoolean(true)
        val untrustCount = AtomicInteger()
        val trustCount = AtomicInteger()
        val server = startTrustServer(trusted, untrustCount, trustCount, wsDir.absolutePath)
        try {
            UpstreamCompat.revokeDefaultWorkspace(base, null, null)
            assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
            assertTrue("前提：磁盘上确实持久化了旧 last_revoke_cancelled=true",
                realPrefs.getBoolean("workspace_trust.last_revoke_cancelled", false))
            val diskSnap = HashMap<String, Any>()
            realPrefs.all.forEach { (k, v) -> if (v != null) diskSnap[k] = v }
            val freshPrefs = CommitFailingSharedPreferences(diskSnap, failCommit = false)
            val restartCtx = contextForPrefs(base, freshPrefs)

            var returned: Boolean? = null
            val t = thread { returned = WorkspaceTrustCompat.revokeDefaultWorkspace(restartCtx, server.port, "tok") { true } }
            t.join(15_000)
            assertFalse(t.isAlive)
            assertEquals(true, returned)
            assertEquals(1, untrustCount.get())
            assertFalse(trusted.get())
            assertTrue(UpstreamCompat.isUserOptOut(restartCtx))
            assertEquals(true, freshPrefs.disk["workspace_trust.user_opt_out"])
        } finally {
            server.shutdown()
            realPrefs.edit().clear().commit()
        }
    }

    @Test fun pendingOnlyEntryWithoutPendingDoesZeroHttpAndZeroPrefsWrites() {
        val base = RuntimeEnvironment.getApplication()
        val prefs = base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
        val wsDir = File(base.getExternalFilesDir(null) ?: base.filesDir, "workspace")
        wsDir.mkdirs()
        val trusted = AtomicBoolean(true)
        val untrustCount = AtomicInteger()
        val trustCount = AtomicInteger()
        val server = startTrustServer(trusted, untrustCount, trustCount, wsDir.absolutePath)
        try {
            val before = HashMap(prefs.all)
            assertFalse(UpstreamCompat.revokePendingWorkspace(base, server.port, "tok") { true })
            assertEquals(0, server.requestCount)
            assertEquals(before, HashMap(prefs.all))
            assertFalse(UpstreamCompat.isUserOptOut(base))
            assertFalse(UpstreamCompat.isPendingRevocation(base))
        } finally {
            server.shutdown()
            prefs.edit().clear().commit()
        }
    }

    @Test fun pendingOnlyWorkerCancelledWhileWaitingIoLockDoesZeroHttpAndUntrust() {
        val base = RuntimeEnvironment.getApplication()
        base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val wsDir = File(base.getExternalFilesDir(null) ?: base.filesDir, "workspace")
        wsDir.mkdirs()
        val trusted = AtomicBoolean(true)
        val untrustCount = AtomicInteger()
        val trustCount = AtomicInteger()
        val server = startTrustServer(trusted, untrustCount, trustCount, wsDir.absolutePath)
        val ioLock = WorkspaceTrustCompat::class.java.getDeclaredField("ioLock").apply { isAccessible = true }
            .get(WorkspaceTrustCompat)!!
        var result: Boolean? = null
        var worker: Thread? = null
        try {
            UpstreamCompat.revokeDefaultWorkspace(base, null, null)
            assertTrue(UpstreamCompat.isPendingRevocation(base))
            synchronized(ioLock) {
                worker = thread { result = UpstreamCompat.revokePendingWorkspace(base, server.port, "tok") { true } }
                val deadline = System.currentTimeMillis() + 5_000
                while (System.currentTimeMillis() < deadline) {
                    val t = worker!!
                    if (t.state == Thread.State.BLOCKED &&
                        t.stackTrace.any { it.methodName == "revokePendingWorkspace" }
                    ) break
                    Thread.sleep(20)
                }
                assertEquals(Thread.State.BLOCKED, worker!!.state)
                assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
            }
            worker!!.join(15_000)
            assertFalse(worker!!.isAlive)
            assertFalse(result == true)
            assertEquals(0, server.requestCount)
            assertEquals(0, untrustCount.get())
            assertFalse(UpstreamCompat.isUserOptOut(base))
            assertFalse(UpstreamCompat.isPendingRevocation(base))
        } finally {
            worker?.join(1000)
            server.shutdown()
            base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun oldAndNewPendingOnlyWorkersInterleaveConvergeWithSingleUntrust() {
        val base = RuntimeEnvironment.getApplication()
        repeat(3) { round ->
            base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
            val wsDir = File(base.getExternalFilesDir(null) ?: base.filesDir, "workspace")
            wsDir.mkdirs()
            val trusted = AtomicBoolean(true)
            val untrustCount = AtomicInteger()
            val trustCount = AtomicInteger()
            val server = startTrustServer(trusted, untrustCount, trustCount, wsDir.absolutePath)
            val enteredDir = CountDownLatch(1)
            val releaseW1 = CountDownLatch(1)
            val pauseOnce = AtomicBoolean(true)
            val w1Ctx = object : ContextWrapper(base) {
                override fun getExternalFilesDir(type: String?): File? {
                    if (pauseOnce.compareAndSet(true, false)) {
                        enteredDir.countDown()
                        releaseW1.await(10, TimeUnit.SECONDS)
                    }
                    return super.getExternalFilesDir(type)
                }
            }
            var r1: Boolean? = null
            var r2: Boolean? = null
            var t1: Thread? = null
            var t2: Thread? = null
            try {
                UpstreamCompat.revokeDefaultWorkspace(base, null, null)
                t1 = thread(name = "old-pending-worker-$round") {
                    r1 = UpstreamCompat.revokePendingWorkspace(w1Ctx, server.port, "tok") { true }
                }
                assertTrue(enteredDir.await(5, TimeUnit.SECONDS))
                // 先恢复（取消第 1 代），再发起第 2 代 UI 预落盘撤销并起新 pending-only worker W2
                assertTrue(UpstreamCompat.setAutoTrustEnabled(base, true))
                UpstreamCompat.revokeDefaultWorkspace(base, null, null)
                assertTrue(UpstreamCompat.isPendingRevocation(base))

                releaseW1.countDown()
                t2 = thread(name = "new-pending-worker-$round") {
                    r2 = UpstreamCompat.revokePendingWorkspace(base, server.port, "tok") { true }
                }
                t1!!.join(20_000)
                t2!!.join(20_000)
                assertFalse(t1!!.isAlive || t2!!.isAlive)
                assertTrue("两代仍存在的 pending worker 至少一个执行有效撤销: r1=$r1 r2=$r2", r1 == true || r2 == true)
                assertEquals("第 $round 轮：只执行一次 untrust", 1, untrustCount.get())
                assertFalse(trusted.get())
                assertTrue(UpstreamCompat.isUserOptOut(base))
                assertFalse(UpstreamCompat.isPendingRevocation(base))
            } finally {
                releaseW1.countDown()
                t1?.join(1000)
                t2?.join(1000)
                server.shutdown()
                base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }
    }

    @Test fun serviceUntrustActionExtraSeparatesFreshRequestFromUiPendingOnly() {
        val app = RuntimeEnvironment.getApplication()
        val svc = Robolectric.buildService(KimiService::class.java).create().get()
        KimiService::class.java.getDeclaredField("engineThreadRunning").apply { isAccessible = true }.setBoolean(svc, true)
        KimiState.port = null
        KimiState.running = false
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val baseIntent = Intent(app, KimiService::class.java).setAction(KimiService.ACTION_UNTRUST_WORKSPACE)

        // 1) UI 已预落盘的 pending-only 请求在到达服务前被用户恢复：服务不得再创建撤销意图
        prefs.edit().clear().commit()
        assertTrue(UpstreamCompat.setAutoTrustEnabled(app, true))
        svc.onStartCommand(
            Intent(baseIntent).putExtra(KimiService.EXTRA_PENDING_ONLY_REVOKE, true), 0, 1,
        )
        assertFalse(UpstreamCompat.isUserOptOut(app))
        assertFalse(UpstreamCompat.isPendingRevocation(app))

        // 2) 不带 extra 的外部服务 fresh 请求：调用线程同步落盘新撤销意图
        svc.onStartCommand(baseIntent, 0, 2)
        assertTrue(UpstreamCompat.isUserOptOut(app))
        assertTrue(UpstreamCompat.isPendingRevocation(app))

        // 3) 在线真实链路：UI 预落盘 + pending-only extra → 同步返回时 pending 已在，后台 worker 走 pending-only 完成 untrust
        val wsDir = File(app.getExternalFilesDir(null) ?: app.filesDir, "workspace")
        wsDir.mkdirs()
        val trusted = AtomicBoolean(true)
        val untrustCount = AtomicInteger()
        val trustCount = AtomicInteger()
        val server = startTrustServer(trusted, untrustCount, trustCount, wsDir.absolutePath, untrustDelayMs = 200L)
        val dummy = ProcessBuilder("sleep", "30").start()
        try {
            UpstreamCompat.setAutoTrustEnabled(app, true)
            KimiService::class.java.getDeclaredField("process").apply { isAccessible = true }.set(svc, dummy)
            KimiService::class.java.getDeclaredField("currentToken").apply { isAccessible = true }.set(svc, "tok")
            KimiService::class.java.getDeclaredField("stopped").apply { isAccessible = true }.setBoolean(svc, false)
            KimiState.port = server.port
            KimiState.running = true
            assertFalse(UpstreamCompat.revokeDefaultWorkspace(app, null, null))

            svc.onStartCommand(
                Intent(baseIntent).putExtra(KimiService.EXTRA_PENDING_ONLY_REVOKE, true), 0, 3,
            )
            assertTrue("onStartCommand 返回时撤销意图必须已同步在盘", UpstreamCompat.isPendingRevocation(app))
            val deadline = System.currentTimeMillis() + 10_000
            while (UpstreamCompat.isPendingRevocation(app) && System.currentTimeMillis() < deadline) Thread.sleep(30)
            assertFalse(UpstreamCompat.isPendingRevocation(app))
            assertEquals(1, untrustCount.get())
            assertFalse(trusted.get())
            assertTrue(UpstreamCompat.isUserOptOut(app))
        } finally {
            dummy.destroyForcibly()
            dummy.waitFor(3, TimeUnit.SECONDS)
            KimiState.port = null
            KimiState.running = false
            server.shutdown()
            prefs.edit().clear().commit()
        }
    }

    private companion object {
        const val PREFS_NAME = "kimipocket_upstream_compat"
    }

    @Test fun malformedTrustRepliesDoNotConfirmRevocation() {
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "workspace")
        dir.mkdirs()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        for (trustReply in listOf("""{"trusted":null}""", "{}", """{"trusted":"false"}""", """{"trusted":0}""")) {
            prefs.edit().clear().commit()
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val data = when (request.path) {
                        "/api/v1/workspaces" -> """{"items":[{"id":"one","root":${JSONObject.quote(dir.absolutePath)}}]}"""
                        "/api/v1/workspaces/one/untrust" -> """{"trusted":true}"""
                        "/api/v1/workspaces/one/trust" -> trustReply
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setBody("""{"code":0,"data":$data}""")
                }
            }
            server.start()
            try {
                assertFalse("reply=$trustReply", WorkspaceTrustCompat.revokeDefaultWorkspace(app, server.port, "test"))
                val ui = WorkspaceTrustCompat.getTrustUiState(app)
                assertTrue("reply=$trustReply", ui.pendingRevocation)
                assertNotEquals("reply=$trustReply", "CONFIRMED_REVOKED", ui.revokeStatus.name)
                assertEquals("reply=$trustReply", 9, server.requestCount)
            } finally { server.shutdown() }
        }
    }
}
