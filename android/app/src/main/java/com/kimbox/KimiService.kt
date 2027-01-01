package com.kimbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.io.FileWriter
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class KimiService : Service() {

    companion object {
        private const val CHANNEL_ID = "kimi"
        private const val NOTIF_ID = 1

        // 通知栏「重启引擎」动作
        const val ACTION_RESTART = "com.kimbox.action.RESTART_ENGINE"
        // 设置页手动恢复/撤销默认工作区信任（不重启引擎，复用当前进程 token）
        const val ACTION_TRUST_WORKSPACE = "com.kimbox.action.TRUST_WORKSPACE"
        const val ACTION_UNTRUST_WORKSPACE = "com.kimbox.action.UNTRUST_WORKSPACE"
        // true 表示 UI 已同步落盘的 pending-only 撤销 worker；缺省/false 表示外部服务请求的全新 fresh 撤销
        const val EXTRA_PENDING_ONLY_REVOKE = "com.kimbox.extra.PENDING_ONLY_REVOKE"
        const val ACTION_MEMORY_SETTINGS_CHANGED = "com.kimbox.action.MEMORY_SETTINGS_CHANGED"
        private const val REQ_RESTART = 1

        // 固定端口让 WebView 的 localStorage（同源按端口隔离）在重启后仍然有效；
        // 被占用时才退到随机端口
        private const val PREFERRED_PORT = 17234

        // 时间窗内崩溃这么多次后放弃自动重启，避免烧电死循环。
        // 注意是「窗口内累计」而不是「连续」：引擎能启动、跑一会再被杀（phantom killer/OOM）
        // 是国产手机最常见的死法，连续计数会被每次成功启动清零而永远摸不到上限
        private const val MAX_CRASHES = 5
        private const val CRASH_WINDOW_MS = 10 * 60 * 1000L
        private const val SELF_HEAL_WAKELOCK_MAX_MS = 180_000L
        private const val SHUTDOWN_WAKELOCK_TIMEOUT_MS = 115_000L

        // token 明文会被引擎启动 banner 打进 stdout（进而落 kimi.log），落盘与上屏前都要脱敏
        private val RE_FRAG_TOKEN = Regex("#token=\\S+")
        private val RE_BANNER_TOKEN = Regex("(?i)token:\\s+\\S+")
    }

    private var process: Process? = null
    private val wakeLockInitLock = Any()
    private var wakeLockController: EngineWakeLockController? = null
    private var wakeLockSchedulerExecutor: ScheduledThreadPoolExecutor? = null
    private var shutdownWakeLock: PowerManager.WakeLock? = null
    /** 日志泵线程：进程退出后需 join 确保所有输出落盘再做自愈判定 */
    private var logPumpThread: Thread? = null
    private var completionMonitor: TaskCompletionMonitor? = null
    private var memoryConsolidation: MemoryConsolidationController? = null
    @Volatile private var stopped = false
    @Volatile private var engineThreadRunning = false
    @Volatile private var restartRequested = false

    /** 本次引擎进程启动时 kimi.log 的字节偏移：自愈判定只看本次新产生的输出，不吃历史旧错误 */
    @Volatile private var logStartOffset = 0L
    /** 从 server.token 读到的当前 token，用于日志脱敏（不用于网络探测——见 waitForServer） */
    @Volatile private var currentToken: String? = null
    /** 引擎 banner 自报的绑定端口（从本次 stdout 解析），用于确认 healthz 应答者是我们的进程 */
    @Volatile private var bannerPort: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Reopening the Activity starts this service again; preserve the actual engine state.
        startForegroundWithText(if (KimiState.running) "Kimi 运行中，点我打开" else KimiState.status)
        if (intent?.action == ACTION_RESTART) {
            wakeController().beginStartupProtection()
            // SIGTERM 让引擎先保存正在换发的 OAuth 凭据，再由旧线程交接新引擎。
            restartRequested = true
            stopped = true
            process?.destroy()
        }
        when (intent?.action) {
            ACTION_TRUST_WORKSPACE -> triggerDefaultWorkspaceTrust()
            ACTION_UNTRUST_WORKSPACE -> revokeDefaultWorkspaceTrust(intent?.getBooleanExtra(EXTRA_PENDING_ONLY_REVOKE, false) ?: false)
        }
        if (intent?.action == ACTION_MEMORY_SETTINGS_CHANGED) memoryConsolidation?.onSettingsChanged()
        if (!engineThreadRunning) {
            wakeController().beginStartupProtection()
            stopped = false
            restartRequested = false
            startEngineThread()
        }
        return START_STICKY
    }

    /** 手动恢复开关后，若当前引擎已就绪则在后台线程立即补做信任；否则留待下次引擎启动生效。 */
    private fun triggerDefaultWorkspaceTrust() {
        val port = KimiState.port ?: return
        val token = currentToken ?: return
        val p = process ?: return
        if (!KimiState.running || !p.isAlive) return
        Thread {
            com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(
                applicationContext, port, token
            ) { !stopped && process === p && p.isAlive }
        }.start()
    }

    /** 无 extra 的服务撤销请求默认按 fresh revoke 处理；保留显式 0 参方法供反射/兼容调用。 */
    private fun revokeDefaultWorkspaceTrust() = revokeDefaultWorkspaceTrust(pendingOnly = false)

    /**
     * 手动撤销默认工作区信任：在任何后台 Thread 启动前于本调用线程同步确定并落盘请求状态。
     * - pendingOnly=false（fresh service 请求）：先同步落盘一次全新撤销意图（userOptOut=true + pendingRevocation=true）；
     * - pendingOnly=true（UI 已预落盘的 pending-only 请求）：只读取确认 pendingRevocation 仍存在，绝不创建或重建撤销意图。
     * 若已无 pending 或引擎离线则不启动后台线程；后台 worker 一律走 pending-only 入口处理仍存在的撤销，绝不重放已被取消的意图。
     */
    private fun revokeDefaultWorkspaceTrust(pendingOnly: Boolean) {
        if (!pendingOnly) {
            com.kimbox.upstreamcompat.UpstreamCompat.revokeDefaultWorkspace(applicationContext, null, null)
        }
        if (!com.kimbox.upstreamcompat.UpstreamCompat.isPendingRevocation(applicationContext)) {
            return
        }
        val port = KimiState.port
        val token = currentToken
        val p = process
        if (port == null || token == null || p == null || !p.isAlive || !KimiState.running) {
            return
        }
        Thread {
            com.kimbox.upstreamcompat.UpstreamCompat.revokePendingWorkspace(
                applicationContext, port, token
            ) { !stopped && process === p && p.isAlive }
        }.start()
    }

    /**
     * 启动引擎工作线程。线程结束时检查是否有挂起的重启请求：
     * 若有则 handedOff=true，调用方不清 engineThreadRunning（由新线程的 finally 负责）；
     * 若无则 handedOff=false，调用方清 engineThreadRunning 释放槽位。
     * 这避免了「旧线程 finally 清掉标志 → 新线程已在跑但标志为 false」的竞态。
     */
    private fun startEngineThread() {
        selfHealed = false
        engineThreadRunning = true
        KimiState.engineThreadActive = true
        Thread {
            val handedOff = try { run() } catch (_: Throwable) { false }
            if (!handedOff) {
                engineThreadRunning = false
                KimiState.engineThreadActive = false
                wakeController().onEngineProcessGone()
            }
        }.start()
    }

    private fun wakeController(): EngineWakeLockController = synchronized(wakeLockInitLock) {
        wakeLockController ?: run {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kimbox:engine").apply {
                setReferenceCounted(false)
            }
            val executor = ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, "engine-wakelock").apply { isDaemon = true }
            }.apply { removeOnCancelPolicy = true }
            wakeLockSchedulerExecutor = executor
            val handle = object : EngineWakeLockController.WakeLockHandle {
                override val isHeld: Boolean get() = try { wl.isHeld } catch (_: Throwable) { false }
                override fun acquire(timeoutMs: Long) { wl.acquire(timeoutMs.coerceAtLeast(1_000L)) }
                override fun release() {
                    try { if (wl.isHeld) wl.release() } catch (_: Throwable) {}
                }
            }
            val scheduler = object : EngineWakeLockController.Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
                    val future = try {
                        executor.schedule({ task() }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                    } catch (_: Throwable) {
                        return EngineWakeLockController.ScheduledTask {}
                    }
                    return EngineWakeLockController.ScheduledTask { future.cancel(false) }
                }
            }
            EngineWakeLockController(
                lockHandle = handle,
                clock = { SystemClock.elapsedRealtime() },
                scheduler = scheduler,
                onDiagnostic = { msg -> android.util.Log.i("kimbox", "engine-wakelock $msg") },
            ).also { wakeLockController = it }
        }
    }

    override fun onDestroy() {
        completionMonitor?.close()
        completionMonitor = null
        memoryConsolidation?.close()
        memoryConsolidation = null
        stopped = true
        synchronized(wakeLockInitLock) {
            wakeLockController?.close()
            wakeLockSchedulerExecutor?.shutdownNow()
            wakeLockSchedulerExecutor = null
        }
        val p = process
        process = null
        val closingWakeLock = if (p != null) {
            try {
                (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kimbox:engine:shutdown").apply {
                        setReferenceCounted(false)
                        acquire(SHUTDOWN_WAKELOCK_TIMEOUT_MS)
                    }.also { shutdownWakeLock = it }
            } catch (_: Throwable) { null }
        } else null
        if (p != null) {
            p.destroy()
            Thread {
                try {
                    // OAuth hook 最多等 105 秒，覆盖三次 30 秒请求及退避。
                    if (!p.waitFor(110, TimeUnit.SECONDS)) p.destroyForcibly()
                } catch (_: Throwable) {
                    try { p.destroyForcibly() } catch (_: Throwable) {}
                } finally {
                    closingWakeLock?.let { if (it.isHeld) it.release() }
                    shutdownWakeLock = null
                }
            }.start()
        }
        KimiState.running = false
        KimiState.url = null
        engineThreadRunning = false
        KimiState.engineThreadActive = false
        super.onDestroy()
    }

    /**
     * 引擎主循环。返回 true 表示已将控制权交给新的重启线程（调用方不清 engineThreadRunning）；
     * 返回 false 表示本线程彻底结束，调用方应释放 engineThreadRunning。
     *
     * 所有退出路径（正常 startKimiLoop 返回、bootstrap 重试 3 次放弃、stopped 导致 while 退出）
     * 都汇聚到末尾的 honorRestart()，确保任何时机收到的重启请求都不会被吞掉。
     */
    private fun run(): Boolean {
        var attempts = 0
        while (!stopped) {
            try {
                RuntimeInstaller.ensureInstalled(applicationContext)
                RuntimeInstaller.ensureHome(applicationContext)
                prepareWorkspace()
                startKimiLoop()
                return honorRestart()
            } catch (t: Throwable) {
                attempts++
                android.util.Log.e("kimbox", "engine bootstrap failed (attempt $attempts)", t)
                KimiState.lastError = t.stackTraceToString().take(600)
                if (attempts >= 3) {
                    KimiState.status = "启动失败（已自动重试 $attempts 次）。回 App 或点通知上的「重启引擎」可再次尝试（登录态保留）；仍不行再考虑清除数据（会退出登录）"
                    updateNotification("启动失败已暂停 · 点「重启引擎」重试")
                    return honorRestart()
                }
                KimiState.status = "启动失败（${t.message}），30 秒后自动重试（$attempts/3）…"
                updateNotification("启动失败，稍后自动重试")
                wakeController().endStartupProtection()
                var left = 30_000L
                while (left > 0 && !stopped) {
                    Thread.sleep(500)
                    left -= 500
                }
            }
        }
        return honorRestart()
    }

    /**
     * 检查是否有挂起的重启请求。若有则启动新线程接管引擎，返回 true（告诉调用方不要清 engineThreadRunning）。
     * 若无则返回 false，调用方正常释放。
     */
    private fun honorRestart(): Boolean {
        if (!restartRequested) return false
        restartRequested = false
        stopped = false
        selfHealed = false
        startEngineThread()
        return true
    }

    private fun workspaceDir(): File {
        // 工作目录放外部应用私有目录：文件管理器可见，朋友能拿到产出物
        val base = getExternalFilesDir(null) ?: filesDir
        return File(base, "workspace")
    }

    private fun prepareWorkspace() {
        val ws = workspaceDir()
        ws.mkdirs()
        val readme = File(ws, "README.txt")
        if (!readme.exists()) {
            readme.writeText(
                """
                这是 Kimi 在手机上的工作目录。

                Kimi 帮你写的代码、做的文件都放在这里。
                想让它干活，直接在聊天框里说人话就行，比如：
                「帮我做一个记录每天开销的网页」

                本目录位置：Android/data/com.kimbox/files/workspace
                （安卓 11 起文件管理器可能进不去这个目录：连电脑可以看到；
                 要导出文件到手机公共位置，把文件放入 ~/exports，再点设置悬浮钮 → 高级设置 → 导出文件；
                 或者开启「存储权限」后直接读写 /sdcard/ 公共目录，
                 例如 cp 文件.jar /sdcard/Download/）
                """.trimIndent() + "\n"
            )
        }
    }

    private fun startKimiLoop() {
        val crashTimes = ArrayDeque<Long>()
        var consecutiveFastFailures = 0
        while (!stopped) {
            wakeController().beginStartupProtection()
            val port = pickPort()
            KimiState.status = "正在启动 Kimi 引擎…"
            updateNotification("正在启动 Kimi 引擎…")
            val launchedAtMs = SystemClock.elapsedRealtime()
            val p = try {
                startKimiProcess(port)
            } catch (t: Throwable) {
                KimiState.lastError = t.message
                if (giveUpIfHopeless(recordCrash(crashTimes))) break
                sleepBackoff(crashTimes.size)
                continue
            }
            process = p
            val token = if (waitForServer(p, port, 45_000)) readServerToken(10_000) else null
            if (token != null) {
                currentToken = token
                com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(applicationContext, port, token) { !stopped && process === p && p.isAlive }
            }
            val engineUiReady = com.kimbox.upstreamcompat.WorkspaceTrustCore.shouldPublishEngineUi(token != null, stopped, process === p, p.isAlive)
            if (engineUiReady) {
                // Web UI 从 URL fragment 读 token（#token=...），fragment 不会随请求发出
                // 先写 port 再写 url：UI 看到新 url 就会 loadUrl，此时 port 必须已就绪，
                // 否则 shouldOverrideUrlLoading 会把引擎导航误判成外部链接跳浏览器
                KimiState.port = port
                KimiState.url = "http://127.0.0.1:$port/#token=" + URLEncoder.encode(token, "UTF-8")
                KimiState.status = "运行中"
                KimiState.running = true
                KimiState.lastError = null
                updateNotification("Kimi 运行中，点我打开")
                completionMonitor?.close()
                completionMonitor = TaskCompletionMonitor(
                    applicationContext, port,
                    shouldNotify = { id -> !MemoryConsolidationController.isOrganizerSession(applicationContext, id) },
                    onActiveMainTurnsChanged = { ids -> wakeController().onActiveTurnsChanged(ids) },
                    onWsConnectionChanged = { connected ->
                        if (connected) wakeController().onWsConnected() else wakeController().onWsDisconnected()
                    },
                    onRestSnapshotApplied = { itemCount, totalCount ->
                        wakeController().onRestSnapshotApplied(itemCount, totalCount)
                    },
                ).also { it.start() }
                memoryConsolidation?.close()
                memoryConsolidation = MemoryConsolidationController(
                    applicationContext, port,
                    isEngineAlive = { !stopped && process === p && p.isAlive && KimiState.running && KimiState.port == port },
                ).also { it.start() }
            } else {
                KimiState.lastError = "引擎未能正常就绪（无 server token）"
                try { p.destroy() } catch (_: Throwable) {}
            }
            val code = try { p.waitFor() } catch (_: InterruptedException) { break }
            // 等日志泵线程把所有剩余输出刷完再做判定，否则关键错误可能被截掉
            try { logPumpThread?.join(2000) } catch (_: Throwable) {}
            process = null
            completionMonitor?.close()
            completionMonitor = null
            memoryConsolidation?.close()
            memoryConsolidation = null
            wakeController().onEngineProcessGone()
            KimiState.url = null
            KimiState.port = null
            KimiState.running = false
            if (stopped) break
            val crashes = recordCrash(crashTimes)
            // 把引擎日志尾巴亮出来，别让小白用户只看到"退出码=1"干瞪眼；
            // 只取本次进程新产生的输出：历史旧错误文本不该触发对完好运行时的自愈
            val displayTail = tailOfLog(logStartOffset)
            if (displayTail != null) KimiState.lastError = displayTail
            // 自愈判定用完整诊断尾部（8KB），不做 3 行裁剪：
            // Node 模块缺失错误的关键词常出现在输出中段，3 行截断会把它推出窗口
            val diagTail = tailOfLogForDiagnosis(logStartOffset)
            val uptimeMs = SystemClock.elapsedRealtime() - launchedAtMs
            if (code == 0 || uptimeMs >= RuntimeHealPolicy.MAX_UPTIME_MS) consecutiveFastFailures = 0
            else consecutiveFastFailures++
            if (RuntimeHealPolicy.shouldSelfHeal(code, consecutiveFastFailures, uptimeMs, diagTail) && trySelfHeal()) {
                // 自愈后是全新运行时，崩溃窗口一并清零重新计
                crashTimes.clear()
                consecutiveFastFailures = 0
                continue
            }
            if (giveUpIfHopeless(crashes)) break
            KimiState.status = "引擎退出(code=$code)，稍后重启…"
            updateNotification("Kimi 引擎已退出，准备重启")
            sleepBackoff(crashes)
        }
    }

    private fun recordCrash(crashTimes: ArrayDeque<Long>): Int {
        val now = System.currentTimeMillis()
        crashTimes.addLast(now)
        while (!crashTimes.isEmpty() && now - crashTimes.first() > CRASH_WINDOW_MS) {
            crashTimes.removeFirst()
        }
        return crashTimes.size
    }

    private fun redact(s: String): String {
        var out = s
        currentToken?.let { if (it.isNotEmpty()) out = out.replace(it, "***") }
        return out
            .replace(RE_FRAG_TOKEN, "#token=***")
            .replace(RE_BANNER_TOKEN, "Token: ***")
    }

    private fun tailOfLog(fromOffset: Long): String? {
        return try {
            val f = File(filesDir, "logs/kimi.log")
            if (!f.isFile) return null
            val bytes = f.readBytes()
            var off = fromOffset
            // 日志被 2MB 截断重置过的话偏移会越界，退回整份尾巴
            if (off < 0 || off > bytes.size) off = 0
            if (bytes.size - off > 2048L) off = bytes.size - 2048L
            redact(String(bytes, off.toInt(), (bytes.size - off).toInt()))
                .lines().map { it.trim() }.filter { it.isNotEmpty() }
                .takeLast(3).joinToString("\n").take(500).ifBlank { null }
        } catch (_: Throwable) { null }
    }

    /**
     * 自愈判定用的诊断尾部：保留本次进程增量的最后 8KB，不做 3 行裁剪。
     * Node 模块缺失错误输出形如「Cannot find module ... requireStack: [] } Node.js vXX」，
     * 关键词在中段，3 行截断会让 looksLikeBrokenRuntime 永远看不到关键词。
     * 仍保留 redact() 脱敏。
     */
    private fun tailOfLogForDiagnosis(fromOffset: Long): String? {
        return try {
            val f = File(filesDir, "logs/kimi.log")
            if (!f.isFile) return null
            val bytes = f.readBytes()
            var off = fromOffset
            if (off < 0 || off > bytes.size) off = 0
            if (bytes.size - off > 8192L) off = bytes.size - 8192L
            redact(String(bytes, off.toInt(), (bytes.size - off).toInt())).ifBlank { null }
        } catch (_: Throwable) { null }
    }

    /**
     * 变砖自愈：清掉被污染的 usr/ 重解压（home/ 登录态不动）。每次服务运行只自愈一次，防死循环。
     * 触发前先把当前 dpkg 已安装包清单写入 logs/self-heal-packages.txt，便于事后找回自装 apt 包。
     */
    private var selfHealed = false
    private fun trySelfHeal(): Boolean {
        if (selfHealed) return false
        selfHealed = true
        return performSelfHeal()
    }

    internal fun performSelfHeal(
        availableBytes: Long? = null,
        runtimePkgOpener: (() -> java.io.InputStream)? = null,
        extractNewRuntime: (() -> Unit)? = null,
    ): Boolean {
        return try {
            wakeController().beginStartupProtection(SELF_HEAL_WAKELOCK_MAX_MS)
            KimiState.status = "检测到引擎运行时连续启动损坏，正在自动修复（重装 usr，登录态保留）…"
            updateNotification("运行时损坏，正在自动修复…")
            try {
                val statusFile = File(filesDir, "usr/var/lib/dpkg/status")
                val pkgs = if (statusFile.isFile) RuntimeHealPolicy.installedPackages(statusFile.readText()) else emptyList()
                File(filesDir, "logs").mkdirs()
                File(filesDir, "logs/self-heal-packages.txt").writeText(
                    buildString {
                        append("# 自愈重置 usr/ 前 dpkg 已安装包清单（共 ${pkgs.size} 个，含预装包；可在修复后对照 apt install 补装自装包）\n")
                        pkgs.forEach { append(it).append('\n') }
                    }
                )
                android.util.Log.w("kimbox", "runtime self-heal: recorded ${pkgs.size} dpkg packages before resetting usr/")
            } catch (e: Throwable) {
                android.util.Log.w("kimbox", "runtime self-heal: failed to record dpkg package list", e)
            }
            // 强制重装只跳过同版本提前返回：空间/哈希预检通过前不动旧 usr/，
            // 解压/写入失败时安装器回滚恢复原 usr/（含用户自装包与 usr 下配置）。
            val free = availableBytes ?: android.os.StatFs(filesDir.absolutePath).availableBytes
            RuntimeInstaller.ensureInstalled(applicationContext, free, runtimePkgOpener, forceReinstall = true, extractNewRuntime = extractNewRuntime)
            RuntimeInstaller.ensureHome(applicationContext)
            true
        } catch (t: Throwable) {
            KimiState.lastError = "自动修复失败：${t.message}"
            false
        } finally {
            wakeController().endStartupProtection()
        }
    }

    private fun giveUpIfHopeless(crashes: Int): Boolean {
        if (crashes < MAX_CRASHES) return false
        // 不再 stopSelf()：保留前台服务与通知栏「重启引擎」按钮；线程自然退出后
        // engineThreadActive=false，用户回 App（onNewIntent/onResume）、点通知动作或设置内按钮均可拉起。
        KimiState.status = "引擎在 10 分钟内崩溃 $crashes 次，已暂停自动重启。回 App 会自动再试，也可点通知上的「重启引擎」（登录态保留）"
        updateNotification("引擎反复崩溃已暂停 · 点「重启引擎」恢复")
        return true
    }

    private fun sleepBackoff(crashes: Int) {
        wakeController().endStartupProtection()
        val delay = if (crashes > 3) 30_000L else 5_000L
        var left = delay
        while (left > 0 && !stopped) {
            Thread.sleep(500)
            left -= 500
        }
    }

    /** 引擎首启时自动生成并复用 files/home/.kimi-code/server.token（0600） */
    private fun readServerToken(timeoutMs: Long): String? {
        val f = File(filesDir, "home/.kimi-code/server.token")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !stopped) {
            try {
                if (f.isFile) {
                    val t = f.readText().trim()
                    if (t.isNotEmpty()) return t
                }
            } catch (_: Throwable) {}
            Thread.sleep(300)
        }
        return null
    }

    private fun startKimiProcess(port: Int): Process {
        val prefix = File(filesDir, "usr")
        val home = File(filesDir, "home").apply { mkdirs() }
        File(prefix, "tmp").mkdirs()
        File(filesDir, "logs").mkdirs()

        // 记录本次启动的日志起点（自愈判定只看新增输出），并预载 token 供日志脱敏
        val logFile = File(filesDir, "logs/kimi.log")
        logStartOffset = if (logFile.isFile) logFile.length() else 0L
        if (currentToken == null) {
            currentToken = try {
                File(filesDir, "home/.kimi-code/server.token").readText().trim().ifEmpty { null }
            } catch (_: Throwable) { null }
        }
        bannerPort = null

        val marketplace = File(prefix, "libexec/kimbox-marketplace.mjs")
        val pb = ProcessBuilder(
            "${prefix.path}/bin/node",
            "--import", "${prefix.path}/libexec/kimbox-oauth-guard.mjs",
            *if (marketplace.isFile) arrayOf("--import", marketplace.path) else emptyArray(),
            "${prefix.path}/lib/node_modules/@moonshot-ai/kimi-code/dist/main.mjs",
            "web",
            "--port", port.toString(),
            // 只绑 loopback；REST/WS 走内置 bearer token（server.token），同机其他 App 无法冒用
            "--no-open",
            "--web-title", "口袋Kimi"
        )
        pb.directory(workspaceDir())
        val env = pb.environment()
        env["PREFIX"] = prefix.path
        env["KIMBOX_OTG_DIR"] = OtgController.directory(this).path
        env["HOME"] = home.path
        env["PATH"] = "${prefix.path}/bin"
        env["LD_LIBRARY_PATH"] = "${prefix.path}/lib"
        // termux-exec：修正脚本 shebang（#!/usr/bin/env 等），没有它 npm/kimi 子进程会挂
        env["LD_PRELOAD"] = "${prefix.path}/lib/libtermux-exec.so"
        env["TMPDIR"] = "${prefix.path}/tmp"
        env["LANG"] = "C.UTF-8"
        env["TERM"] = "xterm-256color"
        env["SHELL"] = "${prefix.path}/bin/bash"
        env["KIMBOX_OAUTH_GUARD"] = "1"
        // 手机进程生命周期短；按需刷新保留，避免仅打开界面就后台轮换凭据。
        env["KIMI_CODE_MODEL_CATALOG_REFRESH_ON_START"] = "0"
        env["KIMI_CODE_MODEL_CATALOG_REFRESH_INTERVAL_MS"] = "0"
        pb.redirectErrorStream(true)

        val p = pb.start()
        val bannerRe = Regex("""Local:\s+http://127\.0\.0\.1:(\d+)""")
        val pump = Thread {
            try {
                FileWriter(logFile, true).use { w ->
                    p.inputStream.bufferedReader().forEachLine { line ->
                        // banner 里的绑定端口来自进程自己的 stdout，同机抢端口者无法伪造这一条
                        val m = bannerRe.find(line)
                        if (m != null) bannerPort = m.groupValues[1].toIntOrNull()
                        if (logFile.length() > 2 * 1024 * 1024) logFile.writeText("")
                        w.write(redact(line) + "\n")
                        w.flush()
                    }
                }
            } catch (_: Throwable) {}
        }
        pump.start()
        logPumpThread = pump
        return p
    }

    /**
     * 两道验证缺一不可：
     * 1) healthz HTTP 指纹（不能只验 TCP connect——端口可能被别的进程占用）
     * 2) 引擎 banner 自报端口与探测端口一致——healthz 无需认证、谁都能伪造应答，
     *    但 banner 来自我们子进程的 stdout，同机恶意 App 抢端口后写不进这条日志。
     *    注意：绝不在探测请求里带 token（伪造者应答 200 不需要知道 token，带了反而白送）。
     */
    private fun waitForServer(p: Process, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive) return false
            if (bannerPort == port && probeHealthz(port)) return true
            Thread.sleep(300)
        }
        return false
    }

    private fun probeHealthz(port: Int): Boolean {
        return try {
            val conn = URL("http://127.0.0.1:$port/api/v1/healthz")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 500
            conn.readTimeout = 500
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            body.contains("\"code\":0") && body.contains("\"ok\":true")
        } catch (_: Throwable) {
            false
        }
    }

    private fun pickPort(): Int {
        try {
            ServerSocket(PREFERRED_PORT).use { return PREFERRED_PORT }
        } catch (_: Throwable) {}
        return try {
            ServerSocket(0).use { it.localPort }
        } catch (_: Throwable) {
            58627
        }
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Kimi 后台服务", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // 「重启引擎」动作：让 npm 升级后的新引擎生效（立即终止旧进程，正在跑的任务会被中断）
        val restartIntent = Intent(this, KimiService::class.java).apply {
            action = ACTION_RESTART
        }
        val restartPi = PendingIntent.getService(
            this, REQ_RESTART, restartIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("口袋Kimi")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pi)
            .addAction(
                android.R.drawable.ic_menu_rotate,
                "重启引擎",
                restartPi
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundWithText(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

}
