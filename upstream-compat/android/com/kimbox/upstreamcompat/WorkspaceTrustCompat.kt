package com.kimbox.upstreamcompat

import android.content.Context
import android.content.SharedPreferences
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
        fun untrustWorkspace(workspaceId: String): Boolean = throw IOException("untrust not supported by gateway")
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
        REVOCATION_PENDING("revocation_pending"),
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
        val pendingRevocation: Boolean = false,
        val lastDetail: String? = null,
        // 仅保留用于旧版本落盘键兼容与诊断（reEnableState/revokeIntentState 照常写入、save/load 保留）；
        // 任何 fresh direct、pending-only 或 ensure 决策都绝不读取它，撤销与否只由入口类型与实时 pending/userOptOut 决定。
        val lastRevokeCancelled: Boolean = false,
        // pending 期间 observedRoot / observedWorkspaceId 固定为撤销目标，版本隔离取消后重新提交的同路径请求。
        val revokeRevision: Long = 0L,
    )

    interface PolicyStore {
        fun load(): PolicyState
        fun save(state: PolicyState): Boolean

        /** 读-改-写原子更新；持久化失败必须抛异常（fail-closed），不得返回未落盘的内存新值冒充成功。 */
        fun update(transform: (PolicyState) -> PolicyState): PolicyState {
            val next = transform(load())
            if (!save(next)) throw IOException("policy store save failed")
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
            if (failSave) throw IOException("in-memory policy store failSave=true")
            state = next
            next
        }
    }

    /**
     * 用户显式恢复自动信任的状态变换：清撤销标记，并把 observedRoot 撤销基线置空。
     * 必须重置基线：否则手动恢复后服务端仍 trusted=false 会被旧基线立即误判为“再次撤销”，导致永远无法手动恢复信任。
     */
    fun reEnableState(state: PolicyState): PolicyState =
        state.copy(
            autoTrustEnabled = true,
            userOptOut = false,
            observedRoot = null,
            observedWorkspaceId = null,
            pendingRevocation = false,
            lastRevokeCancelled = true,
            lastDetail = null,
        )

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

    /** 用户显式撤销的状态意图（与单纯关闭自动开关分离）：持久化撤销意图并进入待撤销队列。 */
    fun revokeIntentState(state: PolicyState, normalizedRoot: String?): PolicyState {
        // 用户在存储暂不可用时点重试，不能用内部回退目录替换原来的外部目标。
        val root = if (state.pendingRevocation && state.observedRoot != null) state.observedRoot
            else normalizedRoot ?: state.observedRoot
        return state.copy(
            userOptOut = true,
            pendingRevocation = true,
            revokeRevision = state.revokeRevision + 1,
            lastRevokeCancelled = false,
            everAutoTrusted = true,
            observedRoot = root,
            observedWorkspaceId = state.observedWorkspaceId.takeIf { state.observedRoot == root },
            pendingFirstTrustNotice = false,
        )
    }

    private fun PolicyState.matchesRevoke(intent: PolicyState): Boolean =
        userOptOut && pendingRevocation && revokeRevision == intent.revokeRevision &&
            observedRoot == intent.observedRoot && observedWorkspaceId == intent.observedWorkspaceId

    private class TrustSession(
        val store: PolicyStore,
        val isEngineAlive: () -> Boolean,
        val budgetMs: Long,
        val nanoClock: () -> Long,
        val startNs: Long = nanoClock(),
    ) {
        val safeBudgetMs: Long = budgetMs.coerceAtLeast(0L)
        val deadlineNs: Long = startNs + safeBudgetMs * 1_000_000L

        fun remainingMs(): Long = (deadlineNs - nanoClock()) / 1_000_000L
        fun elapsedMs(): Long = ((nanoClock() - startNs) / 1_000_000L).coerceAtLeast(0L)
        fun alive(): Boolean = try { isEngineAlive() } catch (_: Throwable) { false }

        /** 偏好读取失败必须 fail-closed：返回 null 由调用方中止写入，绝不回退到默认开启的新 PolicyState。 */
        fun loadStoreOrNull(): PolicyState? = try { store.load() } catch (_: Throwable) { null }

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
                store.update {
                    it.copy(
                        lastOutcome = outcome.wire,
                        lastDurationMs = duration,
                        lastAttempts = attempts,
                        lastDetail = detail?.take(120),
                    )
                }
            } catch (_: Throwable) {
                // 诊断字段持久化失败不影响已完成的信任/撤销决策
            }
            return TrustReport(
                outcome, trusted, wroteTrust, createdWorkspace, firstAutoTrust,
                attempts, duration, safeBudgetMs, detail,
            )
        }
    }

    /**
     * 在线执行待撤销任务（调用方须已落盘 userOptOut=true + pendingRevocation=true，或并发撤销已落盘）：
     * - 不检查 autoTrustEnabled（即使关闭自动信任也必须执行用户已提交的撤销）；
     * - 调官方 POST .../untrust 后再 GET .../trust 复核确实为 false 才清 pendingRevocation；
     * - 失败/超时/引擎退出保持 pendingRevocation=true 且绝不落入后续自动信任；结果可通过 outcome/lastOutcome 观察并重试。
     */
    private fun performOnlineRevoke(
        session: TrustSession,
        gatewayFactory: (deadlineNanos: Long) -> Gateway,
        normalized: String,
        intent: PolicyState,
        attemptsAllowed: Int,
        sleeper: (Long) -> Unit,
        logger: (String) -> Unit,
    ): TrustReport {
        if (intent.observedRoot != normalized) {
            return session.finish(Outcome.FAILED, attempts = 0, detail = "revocation_target_unavailable")
        }
        var activeIntent = intent
        val gateway by lazy(LazyThreadSafetyMode.NONE) { gatewayFactory(session.deadlineNs) }
        var lastDetail: String? = null

        for (attempt in 1..attemptsAllowed) {
            if (!session.alive()) {
                return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt - 1, detail = "engine_inactive")
            }
            if (session.remainingMs() <= 0L) {
                return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt - 1, detail = "budget_exceeded")
            }
            val preState = session.loadStoreOrNull()
                ?: return session.finish(Outcome.FAILED, attempts = attempt - 1, detail = "store_read_failed")
            // 用户在此期间手动“开启并恢复信任”（reEnableState 同时清 userOptOut 与 pendingRevocation）则取消本次撤销。
            if (!preState.matchesRevoke(activeIntent)) {
                return session.finish(Outcome.DISABLED, attempts = attempt - 1, detail = "revocation_cancelled")
            }

            try {
                // 撤销只允许操作原有工作区。目标消失、ID 变化或路径歧义时保留待办。
                val item = gateway.listWorkspaces().singleOrNull {
                    normalizeDirPath(it.dirPath) == normalized &&
                        (activeIntent.observedWorkspaceId == null || it.id == activeIntent.observedWorkspaceId)
                } ?: throw IOException("revocation target unavailable")
                if (!isSafeWorkspaceId(item.id)) throw IOException("workspace item invalid")
                // POST untrust 前再次复核意图未被并发恢复取消，且偏好读取未失败。
                val beforeWrite = session.loadStoreOrNull()
                    ?: return session.finish(Outcome.FAILED, attempts = attempt, detail = "store_read_failed_before_untrust")
                if (!beforeWrite.matchesRevoke(activeIntent)) {
                    return session.finish(Outcome.DISABLED, attempts = attempt, detail = "revocation_cancelled")
                }
                if (!session.alive()) {
                    return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                }
                if (session.remainingMs() <= 0L) {
                    return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded_before_untrust")
                }

                var cancelledWhileBinding = false
                val boundIntent = if (activeIntent.observedWorkspaceId == item.id) {
                    activeIntent
                } else {
                    try {
                        session.store.update { cur ->
                            if (!cur.matchesRevoke(activeIntent)) {
                                cancelledWhileBinding = true
                                cur
                            } else {
                                cur.copy(observedWorkspaceId = item.id)
                            }
                        }
                    } catch (t: Throwable) {
                        logger("policy persist failed while binding revoke target: ${t.javaClass.simpleName}")
                        return session.finish(
                            Outcome.FAILED, attempts = attempt, detail = "revoke_target_persist_failed",
                        )
                    }
                    activeIntent.copy(observedWorkspaceId = item.id)
                }
                if (cancelledWhileBinding) {
                    return session.finish(Outcome.DISABLED, attempts = attempt, detail = "revocation_cancelled")
                }
                if (!session.alive()) {
                    return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                }
                if (session.remainingMs() <= 0L) {
                    return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded_before_untrust")
                }
                activeIntent = boundIntent

                gateway.untrustWorkspace(item.id)
                val beforeConfirm = session.loadStoreOrNull()
                    ?: return session.finish(Outcome.FAILED, attempts = attempt, detail = "store_read_failed_before_confirm")
                if (!beforeConfirm.matchesRevoke(boundIntent)) {
                    return session.finish(Outcome.DISABLED, attempts = attempt, detail = "revocation_cancelled")
                }
                if (!session.alive()) {
                    return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                }
                if (session.remainingMs() <= 0L) {
                    return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded_before_confirm")
                }
                val stillTrusted = gateway.getTrust(item.id)
                if (!stillTrusted) {
                    var cancelledDuringConfirm = false
                    try {
                        session.store.update { cur ->
                            if (!cur.matchesRevoke(boundIntent)) {
                                // 撤销/复核在途窗口用户已点“开启并恢复信任”（reEnableState 清 userOptOut 与 pendingRevocation）：
                                // 保持 cur 原样（尤其不得回填 observedRoot 基线，否则下一次 ensure 会把服务端 trusted=false 误判为外部撤销），
                                // 只在本 storeLock 原子块内标记取消，绝不覆盖用户最新意图。
                                cancelledDuringConfirm = true
                                cur
                            } else {
                                cur.copy(
                                    userOptOut = true,
                                    pendingRevocation = false,
                                    everAutoTrusted = true,
                                    observedRoot = normalized,
                                    observedWorkspaceId = item.id,
                                    pendingFirstTrustNotice = false,
                                )
                            }
                        }
                    } catch (t: Throwable) {
                        logger("policy persist failed after untrust confirm: ${t.javaClass.simpleName}")
                        return session.finish(
                            Outcome.FAILED, trusted = false, attempts = attempt,
                            detail = "revoke_confirm_persist_failed",
                        )
                    }
                    if (cancelledDuringConfirm) {
                        return session.finish(
                            Outcome.DISABLED, trusted = false, attempts = attempt,
                            detail = "revocation_cancelled_after_untrust",
                        )
                    }
                    return session.finish(Outcome.REVOKED, trusted = false, attempts = attempt)
                }
                lastDetail = "untrust_unconfirmed"
            } catch (e: EngineInactiveException) {
                return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
            } catch (e: BudgetExceededException) {
                return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
            } catch (t: Throwable) {
                if (t is InterruptedException || Thread.currentThread().isInterrupted) {
                    if (t is InterruptedException) Thread.currentThread().interrupt()
                    return session.finish(Outcome.FAILED, attempts = attempt, detail = "interrupted")
                }
                lastDetail = t.javaClass.simpleName ?: "unknown"
            }

            if (attempt < attemptsAllowed) {
                val backoffOk = sleepWithChecks(400L * attempt, session::alive, session::remainingMs, sleeper)
                if (!backoffOk) {
                    if (!session.alive()) {
                        return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                    }
                    if (session.remainingMs() <= 0L) {
                        return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
                    }
                    return session.finish(Outcome.FAILED, attempts = attempt, detail = "interrupted")
                }
            }
        }

        val budgetOut = session.remainingMs() <= 0L
        return session.finish(
            if (budgetOut) Outcome.BUDGET_EXHAUSTED else Outcome.FAILED,
            attempts = attemptsAllowed,
            detail = lastDetail ?: "untrust_failed",
        )
    }

    /**
     * 显式撤销默认工作区入口（停机与在线共用）：
     * 1. 先原子持久化 userOptOut=true + pendingRevocation=true（不动 autoTrustEnabled，避免与“关闭自动信任开关”混同）；
     *    若持久化本身失败则 fail-closed 返回 FAILED（revocation_persist_failed），不谎称已提交。
     * 2. gatewayFactory == null（引擎停机/token 未就绪）时仅提交持久化意图并返回 REVOCATION_PENDING，留待下次引擎就绪处理；
     *    gatewayFactory != null 时立即在线执行撤销并复核未信任。
     * @param persistIntent 默认 true（调用方尚未落盘意图）；若调用方已在 ioLock 外同步落盘过撤销意图则传 false，
     *    避免在 ioLock 内重放 revokeIntentState 覆盖等待锁期间用户已执行的「开启并恢复信任」取消。
     */
    fun revokeWithPolicy(
        gatewayFactory: ((deadlineNanos: Long) -> Gateway)?,
        rawDirPath: String,
        store: PolicyStore,
        isEngineAlive: () -> Boolean = { true },
        budgetMs: Long = 8_000L,
        maxAttempts: Int = 3,
        nanoClock: () -> Long = System::nanoTime,
        sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
        logger: (String) -> Unit = {},
        persistIntent: Boolean = true,
    ): TrustReport {
        val session = TrustSession(store, isEngineAlive, budgetMs, nanoClock)
        val attemptsAllowed = maxAttempts.coerceAtLeast(1)
        val normalized = try {
            if (rawDirPath.isBlank()) null else normalizeDirPath(rawDirPath)
        } catch (_: Throwable) {
            null
        }
        if (normalized == null || !normalized.startsWith('/') || normalized.length <= 1) {
            return session.finish(Outcome.FAILED, attempts = 0, detail = "invalid_path")
        }

        val intent = if (persistIntent) {
            try {
                store.update { revokeIntentState(it, normalized) }
            } catch (t: Throwable) {
                logger("revoke intent persist failed: ${t.javaClass.simpleName}")
                return session.finish(Outcome.FAILED, attempts = 0, detail = "revocation_persist_failed")
            }
        } else {
            // 调用方已在 ioLock 外持久化过撤销意图；锁内绝不重放 revokeIntentState，避免复活等待锁期间已被用户取消的旧意图。
            val cur = session.loadStoreOrNull()
                ?: return session.finish(Outcome.FAILED, attempts = 0, detail = "store_read_failed")
            if (!cur.userOptOut && !cur.pendingRevocation) {
                return session.finish(Outcome.DISABLED, attempts = 0, detail = "revocation_cancelled")
            }
            if (cur.userOptOut && !cur.pendingRevocation) {
                return session.finish(Outcome.OPTED_OUT, attempts = 0, detail = "already_revoked")
            }
            cur
        }

        if (gatewayFactory == null) {
            return session.finish(Outcome.REVOCATION_PENDING, trusted = false, attempts = 0)
        }
        return performOnlineRevoke(session, gatewayFactory, normalized, intent, attemptsAllowed, sleeper, logger)
    }

    /**
     * 带用户偏好与撤销记忆的受控确保流程（纯 Kotlin，可注入时钟/睡眠器做单测）：
     * - 偏好读取失败一律 fail-closed 不写入；每次写信任前同时复核 autoTrustEnabled 与 userOptOut/pendingRevocation；
     * - 若存在 pendingRevocation，最优先处理撤销（即使 autoTrustEnabled=false 或 userOptOut=true），本轮绝不随后自动信任；
     * - observedRoot 只在该规范化目录被确认 trusted==true 后写入；后续对同一 observedRoot 观察到 HTTP 200 明确 trusted=false
     *   时视为用户/外部撤销，先同步落盘 userOptOut=true 再返回；
     * - 网络异常、HTTP 5xx、预算耗尽、引擎退出均不写 userOptOut（显式撤销/外部撤销除外），也不改 everAutoTrusted。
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
        val session = TrustSession(store, isEngineAlive, budgetMs, nanoClock)
        val attemptsAllowed = maxAttempts.coerceAtLeast(1)

        val normalized = try {
            if (rawDirPath.isBlank()) null else normalizeDirPath(rawDirPath)
        } catch (_: Throwable) {
            null
        }
        if (normalized == null || !normalized.startsWith('/') || normalized.length <= 1) {
            return session.finish(Outcome.FAILED, attempts = 0, detail = "invalid_path")
        }

        val initial = session.loadStoreOrNull()
            ?: return session.finish(Outcome.FAILED, attempts = 0, detail = "store_read_failed")
        if (initial.pendingRevocation) {
            return performOnlineRevoke(session, gatewayFactory, normalized, initial, attemptsAllowed, sleeper, logger)
        }
        if (initial.userOptOut) return session.finish(Outcome.OPTED_OUT, attempts = 0)
        if (!initial.autoTrustEnabled) return session.finish(Outcome.DISABLED, attempts = 0)
        if (session.safeBudgetMs <= 0L || session.remainingMs() <= 0L) {
            return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = 0)
        }
        if (!session.alive()) return session.finish(Outcome.ENGINE_INACTIVE, attempts = 0)

        val gateway by lazy(LazyThreadSafetyMode.NONE) { gatewayFactory(session.deadlineNs) }
        var lastDetail: String? = null

        for (attempt in 1..attemptsAllowed) {
            if (!session.alive()) return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt - 1, detail = "engine_inactive")
            if (session.remainingMs() <= 0L) return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt - 1, detail = "budget_exceeded")
            try {
                val existing = gateway.listWorkspaces().firstOrNull { normalizeDirPath(it.dirPath) == normalized }
                val item = existing ?: gateway.createWorkspace(normalized, WORKSPACE_NAME, idempotencyKey(normalized))
                if (!isSafeWorkspaceId(item.id) || normalizeDirPath(item.dirPath) != normalized) {
                    throw IOException("workspace item invalid")
                }
                val stateMid = session.loadStoreOrNull()
                    ?: return session.finish(Outcome.FAILED, attempts = attempt, detail = "store_read_failed_before_get_trust")
                if (stateMid.pendingRevocation) {
                    // 在途 ensure 期间收到显式撤销意图：本轮不写入，立即转入撤销流程由当前 ioLock 内完成。
                    return performOnlineRevoke(session, gatewayFactory, normalized, stateMid, attemptsAllowed, sleeper, logger)
                }
                if (stateMid.userOptOut) {
                    return session.finish(Outcome.OPTED_OUT, attempts = attempt)
                }
                if (!stateMid.autoTrustEnabled) {
                    return session.finish(Outcome.DISABLED, attempts = attempt, detail = "auto_trust_disabled")
                }

                val trustedNow = gateway.getTrust(item.id)
                val stateAfterRead = session.loadStoreOrNull()
                    ?: return session.finish(Outcome.FAILED, attempts = attempt, detail = "store_read_failed_after_get_trust")
                if (stateAfterRead.pendingRevocation) {
                    return performOnlineRevoke(session, gatewayFactory, normalized, stateAfterRead, attemptsAllowed, sleeper, logger)
                }
                if (stateAfterRead.userOptOut) {
                    return session.finish(
                        Outcome.OPTED_OUT, trusted = trustedNow, createdWorkspace = existing == null,
                        attempts = attempt, detail = "user_opt_out_during_read",
                    )
                }
                // RW 修复：getTrust() 在途期间关闭自动开关也必须阻止随后的 trust POST。
                if (!stateAfterRead.autoTrustEnabled) {
                    return session.finish(
                        Outcome.DISABLED, trusted = trustedNow, wroteTrust = false,
                        createdWorkspace = existing == null, attempts = attempt,
                        detail = "auto_trust_disabled_during_read",
                    )
                }

                if (trustedNow) {
                    if (stateAfterRead.observedRoot != normalized || stateAfterRead.observedWorkspaceId != item.id) {
                        try {
                            session.store.update { cur ->
                                if (!cur.autoTrustEnabled || cur.userOptOut || cur.pendingRevocation) cur
                                else cur.copy(observedRoot = normalized, observedWorkspaceId = item.id)
                            }
                        } catch (_: Throwable) {
                            logger("policy persist failed on adopt")
                        }
                    }
                    return session.finish(
                        Outcome.TRUSTED_EXISTING,
                        trusted = true,
                        wroteTrust = false,
                        createdWorkspace = existing == null,
                        attempts = attempt,
                    )
                }

                if (stateAfterRead.observedRoot == normalized) {
                    // 曾确认信任的同一默认目录现在明确返回 trusted=false：视为用户/外部撤销，先同步持久化撤销再退出。
                    val persisted = try {
                        session.store.update { cur ->
                            if (cur.pendingRevocation || cur.observedRoot != normalized) cur
                            else cur.copy(userOptOut = true)
                        }
                    } catch (_: Throwable) {
                        logger("policy persist failed on opt-out")
                        null
                    }
                    if (persisted?.pendingRevocation == true) {
                        return performOnlineRevoke(session, gatewayFactory, normalized, persisted, attemptsAllowed, sleeper, logger)
                    }
                    if (persisted == null || !persisted.userOptOut) {
                        return session.finish(Outcome.FAILED, attempts = attempt, detail = "opt_out_persist_failed")
                    }
                    return session.finish(
                        Outcome.OPTED_OUT,
                        trusted = false,
                        wroteTrust = false,
                        createdWorkspace = existing == null,
                        attempts = attempt,
                        detail = "external_untrust_detected",
                    )
                }

                if (!session.alive()) {
                    return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                }
                if (session.remainingMs() <= 0L) {
                    return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
                }

                // 紧邻 trust POST 前的最后一次双字段复核：任何关闭开关/撤销或读取异常都不写信任。
                val preWrite = session.loadStoreOrNull()
                    ?: return session.finish(Outcome.FAILED, attempts = attempt, detail = "store_read_failed_before_trust_write")
                if (preWrite.userOptOut || preWrite.pendingRevocation) {
                    return session.finish(Outcome.OPTED_OUT, attempts = attempt, detail = "opt_out_before_write")
                }
                if (!preWrite.autoTrustEnabled) {
                    return session.finish(Outcome.DISABLED, attempts = attempt, detail = "auto_trust_disabled_before_write")
                }

                val posted = gateway.trustWorkspace(item.id)
                val confirmed = gateway.getTrust(item.id)
                if (posted && confirmed) {
                    if (!session.alive()) {
                        return session.finish(Outcome.ENGINE_INACTIVE, trusted = true, wroteTrust = true, attempts = attempt, detail = "engine_inactive")
                    }
                    val postWrite = session.loadStoreOrNull()
                    val policyStillActive = postWrite != null && postWrite.autoTrustEnabled &&
                        !postWrite.userOptOut && !postWrite.pendingRevocation
                    val first = postWrite?.everAutoTrusted == false
                    val saved = try {
                        session.store.update { cur ->
                            if (cur.pendingRevocation) {
                                // 已提交的撤销目标优先，迟到的信任响应不能改写目标。
                                cur
                            } else if (!cur.autoTrustEnabled || cur.userOptOut) {
                                // 写入发生在途期间用户已改偏好：如实记录服务端已信任，但不覆盖撤销/关闭意图、不排首次提示。
                                cur.copy(
                                    everAutoTrusted = true,
                                    observedRoot = normalized,
                                    observedWorkspaceId = item.id,
                                    pendingFirstTrustNotice = false,
                                )
                            } else {
                                cur.copy(
                                    everAutoTrusted = true,
                                    observedRoot = normalized,
                                    observedWorkspaceId = item.id,
                                    pendingFirstTrustNotice = cur.pendingFirstTrustNotice || first,
                                )
                            }
                        }
                    } catch (_: Throwable) {
                        null
                    }

                    if (policyStillActive && saved != null && saved.autoTrustEnabled && !saved.userOptOut && !saved.pendingRevocation) {
                        if (session.remainingMs() <= 0L) {
                            return session.finish(
                                Outcome.BUDGET_EXHAUSTED, trusted = true, wroteTrust = true,
                                createdWorkspace = existing == null, attempts = attempt,
                                detail = "budget_exceeded_after_confirm",
                            )
                        }
                        return session.finish(
                            Outcome.TRUSTED_WROTE,
                            trusted = true,
                            wroteTrust = true,
                            createdWorkspace = existing == null,
                            firstAutoTrust = first,
                            attempts = attempt,
                        )
                    }

                    val changedToDisable = postWrite != null && !postWrite.autoTrustEnabled &&
                        !postWrite.userOptOut && !postWrite.pendingRevocation
                    return session.finish(
                        if (changedToDisable) Outcome.DISABLED else Outcome.OPTED_OUT,
                        trusted = true,
                        wroteTrust = true,
                        createdWorkspace = existing == null,
                        attempts = attempt,
                        detail = "policy_changed_during_trust_write",
                    )
                }
                lastDetail = "trust_unconfirmed"
            } catch (e: EngineInactiveException) {
                return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
            } catch (e: BudgetExceededException) {
                return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
            } catch (t: Throwable) {
                if (t is InterruptedException || Thread.currentThread().isInterrupted) {
                    if (t is InterruptedException) Thread.currentThread().interrupt()
                    return session.finish(Outcome.FAILED, attempts = attempt, detail = "interrupted")
                }
                lastDetail = t.javaClass.simpleName ?: "unknown"
            }

            if (attempt < attemptsAllowed) {
                val backoffOk = sleepWithChecks(400L * attempt, session::alive, session::remainingMs, sleeper)
                if (!backoffOk) {
                    if (!session.alive()) return session.finish(Outcome.ENGINE_INACTIVE, attempts = attempt, detail = "engine_inactive")
                    if (session.remainingMs() <= 0L) return session.finish(Outcome.BUDGET_EXHAUSTED, attempts = attempt, detail = "budget_exceeded")
                    return session.finish(Outcome.FAILED, attempts = attempt, detail = "interrupted")
                }
            }
        }

        val budgetOut = session.remainingMs() <= 0L
        return session.finish(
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
    private const val KEY_REVOKE_REVISION = "workspace_trust.revoke_revision"
    private const val KEY_PENDING_REVOCATION = "workspace_trust.pending_revocation"
    private const val KEY_LAST_DETAIL = "workspace_trust.last_detail"
    private const val KEY_LAST_REVOKE_CANCELLED = "workspace_trust.last_revoke_cancelled"

    private val storeLock = Any()
    private val ioLock = Any()

    /**
     * AOSP SharedPreferencesImpl.commit() 先写进程内 mMap 再落盘，落盘失败返回 false 时内存不回滚。
     * 某 SharedPreferences 实例一旦发生 commit=false，这里记录该实例最后一次已知一致的提交前状态作为恢复基线；
     * poison 期间 load()/ensure 一律 fail-closed（绝不读被污染的 mMap），仅允许后续基于基线的完整状态 commit 成功时解除 poison。
     * 仅由 storeLock 保护，按 SharedPreferences 实例身份键索引。
     */
    private val failedCommitBaseline = java.util.IdentityHashMap<SharedPreferences, WorkspaceTrustCore.PolicyState>()

    private fun isEngineAliveSafe(isEngineAlive: () -> Boolean): Boolean =
        try { isEngineAlive() } catch (_: Throwable) { false }

    private fun remainingMs(deadlineNanos: Long): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L

    private class SharedPrefsPolicyStore(context: Context) : WorkspaceTrustCore.PolicyStore {
        private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        private fun readPrefsLocked(): WorkspaceTrustCore.PolicyState = WorkspaceTrustCore.PolicyState(
            autoTrustEnabled = prefs.getBoolean(KEY_AUTO_ENABLED, true),
            userOptOut = prefs.getBoolean(KEY_USER_OPT_OUT, false),
            everAutoTrusted = prefs.getBoolean(KEY_EVER_AUTO_TRUSTED, false),
            observedRoot = prefs.getString(KEY_OBSERVED_ROOT, null),
            observedWorkspaceId = prefs.getString(KEY_OBSERVED_WS_ID, null),
            pendingFirstTrustNotice = prefs.getBoolean(KEY_PENDING_FIRST_NOTICE, false),
            lastOutcome = prefs.getString(KEY_LAST_OUTCOME, "never_run") ?: "never_run",
            lastDurationMs = prefs.getLong(KEY_LAST_DURATION_MS, 0L),
            lastAttempts = prefs.getInt(KEY_LAST_ATTEMPTS, 0),
            revokeRevision = prefs.getLong(KEY_REVOKE_REVISION, 0L),
            pendingRevocation = prefs.getBoolean(KEY_PENDING_REVOCATION, false),
            lastDetail = prefs.getString(KEY_LAST_DETAIL, null),
            lastRevokeCancelled = prefs.getBoolean(KEY_LAST_REVOKE_CANCELLED, false),
        )

        private fun loadLocked(): WorkspaceTrustCore.PolicyState {
            if (failedCommitBaseline.containsKey(prefs)) {
                throw IOException("workspace trust prefs poisoned by failed commit")
            }
            return readPrefsLocked()
        }

        private fun saveLocked(state: WorkspaceTrustCore.PolicyState): Boolean {
            val editor = prefs.edit()
                .putBoolean(KEY_AUTO_ENABLED, state.autoTrustEnabled)
                .putBoolean(KEY_USER_OPT_OUT, state.userOptOut)
                .putBoolean(KEY_EVER_AUTO_TRUSTED, state.everAutoTrusted)
                .putBoolean(KEY_PENDING_FIRST_NOTICE, state.pendingFirstTrustNotice)
                .putString(KEY_LAST_OUTCOME, state.lastOutcome)
                .putLong(KEY_LAST_DURATION_MS, state.lastDurationMs)
                .putInt(KEY_LAST_ATTEMPTS, state.lastAttempts)
                .putLong(KEY_REVOKE_REVISION, state.revokeRevision)
                .putBoolean(KEY_PENDING_REVOCATION, state.pendingRevocation)
                .putBoolean(KEY_LAST_REVOKE_CANCELLED, state.lastRevokeCancelled)
            if (state.observedRoot != null) editor.putString(KEY_OBSERVED_ROOT, state.observedRoot)
            else editor.remove(KEY_OBSERVED_ROOT)
            if (state.observedWorkspaceId != null) editor.putString(KEY_OBSERVED_WS_ID, state.observedWorkspaceId)
            else editor.remove(KEY_OBSERVED_WS_ID)
            if (state.lastDetail != null) editor.putString(KEY_LAST_DETAIL, state.lastDetail)
            else editor.remove(KEY_LAST_DETAIL)
            return editor.commit()
        }

        override fun load(): WorkspaceTrustCore.PolicyState = synchronized(storeLock) { loadLocked() }

        override fun save(state: WorkspaceTrustCore.PolicyState): Boolean =
            synchronized(storeLock) {
                // 必须在 saveLocked/commit 之前捕获提交前一致基线：AOSP commit=false 后 mMap 已被 state 污染，提交后再读会误存污染值。
                val preCommitBaseline = failedCommitBaseline[prefs] ?: try {
                    readPrefsLocked()
                } catch (_: Throwable) {
                    null
                }
                if (saveLocked(state)) {
                    failedCommitBaseline.remove(prefs)
                    true
                } else {
                    if (preCommitBaseline != null) failedCommitBaseline[prefs] = preCommitBaseline
                    false
                }
            }

        override fun update(transform: (WorkspaceTrustCore.PolicyState) -> WorkspaceTrustCore.PolicyState): WorkspaceTrustCore.PolicyState =
            synchronized(storeLock) {
                // poison 状态下基于最后一次已知一致的基线重试完整状态提交，绝不读取被污染 prefs 内存值。
                val current = failedCommitBaseline[prefs] ?: readPrefsLocked()
                val next = transform(current)
                if (!saveLocked(next)) {
                    failedCommitBaseline[prefs] = current
                    throw IOException("workspace trust prefs commit failed")
                }
                failedCommitBaseline.remove(prefs)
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
        false
    }

    @JvmStatic
    fun setAutoTrustEnabled(context: Context, enabled: Boolean): Boolean = try {
        storeFor(context).update { cur ->
            if (enabled) WorkspaceTrustCore.reEnableState(cur) else WorkspaceTrustCore.disableAutoTrustState(cur)
        }
        true
    } catch (t: Throwable) {
        Log.w(TAG, "workspace trust pref write failed: ${t.javaClass.simpleName ?: "unknown"}")
        false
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

    enum class RevokeUiStatus {
        NONE,
        WAITING_ENGINE,
        FAILED_RETRYABLE,
        CONFIRMED_REVOKED,
    }

    data class TrustUiState(
        val autoTrustEnabled: Boolean,
        val userOptOut: Boolean,
        val pendingRevocation: Boolean,
        val revokeStatus: RevokeUiStatus,
        val lastOutcome: String,
        val lastDetail: String?,
        val lastDurationMs: Long,
    )

    private fun toUiState(s: WorkspaceTrustCore.PolicyState): TrustUiState {
        val status = when {
            s.pendingRevocation && (s.lastOutcome == WorkspaceTrustCore.Outcome.FAILED.wire ||
                s.lastOutcome == WorkspaceTrustCore.Outcome.BUDGET_EXHAUSTED.wire) -> RevokeUiStatus.FAILED_RETRYABLE
            s.pendingRevocation -> RevokeUiStatus.WAITING_ENGINE
            s.userOptOut && (s.lastOutcome == WorkspaceTrustCore.Outcome.REVOKED.wire ||
                s.lastOutcome == WorkspaceTrustCore.Outcome.OPTED_OUT.wire) -> RevokeUiStatus.CONFIRMED_REVOKED
            else -> RevokeUiStatus.NONE
        }
        return TrustUiState(
            autoTrustEnabled = s.autoTrustEnabled,
            userOptOut = s.userOptOut,
            pendingRevocation = s.pendingRevocation,
            revokeStatus = status,
            lastOutcome = s.lastOutcome,
            lastDetail = s.lastDetail,
            lastDurationMs = s.lastDurationMs,
        )
    }

    @JvmStatic
    fun getTrustUiState(context: Context): TrustUiState = try {
        toUiState(storeFor(context).load())
    } catch (t: Throwable) {
        Log.w(TAG, "workspace trust ui state read failed: ${t.javaClass.simpleName ?: "unknown"}")
        TrustUiState(false, false, false, RevokeUiStatus.NONE, "store_unavailable", "store_read_failed", 0L)
    }

    @JvmStatic
    fun isPendingRevocation(context: Context): Boolean = try {
        storeFor(context).load().pendingRevocation
    } catch (_: Throwable) {
        false
    }

    /**
     * 兼容保留原方法签名：在线撤销等价于 revokeDefaultWorkspace(context, port, token, isEngineAlive)。
     */
    @JvmStatic
    fun untrustDefaultWorkspace(
        context: Context,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean = revokeDefaultWorkspace(context, port, token, isEngineAlive)

    /**
     * 统一撤销入口（停机与在线均可用，必须在后台线程调用；停机提交只写 SharedPreferences，不做网络、不等 ioLock）：
     * - fresh direct 契约：每次公开三参在线调用都视为一次全新显式撤销，无条件同步落盘新撤销意图，绝不被旧 re-enable/lastRevokeCancelled 吞掉；
     *   （UI 预落盘后派发的延迟后台 worker 不得调用本方法，必须走 revokePendingWorkspace）
     * - 先持久化 userOptOut=true + pendingRevocation=true（不改变 autoTrustEnabled 开关值本身），立即阻止一切在途自动信任写入；
     * - port/token 无效、引擎不存活或目录为符号链接时按停机路径仅落盘待撤销意图，返回 false（等待引擎就绪时由 ensure 最先处理）；
     * - 在线时在 ioLock 内串行执行 POST /untrust + GET /trust 复核未信任后才清 pendingRevocation 并返回 true；失败保持 pending 可重试并返回 false。
     */
    @JvmStatic
    fun revokeDefaultWorkspace(
        context: Context,
        port: Int?,
        token: String?,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        val dir = try {
            File(context.getExternalFilesDir(null) ?: context.filesDir, "workspace")
        } catch (_: Throwable) {
            File(context.filesDir, "workspace")
        }
        val store = try { storeFor(context) } catch (_: Throwable) { null }
        if (store == null) {
            Log.w(TAG, "default workspace untrust aborted: prefs store unavailable")
            return false
        }
        val onlineReady = port != null && port in 1..65535 && !token.isNullOrBlank() &&
            isEngineAliveSafe(isEngineAlive) && !Files.isSymbolicLink(dir.toPath())

        if (!onlineReady) {
            val report = WorkspaceTrustCore.revokeWithPolicy(
                gatewayFactory = null,
                rawDirPath = dir.absolutePath,
                store = store,
                isEngineAlive = isEngineAlive,
                budgetMs = OVERALL_BUDGET_MS,
                maxAttempts = MAX_ATTEMPTS,
                logger = { msg -> Log.w(TAG, "workspace untrust policy: $msg") },
            )
            Log.i(
                TAG,
                "default workspace untrust submitted offline outcome=${report.outcome.wire} elapsedMs=${report.durationMs}",
            )
            return false
        }

        // fresh direct：每次公开在线调用都在 ioLock 外同步落盘一次新撤销意图，绝不因旧墓碑/旧取消标记跳过。
        // 若在锁内真正执行前用户又手动“开启并恢复信任”，performOnlineRevoke 的 persistIntent=false 分支仍会尊重该最新取消。
        try {
            val normalized = WorkspaceTrustCore.normalizeDirPath(dir.absolutePath)
            store.update { cur -> WorkspaceTrustCore.revokeIntentState(cur, normalized) }
        } catch (t: Throwable) {
            Log.w(TAG, "default workspace untrust intent persist failed: ${t.javaClass.simpleName ?: "unknown"}")
            return false
        }

        val report = try {
            synchronized(ioLock) {
                if (!isEngineAliveSafe(isEngineAlive)) {
                    WorkspaceTrustCore.revokeWithPolicy(
                        gatewayFactory = null,
                        rawDirPath = dir.absolutePath,
                        store = store,
                        isEngineAlive = isEngineAlive,
                        budgetMs = OVERALL_BUDGET_MS,
                        persistIntent = false,
                    )
                } else {
                    val safePort = port ?: return false
                    val safeToken = token ?: return false
                    WorkspaceTrustCore.revokeWithPolicy(
                        gatewayFactory = { deadline -> HttpGateway(safePort, safeToken, isEngineAlive, deadline) },
                        rawDirPath = dir.absolutePath,
                        store = store,
                        isEngineAlive = isEngineAlive,
                        budgetMs = OVERALL_BUDGET_MS,
                        maxAttempts = MAX_ATTEMPTS,
                        logger = { msg -> Log.w(TAG, "workspace untrust policy: $msg") },
                        persistIntent = false,
                    )
                }
            }
        } catch (t: Throwable) {
            if (t is InterruptedException || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            Log.w(TAG, "default workspace untrust failed: ${t.javaClass.simpleName ?: "unknown"}")
            return false
        }
        Log.i(
            TAG,
            "default workspace untrust online outcome=${report.outcome.wire} elapsedMs=${report.durationMs} attempts=${report.attempts}",
        )
        return report.outcome == WorkspaceTrustCore.Outcome.REVOKED && !report.trusted
    }

    /**
     * pending-only 撤销入口（仅供 UI/服务已预落盘撤销意图的后台 worker 调用，不是 fresh direct 入口）：
     * - 只处理调用时仍存在的 pendingRevocation=true；若 pendingRevocation=false 立即返回 false，0 HTTP、0 prefs 写入、绝不创建或重建撤销意图；
     * - 引擎离线/未就绪时同样 0 HTTP、0 prefs 写入，保留 pendingRevocation=true 供下次引擎就绪由 ensure 或后续 pending-only worker 继续处理；
     * - 在线进入 ioLock 后以 persistIntent=false 执行官方 POST /untrust 并 GET 复核 trusted=false；
     * - 等待 ioLock 期间或撤销在途期间用户执行“开启并恢复信任”，立即取消本次撤销（0 untrust），且绝不覆盖最新恢复状态。
     */
    @JvmStatic
    fun revokePendingWorkspace(
        context: Context,
        port: Int?,
        token: String?,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        val store = try { storeFor(context) } catch (_: Throwable) { return false }
        val initial = try { store.load() } catch (t: Throwable) {
            Log.w(TAG, "pending workspace untrust pref read failed: ${t.javaClass.simpleName ?: "unknown"}")
            return false
        }
        if (!initial.pendingRevocation) return false

        val dir = try {
            File(context.getExternalFilesDir(null) ?: context.filesDir, "workspace")
        } catch (_: Throwable) {
            File(context.filesDir, "workspace")
        }
        val onlineReady = port != null && port in 1..65535 && !token.isNullOrBlank() &&
            isEngineAliveSafe(isEngineAlive) && !Files.isSymbolicLink(dir.toPath())
        if (!onlineReady) {
            Log.i(TAG, "pending workspace untrust deferred: engine offline or dir invalid")
            return false
        }

        val report = try {
            synchronized(ioLock) {
                if (!isEngineAliveSafe(isEngineAlive)) {
                    null
                } else {
                    val safePort = port ?: return false
                    val safeToken = token ?: return false
                    WorkspaceTrustCore.revokeWithPolicy(
                        gatewayFactory = { deadline -> HttpGateway(safePort, safeToken, isEngineAlive, deadline) },
                        rawDirPath = dir.absolutePath,
                        store = store,
                        isEngineAlive = isEngineAlive,
                        budgetMs = OVERALL_BUDGET_MS,
                        maxAttempts = MAX_ATTEMPTS,
                        logger = { msg -> Log.w(TAG, "workspace untrust policy: $msg") },
                        persistIntent = false,
                    )
                }
            }
        } catch (t: Throwable) {
            if (t is InterruptedException || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            Log.w(TAG, "pending workspace untrust failed: ${t.javaClass.simpleName ?: "unknown"}")
            null
        } ?: return false
        Log.i(
            TAG,
            "pending workspace untrust outcome=${report.outcome.wire} elapsedMs=${report.durationMs} attempts=${report.attempts}",
        )
        return report.outcome == WorkspaceTrustCore.Outcome.REVOKED && !report.trusted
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

        private fun readTrusted(data: JSONObject): Boolean =
            data.opt("trusted") as? Boolean ?: throw IOException("trusted must be a boolean")

        override fun getTrust(workspaceId: String): Boolean {
            val data = request("GET", trustPath(workspaceId), null)
            return readTrusted(data)
        }

        override fun trustWorkspace(workspaceId: String): Boolean {
            val data = request("POST", trustPath(workspaceId), JSONObject())
            return readTrusted(data)
        }

        override fun untrustWorkspace(workspaceId: String): Boolean {
            val data = request("POST", workspaceActionPath(workspaceId, "untrust"), JSONObject())
            return readTrusted(data)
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
