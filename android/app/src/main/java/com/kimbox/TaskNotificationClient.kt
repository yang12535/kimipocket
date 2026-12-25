package com.kimbox

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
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
    private val restExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "task-notify-rest").apply { isDaemon = true }
    }

    private val connectionLock = Any()
    private var retryPending = false
    private var socket: WebSocket? = null
    private var retryMs = initialRetryMs
    private var closed = false
    private var generation = 0L
    private var activeRestCall: Call? = null
    private val lastInboundNs = AtomicLong(System.nanoTime())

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
            return
        }
        val current = synchronized(connectionLock) {
            if (closed) return
            retryPending = false
            socket?.cancel()
            socket = null
            activeRestCall?.let { runCatching { it.cancel() } }
            activeRestCall = null
            ++generation
        }
        lastInboundNs.set(System.nanoTime())
        try {
            val token = tokenProvider()
            val next = client.newWebSocket(Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer $token")
                .build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (closed || current != generation) {
                        webSocket.cancel()
                        return
                    }
                    diag("ws_open gen=$current")
                    lastInboundNs.set(System.nanoTime())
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
                if (change != "created" && change != "updated") return
                val session = event.optJSONObject("session") ?: return
                val result = observeSessionJson(session) ?: return
                notifyIfAppropriate(result.first, result.second)
            }
        }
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

    private fun reconcileFromRest(current: Long) {
        val call = restClient.newCall(
            Request.Builder()
                .url(sessionsUrl)
                .header("Authorization", "Bearer ${tokenProvider()}")
                .build()
        )
        synchronized(connectionLock) {
            if (closed || current != generation) return
            activeRestCall?.let { runCatching { it.cancel() } }
            activeRestCall = call
        }
        val beforeRequest = tracker.revision()
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return
                val body = resp.body?.string() ?: return
                if (body.length > 4 * 1024 * 1024) return
                val json = JSONObject(body)
                if (json.optInt("code", -1) != 0) return
                val items = json.optJSONObject("data")?.optJSONArray("items") ?: return
                diag("rest_snapshot items=${items.length()}")
                for (i in 0 until items.length()) {
                    if (closed || current != generation) return
                    val item = items.optJSONObject(i) ?: continue
                    val (id, mainActive, outcome) = sessionState(item) ?: continue
                    val notified = tracker.reconcile(id, mainActive, outcome, beforeRequest) ?: continue
                    notifyIfAppropriate(id, notified)
                }
            }
        } catch (_: Exception) {
            // REST 快照失败时仍依赖实时 WS 事件；异常细节不入日志以防携带 token。
        } finally {
            synchronized(connectionLock) {
                if (activeRestCall === call) activeRestCall = null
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

    private fun retry(current: Long) = synchronized(connectionLock) {
        if (closed || current != generation || retryPending) return@synchronized
        retryPending = true
        try {
            executor.schedule({
                synchronized(connectionLock) { retryPending = false }
                connect()
            }, retryMs, TimeUnit.MILLISECONDS)
            retryMs = (retryMs * 2).coerceAtMost(maxRetryMs)
        } catch (_: RejectedExecutionException) {}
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

    override fun close() {
        synchronized(connectionLock) {
            if (closed) return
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
    }
}
