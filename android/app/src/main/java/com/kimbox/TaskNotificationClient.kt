package com.kimbox

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 任务完成通知协议客户端（纯 JVM 依赖：OkHttp + org.json，可在本地单测用 MockWebServer 跑真实 WS/REST）。
 *
 * 适配内置 KCC 2.11.0（同时兼容旧 2.4.1 帧的 ping/payload 兜底）：
 * - 心跳：服务端每 10s 下发扁平 {"type":"ping"}（无 payload），客户端回 {"type":"pong"}。
 *   2.11.0 的 WsConnectionV1 对任意带字符串 type 的 JSON 帧先刷新 lastInboundAt 再判断是否命令，
 *   pong 不在 COMMAND_TYPES 中所以不需要 request_id，也不会触发 1008 关闭。
 * - 全局事件：连接建立后无需 subscribe / client_hello 即收到扁平帧：
 *   {"type":"session","change":"created|updated|...","session":{"id":..., "activity":"idle|turn|background",
 *   "last_turn_outcome":"completed|failed|interrupted", ...},"event_created_at":...}
 * - REST 快照：GET /api/v1/sessions?page_size=100 → data.items[]（字段同 session 对象），用于断线重连补偿。
 */
class TaskNotificationClient(
    private val wsUrl: String,
    private val sessionsUrl: String,
    private val tokenProvider: () -> String,
    private val isEngineAlive: () -> Boolean,
    private val isAppVisible: () -> Boolean,
    private val onFinished: (sessionId: String, outcome: String) -> Unit,
    private val tracker: CompletionTracker = CompletionTracker(),
    private val initialRetryMs: Long = 1_000L,
    private val maxRetryMs: Long = 30_000L,
    private val stableResetMs: Long = 60_000L,
    private val heartbeatTimeoutMs: Long = 25_000L,
    private val watchdogPeriodMs: Long = 5_000L,
    private val onDiagnostic: (String) -> Unit = {},
    private val onActiveMainTurnsChanged: (activeIds: Set<String>) -> Unit = {},
    private val onWsConnectionChanged: (connected: Boolean) -> Unit = {},
    private val onRestSnapshotApplied: (itemCount: Int, totalCount: Int) -> Unit = { _, _ -> },
    private val restMaxAttempts: Int = 3,
    private val restRetryBackoffMs: Long = 2_000L,
) : Closeable {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    // WS 需 readTimeout=0 保长连；REST 用独立超时上限（总调用 ≤8s、单次 read ≤5s）且跑在独立线程池，
    // 防止引擎 accept 后停摆把共享单线程 executor 永久占死（那会连带卡死心跳 watchdog 与重连）。
    private val restClient: OkHttpClient = client.newBuilder()
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val restExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "task-notify-rest").apply { isDaemon = true }
    }

    private val connectionLock = Any()
    private var retryPending = false
    private var socket: WebSocket? = null
    private var retryMs = initialRetryMs
    @Volatile private var closed = false
    @Volatile private var generation = 0L
    private var activeRestCall: Call? = null
    private val lastInboundNs = AtomicLong(System.nanoTime())

    // 独立于 CompletionTracker 的活跃主 turn 集合：绝不因 512 条历史淘汰而丢活跃会话。
    // activeRevisions 用于防止请求发出后到达的 WS 状态被慢 REST 快照覆盖；非活跃项可清理。
    private val activeTurnsLock = Any()
    private val activeMainTurnIds = LinkedHashSet<String>()
    private val activeRevisions = LinkedHashMap<String, Long>()
    private var activityCounter = 0L
    // 由 connectionLock 统一保护（与 generation 同一临界区），加 @Volatile 保证无锁反射/诊断读取可见。
    @Volatile private var wsConnectedReported = false

    fun start() {
        submit { connect() }
        try {
            executor.scheduleWithFixedDelay({
                if (!closed) watchdogTick()
            }, watchdogPeriodMs, watchdogPeriodMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {}
    }

    private fun watchdogTick() {
        val current: Long
        val activeSocket: WebSocket?
        synchronized(connectionLock) {
            if (closed) return
            current = generation
            activeSocket = socket
        }
        if (activeSocket == null) return
        val idleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastInboundNs.get())
        if (idleMs >= heartbeatTimeoutMs) {
            // 静默超期：主动断开并走带退避的重连；重连去重由 retryPending 保证只排一次。
            diag("heartbeat_timeout idleMs=$idleMs")
            try { activeSocket.cancel() } catch (_: Throwable) {}
            retry(current)
        }
    }

    private fun connect() {
        if (closed || !isEngineAlive()) {
            diag("connect_skipped closed=$closed alive=${!closed && isEngineAlive()}")
            notifyConnectionChanged(false)
            return
        }
        var oldSocket: WebSocket? = null
        var oldRest: Call? = null
        var connEmit: ConnectionEmit? = null
        val current = synchronized(connectionLock) {
            if (closed) return
            retryPending = false
            oldSocket = socket
            socket = null
            oldRest = activeRestCall
            activeRestCall = null
            connEmit = updateConnectionLocked(false)
            ++generation
        }
        deliverConnection(connEmit)
        oldRest?.let { runCatching { it.cancel() } }
        oldSocket?.let { runCatching { it.cancel() } }
        lastInboundNs.set(System.nanoTime())
        try {
            val token = tokenProvider()
            val next = client.newWebSocket(Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer $token")
                .build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val openEmit = synchronized(connectionLock) {
                        if (closed || current != generation) null else updateConnectionLocked(true)
                    }
                    if (openEmit == null) {
                        webSocket.cancel()
                        return
                    }
                    diag("ws_open gen=$current")
                    lastInboundNs.set(System.nanoTime())
                    deliverConnection(openEmit)
                    // 退避只在连接稳定存活满 stableResetMs 后清零；onOpen 本身不无条件清零。
                    submitAfter(stableResetMs) {
                        if (!closed && current == generation) {
                            synchronized(connectionLock) { retryMs = initialRetryMs }
                        }
                    }
                    submitRest { reconcileFromRest(current) }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (closed || current != generation) return
                    lastInboundNs.set(System.nanoTime())
                    handleFrame(text) { reply -> webSocket.send(reply) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    diag("ws_closing code=$code reason=$reason")
                    try { webSocket.close(code, null) } catch (_: Throwable) {}
                    retry(current)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    diag("ws_failure ${t.javaClass.simpleName} http=${response?.code}")
                    retry(current)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    diag("ws_closed code=$code reason=$reason")
                    retry(current)
                }
            })
            synchronized(connectionLock) {
                if (closed || current != generation) next.cancel() else socket = next
            }
        } catch (_: Exception) {
            retry(current)
        }
    }

    internal fun handleFrame(text: String, reply: (String) -> Unit) {
        if (text.length > 256 * 1024) return
        val event = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        when (event.optString("type")) {
            "ping" -> reply(JSONObject().put("type", "pong").toString())
            "session" -> {
                val change = event.optString("change")
                val session = event.optJSONObject("session") ?: return
                if (change == "created" || change == "updated" || change == "archived" || change == "deleted") {
                    updateActiveFromJson(session, change, fromRest = false, beforeRequest = 0L)
                }
                if (change != "created" && change != "updated") return
                val result = observeSessionJson(session) ?: return
                notifyIfAppropriate(result.first, result.second)
            }
        }
    }

    private fun updateActiveFromJson(item: JSONObject, change: String, fromRest: Boolean, beforeRequest: Long) {
        val id = item.optString("id", "")
        if (!CompletionTracker.validSessionId(id)) return
        val archived = item.optBoolean("archived", false) || change == "archived" || change == "deleted"
        val mainActive = !archived && if (item.has("activity")) item.optString("activity") == "turn"
            else item.optBoolean("main_turn_active", false)
        val emit: Triple<Long, Set<String>, Set<String>>? = synchronized(activeTurnsLock) {
            if (fromRest) {
                val rev = activeRevisions[id]
                if (rev != null && rev > beforeRequest) return@synchronized null
            }
            val newRev = if (fromRest) beforeRequest else activityCounter + 1
            if (!fromRest) activityCounter = newRev
            activeRevisions[id] = newRev
            val changed = if (mainActive) activeMainTurnIds.add(id) else activeMainTurnIds.remove(id)
            if (activeRevisions.size > 4096) {
                val it = activeRevisions.entries.iterator()
                while (it.hasNext() && activeRevisions.size > 4096) {
                    val entry = it.next()
                    if (entry.key !in activeMainTurnIds) it.remove()
                }
            }
            if (changed || !fromRest) {
                Triple(GLOBAL_CALLBACK_SEQ.incrementAndGet(), activeMainTurnIds.toSet(), if (mainActive) setOf(id) else emptySet())
            } else null
        }
        if (emit != null) emitActiveMainTurns(emit.second, emit.first, emit.third)
    }

    /** 从 2.11.0 session JSON 提取 (id, mainTurnActive, outcomeReason)，非法/归档条目返回 null */
    private fun sessionState(item: JSONObject): Triple<String, Boolean, String?>? {
        if (item.optBoolean("archived", false)) return null
        val id = item.optString("id", "")
        if (!CompletionTracker.validSessionId(id)) return null
        val activity = item.optString("activity", "")
        val mainActive = if (item.has("activity")) activity == "turn"
            else item.optBoolean("main_turn_active", false) // 兼容旧 2.4.1 REST 快照字段
        val outcomeKey = if (item.has("last_turn_outcome")) "last_turn_outcome" else "last_turn_reason"
        val outcome = if (item.isNull(outcomeKey)) null else item.optString(outcomeKey).ifBlank { null }
        return Triple(id, mainActive, outcome)
    }

    private fun observeSessionJson(item: JSONObject): Pair<String, String>? {
        val (id, mainActive, outcome) = sessionState(item) ?: return null
        return tracker.observe(id, mainActive, outcome)?.let { id to it }
    }

    private class RestBatchApply(
        val activeSnapshot: Set<String>?,
        val activeSeq: Long,
        val confirmedByRest: Set<String>,
        val snapshotSeq: Long,
    )

    /** 原子应用一页 REST 活跃状态并在同一把锁内分配后续回调序列，锁外再投递。 */
    private fun applyRestBatch(items: JSONArray, total: Int, beforeActiveRequest: Long): RestBatchApply {
        synchronized(activeTurnsLock) {
            val seenIds = HashSet<String>()
            val confirmedByRest = HashSet<String>()
            var changed = false
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val id = item.optString("id", "")
                if (!CompletionTracker.validSessionId(id)) continue
                seenIds.add(id)
                val rev = activeRevisions[id]
                if (rev != null && rev > beforeActiveRequest) continue
                val archived = item.optBoolean("archived", false)
                val mainActive = !archived && if (item.has("activity")) item.optString("activity") == "turn"
                    else item.optBoolean("main_turn_active", false)
                activeRevisions[id] = beforeActiveRequest
                if (if (mainActive) activeMainTurnIds.add(id) else activeMainTurnIds.remove(id)) changed = true
                if (mainActive) confirmedByRest.add(id)
            }
            if (total <= items.length()) {
                val stale = activeMainTurnIds.filter { id ->
                    id !in seenIds && (activeRevisions[id] ?: 0L) <= beforeActiveRequest
                }
                if (stale.isNotEmpty()) {
                    stale.forEach { id ->
                        activeMainTurnIds.remove(id)
                        activeRevisions.remove(id)
                    }
                    changed = true
                }
            }
            if (activeRevisions.size > 4096) {
                val it = activeRevisions.entries.iterator()
                while (it.hasNext() && activeRevisions.size > 4096) {
                    val entry = it.next()
                    if (entry.key !in activeMainTurnIds) it.remove()
                }
            }
            val activeSeq = GLOBAL_CALLBACK_SEQ.incrementAndGet()
            val snapshotSeq = GLOBAL_CALLBACK_SEQ.incrementAndGet()
            // 重连会清空控制器的确认集合。分页时即使成员没变，也要重发本页明确活跃的 ID，
            // 未出现在本页的旧成员继续受重连宽限约束。
            val confirmedOnPage = confirmedByRest.toSet()
            val emit = changed || (total > items.length() && confirmedOnPage.isNotEmpty())
            return RestBatchApply(if (emit) activeMainTurnIds.toSet() else null, activeSeq, confirmedOnPage, snapshotSeq)
        }
    }

    private fun reconcileFromRest(current: Long, attempt: Int = 1) {
        val ok = fetchSnapshotOnce(current, attempt)
        if (!ok && !closed && current == generation && attempt < restMaxAttempts.coerceAtLeast(1)) {
            diag("rest_retry_scheduled nextAttempt=${attempt + 1}")
            try {
                restExecutor.schedule(
                    { reconcileFromRest(current, attempt + 1) },
                    restRetryBackoffMs.coerceAtLeast(1L),
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: RejectedExecutionException) {}
        }
    }

    private fun fetchSnapshotOnce(current: Long, attempt: Int): Boolean {
        var call: Call? = null
        try {
            val token = tokenProvider()
            if (token.isBlank()) {
                diag("rest_token_missing attempt=$attempt")
                return false
            }
            val newCall = restClient.newCall(
                Request.Builder()
                    .url(sessionsUrl)
                    .header("Authorization", "Bearer $token")
                    .build()
            )
            synchronized(connectionLock) {
                if (closed || current != generation) return false
                activeRestCall?.let { runCatching { it.cancel() } }
                activeRestCall = newCall
                call = newCall
            }
            val beforeRequest = tracker.revision()
            val beforeActiveRequest = synchronized(activeTurnsLock) { activityCounter }
            newCall.execute().use { resp ->
                if (!resp.isSuccessful) {
                    diag("rest_http_error code=${resp.code} attempt=$attempt")
                    return false
                }
                val body = resp.body?.string() ?: return false
                if (body.length > 4 * 1024 * 1024) return false
                val json = JSONObject(body)
                if (json.optInt("code", -1) != 0) return false
                val data = json.optJSONObject("data") ?: return false
                val items = data.optJSONArray("items") ?: return false
                val total = data.optInt("total", items.length())
                if (!isRestGenerationCurrent(current)) return false
                val batch = applyRestBatch(items, total, beforeActiveRequest)
                if (!isRestGenerationCurrent(current)) return false
                if (batch.activeSnapshot != null) {
                    emitActiveMainTurns(batch.activeSnapshot, batch.activeSeq, batch.confirmedByRest)
                }
                if (!isRestGenerationCurrent(current)) return false
                emitRestSnapshotApplied(items.length(), total, batch.snapshotSeq)
                diag("rest_snapshot items=${items.length()} total=$total")
                for (i in 0 until items.length()) {
                    if (closed || current != generation) return false
                    val item = items.optJSONObject(i) ?: continue
                    val (sid, mainActive, outcome) = sessionState(item) ?: continue
                    val notified = tracker.reconcile(sid, mainActive, outcome, beforeRequest) ?: continue
                    notifyIfAppropriate(sid, notified)
                }
                return true
            }
        } catch (e: Exception) {
            // token 读取/请求构造/执行异常只跳过本次补偿并走有界重试，保留 WS 长连；只记错误类型，不记消息防携带 token。
            if (!closed && current == generation) diag("rest_error type=${e.javaClass.simpleName} attempt=$attempt")
            return false
        } finally {
            synchronized(connectionLock) {
                val c = call
                if (c != null && activeRestCall === c) activeRestCall = null
            }
        }
    }

    private fun submitRest(task: () -> Unit) {
        if (closed) return
        try {
            restExecutor.execute { if (!closed) task() }
        } catch (_: RejectedExecutionException) {}
    }

    private fun notifyIfAppropriate(id: String, outcome: String) {
        if (closed || isAppVisible()) return
        try {
            onFinished(id, outcome)
        } catch (_: Throwable) {}
    }

    private fun retry(current: Long) {
        var cancelledRest: Call? = null
        var connEmit: ConnectionEmit? = null
        synchronized(connectionLock) {
            if (closed || current != generation || retryPending) return
            retryPending = true
            // WS 断线进入重连退避即作废本代 REST：递增代际、摘除并取消在途调用，
            // 防止断线前发出的慢 REST 在断线中或重连后返回时被当成当前连接证据。
            ++generation
            cancelledRest = activeRestCall
            activeRestCall = null
            socket = null
            // 连接 false 状态迁移与 seq 分配必须在 connectionLock 内与断线代际原子确定，
            // 绝不能放到锁外 cancel() 之后（否则新 onOpen(true) 会被旧 retry 迟到 false 覆盖）。
            connEmit = updateConnectionLocked(false)
            try {
                executor.schedule({
                    synchronized(connectionLock) { retryPending = false }
                    connect()
                }, retryMs, TimeUnit.MILLISECONDS)
                retryMs = (retryMs * 2).coerceAtMost(maxRetryMs)
            } catch (_: RejectedExecutionException) {
                // 已迁移到断线状态，即使排程失败也照常投递已分配的 false 事件。
            }
        }
        deliverConnection(connEmit)
        cancelledRest?.let { runCatching { it.cancel() } }
    }

    private fun isRestGenerationCurrent(current: Long): Boolean = synchronized(connectionLock) {
        !closed && current == generation
    }

    private fun submit(task: () -> Unit) {
        if (!closed) try {
            executor.execute { if (!closed) task() }
        } catch (_: RejectedExecutionException) {}
    }

    private fun submitAfter(delayMs: Long, task: () -> Unit) {
        if (!closed) try {
            executor.schedule({ if (!closed) task() }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {}
    }

    internal fun backoffMsSnapshot(): Long = synchronized(connectionLock) { retryMs }
    internal fun hasActiveSocket(): Boolean = synchronized(connectionLock) { socket != null }

    private fun diag(msg: String) {
        try { onDiagnostic(msg) } catch (_: Throwable) {}
    }

    private fun invokeOrdered(seq: Long, confirmedIds: Set<String>?, block: () -> Unit) {
        val prevSeq = WakeCallbackContext.sequence.get()
        val prevIds = WakeCallbackContext.confirmedIds.get()
        WakeCallbackContext.sequence.set(seq)
        WakeCallbackContext.confirmedIds.set(confirmedIds)
        try {
            block()
        } catch (_: Throwable) {
        } finally {
            if (prevSeq == null) WakeCallbackContext.sequence.remove() else WakeCallbackContext.sequence.set(prevSeq)
            if (prevIds == null) WakeCallbackContext.confirmedIds.remove() else WakeCallbackContext.confirmedIds.set(prevIds)
        }
    }

    private fun emitActiveMainTurns(snapshot: Set<String>, seq: Long, confirmedIds: Set<String>) {
        invokeOrdered(seq, confirmedIds) { onActiveMainTurnsChanged(snapshot) }
    }

    private fun emitRestSnapshotApplied(itemCount: Int, totalCount: Int, seq: Long) {
        invokeOrdered(seq, null) { onRestSnapshotApplied(itemCount, totalCount) }
    }

    private class ConnectionEmit(val seq: Long, val connected: Boolean)

    /** 调用方必须持有 connectionLock；不在内部再拿 activeTurnsLock，也不调用外部回调。 */
    private fun updateConnectionLocked(connected: Boolean): ConnectionEmit? {
        if (wsConnectedReported == connected) return null
        wsConnectedReported = connected
        return ConnectionEmit(GLOBAL_CALLBACK_SEQ.incrementAndGet(), connected)
    }

    private fun deliverConnection(emit: ConnectionEmit?) {
        if (emit != null) {
            invokeOrdered(emit.seq, null) { onWsConnectionChanged(emit.connected) }
        }
    }

    private fun notifyConnectionChanged(connected: Boolean) {
        val emit = synchronized(connectionLock) { updateConnectionLocked(connected) }
        deliverConnection(emit)
    }

    override fun close() {
        var connEmit: ConnectionEmit? = null
        synchronized(connectionLock) {
            if (closed) return
            connEmit = updateConnectionLocked(false)
            closed = true
            ++generation
            socket?.cancel()
            socket = null
            activeRestCall?.let { runCatching { it.cancel() } }
            activeRestCall = null
        }
        executor.shutdownNow()
        restExecutor.shutdownNow()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        val closeEmit = synchronized(activeTurnsLock) {
            val nonEmpty = activeMainTurnIds.isNotEmpty()
            activeMainTurnIds.clear()
            activeRevisions.clear()
            if (nonEmpty) GLOBAL_CALLBACK_SEQ.incrementAndGet() to true else null
        }
        if (closeEmit != null) emitActiveMainTurns(emptySet(), closeEmit.first, emptySet())
        deliverConnection(connEmit)
    }

    companion object {
        private val GLOBAL_CALLBACK_SEQ = AtomicLong(0L)
    }
}
