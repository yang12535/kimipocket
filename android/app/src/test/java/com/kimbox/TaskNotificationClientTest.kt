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
import java.util.concurrent.atomic.AtomicLong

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
        tokenProvider: () -> String = { "test-token-123" },
        onDiagnostic: (String) -> Unit = {},
        onActiveMainTurnsChanged: (Set<String>) -> Unit = {},
        onWsConnectionChanged: (Boolean) -> Unit = {},
        onRestSnapshotApplied: (Int, Int) -> Unit = { _, _ -> },
    ): TaskNotificationClient {
        val port = h.server.port
        val c = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:$port/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:$port/api/v1/sessions?page_size=100",
            tokenProvider = tokenProvider,
            isEngineAlive = { true },
            isAppVisible = { visible.get() },
            onFinished = { id, outcome -> notifications.offer(id to outcome) },
            initialRetryMs = initialRetryMs,
            maxRetryMs = 2_000L,
            stableResetMs = stableResetMs,
            heartbeatTimeoutMs = heartbeatTimeoutMs,
            watchdogPeriodMs = watchdogPeriodMs,
            onDiagnostic = onDiagnostic,
            onActiveMainTurnsChanged = onActiveMainTurnsChanged,
            onWsConnectionChanged = onWsConnectionChanged,
            onRestSnapshotApplied = onRestSnapshotApplied,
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

    private class ManualScheduler(private val clockMs: AtomicLong) : EngineWakeLockController.Scheduler {
        private class Handle : EngineWakeLockController.ScheduledTask {
            @Volatile var cancelled = false
            override fun cancel() { cancelled = true }
        }

        private class Entry(
            val dueAt: Long,
            val order: Long,
            val handle: Handle,
            val action: () -> Unit,
        )

        private val entries = mutableListOf<Entry>()
        private var nextOrder = 0L

        override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
            val handle = Handle()
            synchronized(entries) {
                entries.add(Entry(clockMs.get() + delayMs.coerceAtLeast(0L), nextOrder++, handle, task))
            }
            return handle
        }

        fun advanceBy(deltaMs: Long) {
            val target = clockMs.get() + deltaMs
            while (true) {
                val due = synchronized(entries) {
                    entries.removeAll { it.handle.cancelled }
                    val next = entries.filter { it.dueAt <= target }
                        .minWithOrNull(compareBy<Entry> { it.dueAt }.thenBy { it.order })
                        ?: return@synchronized null
                    entries.remove(next)
                    next.handle.cancelled = true
                    next
                } ?: break
                clockMs.set(due.dueAt)
                due.action()
            }
            clockMs.set(target)
        }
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

    @Test fun tokenReadFailureDuringRestIsContainedAndPreservesHealthyWs() {
        val h = startHarness { _ ->
            object : WebSocketListener() { /* WS 正常打开且保持长连 */ }
        }
        val tokenCalls = AtomicInteger()
        val uncaught = LinkedBlockingQueue<Throwable>()
        val diags = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t.name == "task-notify-rest") uncaught.offer(e) else oldHandler?.uncaughtException(t, e)
        }
        try {
            val client = newClient(
                h,
                initialRetryMs = 50L,
                heartbeatTimeoutMs = 10_000L,
                watchdogPeriodMs = 500L,
                tokenProvider = {
                    // 第 1 次供 WS 握手使用成功；第 2 次供 onOpen 后 REST 快照读取时模拟 token 文件消失
                    if (tokenCalls.incrementAndGet() >= 2) {
                        throw java.io.FileNotFoundException("synthetic server.token secret-content")
                    }
                    "fake"
                },
                onDiagnostic = { diags.offer(it) },
            )
            assertTrue("REST token read must actually run and fail",
                awaitTrue(3000) { tokenCalls.get() >= 2 })
            assertTrue("token failure must be reported by type only",
                awaitTrue(3000) { diags.any { it.contains("FileNotFoundException") } })
            Thread.sleep(500)
            assertNull("REST token exception must never escape to uncaught handler", uncaught.poll())
            assertTrue("healthy WebSocket must stay connected after REST failure", client.hasActiveSocket())
            assertEquals("WS must not be disconnected/reconnected by REST failure", 1, h.openCount.get())
            assertTrue("diagnostic logs must never contain token/file secret",
                diags.none { it.contains("synthetic") || it.contains("secret-content") })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(oldHandler)
        }
    }

    private fun bareClient(
        notifications: LinkedBlockingQueue<Pair<String, String>> = LinkedBlockingQueue(),
        onActive: (Set<String>) -> Unit = {},
    ) = TaskNotificationClient(
        wsUrl = "ws://127.0.0.1:1/api/v1/ws",
        sessionsUrl = "http://127.0.0.1:1/api/v1/sessions?page_size=100",
        tokenProvider = { "t" },
        isEngineAlive = { false },
        isAppVisible = { false },
        onFinished = { id, outcome -> notifications.offer(id to outcome) },
        onActiveMainTurnsChanged = onActive,
    )

    private fun frameJson(rawSession: String, change: String = "updated"): String =
        """{"type":"session","change":"$change","session":$rawSession}"""

    @Test fun activeMainTurnSetHandlesCompatArchiveChangeAndInvalidIds() {
        val emitted = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        val notifications = LinkedBlockingQueue<Pair<String, String>>()
        val client = bareClient(notifications, onActive = { emitted.add(it) })
        try {
            client.handleFrame(sessionFrame("s_a", "turn")) {}
            client.handleFrame(sessionFrame("s_a", "turn")) {}
            assertEquals("duplicate active frame never changes active set membership", setOf("s_a"), emitted.last())
            assertEquals(setOf("s_a"), emitted.last())

            client.handleFrame(frameJson("""{"id":"legacy_b","main_turn_active":true}""")) {}
            assertEquals(setOf("s_a", "legacy_b"), emitted.last())
            client.handleFrame(frameJson("""{"id":"legacy_b","main_turn_active":false}""")) {}
            assertEquals(setOf("s_a"), emitted.last())

            client.handleFrame(sessionFrame("s_bg", "turn")) {}
            client.handleFrame(sessionFrame("s_bg", "background")) {}
            assertFalse("s_bg" in emitted.last())
            assertEquals(setOf("s_a"), emitted.last())

            client.handleFrame(sessionFrame("s_arch", "turn")) {}
            assertTrue("s_arch" in emitted.last())
            client.handleFrame(sessionFrame("s_arch", "idle", "completed", archived = true)) {}
            assertFalse("archived=true must clear active main turn", "s_arch" in emitted.last())
            assertNull("archived session must never emit completion notification", notifications.poll(200, TimeUnit.MILLISECONDS))

            client.handleFrame(sessionFrame("s_chg_arch", "turn")) {}
            assertTrue("s_chg_arch" in emitted.last())
            client.handleFrame(frameJson("""{"id":"s_chg_arch","activity":"turn"}""", change = "archived")) {}
            assertFalse("change=archived must clear active main turn even if flag omitted", "s_chg_arch" in emitted.last())

            val beforeInvalid = emitted.toList()
            client.handleFrame(frameJson("""{"id":"../bad","activity":"turn"}""")) {}
            client.handleFrame(frameJson("""{"id":"","activity":"turn"}""")) {}
            assertEquals(beforeInvalid, emitted)
        } finally {
            client.close()
        }
    }

    @Test fun activeMainTurnSetNotEvictedBy512CompletionHistory() {
        val latest = java.util.concurrent.atomic.AtomicReference<Set<String>>(emptySet())
        val client = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:1/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:1/api/v1/sessions?page_size=100",
            tokenProvider = { "t" },
            isEngineAlive = { false },
            isAppVisible = { true },
            onFinished = { _, _ -> },
            onActiveMainTurnsChanged = { latest.set(it) },
        )
        try {
            client.handleFrame(sessionFrame("long_turn", "turn")) {}
            assertEquals(setOf("long_turn"), latest.get())
            for (i in 1..600) {
                client.handleFrame(sessionFrame("hist_$i", "turn")) {}
                client.handleFrame(sessionFrame("hist_$i", "idle", "completed")) {}
            }
            assertEquals("512-capped notification history must never evict an active turn", setOf("long_turn"), latest.get())
        } finally {
            client.close()
        }
    }

    @Test fun staleRestSnapshotDoesNotOverwriteNewerWsActiveTurnAndReportsIncompleteTotal() {
        val server = MockWebServer()
        servers.add(server)
        val restArrived = java.util.concurrent.CountDownLatch(1)
        val releaseRest = java.util.concurrent.CountDownLatch(1)
        val restBody = java.util.concurrent.atomic.AtomicReference(
            envelope("""{"items":[{"id":"s_race","activity":"idle"}],"total":150}""")
        )
        val wsSockets = LinkedBlockingQueue<WebSocket>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().startsWith("/api/v1/sessions")) {
                    restArrived.countDown()
                    releaseRest.await(6, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(restBody.get())
                }
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        wsSockets.offer(webSocket)
                    }
                })
            }
        }
        server.start()

        val activeRef = java.util.concurrent.atomic.AtomicReference<Set<String>>(emptySet())
        val snapshots = LinkedBlockingQueue<Pair<Int, Int>>()
        val notifications = LinkedBlockingQueue<Pair<String, String>>()
        val c = newClient(
            h = Harness(server, restBody, { object : WebSocketListener() {} }, AtomicInteger(), AtomicInteger(), wsSockets),
            notifications = notifications,
            onActiveMainTurnsChanged = { activeRef.set(it) },
            onRestSnapshotApplied = { itemCount, total -> snapshots.offer(itemCount to total) },
        )
        // newClient 内部 start() 连接的是 h.server 的 dispatcher；此处 h.server 已 start，直接使用同一实例。
        assertTrue(restArrived.await(4, TimeUnit.SECONDS))
        val ws = wsSockets.poll(4, TimeUnit.SECONDS)
        assertNotNull(ws)
        ws!!.send(sessionFrame("s_race", "turn"))
        assertTrue("WS turn must become active before REST snapshot returns",
            awaitTrue(3_000L) { activeRef.get().contains("s_race") })

        // 请求发出后才完成的旧快照把 s_race 报成 idle，revision 守卫必须阻止它覆盖更新的 WS turn 状态。
        restBody.set(envelope("""{"items":[{"id":"s_race","activity":"idle","last_turn_outcome":"completed"}],"total":150}"""))
        releaseRest.countDown()
        assertEquals("incomplete total must reach controller for bounded fail-safe policy", 1 to 150, snapshots.poll(4, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertTrue("stale idle snapshot must not clear newer WS active turn", activeRef.get().contains("s_race"))
        assertTrue("stale snapshot must not emit spurious completion", notifications.isEmpty())
    }

    @Test fun latchForcedCrossThreadOutOfOrderConnectionAndActiveCallbacksAreRejectedByController() {
        val pool = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-wl-sched").apply { isDaemon = true }
        }
        val lockHandle = object : EngineWakeLockController.WakeLockHandle {
            @Volatile override var isHeld: Boolean = false
            override fun acquire(timeoutMs: Long) { isHeld = true }
            override fun release() { isHeld = false }
        }
        val controller = EngineWakeLockController(
            lockHandle = lockHandle,
            clock = { System.nanoTime() / 1_000_000L },
            scheduler = object : EngineWakeLockController.Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
                    val f = pool.schedule({ task() }, delayMs, TimeUnit.MILLISECONDS)
                    return EngineWakeLockController.ScheduledTask { f.cancel(false) }
                }
            },
        )
        val staleConnInCallback = java.util.concurrent.CountDownLatch(1)
        val releaseStaleConn = java.util.concurrent.CountDownLatch(1)
        val staleActiveInCallback = java.util.concurrent.CountDownLatch(1)
        val releaseStaleActive = java.util.concurrent.CountDownLatch(1)
        val client = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:1/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:1/api/v1/sessions?page_size=100",
            tokenProvider = { "t" },
            isEngineAlive = { false },
            isAppVisible = { true },
            onFinished = { _, _ -> },
            onWsConnectionChanged = { ok ->
                if (!ok && Thread.currentThread().name == "test-stale-conn") {
                    staleConnInCallback.countDown()
                    releaseStaleConn.await(4, TimeUnit.SECONDS)
                }
                if (ok) controller.onWsConnected() else controller.onWsDisconnected()
            },
            onActiveMainTurnsChanged = { ids ->
                if (ids.isNotEmpty() && Thread.currentThread().name == "test-stale-active") {
                    staleActiveInCallback.countDown()
                    releaseStaleActive.await(4, TimeUnit.SECONDS)
                }
                controller.onActiveTurnsChanged(ids)
            },
        )
        val notifyConn = TaskNotificationClient::class.java.getDeclaredMethod(
            "notifyConnectionChanged", Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val updateActive = TaskNotificationClient::class.java.getDeclaredMethod(
            "updateActiveFromJson", JSONObject::class.java, String::class.java,
            Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType
        ).apply { isAccessible = true }
        try {
            notifyConn.invoke(client, true)
            assertTrue(controller.snapshot().wsConnected)

            val tFalse = Thread({ notifyConn.invoke(client, false) }, "test-stale-conn").apply { start() }
            assertTrue(staleConnInCallback.await(2, TimeUnit.SECONDS))
            notifyConn.invoke(client, true)
            releaseStaleConn.countDown()
            tFalse.join(3_000)
            assertTrue("late stale disconnect callback must not regress controller wsConnected", controller.snapshot().wsConnected)

            client.handleFrame(sessionFrame("m1", "turn")) {}
            client.handleFrame(sessionFrame("m1", "idle")) {}
            assertEquals(0, controller.snapshot().activeTurnCount)
            val tActive = Thread({
                updateActive.invoke(client, JSONObject().put("id", "m1").put("activity", "turn"), "rest", true, 2L)
            }, "test-stale-active").apply { start() }
            assertTrue(staleActiveInCallback.await(2, TimeUnit.SECONDS))
            client.handleFrame(sessionFrame("m1", "idle")) {}
            releaseStaleActive.countDown()
            tActive.join(3_000)
            assertEquals("late stale active callback must not resurrect phantom turn", 0, controller.snapshot().activeTurnCount)
        } finally {
            client.close()
            controller.close()
            pool.shutdownNow()
        }
    }

    @Test fun randomizedMultiThreadCallbackStressControllerMatchesClientActiveAndConnectionState() {
        val pool = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-wl-stress-sched").apply { isDaemon = true }
        }
        val lockHandle = object : EngineWakeLockController.WakeLockHandle {
            @Volatile override var isHeld: Boolean = false
            override fun acquire(timeoutMs: Long) { isHeld = true }
            override fun release() { isHeld = false }
        }
        val controller = EngineWakeLockController(
            lockHandle = lockHandle,
            clock = { System.nanoTime() / 1_000_000L },
            scheduler = object : EngineWakeLockController.Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
                    val f = pool.schedule({ task() }, delayMs, TimeUnit.MILLISECONDS)
                    return EngineWakeLockController.ScheduledTask { f.cancel(false) }
                }
            },
            turnGraceMs = 80L,
            disconnectGraceMs = 120L,
        )
        val client = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:1/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:1/api/v1/sessions?page_size=100",
            tokenProvider = { "t" },
            isEngineAlive = { false },
            isAppVisible = { true },
            onFinished = { _, _ -> },
            onWsConnectionChanged = { ok ->
                Thread.sleep(kotlin.random.Random.nextLong(0, 4))
                if (ok) controller.onWsConnected() else controller.onWsDisconnected()
            },
            onActiveMainTurnsChanged = { ids ->
                Thread.sleep(kotlin.random.Random.nextLong(0, 4))
                controller.onActiveTurnsChanged(ids)
            },
        )
        val notifyConn = TaskNotificationClient::class.java.getDeclaredMethod(
            "notifyConnectionChanged", Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }
        try {
            repeat(30) { round ->
                val threads = (0 until 4).map { idx ->
                    Thread {
                        repeat(20) { k ->
                            val ok = (k + idx + round) % 2 == 0
                            notifyConn.invoke(client, ok)
                            val sid = "st_${(k + idx) % 3}"
                            client.handleFrame(sessionFrame(sid, if ((k + idx) % 3 == 0) "turn" else "idle")) {}
                        }
                    }.apply { start() }
                }
                threads.forEach { it.join(5_000) }

                // 收敛到已知真实状态：先清掉随机帧可能留下的其他活跃会话，再置 s_final 活跃。
                for (sid in listOf("st_0", "st_1", "st_2", "s_final")) {
                    client.handleFrame(sessionFrame(sid, "idle")) {}
                }
                notifyConn.invoke(client, true)
                client.handleFrame(sessionFrame("s_final", "turn")) {}
                assertTrue("round $round: controller wsConnected must match client connected", controller.snapshot().wsConnected)
                assertEquals("round $round: active set size mismatch", 1, controller.snapshot().activeTurnCount)
                assertTrue("round $round: active turn must hold lock after concurrent races", controller.snapshot().isHolding)

                // 收敛到全 idle：活跃计数立即归零且控制器不得有幻影 active。
                client.handleFrame(sessionFrame("s_final", "idle")) {}
                assertEquals("round $round: phantom active after WS idle", 0, controller.snapshot().activeTurnCount)
            }
        } finally {
            client.close()
            controller.close()
            pool.shutdownNow()
        }
    }

    @Test fun persistentReconnectRestHttp500ReleasesLockWithinBoundedWindowAndRetriesAreBounded() {
        val server = MockWebServer()
        servers.add(server)
        val restHits = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().startsWith("/api/v1/sessions")) {
                    val n = restHits.incrementAndGet()
                    return if (n == 1) {
                        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                            .setBody("""{"code":0,"data":{"items":[{"id":"p500","activity":"turn"}],"total":1}}""")
                    } else {
                        MockResponse().setResponseCode(500).setBody("boom")
                    }
                }
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {})
            }
        }
        server.start()
        val pool = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-p500-sched").apply { isDaemon = true }
        }
        val lockHandle = object : EngineWakeLockController.WakeLockHandle {
            @Volatile override var isHeld: Boolean = false
            override fun acquire(timeoutMs: Long) { isHeld = true }
            override fun release() { isHeld = false }
        }
        val controller = EngineWakeLockController(
            lockHandle = lockHandle,
            clock = { System.nanoTime() / 1_000_000L },
            scheduler = object : EngineWakeLockController.Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
                    val f = pool.schedule({ task() }, delayMs, TimeUnit.MILLISECONDS)
                    return EngineWakeLockController.ScheduledTask { f.cancel(false) }
                }
            },
            disconnectGraceMs = 600L,
            activeSafetyMaxMs = 800L,
        )
        val port = server.port
        val client = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:$port/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:$port/api/v1/sessions?page_size=100",
            tokenProvider = { "tok" },
            isEngineAlive = { true },
            isAppVisible = { true },
            onFinished = { _, _ -> },
            initialRetryMs = 80L,
            maxRetryMs = 160L,
            heartbeatTimeoutMs = 10_000L,
            watchdogPeriodMs = 500L,
            onActiveMainTurnsChanged = { controller.onActiveTurnsChanged(it) },
            onWsConnectionChanged = { if (it) controller.onWsConnected() else controller.onWsDisconnected() },
            onRestSnapshotApplied = { n, t -> controller.onRestSnapshotApplied(n, t) },
            restMaxAttempts = 3,
            restRetryBackoffMs = 100L,
        )
        try {
            client.start()
            assertTrue("initial active turn confirmed and holding", awaitTrue(4_000L) {
                restHits.get() >= 1 && controller.snapshot().liveActiveHold && lockHandle.isHeld
            })
            val socketField = TaskNotificationClient::class.java.getDeclaredField("socket").apply { isAccessible = true }
            (socketField.get(client) as? WebSocket)?.cancel()

            assertTrue("persistent failure must release lock within bounded window", awaitTrue(5_000L) {
                restHits.get() >= 2 && !lockHandle.isHeld
            })
            Thread.sleep(800L) // 等满所有有界重试（每次 backoff 100ms）完成
            val settledHits = restHits.get()
            assertTrue("bounded retries must have run (hits=$settledHits)", settledHits >= 2)
            assertTrue("retries must be bounded (no unbounded HTTP storm), hits=$settledHits", settledHits <= 6)
            Thread.sleep(1_200L) // 超过多个 safety tick 仍不得复活
            assertFalse("lock must stay released after retries exhausted and safety windows pass", lockHandle.isHeld)
            assertEquals("no further REST attempts after bounded retries exhausted", settledHits, restHits.get())
        } finally {
            client.close()
            controller.close()
            pool.shutdownNow()
        }
    }

    @Test fun uncancellableAndCancelledLateRestResponsesFromOldGenerationEmitNothing() {
        val server = MockWebServer()
        servers.add(server)
        val restHits = AtomicInteger()
        val slowRestArrived = java.util.concurrent.CountDownLatch(1)
        val releaseSlowRest = java.util.concurrent.CountDownLatch(1)
        val body200 = """{"code":0,"data":{"items":[{"id":"s_old","activity":"turn"}],"total":1}}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = restHits.incrementAndGet()
                if (n == 1) {
                    return MockResponse().setResponseCode(200).setBody(body200)
                }
                slowRestArrived.countDown()
                releaseSlowRest.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody(body200)
            }
        }
        server.start()
        val activeEmits = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        val snapEmits = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:${server.port}/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:${server.port}/api/v1/sessions?page_size=100",
            tokenProvider = { "tok" },
            isEngineAlive = { false },
            isAppVisible = { false },
            onFinished = { _, _ -> },
            initialRetryMs = 60_000L,
            maxRetryMs = 60_000L,
            onActiveMainTurnsChanged = { activeEmits.add(it) },
            onRestSnapshotApplied = { n, t -> snapEmits.add("$n/$t") },
        )
        try {
            val fetch = TaskNotificationClient::class.java.getDeclaredMethod(
                "fetchSnapshotOnce", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val retry = TaskNotificationClient::class.java.getDeclaredMethod(
                "retry", Long::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val genField = TaskNotificationClient::class.java.getDeclaredField("generation").apply { isAccessible = true }

            val gen0 = genField.getLong(client)
            assertEquals(true, fetch.invoke(client, gen0, 1))
            assertTrue("baseline current-generation REST must apply", activeEmits.isNotEmpty())
            activeEmits.clear()
            snapEmits.clear()

            // 在途慢 REST：retry（断线重试路径）取消 activeRestCall 并递增代际，同时服务端仍尝试放行响应。
            val slowThread = Thread {
                fetch.invoke(client, gen0, 1)
            }
            slowThread.start()
            assertTrue(slowRestArrived.await(3, TimeUnit.SECONDS))
            retry.invoke(client, gen0)
            assertTrue(genField.getLong(client) > gen0)
            releaseSlowRest.countDown()
            slowThread.join(4_000)
            assertFalse(slowThread.isAlive)

            // 即便直接强制用旧代 current 再取一次 200 响应，代际守卫也必须拒绝应用与回调。
            assertEquals(false, fetch.invoke(client, gen0, 1))
            Thread.sleep(300L)
            assertTrue("旧代慢响应不得投递 active 回调: $activeEmits", activeEmits.isEmpty())
            assertTrue("旧代慢响应不得投递 REST 确认回调: $snapEmits", snapEmits.isEmpty())
        } finally {
            releaseSlowRest.countDown()
            client.close()
        }
    }

    @Test fun retryAndDisconnectRaceDuringInFlightRestKeepsLockBoundedAndClosePreventsRevival() {
        val server = MockWebServer()
        servers.add(server)
        val restHits = AtomicInteger()
        val rest1Arrived = java.util.concurrent.CountDownLatch(1)
        val releaseRest1 = java.util.concurrent.CountDownLatch(1)
        val sockets = LinkedBlockingQueue<WebSocket>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().startsWith("/api/v1/sessions")) {
                    val n = restHits.incrementAndGet()
                    if (n == 1) {
                        rest1Arrived.countDown()
                        releaseRest1.await(5, TimeUnit.SECONDS)
                        return MockResponse().setResponseCode(200).setBody(
                            """{"code":0,"data":{"items":[{"id":"s_race_rest","activity":"turn"}],"total":1}}"""
                        )
                    }
                    return MockResponse().setResponseCode(500).setBody("post reconnect broken")
                }
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        sockets.offer(webSocket)
                    }
                })
            }
        }
        server.start()
        val pool = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-retry-race-sched").apply { isDaemon = true }
        }
        val lockSync = Any()
        var held = false
        val handle = object : EngineWakeLockController.WakeLockHandle {
            override val isHeld: Boolean get() = synchronized(lockSync) { held }
            override fun acquire(timeoutMs: Long) { synchronized(lockSync) { held = true } }
            override fun release() { synchronized(lockSync) { held = false } }
        }
        val controller = EngineWakeLockController(
            lockHandle = handle,
            clock = { System.nanoTime() / 1_000_000L },
            scheduler = object : EngineWakeLockController.Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
                    val f = pool.schedule({ task() }, delayMs, TimeUnit.MILLISECONDS)
                    return EngineWakeLockController.ScheduledTask { f.cancel(false) }
                }
            },
            disconnectGraceMs = 500L,
            revalidationGraceMs = 500L,
            activeSafetyMaxMs = 800L,
        )
        val client = TaskNotificationClient(
            wsUrl = "ws://127.0.0.1:${server.port}/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:${server.port}/api/v1/sessions?page_size=100",
            tokenProvider = { "tok" },
            isEngineAlive = { true },
            isAppVisible = { false },
            onFinished = { _, _ -> },
            initialRetryMs = 300L,
            maxRetryMs = 600L,
            heartbeatTimeoutMs = 20_000L,
            watchdogPeriodMs = 1_000L,
            onActiveMainTurnsChanged = { controller.onActiveTurnsChanged(it) },
            onWsConnectionChanged = { if (it) controller.onWsConnected() else controller.onWsDisconnected() },
            onRestSnapshotApplied = { n, t -> controller.onRestSnapshotApplied(n, t) },
            restMaxAttempts = 3,
            restRetryBackoffMs = 150L,
        )
        try {
            client.start()
            sockets.poll(4, TimeUnit.SECONDS) ?: error("no first ws")
            assertTrue(rest1Arrived.await(3, TimeUnit.SECONDS))
            client.handleFrame(
                """{"type":"session","change":"updated","session":{"id":"s_race_rest","activity":"turn"}}"""
            ) {}

            val genField = TaskNotificationClient::class.java.getDeclaredField("generation").apply { isAccessible = true }
            val retryMethod = TaskNotificationClient::class.java.getDeclaredMethod(
                "retry", Long::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val socketField = TaskNotificationClient::class.java.getDeclaredField("socket").apply { isAccessible = true }
            val ws1Client = socketField.get(client) as WebSocket

            // 并发 retry 与 socket.cancel 以及慢 REST 放行互相竞态。
            val raceThreads = (0 until 6).map { idx ->
                Thread {
                    val g = genField.getLong(client)
                    if (idx % 2 == 0) retryMethod.invoke(client, g) else ws1Client.cancel()
                }.apply { start() }
            }
            Thread.sleep(40L)
            releaseRest1.countDown()
            raceThreads.forEach { it.join(3_000) }

            val ws2 = sockets.poll(5, TimeUnit.SECONDS)
            assertTrue("must reconnect to WS #2 after retry/disconnect race", ws2 != null)
            assertTrue("post-reconnect REST must be attempted", awaitTrue(4_000) { restHits.get() >= 2 })
            assertTrue("lock must be released within bounded window", awaitTrue(5_000) {
                synchronized(lockSync) { !held }
            })
            Thread.sleep(1_500)
            assertFalse("lock must stay released after retry storms settle", synchronized(lockSync) { held })

            client.close()
            controller.close()
            client.handleFrame(
                """{"type":"session","change":"updated","session":{"id":"s_after_close","activity":"turn"}}"""
            ) {}
            assertFalse("close 后迟到帧不得复活锁", synchronized(lockSync) { held })
        } finally {
            releaseRest1.countDown()
            client.close()
            controller.close()
            pool.shutdownNow()
        }
    }

    @Test fun retryBlockingCancelOutsideLockKeepsNewOpenTrueAndActiveTurnLock() {
        val server = MockWebServer()
        servers.add(server)
        val sockets = LinkedBlockingQueue<WebSocket>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().startsWith("/api/v1/sessions")) {
                    return MockResponse().setResponseCode(500).setBody("fail")
                }
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        sockets.offer(webSocket)
                    }
                })
            }
        }
        server.start()
        val pool = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "test-retry-cancel-sched").apply { isDaemon = true }
        }
        val lockSync = Any()
        var held = false
        val handle = object : EngineWakeLockController.WakeLockHandle {
            override val isHeld: Boolean get() = synchronized(lockSync) { held }
            override fun acquire(timeoutMs: Long) { synchronized(lockSync) { held = true } }
            override fun release() { synchronized(lockSync) { held = false } }
        }
        val controller = EngineWakeLockController(
            lockHandle = handle,
            clock = { System.nanoTime() / 1_000_000L },
            scheduler = object : EngineWakeLockController.Scheduler {
                override fun schedule(delayMs: Long, task: () -> Unit): EngineWakeLockController.ScheduledTask {
                    val f = pool.schedule({ task() }, delayMs, TimeUnit.MILLISECONDS)
                    return EngineWakeLockController.ScheduledTask { f.cancel(false) }
                }
            },
            disconnectGraceMs = 800L,
            revalidationGraceMs = 800L,
            activeSafetyMaxMs = 1_500L,
        )
        val firstRestResponse = java.util.concurrent.CountDownLatch(1)
        val client = TaskNotificationClient(
            onDiagnostic = { if (it.startsWith("rest_http_error code=500")) firstRestResponse.countDown() },
            wsUrl = "ws://127.0.0.1:${server.port}/api/v1/ws",
            sessionsUrl = "http://127.0.0.1:${server.port}/api/v1/sessions?page_size=100",
            tokenProvider = { "tok" },
            isEngineAlive = { true },
            isAppVisible = { false },
            onFinished = { _, _ -> },
            initialRetryMs = 120L,
            maxRetryMs = 120L,
            restMaxAttempts = 1,
            heartbeatTimeoutMs = 30_000L,
            watchdogPeriodMs = 1_000L,
            onActiveMainTurnsChanged = { controller.onActiveTurnsChanged(it) },
            onWsConnectionChanged = { if (it) controller.onWsConnected() else controller.onWsDisconnected() },
            onRestSnapshotApplied = { n, t -> controller.onRestSnapshotApplied(n, t) },
        )
        val cancelEntered = java.util.concurrent.CountDownLatch(1)
        val releaseCancel = java.util.concurrent.CountDownLatch(1)
        try {
            client.start()
            sockets.poll(4, TimeUnit.SECONDS) ?: error("no ws1")
            assertTrue(awaitTrue(3_000) { controller.snapshot().wsConnected })

            val restField = TaskNotificationClient::class.java.getDeclaredField("activeRestCall").apply { isAccessible = true }
            // 先等首个真实 REST 请求进入响应阶段，避免它在安装 fakeCall 后才启动并抢先 cancel。
            assertTrue(firstRestResponse.await(4, TimeUnit.SECONDS))
            val fakeCall = object : okhttp3.Call {
                override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("http://127.0.0.1/").build()
                override fun execute(): okhttp3.Response = throw UnsupportedOperationException()
                override fun enqueue(responseCallback: okhttp3.Callback) {}
                override fun cancel() {
                    cancelEntered.countDown()
                    releaseCancel.await(5, TimeUnit.SECONDS)
                }
                override fun isExecuted() = false
                override fun isCanceled() = false
                override fun timeout(): okio.Timeout = okio.Timeout()
                override fun clone(): okhttp3.Call = this
            }
            restField.set(client, fakeCall)

            val socketField = TaskNotificationClient::class.java.getDeclaredField("socket").apply { isAccessible = true }
            (socketField.get(client) as WebSocket).cancel()
            assertTrue("retry 必须在锁外进入 cancel()（否则死锁）", cancelEntered.await(3, TimeUnit.SECONDS))

            val ws2 = sockets.poll(4, TimeUnit.SECONDS) ?: error("no ws2 reconnect")
            assertTrue("新连接 onOpen 必须先到达控制器为在线", awaitTrue(3_000) { controller.snapshot().wsConnected })
            val reportedField = TaskNotificationClient::class.java.getDeclaredField("wsConnectedReported").apply { isAccessible = true }
            assertTrue(reportedField.getBoolean(client))

            releaseCancel.countDown()
            Thread.sleep(300L)
            assertTrue("旧 retry 解除阻塞后不得把新连接 wsConnectedReported 改回 false", reportedField.getBoolean(client))
            assertTrue("控制器不得被旧 retry 迟到 false 回退为断线", controller.snapshot().wsConnected)

            ws2.send("""{"type":"session","change":"updated","session":{"id":"s_live_new","activity":"turn"}}""")
            assertTrue(awaitTrue(2_000) { controller.snapshot().activeTurnCount >= 1 })
            Thread.sleep(2_500L)
            assertTrue("健康新 WS 上的活跃 turn 越过未确认预算后仍须持锁", synchronized(lockSync) { held })
            assertTrue(controller.snapshot().liveActiveHold)
        } finally {
            releaseCancel.countDown()
            client.close()
            controller.close()
            pool.shutdownNow()
        }
    }

    @Test fun reconnectConfirmsUnchangedActiveTurnOnPartialPage() = verifyRestReconfirmation(101)
    @Test fun reconnectConfirmsUnchangedActiveTurnOnCompletePage() = verifyRestReconfirmation(100)

    private fun verifyRestReconfirmation(total: Int) {
        val h = startHarness { object : WebSocketListener() {} }
        val rows = (1..100).joinToString(",") { i ->
            val activity = if (i == 1) "turn" else "idle"
            """{"id":"sid_$i","activity":"$activity"}"""
        }
        h.restBodies.set(envelope("""{"items":[$rows],"total":$total}"""))
        val clockMs = AtomicLong(1_000_000L)
        val scheduler = ManualScheduler(clockMs)
        val ctl = EngineWakeLockController(
            object : EngineWakeLockController.WakeLockHandle {
                @Volatile override var isHeld = false
                override fun acquire(timeoutMs: Long) { isHeld = true }
                override fun release() { isHeld = false }
            },
            { clockMs.get() },
            scheduler,
            turnGraceMs = 800L,
            disconnectGraceMs = 800L,
            revalidationGraceMs = 800L,
        )
        val applied = LinkedBlockingQueue<EngineWakeLockController.Snapshot>()
        val client = newClient(h,
            onWsConnectionChanged = { if (it) ctl.onWsConnected() else ctl.onWsDisconnected() },
            onActiveMainTurnsChanged = ctl::onActiveTurnsChanged,
            onRestSnapshotApplied = { n, count ->
                ctl.onRestSnapshotApplied(n, count)
                applied.offer(ctl.snapshot())
            },
        )
        try {
            val first = h.serverSockets.poll(5, TimeUnit.SECONDS) ?: error("no first connection")
            assertTrue(applied.poll(5, TimeUnit.SECONDS)?.liveActiveHold == true)
            first.close(1000, "reconnect")
            assertNotNull(h.serverSockets.poll(5, TimeUnit.SECONDS))
            val state = applied.poll(5, TimeUnit.SECONDS) ?: error("no snapshot after reconnect")
            assertTrue("$state", state.wsConnected && state.liveActiveHold && !state.revalidationHold)
            scheduler.advanceBy(2_000L)
            val afterGrace = ctl.snapshot()
            assertTrue("100+$total page must keep live hold after reconnect grace expires, got $afterGrace",
                afterGrace.wsConnected && afterGrace.liveActiveHold && afterGrace.isHolding)
        } finally {
            client.close()
            ctl.close()
        }
    }

    @Test fun reconnectPartialPageKeepsListedTurnLiveAndExpiresUnlistedOldTurn() {
        val h = startHarness { object : WebSocketListener() {} }
        val rows = (1..100).joinToString(",") { i ->
            val activity = if (i == 1) "turn" else "idle"
            """{"id":"sid_$i","activity":"$activity"}"""
        }
        h.restBodies.set(envelope("""{"items":[$rows],"total":101}"""))
        val clockMs = AtomicLong(1_000_000L)
        val scheduler = ManualScheduler(clockMs)
        val ctl = EngineWakeLockController(
            object : EngineWakeLockController.WakeLockHandle {
                @Volatile override var isHeld = false
                override fun acquire(timeoutMs: Long) { isHeld = true }
                override fun release() { isHeld = false }
            },
            { clockMs.get() },
            scheduler,
            turnGraceMs = 800L,
            disconnectGraceMs = 800L,
            revalidationGraceMs = 800L,
        )
        val applied = LinkedBlockingQueue<EngineWakeLockController.Snapshot>()
        val client = newClient(
            h,
            initialRetryMs = 40L,
            onWsConnectionChanged = { if (it) ctl.onWsConnected() else ctl.onWsDisconnected() },
            onActiveMainTurnsChanged = ctl::onActiveTurnsChanged,
            onRestSnapshotApplied = { n, count ->
                ctl.onRestSnapshotApplied(n, count)
                applied.offer(ctl.snapshot())
            },
        )
        try {
            val first = h.serverSockets.poll(5, TimeUnit.SECONDS) ?: error("no first connection")
            assertTrue(applied.poll(5, TimeUnit.SECONDS)?.liveActiveHold == true)
            first.send(sessionFrame("sid_101", "turn"))
            assertTrue("off-page old turn must enter active set before reconnect",
                awaitTrue(3_000L) { ctl.snapshot().activeTurnCount == 2 && ctl.snapshot().liveActiveHold })

            first.close(1000, "reconnect")
            val second = h.serverSockets.poll(5, TimeUnit.SECONDS) ?: error("no reconnect")
            val reconfirmed = applied.poll(5, TimeUnit.SECONDS) ?: error("no snapshot after reconnect")
            assertTrue("$reconfirmed", reconfirmed.wsConnected && reconfirmed.liveActiveHold &&
                reconfirmed.activeTurnCount == 2 && reconfirmed.revalidationHold)

            scheduler.advanceBy(2_000L)
            val afterGrace = ctl.snapshot()
            assertTrue("listed sid_1 must keep live hold while off-page sid_101 expires, got $afterGrace",
                afterGrace.liveActiveHold && afterGrace.isHolding && !afterGrace.revalidationHold)

            second.send(sessionFrame("sid_1", "idle"))
            assertTrue("unlisted sid_101 must not remain confirmed after reconnect grace",
                awaitTrue(3_000L) { ctl.snapshot().activeTurnCount == 1 && !ctl.snapshot().isHolding })
            assertFalse(ctl.snapshot().liveActiveHold)
        } finally {
            client.close()
            ctl.close()
        }
    }
}
