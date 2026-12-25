package com.kimbox

import android.content.Context
import android.content.ContextWrapper
import com.kimbox.upstreamcompat.UpstreamCompat
import com.kimbox.upstreamcompat.WorkspaceTrustCompat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkspaceTrustIssue36Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val servers = mutableListOf<MiniServer>()

    @After fun tearDown() {
        context.getSharedPreferences("kimipocket_upstream_compat", Context.MODE_PRIVATE)
            .edit().clear().commit()
        servers.forEach { it.close() }
        servers.clear()
    }

    private data class Recorded(val method: String, val path: String, val auth: String?, val contentType: String?, val body: String)
    private data class Reply(val status: Int, val body: String, val extraHeaders: Map<String, String> = emptyMap())

    companion object {
        private fun ok(data: Any?): Reply {
            val env = JSONObject().put("code", 0).put("msg", "success").put("data", data).put("request_id", "req-test")
            return Reply(200, env.toString())
        }
    }

    private class MiniServer(val handler: (Recorded) -> Reply) : Closeable {
        val ss = ServerSocket()
        val requests = CopyOnWriteArrayList<Recorded>()
        private val openSockets = CopyOnWriteArrayList<Socket>()
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "wt-test-http").apply { isDaemon = true }
        }
        private val acceptThread = Thread {
            while (!ss.isClosed) {
                try {
                    val s = ss.accept()
                    openSockets.add(s)
                    pool.execute { serve(s) }
                } catch (_: Throwable) {
                    break
                }
            }
        }
        val port: Int get() = ss.localPort

        init {
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            acceptThread.isDaemon = true
            acceptThread.start()
        }

        private fun serve(s: Socket) {
            try {
                s.soTimeout = 8000
                val input = s.getInputStream()
                val headBuf = ByteArrayOutputStream()
                var matched = 0
                while (matched < 4) {
                    val b = input.read()
                    if (b < 0) return
                    headBuf.write(b)
                    matched = when {
                        (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                        (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                        b == '\r'.code -> 1
                        else -> 0
                    }
                }
                val lines = headBuf.toString(Charsets.UTF_8).split("\r\n").filter { it.isNotEmpty() }
                val first = lines.firstOrNull() ?: return
                val parts = first.split(' ')
                if (parts.size < 2) return
                val headers = HashMap<String, String>()
                for (l in lines.drop(1)) {
                    val idx = l.indexOf(':')
                    if (idx > 0) headers[l.substring(0, idx).trim().lowercase()] = l.substring(idx + 1).trim()
                }
                val cl = headers["content-length"]?.toIntOrNull() ?: 0
                val bodyBytes = ByteArray(cl)
                var off = 0
                while (off < cl) {
                    val n = input.read(bodyBytes, off, cl - off)
                    if (n < 0) break
                    off += n
                }
                val rec = Recorded(parts[0], parts[1], headers["authorization"], headers["content-type"], String(bodyBytes, 0, off, Charsets.UTF_8))
                requests.add(rec)
                val reply = try {
                    handler(rec)
                } catch (t: Throwable) {
                    Reply(500, "{\"code\":50000,\"msg\":\"handler error\",\"data\":null}")
                }
                val payload = reply.body.toByteArray(Charsets.UTF_8)
                val sb = StringBuilder()
                    .append("HTTP/1.1 ").append(reply.status).append(' ')
                    .append(if (reply.status == 200) "OK" else if (reply.status == 302) "Found" else "Error").append("\r\n")
                    .append("Content-Type: application/json; charset=utf-8\r\n")
                    .append("Content-Length: ").append(payload.size).append("\r\n")
                    .append("Connection: close\r\n")
                for ((k, v) in reply.extraHeaders) sb.append(k).append(": ").append(v).append("\r\n")
                sb.append("\r\n")
                val out = s.getOutputStream()
                out.write(sb.toString().toByteArray(Charsets.UTF_8))
                out.write(payload)
                out.flush()
            } catch (_: Throwable) {
            } finally {
                openSockets.remove(s)
                try { s.close() } catch (_: Throwable) {}
            }
        }

        override fun close() {
            try { ss.close() } catch (_: Throwable) {}
            for (s in openSockets) try { s.close() } catch (_: Throwable) {}
            pool.shutdownNow()
            pool.awaitTermination(3, TimeUnit.SECONDS)
            acceptThread.join(2000)
        }
    }

    private fun startServer(handler: (Recorded) -> Reply): MiniServer {
        val s = MiniServer(handler)
        servers.add(s)
        return s
    }

    private fun expectedWorkspaceDir(): java.io.File =
        java.io.File(context.getExternalFilesDir(null) ?: context.filesDir, "workspace")

    private class FakeKccState(val root: String) {
        val items = LinkedHashMap<String, JSONObject>()
        val trusted = HashSet<String>()
        val idem = HashMap<String, String>()

        fun handle(r: Recorded): Reply {
            when {
                r.method == "GET" && r.path == "/api/v1/workspaces" -> {
                    val arr = JSONArray()
                    items.values.forEach { arr.put(it) }
                    return Reply(200, JSONObject().put("code", 0).put("msg", "success").put("data", JSONObject().put("items", arr)).toString())
                }
                r.method == "POST" && r.path == "/api/v1/workspaces" -> {
                    val body = JSONObject(r.body)
                    val key = body.optString("idempotency_key", "")
                    if (key.isNotEmpty() && idem.containsKey(key)) {
                        return ok(items[idem[key]]!!)
                    }
                    val id = "wm_aaaaaaaa-bbbb-4ccc-8ddd-${"%012d".format(items.size + 1)}"
                    val ws = JSONObject()
                        .put("id", id)
                        .put("root", body.getString("root"))
                        .put("name", body.optString("name", "workspace"))
                        .put("kind", "managed")
                        .put("additional_dirs", JSONArray())
                        .put("visibility", JSONArray().put("desktop").put("cli"))
                        .put("client_kind", "cli/web")
                    items[id] = ws
                    if (key.isNotEmpty()) idem[key] = id
                    return ok(ws)
                }
                r.method == "POST" && r.path.startsWith("/api/v1/workspaces/") && r.path.endsWith("/untrust") -> {
                    val id = r.path.removePrefix("/api/v1/workspaces/").removeSuffix("/untrust")
                    if (!items.containsKey(id)) {
                        return Reply(404, JSONObject().put("code", 40401).put("msg", "not found").put("data", JSONObject.NULL).toString())
                    }
                    trusted.remove(id)
                    return ok(JSONObject().put("trusted", false))
                }
                r.path.startsWith("/api/v1/workspaces/") && r.path.endsWith("/trust") -> {
                    val id = r.path.removePrefix("/api/v1/workspaces/").removeSuffix("/trust")
                    if (!items.containsKey(id)) {
                        return Reply(404, JSONObject().put("code", 40401).put("msg", "not found").put("data", JSONObject.NULL).toString())
                    }
                    if (r.method == "POST") trusted.add(id)
                    return ok(JSONObject().put("trusted", trusted.contains(id)))
                }
            }
            return Reply(404, "{\"code\":40400,\"msg\":\"no route\",\"data\":null}")
        }
    }

    @Test fun freshInstallViaUpstreamCompatEndToEndAndIdempotentOnSecondCall() {
        val expectedRoot = expectedWorkspaceDir().absolutePath
        val state = FakeKccState(expectedRoot)
        val token = "test-token-9f8e7d6c5b"
        val srv = startServer { r ->
            assertEquals("Bearer $token", r.auth)
            assertFalse("token must never appear in URL", r.path.contains(token))
            if (r.method == "POST") assertTrue(r.contentType.orEmpty().startsWith("application/json"))
            state.handle(r)
        }
        assertEquals(0, state.items.size)

        UpstreamCompat.ensureDefaultWorkspaceTrusted(context, srv.port, token)
        assertEquals(1, state.items.size)
        assertEquals(1, state.trusted.size)
        assertEquals(expectedRoot, state.items.values.first().getString("root"))
        assertEquals("managed", state.items.values.first().getString("kind"))
        assertTrue(expectedWorkspaceDir().isDirectory)

        val countAfterFirst = srv.requests.size
        val createPostsAfterFirst = srv.requests.count { it.path == "/api/v1/workspaces" && it.method == "POST" }
        val trustPostsAfterFirst = srv.requests.count { it.path.endsWith("/trust") && it.method == "POST" }
        assertEquals(1, createPostsAfterFirst)
        assertEquals(1, trustPostsAfterFirst)

        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, token)
        assertTrue(srv.requests.size > countAfterFirst)
        assertEquals(1, srv.requests.count { it.path == "/api/v1/workspaces" && it.method == "POST" })
        assertEquals(1, srv.requests.count { it.path.endsWith("/trust") && it.method == "POST" })
        assertEquals(1, state.items.size)
    }

    @Test fun existingImplicitWorkspaceReusedAndPendingRevokeBoundToOriginalRoot() {
        val expectedRoot = expectedWorkspaceDir().absolutePath
        val state = FakeKccState(expectedRoot)
        val implicit = JSONObject()
            .put("id", "wd_workspace_0123456789ab")
            .put("root", "$expectedRoot/")
            .put("name", "workspace")
            .put("kind", "implicit")
        state.items[implicit.getString("id")] = implicit
        val srv = startServer { state.handle(it) }

        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "tok")
        assertEquals(0, srv.requests.count { it.path == "/api/v1/workspaces" && it.method == "POST" })
        assertTrue(state.trusted.contains("wd_workspace_0123456789ab"))
        assertEquals(1, state.items.size)

        val prefs = context.getSharedPreferences("kimipocket_upstream_compat", Context.MODE_PRIVATE)
        val requestsBeforeRevoke = srv.requests.size
        assertFalse(WorkspaceTrustCompat.revokeDefaultWorkspace(context, null, null))
        assertTrue(WorkspaceTrustCompat.isPendingRevocation(context))
        assertEquals(expectedRoot, prefs.getString("workspace_trust.observed_root", null))
        assertEquals("wd_workspace_0123456789ab", prefs.getString("workspace_trust.observed_ws_id", null))
        assertEquals(1L, prefs.getLong("workspace_trust.revoke_revision", 0L))

        val fallbackRoot = File(context.filesDir, "ws-fallback-${System.nanoTime()}").apply { mkdirs() }
        val fallbackContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getExternalFilesDir(type: String?): File = fallbackRoot
            override fun getFilesDir(): File = fallbackRoot
        }
        assertFalse(WorkspaceTrustCompat.revokePendingWorkspace(fallbackContext, srv.port, "tok"))
        assertFalse(WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(fallbackContext, srv.port, "tok"))
        assertEquals("fallback directory must not issue any request", requestsBeforeRevoke, srv.requests.size)
        assertTrue(WorkspaceTrustCompat.isPendingRevocation(context))
        assertEquals(expectedRoot, prefs.getString("workspace_trust.observed_root", null))
        assertEquals("wd_workspace_0123456789ab", prefs.getString("workspace_trust.observed_ws_id", null))
        assertEquals(1L, prefs.getLong("workspace_trust.revoke_revision", 0L))

        assertTrue(WorkspaceTrustCompat.revokePendingWorkspace(context, srv.port, "tok"))
        assertFalse(WorkspaceTrustCompat.isPendingRevocation(context))
        assertFalse(state.trusted.contains("wd_workspace_0123456789ab"))
        assertEquals(1, state.items.size)
        val revokeRequests = srv.requests.drop(requestsBeforeRevoke)
        assertEquals(
            1,
            revokeRequests.count {
                it.method == "POST" && it.path == "/api/v1/workspaces/wd_workspace_0123456789ab/untrust"
            },
        )
        assertTrue(revokeRequests.none { it.method == "POST" && it.path == "/api/v1/workspaces" })
    }

    @Test fun http500OnListRetriesBoundedAndNeverCreatesBlindly() {
        val srv = startServer { Reply(500, "{\"code\":50000,\"msg\":\"boom\"}") }
        val t0 = System.currentTimeMillis()
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "tok")
        val dt = System.currentTimeMillis() - t0
        assertTrue("expected bounded retry (<15s), took ${dt}ms", dt < 15_000)
        assertEquals(3, srv.requests.size)
        assertTrue(srv.requests.all { it.method == "GET" && it.path == "/api/v1/workspaces" })
    }

    @Test fun businessErrorEnvelopeOnCreateRetriesAndNeverTouchesTrust() {
        val srv = startServer { r ->
            if (r.method == "GET") return@startServer ok(JSONObject().put("items", JSONArray()))
            Reply(200, "{\"code\":40006,\"msg\":\"Duplicate source folder\",\"data\":null}")
        }
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "tok")
        assertEquals(3, srv.requests.count { it.method == "POST" })
        assertEquals(0, srv.requests.count { it.path.contains("/trust") })
    }

    @Test fun redirect302IsNotFollowedWithAuthorizationHeader() {
        var targetBHits = 0
        val targetB = startServer { r ->
            targetBHits++
            ok(JSONObject().put("items", JSONArray()))
        }
        val targetA = startServer { r ->
            Reply(302, "{\"code\":0,\"data\":{}}", mapOf("Location" to "http://127.0.0.1:${targetB.port}${r.path}"))
        }
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, targetA.port, "secret-redirect-token")
        assertEquals("Authorization header must not follow cross-port redirect", 0, targetBHits)
        assertTrue(targetA.requests.isNotEmpty())
    }

    @Test fun unsafeWorkspaceIdRejectedBeforeAnyTrustHttpRequest() {
        val expectedRoot = expectedWorkspaceDir().absolutePath
        val srv = startServer { r ->
            assertEquals("GET", r.method)
            assertEquals("/api/v1/workspaces", r.path)
            val item = JSONObject().put("id", "../evil").put("root", expectedRoot)
            ok(JSONObject().put("items", JSONArray().put(item)))
        }
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "tok")
        assertEquals(3, srv.requests.size)
        assertTrue(srv.requests.all { it.method == "GET" && it.path == "/api/v1/workspaces" })
    }

    @Test fun mismatchedCreateRootNeverTrustedOverHttp() {
        val srv = startServer { r ->
            if (r.method == "GET") return@startServer ok(JSONObject().put("items", JSONArray()))
            val item = JSONObject().put("id", "wm_aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee").put("root", "/other/place")
            ok(item)
        }
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "tok")
        assertEquals(0, srv.requests.count { it.path.contains("/trust") })
    }

    @Test fun specialCharacterTokenSentVerbatimOnlyInHeaderAndInvalidInputsSkipped() {
        val special = "ab+cd/ef==#tok?x"
        val expectedRoot = expectedWorkspaceDir().absolutePath
        val state = FakeKccState(expectedRoot)
        val srv = startServer { r ->
            assertEquals("Bearer $special", r.auth)
            state.handle(r)
        }
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, special)
        assertEquals(1, state.trusted.size)

        val before = srv.requests.size
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, 0, "tok")
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, 70000, "tok")
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "")
        WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "   ")
        assertEquals(before, srv.requests.size)
    }

    @Test fun engineDyingMidRunStopsAllFurtherTokenRequestsImmediately() {
        val alive = AtomicBoolean(true)
        val srv = startServer {
            alive.set(false) // 模拟第一次响应后引擎子进程立即退出
            Reply(500, "{\"code\":50000,\"msg\":\"engine died\"}")
        }
        val result = WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "secret-after-death", isEngineAlive = { alive.get() })
        assertFalse(result)
        assertEquals(1, srv.requests.size)
        Thread.sleep(1_200)
        assertEquals("engine gone: no further token-carrying request may be sent", 1, srv.requests.size)
    }

    @Test fun dotAndDotDotIdsFromServerNeverReachTrustHttpRequest() {
        for (badId in listOf(".", "..")) {
            val expectedRoot = expectedWorkspaceDir().absolutePath
            val srv = startServer {
                val item = JSONObject().put("id", badId).put("root", expectedRoot)
                ok(JSONObject().put("items", JSONArray().put(item)))
            }
            val okResult = WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, srv.port, "tok")
            assertFalse(okResult)
            assertTrue(srv.requests.isNotEmpty())
            assertTrue(srv.requests.all { it.path == "/api/v1/workspaces" && it.method == "GET" })
        }
    }

    @Test fun overallTimeBudgetBoundsSlowServerWithoutLongRetries() {
        val srv = startServer {
            Thread.sleep(2_000)
            Reply(500, "{\"code\":50000,\"msg\":\"slow\"}")
        }
        val dir = File(context.filesDir, "ws-budget-${System.nanoTime()}")
        val t0 = System.nanoTime()
        val okResult = WorkspaceTrustCompat.ensureDefaultWorkspaceDir(dir, srv.port, "tok", budgetMs = 600L)
        val dtMs = (System.nanoTime() - t0) / 1_000_000L
        assertFalse(okResult)
        assertTrue("overall budget should abort well under slow server sleep, took ${dtMs}ms", dtMs < 1_800L)
        Thread.sleep(200)
        assertTrue("unexpected extra requests: ${srv.requests.size}", srv.requests.size <= 1)
    }

    @Test fun throwingPredicateAndSymlinkWorkspaceFailClosedWithoutAnyHttpRequest() {
        val srv = startServer { ok(JSONObject().put("items", JSONArray())) }
        val r1 = WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(
            context, srv.port, "tok", isEngineAlive = { throw IllegalStateException("predicate boom") },
        )
        assertFalse(r1)

        val base = File(context.filesDir, "ws-link-test-${System.nanoTime()}").apply { mkdirs() }
        val realDir = File(base, "real").apply { mkdirs() }
        val linkDir = File(base, "link")
        Files.createSymbolicLink(linkDir.toPath(), realDir.toPath())
        val r2 = WorkspaceTrustCompat.ensureDefaultWorkspaceDir(linkDir, srv.port, "tok")
        assertFalse(r2)
        assertEquals(0, srv.requests.size)
    }

    @Test fun slowDripResponseBodyAbortedByOverallDeadlineEvenWhenChunksArriveFrequently() {
        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val sockets = CopyOnWriteArrayList<Socket>()
        val headerHits = java.util.concurrent.atomic.AtomicInteger(0)
        val running = AtomicBoolean(true)
        val acceptThread = Thread {
            while (running.get()) {
                val s = try { ss.accept() } catch (_: Throwable) { break }
                sockets.add(s)
                Thread {
                    try {
                        s.soTimeout = 5000
                        val input = s.getInputStream()
                        var matched = 0
                        while (matched < 4) {
                            val b = input.read()
                            if (b < 0) return@Thread
                            matched = when {
                                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                                b == '\r'.code -> 1
                                else -> 0
                            }
                        }
                        headerHits.incrementAndGet()
                        val out = s.getOutputStream()
                        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1048576\r\nConnection: close\r\n\r\n"
                        out.write(head.toByteArray(Charsets.UTF_8))
                        out.flush()
                        // 每 60ms 滴 1KB：单次 socket read 永不超时，但总时长远超 700ms 预算
                        val chunk = ByteArray(1024) { ' '.code.toByte() }
                        for (i in 0 until 1000) {
                            out.write(chunk)
                            out.flush()
                            Thread.sleep(60)
                        }
                    } catch (_: Throwable) {
                    } finally {
                        sockets.remove(s)
                        try { s.close() } catch (_: Throwable) {}
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val dir = File(context.filesDir, "ws-drip-${System.nanoTime()}")
            val t0 = System.nanoTime()
            val okResult = WorkspaceTrustCompat.ensureDefaultWorkspaceDir(dir, ss.localPort, "tok", budgetMs = 700L)
            val dtMs = (System.nanoTime() - t0) / 1_000_000L
            assertFalse(okResult)
            assertTrue("slow-drip body must be cut by overall deadline, took ${dtMs}ms", dtMs in 400L..2_500L)
            Thread.sleep(200)
            assertEquals("预算耗尽后立即中止，不得重试新连接", 1, headerHits.get())
        } finally {
            running.set(false)
            try { ss.close() } catch (_: Throwable) {}
            sockets.forEach { try { it.close() } catch (_: Throwable) {} }
            sockets.clear()
        }
    }
}
