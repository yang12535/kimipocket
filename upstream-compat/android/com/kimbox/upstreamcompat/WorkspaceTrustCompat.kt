package com.kimbox.upstreamcompat

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.security.MessageDigest

/** 纯 Kotlin 决策核心：不引用 android.* 或 org.json，可在无 Robolectric 的单测中直接运行。 */
internal object WorkspaceTrustCore {
    const val WORKSPACE_NAME = "默认工作目录"
    private const val IDEMPOTENCY_PREFIX = "kimipocket-default-workspace-v1-"
    private val SAFE_WORKSPACE_ID = Regex("^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,199}$")

    data class WorkspaceItem(val id: String, val dirPath: String)

    interface Gateway {
        fun listWorkspaces(): List<WorkspaceItem>
        fun createWorkspace(dirPath: String, name: String, idempotencyKey: String): WorkspaceItem
        fun getTrust(workspaceId: String): Boolean
        fun trustWorkspace(workspaceId: String): Boolean
    }

    data class EnsureResult(
        val workspaceId: String,
        val createdWorkspace: Boolean,
        val wroteTrust: Boolean,
        val trusted: Boolean,
    )

    enum class Outcome(val wire: String) {
        TRUSTED_EXISTING("trusted_existing"),
        TRUSTED_WROTE("trusted_wrote"),
        OPTED_OUT("opted_out"),
        DISABLED("disabled"),
        ENGINE_INACTIVE("engine_inactive"),
        BUDGET_EXHAUSTED("budget_exhausted"),
        FAILED("failed"),
        REVOKED("revoked"),
    }

    data class PolicyState(
        val autoTrustEnabled: Boolean = true,
        val userOptOut: Boolean = false,
        val everAutoTrusted: Boolean = false,
        val observedRoot: String? = null,
        val observedWorkspaceId: String? = null,
        val pendingFirstTrustNotice: Boolean = false,
        val lastOutcome: String = "never_run",
        val lastDurationMs: Long = 0L,
        val lastAttempts: Int = 0,
    )

    interface PolicyStore {
        fun load(): PolicyState
        fun save(state: PolicyState): Boolean

        /** 读-改-写原子更新；SharedPreferences 实现用锁 + commit() 覆盖，纯测试可用内存实现。 */
        fun update(transform: (PolicyState) -> PolicyState): PolicyState {
            val next = transform(load())
            save(next)
            return next
        }
    }

    class InMemoryPolicyStore(initial: PolicyState = PolicyState()) : PolicyStore {
        private val lock = Any()
        private var state = initial
        var saveCalls = 0
            private set
        var failSave = false

        override fun load(): PolicyState = synchronized(lock) { state }

        override fun save(state: PolicyState): Boolean = synchronized(lock) {
            saveCalls++
            if (failSave) return@synchronized false
            this.state = state
            true
        }

        override fun update(transform: (PolicyState) -> PolicyState): PolicyState = synchronized(lock) {
            val next = transform(state)
            saveCalls++
            if (!failSave) state = next
            next
        }
    }

    /**
     * 用户显式恢复自动信任的状态变换：清撤销标记，并把 observedRoot 撤销基线置空。
     * 必须重置基线：否则手动恢复后服务端仍 trusted=false 会被旧基线立即误判为“再次撤销”，导致永远无法手动恢复信任。
     */
    fun reEnableState(state: PolicyState): PolicyState =
        state.copy(autoTrustEnabled = true, userOptOut = false, observedRoot = null)

    fun disableAutoTrustState(state: PolicyState): PolicyState = state.copy(autoTrustEnabled = false)

    data class TrustReport(
        val outcome: Outcome,
        val trusted: Boolean,
        val wroteTrust: Boolean,
        val createdWorkspace: Boolean,
        val firstAutoTrust: Boolean,
        val attempts: Int,
        val durationMs: Long,
        val budgetMs: Long,
        val detail: String? = null,
    )

    internal class EngineInactiveException : Exception("engine process inactive")
    internal class BudgetExceededException : Exception("workspace trust time budget exhausted")

    /**
     * 纯路径字符串归一化（对齐上游 POSIX workspaceRootKey 的字符串格式）：反斜杠转正斜杠、去尾部多余斜杠。
     * 仅用于比较目录路径字符串；上游 API 的 JSON 字段名固定叫 "root"（含义是目录路径字符串，与 Linux root 用户无关），
     * 本补丁实际只传 App 私有 workspace/ 目录，并在 ensureDefaultWorkspace 中明确拒绝文件系统根目录 "/"。
     */
    fun normalizeDirPath(dirPath: String): String {
        val slashed = dirPath.replace('\\', '/')
        val stripped = slashed.trimEnd('/')
        return stripped.ifEmpty { "/" }
    }

    /**
     * 按规范化工作区目录路径派生幂等键：上游按键命中后直接返回旧 id、不核对该项的目录路径，
     * 若固定同一个 key，外部目录与内部回退目录切换后会永久命中旧目录项而失败。
     */
    fun idempotencyKey(normalizedDirPath: String): String {
        val hex = MessageDigest.getInstance("SHA-256")
            .digest(normalizedDirPath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return IDEMPOTENCY_PREFIX + hex.take(16)
    }

    /** 首字符必须是字母/数字/_/-，从而排除 "."、".." 及任何点开头的路径段；总长 1..200。 */
    fun isSafeWorkspaceId(id: String): Boolean = SAFE_WORKSPACE_ID.matches(id)

    /**
     * 兼容层结束后是否允许发布引擎 UI 状态：必须 token 已就绪、服务未停止、当前进程未被替换且进程仍存活。
     * 任一不满足时调用方不得发布 url/running，也不得提前 break，必须落入原有统一退出清理/重启流程。
     */
    fun shouldPublishEngineUi(
        hasToken: Boolean,
        stopped: Boolean,
        processIdentityMatches: Boolean,
        processAlive: Boolean,
    ): Boolean = hasToken && !stopped && processIdentityMatches && processAlive

    /**
     * 只对 [rawDirPath] 这一个 App 私有默认目录登记并信任；绝不触碰或信任列表里的其他工作目录，
     * 也绝不把文件系统根目录 "/" 当作工作区。
     * list 失败直接抛出由上层重试，绝不盲建重复工作区。
     */
    fun ensureDefaultWorkspace(gateway: Gateway, rawDirPath: String): EnsureResult {
        require(rawDirPath.isNotBlank()) { "workspace directory path must not be blank" }
        val normalized = normalizeDirPath(rawDirPath)
        require(normalized.startsWith('/') && normalized.length > 1) {
            "workspace directory must be an absolute non-root directory path"
        }

        val existing = gateway.listWorkspaces().firstOrNull { normalizeDirPath(it.dirPath) == normalized }
        val item = existing ?: gateway.createWorkspace(normalized, WORKSPACE_NAME, idempotencyKey(normalized))
        if (!isSafeWorkspaceId(item.id) || normalizeDirPath(item.dirPath) != normalized) {
            throw IOException("workspace item invalid")
        }

        if (gateway.getTrust(item.id)) {
            return EnsureResult(item.id, createdWorkspace = existing == null, wroteTrust = false, trusted = true)
        }
        val posted = gateway.trustWorkspace(item.id)
        val confirmed = gateway.getTrust(item.id)
        return EnsureResult(
            workspaceId = item.id,
            createdWorkspace = existing == null,
            wroteTrust = true,
            trusted = posted && confirmed,
        )
    }

    /**
     * 带用户偏好与撤销记忆的受控确保流程（纯 Kotlin，可注入时钟/睡眠器做单测）：
     * - 开关关闭或已持久化撤销时 0 次网关调用直接返回；
     * - observedRoot 只在该规范化目录被确认 trusted==true 后（或 App 主动撤销时）写入；
     *   后续对同一 observedRoot 观察到 HTTP 200 明确 trusted==false 时判定为用户/外部撤销，先落盘 userOptOut 再返回；
     * - 网络异常、HTTP 5xx、预算耗尽、引擎退出均不写 userOptOut，也不改 everAutoTrusted；
     * - 预算耗尽或引擎退出只返回 false 对应结果，绝不操作或杀死引擎进程。
     */
    fun ensureWithPolicy(
        gatewayFactory: (deadlineNanos: Long) -> Gateway,
        rawDirPath: String,
        store: PolicyStore,
        isEngineAlive: () -> Boolean = { true },
        budgetMs: Long = 8_000L,
        maxAttempts: Int = 3,
        nanoClock: () -> Long = System::nanoTime,
        sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
        logger: (String) -> Unit = {},
    ): TrustReport {
        val startNs = nanoClock()
        val safeBudgetMs = budgetMs.coerceAtLeast(0L)
        val deadlineNs = startNs + safeBudgetMs * 1_000_000L
        val attemptsAllowed = maxAttempts.coerceAtLeast(1)

        fun remainingMs(): Long = (deadlineNs - nanoClock()) / 1_000_000L
        fun elapsedMs(): Long = ((nanoClock() - startNs) / 1_000_000L).coerceAtLeast(0L)
        fun alive(): Boolean = try { isEngineAlive() } catch (_: Throwable) { false }
        fun loadStore(): PolicyState = try { store.load() } catch (_: Throwable) { PolicyState() }

        fun finish(
            outcome: Outcome,
            trusted: Boolean = false,
            wroteTrust: Boolean = false,
            createdWorkspace: Boolean = false,
            firstAutoTrust: Boolean = false,
            attempts: Int,
            detail: String? = null,
        ): TrustReport {
            val duration = elapsedMs()
            try {
                store.update { it.copy(lastOutcome = outcome.wire, lastDurationMs = duration, lastAttempts = attempts) }
            } catch (_: Throwable) {
                // 持久化诊断字段失败不影响引擎启动与已落盘的信任/撤销决策
            }
            return TrustReport(outcome, trusted, wroteTrust, createdWorkspace, firstAutoTrust, attempts, duration, safeBudgetMs, detail)
        }

        val normalized = try {
            if (rawDirPath.isBlank()) null else normalizeDirPath(rawDirPath)
        } catch (_: Throwable) {
            null
        }
        if (normalized == null || !normalized.startsWith('/') || normalized.length <= 1) {
            return finish(Outcome.FAILED, attempts = 0, detail = "invalid_path")
        }

        val initial = loadStore()
        if (!initial.autoTrustEnabled) return finish(Outcome.DISABLED, attempts = 0)
        if (initial.userOptOut) return finish(Outcome.OPTED_OUT, attempts = 0)
        if (safeBudgetMs <= 0L || remainingMs() <= 0L) return finish(Outcome.BUDGET_EXHAUSTED, attempts = 0)
        if (!alive()) return finish(Outcome.ENGINE_INACTIVE, attempts = 0)

        val gateway by lazy(LazyThreadSafetyMode.NONE) { gatewayFactory(deadlineNs) }
        var lastDetail: String? = null

        for (attempt in 1..attemptsAllowed) {
            if (!alive()) return finish(Outcome.ENGINE_INACTIVE, attempts = attempt - 1)
            if (remainingMs() <= 0L) return finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt - 1)
            try {
                val existing = gateway.listWorkspaces().firstOrNull { normalizeDirPath(it.dirPath) == normalized }
                val item = existing ?: gateway.createWorkspace(normalized, WORKSPACE_NAME, idempotencyKey(normalized))
                if (!isSafeWorkspaceId(item.id) || normalizeDirPath(item.dirPath) != normalized) {
                    throw IOException("workspace item invalid")
                }
                if (!loadStore().autoTrustEnabled) {
                    return finish(Outcome.DISABLED, createdWorkspace = existing == null, attempts = attempt)
                }
                if (loadStore().userOptOut) {
                    return finish(Outcome.OPTED_OUT, createdWorkspace = existing == null, attempts = attempt)
                }

                val trustedNow = gateway.getTrust(item.id)
                val stateAfterRead = loadStore()
                if (stateAfterRead.userOptOut) {
                    return finish(Outcome.OPTED_OUT, createdWorkspace = existing == null, attempts = attempt)
                }
                if (trustedNow) {
                    if (stateAfterRead.observedRoot != normalized || stateAfterRead.observedWorkspaceId != item.id) {
                        try {
                            store.update { it.copy(observedRoot = normalized, observedWorkspaceId = item.id) }
                        } catch (_: Throwable) {
                            logger("policy persist failed on adopt")
                        }
                    }
                    return finish(
                        Outcome.TRUSTED_EXISTING,
                        trusted = true,
                        wroteTrust = false,
                        createdWorkspace = existing == null,
                        attempts = attempt,
                    )
                }

                if (stateAfterRead.observedRoot == normalized) {
                    // 曾确认信任的同一默认目录现在明确返回 trusted=false：视为用户/外部撤销，先同步持久化撤销再退出。
                    try {
                        store.update { it.copy(userOptOut = true) }
                    } catch (_: Throwable) {
                        logger("policy persist failed on opt-out")
                    }
                    return finish(
                        Outcome.OPTED_OUT,
                        trusted = false,
                        wroteTrust = false,
                        createdWorkspace = existing == null,
                        attempts = attempt,
                        detail = "external_untrust_detected",
                    )
                }

                if (!alive()) return finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                if (remainingMs() <= 0L) {
                    return finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
                }
                val posted = gateway.trustWorkspace(item.id)
                val confirmed = gateway.getTrust(item.id)
                if (posted && confirmed) {
                    if (!alive()) return finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                    if (remainingMs() <= 0L) {
                        return finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded_after_confirm")
                    }
                    val first = !stateAfterRead.everAutoTrusted
                    try {
                        store.update {
                            it.copy(
                                everAutoTrusted = true,
                                observedRoot = normalized,
                                observedWorkspaceId = item.id,
                                pendingFirstTrustNotice = it.pendingFirstTrustNotice || first,
                            )
                        }
                    } catch (_: Throwable) {
                        logger("policy persist failed after trust")
                    }
                    return finish(
                        Outcome.TRUSTED_WROTE,
                        trusted = true,
                        wroteTrust = true,
                        createdWorkspace = existing == null,
                        firstAutoTrust = first,
                        attempts = attempt,
                    )
                }
                lastDetail = "trust_unconfirmed"
            } catch (e: EngineInactiveException) {
                return finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
            } catch (e: BudgetExceededException) {
                return finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
            } catch (t: Throwable) {
                if (t is InterruptedException || Thread.currentThread().isInterrupted) {
                    if (t is InterruptedException) Thread.currentThread().interrupt()
                    return finish(Outcome.FAILED, attempts = attempt, detail = "interrupted")
                }
                lastDetail = t.javaClass.simpleName ?: "unknown"
            }

            if (attempt < attemptsAllowed) {
                val backoffOk = sleepWithChecks(400L * attempt, ::alive, ::remainingMs, sleeper)
                if (!backoffOk) {
                    if (!alive()) return finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                    if (remainingMs() <= 0L) return finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
                    return finish(Outcome.FAILED, attempts = attempt, detail = "interrupted")
                }
            }
        }

        val budgetOut = remainingMs() <= 0L
        return finish(
            if (budgetOut) Outcome.BUDGET_EXHAUSTED else Outcome.FAILED,
            attempts = attemptsAllowed,
            detail = lastDetail,
        )
    }

    internal fun sleepWithChecks(
        totalMs: Long,
        isEngineAlive: () -> Boolean,
        remainingMs: () -> Long,
        sleeper: (Long) -> Unit,
    ): Boolean {
        var left = minOf(totalMs, remainingMs())
        while (left > 0) {
            if (!isEngineAlive() || remainingMs() <= 0) return false
            val slice = minOf(100L, left)
            try {
                sleeper(slice)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            left -= slice
        }
        return isEngineAlive() && remainingMs() > 0
    }
}

/**
 * 问题 5 兼容：上游 KCC 默认开启 workspace.requireTrust=true，且新装 kimi web 不预登记工作区，
 * 导致默认工作目录不在工作区列表里、发送消息被要求“请先选择工作空间”，手动加目录后又被“信任此项目”拦截。
 * 在 WebView 加载前（引擎健康检查与 server token 就绪后）调官方 REST 自动登记并信任 App 自带默认工作目录。
 * 不关闭全局信任门槛、不设 KIMI_CODE_TRUST_WORKSPACE，其他用户自加目录仍需手动信任。
 */
object WorkspaceTrustCompat {
    private const val TAG = "kimbox"
    private const val MAX_ATTEMPTS = 3
    private const val OVERALL_BUDGET_MS = 8_000L
    private const val CONNECT_TIMEOUT_CAP_MS = 1_500L
    private const val READ_TIMEOUT_CAP_MS = 3_000L
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    internal const val PREFS_NAME = "kimipocket_upstream_compat"
    private const val KEY_AUTO_ENABLED = "workspace_trust.auto_enabled"
    private const val KEY_USER_OPT_OUT = "workspace_trust.user_opt_out"
    private const val KEY_EVER_AUTO_TRUSTED = "workspace_trust.ever_auto_trusted"
    private const val KEY_OBSERVED_ROOT = "workspace_trust.observed_root"
    private const val KEY_OBSERVED_WS_ID = "workspace_trust.observed_ws_id"
    private const val KEY_PENDING_FIRST_NOTICE = "workspace_trust.pending_first_trust_notice"
    private const val KEY_LAST_OUTCOME = "workspace_trust.last_outcome"
    private const val KEY_LAST_DURATION_MS = "workspace_trust.last_duration_ms"
    private const val KEY_LAST_ATTEMPTS = "workspace_trust.last_attempts"

    private val storeLock = Any()
    private val ioLock = Any()

    private fun isEngineAliveSafe(isEngineAlive: () -> Boolean): Boolean =
        try { isEngineAlive() } catch (_: Throwable) { false }

    private fun remainingMs(deadlineNanos: Long): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L

    private class SharedPrefsPolicyStore(context: Context) : WorkspaceTrustCore.PolicyStore {
        private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        private fun loadLocked(): WorkspaceTrustCore.PolicyState = WorkspaceTrustCore.PolicyState(
            autoTrustEnabled = prefs.getBoolean(KEY_AUTO_ENABLED, true),
            userOptOut = prefs.getBoolean(KEY_USER_OPT_OUT, false),
            everAutoTrusted = prefs.getBoolean(KEY_EVER_AUTO_TRUSTED, false),
            observedRoot = prefs.getString(KEY_OBSERVED_ROOT, null),
            observedWorkspaceId = prefs.getString(KEY_OBSERVED_WS_ID, null),
            pendingFirstTrustNotice = prefs.getBoolean(KEY_PENDING_FIRST_NOTICE, false),
            lastOutcome = prefs.getString(KEY_LAST_OUTCOME, "never_run") ?: "never_run",
            lastDurationMs = prefs.getLong(KEY_LAST_DURATION_MS, 0L),
            lastAttempts = prefs.getInt(KEY_LAST_ATTEMPTS, 0),
        )

        private fun saveLocked(state: WorkspaceTrustCore.PolicyState): Boolean {
            val editor = prefs.edit()
                .putBoolean(KEY_AUTO_ENABLED, state.autoTrustEnabled)
                .putBoolean(KEY_USER_OPT_OUT, state.userOptOut)
                .putBoolean(KEY_EVER_AUTO_TRUSTED, state.everAutoTrusted)
                .putBoolean(KEY_PENDING_FIRST_NOTICE, state.pendingFirstTrustNotice)
                .putString(KEY_LAST_OUTCOME, state.lastOutcome)
                .putLong(KEY_LAST_DURATION_MS, state.lastDurationMs)
                .putInt(KEY_LAST_ATTEMPTS, state.lastAttempts)
            if (state.observedRoot != null) editor.putString(KEY_OBSERVED_ROOT, state.observedRoot)
            else editor.remove(KEY_OBSERVED_ROOT)
            if (state.observedWorkspaceId != null) editor.putString(KEY_OBSERVED_WS_ID, state.observedWorkspaceId)
            else editor.remove(KEY_OBSERVED_WS_ID)
            return editor.commit()
        }

        override fun load(): WorkspaceTrustCore.PolicyState = synchronized(storeLock) { loadLocked() }

        override fun save(state: WorkspaceTrustCore.PolicyState): Boolean =
            synchronized(storeLock) { saveLocked(state) }

        override fun update(transform: (WorkspaceTrustCore.PolicyState) -> WorkspaceTrustCore.PolicyState): WorkspaceTrustCore.PolicyState =
            synchronized(storeLock) {
                val next = transform(loadLocked())
                saveLocked(next)
                next
            }
    }

    private fun storeFor(context: Context): WorkspaceTrustCore.PolicyStore =
        SharedPrefsPolicyStore(context.applicationContext)

    @JvmStatic
    fun isAutoTrustEnabled(context: Context): Boolean = try {
        storeFor(context).load().autoTrustEnabled
    } catch (t: Throwable) {
        Log.w(TAG, "workspace trust pref read failed: ${t.javaClass.simpleName ?: "unknown"}")
        true
    }

    @JvmStatic
    fun setAutoTrustEnabled(context: Context, enabled: Boolean) {
        try {
            storeFor(context).update { cur ->
                if (enabled) WorkspaceTrustCore.reEnableState(cur) else WorkspaceTrustCore.disableAutoTrustState(cur)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "workspace trust pref write failed: ${t.javaClass.simpleName ?: "unknown"}")
        }
    }

    @JvmStatic
    fun isUserOptOut(context: Context): Boolean = try {
        storeFor(context).load().userOptOut
    } catch (_: Throwable) {
        false
    }

    @JvmStatic
    fun consumeFirstTrustNotice(context: Context): Boolean = try {
        var consumed = false
        storeFor(context).update { cur ->
            if (cur.pendingFirstTrustNotice) {
                consumed = true
                cur.copy(pendingFirstTrustNotice = false)
            } else {
                cur
            }
        }
        consumed
    } catch (_: Throwable) {
        false
    }

    @JvmStatic
    fun getLastOutcome(context: Context): String = try {
        storeFor(context).load().lastOutcome
    } catch (_: Throwable) {
        "never_run"
    }

    @JvmStatic
    fun getLastDurationMs(context: Context): Long = try {
        storeFor(context).load().lastDurationMs
    } catch (_: Throwable) {
        0L
    }

    @JvmStatic
    fun ensureDefaultWorkspaceTrusted(
        context: Context,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        return try {
            if (port !in 1..65535 || token.isBlank() || !isEngineAliveSafe(isEngineAlive)) {
                false
            } else {
                val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "workspace")
                ensureDefaultWorkspaceDirReport(
                    dir = dir,
                    port = port,
                    token = token,
                    isEngineAlive = isEngineAlive,
                    budgetMs = OVERALL_BUDGET_MS,
                    policyStore = storeFor(context),
                ).trusted
            }
        } catch (t: Throwable) {
            if (t is InterruptedException || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            Log.w(TAG, "default workspace trust entry failed: ${t.javaClass.simpleName ?: "unknown"}")
            false
        }
    }

    internal fun ensureDefaultWorkspaceDir(
        dir: File,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
        budgetMs: Long = OVERALL_BUDGET_MS,
    ): Boolean {
        return ensureDefaultWorkspaceDirReport(dir, port, token, isEngineAlive, budgetMs, policyStore = null).trusted
    }

    internal fun ensureDefaultWorkspaceDirReport(
        dir: File,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
        budgetMs: Long = OVERALL_BUDGET_MS,
        policyStore: WorkspaceTrustCore.PolicyStore? = null,
    ): WorkspaceTrustCore.TrustReport {
        val store = policyStore ?: WorkspaceTrustCore.InMemoryPolicyStore()
        if (port !in 1..65535 || token.isBlank() || budgetMs <= 0) {
            return WorkspaceTrustCore.TrustReport(
                WorkspaceTrustCore.Outcome.FAILED, false, false, false, false, 0, 0L, budgetMs.coerceAtLeast(0L), "invalid_input",
            )
        }
        fun preflightFailure(detail: String): WorkspaceTrustCore.TrustReport = WorkspaceTrustCore.TrustReport(
            WorkspaceTrustCore.Outcome.FAILED, false, false, false, false, 0, 0L, budgetMs, detail,
        )
        return try {
            if (!isEngineAliveSafe(isEngineAlive)) return preflightFailure("engine_inactive")
            if (Files.isSymbolicLink(dir.toPath())) {
                Log.w(TAG, "default workspace trust skipped: symlink dir")
                return preflightFailure("symlink_dir")
            }
            if (!dir.isDirectory && !dir.mkdirs()) {
                Log.w(TAG, "default workspace trust skipped: mkdir failed")
                return preflightFailure("mkdir_failed")
            }
            synchronized(ioLock) {
                val report = WorkspaceTrustCore.ensureWithPolicy(
                    gatewayFactory = { deadline -> HttpGateway(port, token, isEngineAlive, deadline) },
                    rawDirPath = dir.absolutePath,
                    store = store,
                    isEngineAlive = isEngineAlive,
                    budgetMs = budgetMs,
                    maxAttempts = MAX_ATTEMPTS,
                    logger = { msg -> Log.w(TAG, "workspace trust policy: $msg") },
                )
                Log.i(
                    TAG,
                    "default workspace trust outcome=${report.outcome.wire} elapsedMs=${report.durationMs} " +
                        "attempts=${report.attempts} trusted=${report.trusted} wroteTrust=${report.wroteTrust} " +
                        "detail=${report.detail ?: "-"}",
                )
                report
            }
        } catch (t: Throwable) {
            if (t is InterruptedException || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            Log.w(TAG, "default workspace trust failed: ${t.javaClass.simpleName ?: "unknown"}")
            WorkspaceTrustCore.TrustReport(
                WorkspaceTrustCore.Outcome.FAILED, false, false, false, false, 0, 0L, budgetMs, t.javaClass.simpleName,
            )
        }
    }

    /**
     * 主动撤销默认工作目录信任：先 fail-closed 持久化 userOptOut=true（阻止任何自动重信任），
     * 再调用上游官方 POST /api/v1/workspaces/{id}/untrust 删除上游信任记录。必须在后台线程调用。
     * 返回服务端确认不再信任（或默认工作区不存在）为 true；HTTP/引擎异常为 false，但本地 userOptOut 已保留。
     */
    @JvmStatic
    fun untrustDefaultWorkspace(
        context: Context,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        val startNs = System.nanoTime()
        val dir = try {
            File(context.getExternalFilesDir(null) ?: context.filesDir, "workspace")
        } catch (_: Throwable) {
            File(context.filesDir, "workspace")
        }
        val normalized = WorkspaceTrustCore.normalizeDirPath(dir.absolutePath)
        val store = try { storeFor(context) } catch (_: Throwable) { null }
        try {
            store?.update {
                it.copy(
                    userOptOut = true,
                    everAutoTrusted = true,
                    observedRoot = normalized,
                    lastOutcome = WorkspaceTrustCore.Outcome.REVOKED.wire,
                    lastDurationMs = 0L,
                    lastAttempts = 0,
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "workspace untrust opt-out persist failed: ${t.javaClass.simpleName ?: "unknown"}")
        }

        if (port !in 1..65535 || token.isBlank()) return false
        val deadline = startNs + OVERALL_BUDGET_MS * 1_000_000L
        return try {
            synchronized(ioLock) {
                if (!isEngineAliveSafe(isEngineAlive)) return false
                if (Files.isSymbolicLink(dir.toPath())) return false
                val gateway = HttpGateway(port, token, isEngineAlive, deadline)
                val item = gateway.listWorkspaces().firstOrNull { WorkspaceTrustCore.normalizeDirPath(it.dirPath) == normalized }
                if (item == null) {
                    recordRevokeResult(store, WorkspaceTrustCore.Outcome.REVOKED, startNs, 0)
                    return true
                }
                if (!WorkspaceTrustCore.isSafeWorkspaceId(item.id)) {
                    recordRevokeResult(store, WorkspaceTrustCore.Outcome.FAILED, startNs, 1)
                    return false
                }
                gateway.untrustWorkspace(item.id)
                val stillTrusted = gateway.getTrust(item.id)
                val ok = !stillTrusted
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                recordRevokeResult(
                    store,
                    if (ok) WorkspaceTrustCore.Outcome.REVOKED else WorkspaceTrustCore.Outcome.FAILED,
                    startNs,
                    1,
                )
                Log.i(TAG, "default workspace untrust revoked=$ok elapsedMs=$elapsedMs")
                ok
            }
        } catch (t: Throwable) {
            if (t is InterruptedException || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            try {
                store?.update {
                    it.copy(
                        lastOutcome = WorkspaceTrustCore.Outcome.FAILED.wire,
                        lastDurationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    )
                }
            } catch (_: Throwable) {
            }
            Log.w(TAG, "default workspace untrust failed: ${t.javaClass.simpleName ?: "unknown"}")
            false
        }
    }

    private fun recordRevokeResult(
        store: WorkspaceTrustCore.PolicyStore?,
        outcome: WorkspaceTrustCore.Outcome,
        startNs: Long,
        attempts: Int,
    ) {
        try {
            store?.update {
                it.copy(
                    lastOutcome = outcome.wire,
                    lastDurationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    lastAttempts = attempts,
                )
            }
        } catch (_: Throwable) {
        }
    }

    private class HttpGateway(
        private val port: Int,
        private val token: String,
        private val isEngineAlive: () -> Boolean,
        private val deadlineNanos: Long,
    ) : WorkspaceTrustCore.Gateway {
        override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
            val data = request("GET", "/api/v1/workspaces", null)
            val arr = data.optJSONArray("items") ?: throw IOException("workspaces items missing")
            val out = ArrayList<WorkspaceTrustCore.WorkspaceItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val dirPath = obj.optString("root", "")
                if (id.isNotEmpty() && dirPath.isNotEmpty()) out.add(WorkspaceTrustCore.WorkspaceItem(id, dirPath))
            }
            return out
        }

        override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String): WorkspaceTrustCore.WorkspaceItem {
            val body = JSONObject()
                // 上游 workspaceCreateSchema 的字段名固定为 "root"，值是目录绝对路径字符串（非超级用户含义）
                .put("root", dirPath)
                .put("name", name)
                .put("idempotency_key", idempotencyKey)
            val data = request("POST", "/api/v1/workspaces", body)
            return toItem(data)
        }

        override fun getTrust(workspaceId: String): Boolean {
            val data = request("GET", trustPath(workspaceId), null)
            if (!data.has("trusted")) throw IOException("trusted field missing")
            return data.optBoolean("trusted", false)
        }

        override fun trustWorkspace(workspaceId: String): Boolean {
            val data = request("POST", trustPath(workspaceId), JSONObject())
            if (!data.has("trusted")) throw IOException("trusted field missing")
            return data.optBoolean("trusted", false)
        }

        fun untrustWorkspace(workspaceId: String): Boolean {
            val data = request("POST", workspaceActionPath(workspaceId, "untrust"), JSONObject())
            if (!data.has("trusted")) throw IOException("trusted field missing")
            return data.optBoolean("trusted", false)
        }

        private fun toItem(data: JSONObject): WorkspaceTrustCore.WorkspaceItem {
            val id = data.optString("id", "")
            val dirPath = data.optString("root", "")
            if (id.isEmpty() || dirPath.isEmpty()) throw IOException("workspace id or directory path missing")
            return WorkspaceTrustCore.WorkspaceItem(id, dirPath)
        }

        private fun trustPath(workspaceId: String): String {
            return workspaceActionPath(workspaceId, "trust")
        }

        private fun workspaceActionPath(workspaceId: String, action: String): String {
            if (!WorkspaceTrustCore.isSafeWorkspaceId(workspaceId)) throw IOException("unsafe workspace id")
            return "/api/v1/workspaces/${URLEncoder.encode(workspaceId, "UTF-8")}/$action"
        }

        private fun request(method: String, path: String, body: JSONObject?): JSONObject {
            if (!isEngineAliveSafe(isEngineAlive)) throw WorkspaceTrustCore.EngineInactiveException()
            val budget = remainingMs(deadlineNanos)
            if (budget <= 0) throw WorkspaceTrustCore.BudgetExceededException()
            val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = minOf(CONNECT_TIMEOUT_CAP_MS, budget).coerceAtLeast(100L).toInt()
                connection.readTimeout = minOf(READ_TIMEOUT_CAP_MS, budget).coerceAtLeast(100L).toInt()
                connection.requestMethod = method
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept", "application/json")
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                if (code != 200) {
                    try { connection.errorStream?.close() } catch (_: Throwable) {}
                    throw IOException("HTTP $code")
                }
                val text = connection.inputStream.use { it.readLimited(MAX_RESPONSE_BYTES).toString(Charsets.UTF_8) }
                val envelope = JSONObject(text)
                if (envelope.optInt("code", -1) != 0) {
                    throw IOException("envelope code ${envelope.optInt("code", -1)}")
                }
                return envelope.optJSONObject("data") ?: JSONObject()
            } finally {
                connection.disconnect()
            }
        }

        private fun InputStream.readLimited(limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                if (!isEngineAliveSafe(isEngineAlive)) throw WorkspaceTrustCore.EngineInactiveException()
                if (remainingMs(deadlineNanos) <= 0) throw WorkspaceTrustCore.BudgetExceededException()
                val n = read(buffer)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > limit) throw IOException("response too large")
                out.write(buffer, 0, n)
            }
        }
    }
}
