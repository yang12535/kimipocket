package com.kimbox

import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TaskNotificationClientTest {
    private val servers = mutableListOf<MockWebServer>()
    private val clients = mutableListOf<TaskNotificationClient>()
    private val timerExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()

    @After fun tearDown() {
        timerExecutor.shutdownNow()
        clients.forEach { it.close() }
        clients.clear()
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private class Harness(
        val server: MockWebServer,
        val restBodies: java.util.concurrent.atomic.AtomicReference<String>,
        val wsFactory: (Int) -> WebSocketListener,
        val openCount: AtomicInteger,
        val restCount: AtomicInteger,
        val serverSockets: LinkedBlockingQueue<WebSocket>,
    )

    private fun startHarness(wsFactory: (Int) -> WebSocketListener): Harness {
        val server = MockWebServer()
        val restBodies = java.util.concurrent.atomic.AtomicReference(envelope("""{"items":[],"total":0}"""))
        val openCount = AtomicInteger()
        val restCount = AtomicInteger()
        val sockets = LinkedBlockingQueue<WebSocket>()
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/v1/sessions")) {
                    restCount.incrementAndGet()
                    return MockResponse().setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(restBodies.get())
                }
                val idx = openCount.incrementAndGet()
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    private val inner = wsFactory(idx)
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        sockets.offer(webSocket)
                        inner.onOpen(webSocket, response)
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        inner.onMessage(webSocket, text)
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        inner.onClosing(webSocket, code, reason)
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        inner.onClosed(webSocket, code, reason)
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                        inner.onFailure(webSocket, t, response)
                    }
                })
            }
        }
        server.dispatcher = dispatcher
        server.start()
        servers.add(server)
        return Harness(server, restBodies, wsFactory, openCount, restCount, sockets)
    }

    private fun newClient(
        h: Harness,
        visible: AtomicBoolean = AtomicBoolean(false),
        notifications: LinkedBlockingQueue<Pair<String, String>> = LinkedBlockingQueue(),
        initialRetryMs: Long = 100L,
        stableResetMs: Long = 60_000L,
        heartbeatTimeoutMs: Long = 25_000L,
        watchdogPeriodMs: Long = 5_000L,
    ): TaskNotificationClient {
        val port = h.server.port
        val c = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:$port/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:$port/api/v1/sessions?page_size=100",
            tokenProvider = { "test-token-123" },
            isEngineAlive = { true },
            isAppVisible = { visible.get() },
            onFinished = { id, outcome -> notifications.offer(id to outcome) },
            initialRetryMs = initialRetryMs,
            maxRetryMs = 2_000L,
            stableResetMs = stableResetMs,
            heartbeatTimeoutMs = heartbeatTimeoutMs,
            watchdogPeriodMs = watchdogPeriodMs,
        )
        clients.add(c)
        c.start()
        return c
    }

    private fun envelope(dataJson: String): String =
        """{"code":0,"msg":"success","data":$dataJson,"request_id":"req-1"}"""

    private fun sessionFrame(id: String, activity: String, outcome: String? = null, change: String = "updated", archived: Boolean = false): String {
        val session = JSONObject()
            .put("id", id)
            .put("activity", activity)
            .put("archived", archived)
        if (outcome != null) session.put("last_turn_outcome", outcome)
        return JSONObject()
            .put("type", "session")
            .put("change", change)
            .put("session", session)
            .put("event_created_at", "2026-12-24T16:00:00.000Z")
            .toString()
    }

    private fun awaitTrue(timeoutMs: Long = 5000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(25)
        }
        return cond()
    }

    @Test fun payloadlessPingReceivesPongOverRealWebSocket() {
        val replies = LinkedBlockingQueue<String>()
        val h = startHarness { _ ->
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    webSocket.send("""{"type":"ping"}""")
                    webSocket.send("""{"type":"ping","payload":{"nonce":7}}""")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    replies.offer(text)
                }
            }
        }
        newClient(h)
        val r1 = replies.poll(4, TimeUnit.SECONDS)
        val r2 = replies.poll(4, TimeUnit.SECONDS)
        assertNotNull(r1); assertNotNull(r2)
        assertEquals("pong", JSONObject(r1!!).getString("type"))
        assertEquals("pong", JSONObject(r2!!).getString("type"))
    }

    @Test fun real2110SessionFramesNotifyOnceAndRespectForegroundSuppression() {
        val notifications = LinkedBlockingQueue<Pair<String, String>>()
        val visible = AtomicBoolean(false)
        val h = startHarness { _ ->
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    val frames = listOf(
                        sessionFrame("session_old", "idle", "completed", change = "created"),
                        sessionFrame("session_a", "turn"),
                        sessionFrame("session_a", "idle", "completed"),
                        sessionFrame("session_a", "idle", "completed"), // 重复帧不重复提醒
                        sessionFrame("session_b", "turn"),
                        sessionFrame("session_b", "idle", "interrupted"), // 取消不提醒
                        sessionFrame("session_c", "turn"),
                        sessionFrame("session_c", "background", "failed"), // 主 turn 失败即提醒
                        sessionFrame("session_c", "idle", "failed"), // 后续 background→idle 不重复
                        sessionFrame("session_d", "turn"),
                        sessionFrame("session_d", "idle", "completed", change = "archived"), // 归档事件不提醒
                    )
                    timerExecutor.schedule({ frames.forEach { webSocket.send(it) } }, 150, TimeUnit.MILLISECONDS)
                }
            }
        }
        newClient(h, visible = visible, notifications = notifications)

        assertEquals("session_a" to "completed", notifications.poll(4, TimeUnit.SECONDS))
        assertEquals("session_c" to "failed", notifications.poll(2, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertTrue("unexpected extra notifications: ${notifications.toList()}", notifications.isEmpty())

        // 前台可见时抑制提醒
        visible.set(true)
        val fgFrames = sessionFrame("session_fg", "turn")
        val fgClose = sessionFrame("session_fg", "idle", "completed")
        val h2sock = h.serverSockets.take()
        h2sock.send(fgFrames)
        h2sock.send(fgClose)
        Thread.sleep(400)
        assertTrue("foreground turn must not notify: ${notifications.toList()}", notifications.isEmpty())

        // 回到后台再跑一轮新任务：正常提醒
        visible.set(false)
        h2sock.send(sessionFrame("session_bg2", "turn"))
        h2sock.send(sessionFrame("session_bg2", "idle", "completed"))
        assertEquals("session_bg2" to "completed", notifications.poll(3, TimeUnit.SECONDS))
    }

    @Test fun disconnectDuringTurnRecoversCompletionViaRestSnapshotAndSkipsOldHistory() {
        val notifications = LinkedBlockingQueue<Pair<String, String>>()
        lateinit var h: Harness
        h = startHarness { idx ->
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    if (idx == 1) {
                        // 连接 1 建立后先把 s_new 标为 turn 活跃，然后断开连接模拟掉线
                        timerExecutor.schedule({
                            h.restBodies.set(envelope("""{"items":[{"id":"s_new","activity":"idle","last_turn_outcome":"completed"}],"total":1}"""))
                            webSocket.close(1000, "drop")
                        }, 300, TimeUnit.MILLISECONDS)
                    }
                }
            }
        }
        h.restBodies.set(envelope("""{"items":[{"id":"s_old","activity":"idle","last_turn_outcome":"completed"},{"id":"s_new","activity":"idle"}],"total":2}"""))
        newClient(h, initialRetryMs = 100L, notifications = notifications)

        assertTrue("initial rest snapshot fetched", awaitTrue(3000) { h.restCount.get() >= 1 && h.openCount.get() >= 1 })
        val s = h.serverSockets.take()
        s.send(sessionFrame("s_new", "turn"))
        // 连接 1 在 300ms 时关闭并更新 REST 快照，重连后 reconcile 应补发 s_new 完成提醒；
        // 而从未在活跃期出现过的历史 s_old 即使 snapshot 有 completed 也不提醒。
        assertEquals("s_new" to "completed", notifications.poll(6, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertNull(notifications.poll())
        assertTrue(h.restCount.get() >= 2)
    }

    @Test fun flappingReconnectsGrowBackoffWithoutOnOpenResetAndResetAfterStableWindow() {
        val h = startHarness { idx ->
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    if (idx <= 3) webSocket.close(1001, "flap $idx")
                }
            }
        }
        val client = newClient(h, initialRetryMs = 60L, stableResetMs = 800L)
        assertTrue("expected at least 4 opens", awaitTrue(8000) { h.openCount.get() >= 4 })
        assertTrue("backoff must grow (>=240ms), got ${client.backoffMsSnapshot()}", client.backoffMsSnapshot() >= 240L)
        assertTrue("stable window should eventually reset backoff", awaitTrue(4000) { client.backoffMsSnapshot() == 60L })
    }

    @Test fun silentServerTriggersHeartbeatWatchdogReconnect() {
        val h = startHarness { _ ->
            object : WebSocketListener() { /* 从不下发 ping，模拟静默假死 */ }
        }
        val client = newClient(h, initialRetryMs = 50L, heartbeatTimeoutMs = 500L, watchdogPeriodMs = 80L)
        assertTrue("expected reconnect after silence", awaitTrue(6000) { h.openCount.get() >= 2 })
        assertTrue(awaitTrue(3000) { client.hasActiveSocket() })
    }

    @Test fun hungRestSnapshotDoesNotBlockHeartbeatWatchdogOrReconnect() {
        val h = startHarness { _ ->
            object : WebSocketListener() { /* WS 正常打开但不下发任何帧（静默） */ }
        }
        // REST 永远接受连接但不回任何字节（模拟引擎 accept 后停摆），验证它不会占死心跳/重连 executor。
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/v1/sessions")) {
                    h.restCount.incrementAndGet()
                    return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE)
                }
                val idx = h.openCount.incrementAndGet()
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        h.serverSockets.offer(webSocket)
                    }
                })
            }
        }
        newClient(h, initialRetryMs = 50L, heartbeatTimeoutMs = 500L, watchdogPeriodMs = 80L)
        assertTrue("initial hung REST attempted", awaitTrue(3000) { h.restCount.get() >= 1 })
        assertTrue("watchdog must still reconnect repeatedly despite hung REST, openCount=${h.openCount.get()}",
            awaitTrue(6000) { h.openCount.get() >= 3 })
        assertTrue("later reconnects must still attempt fresh REST snapshots",
            awaitTrue(3000) { h.restCount.get() >= 2 })
    }
}
