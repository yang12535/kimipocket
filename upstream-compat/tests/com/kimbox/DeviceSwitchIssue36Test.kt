package com.kimbox

import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.kimbox.upstreamcompat.DeviceSwitchCompat
import org.json.JSONArray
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
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceSwitchIssue36Test {
    private val servers = mutableListOf<ServerSocket>()
    private val pools = mutableListOf<ExecutorService>()
    private var oldPort: Int? = null
    private var oldRunning = false
    private var oldUrl: String? = null
    private var backedUp = false

    @After fun tearDown() {
        KimiState.port = oldPort
        KimiState.running = oldRunning
        KimiState.url = oldUrl
        servers.forEach { runCatching { it.close() } }
        pools.forEach { it.shutdownNow() }
        DeviceSwitchCompat::class.java.declaredFields
            .filter { it.name == "lastStart" || it.name == "inFlight" || it.name == "latestIntentByActivity" }
            .forEach { f ->
                f.isAccessible = true
                (f.get(DeviceSwitchCompat) as? MutableMap<*, *>)?.clear()
            }
    }

    private class Req(private val uri: Uri) : WebResourceRequest {
        override fun getUrl() = uri
        override fun isForMainFrame() = true
        override fun isRedirect() = false
        override fun hasGesture() = true
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    private class FakeConfig(
        val selfId: String = "self-local",
        val selfUrl: String = "https://code-rc.kimi.com/relay-self",
        val remoteDevices: List<Pair<String, String>> = listOf("dev-remote-1" to "online"),
        val region: String = "mainland-cn",
        val statusHttp: Int = 200,
        val devicesHttp: Int = 200,
        val devicesDelayMsForCall: (Int) -> Long = { 0L },
        val onDevicesCall: (Int) -> Unit = {},
        val beforeDevicesRespond: (Int) -> Unit = {},
    ) {
        val paths = ConcurrentLinkedQueue<String>()
        val devicesCalls = AtomicInteger(0)
        val regionCalls = AtomicInteger(0)
        val statusCalls = AtomicInteger(0)
    }

    private fun startFakeEngine(cfg: FakeConfig): Int {
        val app = RuntimeEnvironment.getApplication()
        File(app.filesDir, "home/.kimi-code").mkdirs()
        File(app.filesDir, "home/.kimi-code/server.token").writeText("issue36-secret-token")
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        servers.add(ss)
        val pool = Executors.newCachedThreadPool().also { pools.add(it) }
        pool.execute {
            while (!ss.isClosed) {
                val sock = try { ss.accept() } catch (_: Exception) { break }
                runCatching { sock.tcpNoDelay = true }
                pool.execute {
                    try {
                        val reader = sock.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: return@execute
                        val path = requestLine.split(" ").getOrElse(1) { "/" }.substringBefore('?')
                        var auth = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Authorization:", true)) auth = line.substringAfter(":").trim()
                        }
                        if (auth != "Bearer issue36-secret-token") return@execute
                        cfg.paths.add(path)
                        var httpCode = 200
                        val payload: String = when (path) {
                            "/api/v1/remote-control" -> {
                                cfg.statusCalls.incrementAndGet()
                                if (cfg.statusHttp != 200) {
                                    httpCode = cfg.statusHttp
                                    """{"code":1,"msg":"fail","data":{}}"""
                                } else {
                                    JSONObject()
                                        .put("device_id", cfg.selfId)
                                        .put("enabled", false)
                                        .put("state", "off")
                                        .put("url", cfg.selfUrl).toString()
                                }
                            }
                            "/api/v1/oauth/region" -> {
                                cfg.regionCalls.incrementAndGet()
                                JSONObject().put("region", cfg.region).toString()
                            }
                            "/api/v1/remote-control/devices" -> {
                                val n = cfg.devicesCalls.incrementAndGet()
                                cfg.onDevicesCall(n)
                                val delay = cfg.devicesDelayMsForCall(n)
                                if (delay > 0) Thread.sleep(delay)
                                cfg.beforeDevicesRespond(n)
                                if (cfg.devicesHttp != 200) {
                                    httpCode = cfg.devicesHttp
                                    """{"code":1,"msg":"fail","data":{}}"""
                                } else {
                                    val arr = JSONArray()
                                    for ((id, st) in cfg.remoteDevices) {
                                        arr.put(JSONObject().put("device_id", id).put("alias", id).put("status", st))
                                    }
                                    arr.put(JSONObject().put("device_id", cfg.selfId).put("alias", "Self").put("status", "online"))
                                    JSONObject().put("devices", arr).toString()
                                }
                            }
                            else -> "{}"
                        }
                        if (httpCode != 200 || path !in setOf("/api/v1/remote-control", "/api/v1/oauth/region", "/api/v1/remote-control/devices")) {
                            if (httpCode == 200 && path !in setOf("/api/v1/remote-control", "/api/v1/oauth/region", "/api/v1/remote-control/devices")) {
                                val body = """{"code":0,"msg":"success","data":$payload}""".toByteArray(Charsets.UTF_8)
                                writeHttp(sock, 200, body)
                                return@execute
                            }
                            val body = payload.toByteArray(Charsets.UTF_8)
                            writeHttp(sock, httpCode, body)
                            return@execute
                        }
                        val body = """{"code":0,"msg":"success","data":$payload}""".toByteArray(Charsets.UTF_8)
                        writeHttp(sock, httpCode, body)
                    } catch (_: Exception) {
                    } finally {
                        runCatching { sock.close() }
                    }
                }
            }
        }
        return ss.localPort
    }

    private fun writeHttp(sock: java.net.Socket, code: Int, body: ByteArray) {
        val reason = if (code == 200) "OK" else "Error"
        sock.getOutputStream().apply {
            write("HTTP/1.1 $code $reason\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(body)
            flush()
        }
    }

    private fun setupMain(port: Int): Triple<MainActivity, WebViewClient, WebView> {
        if (!backedUp) {
            oldPort = KimiState.port; oldRunning = KimiState.running; oldUrl = KimiState.url
            backedUp = true
        }
        KimiState.port = port
        KimiState.running = true
        KimiState.url = "http://127.0.0.1:$port/#token=issue36-secret-token"
        val activity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        shadowOf(Looper.getMainLooper()).idle()
        val web = MainActivity::class.java.getDeclaredField("web").apply { isAccessible = true }
            .get(activity) as WebView
        return Triple(activity, web.webViewClient, web)
    }

    private fun invoke(
        activity: MainActivity,
        client: WebViewClient,
        web: WebView,
        url: String,
        expectLaunch: Boolean = true,
    ): Pair<Boolean, Intent?> {
        val handled = client.shouldOverrideUrlLoading(web, Req(Uri.parse(url)))
        var started: Intent? = null
        val attempts = if (expectLaunch) 250 else 30
        for (i in 0 until attempts) {
            shadowOf(Looper.getMainLooper()).idle()
            val next = shadowOf(activity).nextStartedActivity
            if (next != null) { started = next; break }
            if (i < attempts - 1) Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return handled to started
    }

    private fun awaitStarted(activity: MainActivity, timeoutMs: Long = 3000): Intent? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val next = shadowOf(activity).nextStartedActivity
            if (next != null) return next
            Thread.sleep(15)
        }
        return null
    }

    private fun assertNoFurtherLaunch(activity: MainActivity, durationMs: Long) {
        val deadline = System.currentTimeMillis() + durationMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("late intent must not launch/overwrite", shadowOf(activity).nextStartedActivity)
            Thread.sleep(25)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun inFlightSize(): Int {
        val f = DeviceSwitchCompat::class.java.getDeclaredField("inFlight").apply { isAccessible = true }
        return (f.get(DeviceSwitchCompat) as Map<*, *>).size
    }

    @Test fun localFakeSwitchOpensInternalRemoteActivityWithCleanUrl() {
        val port = startFakeEngine(FakeConfig(selfId = "self-local", remoteDevices = listOf("dev-remote-1" to "online"), region = "mainland-cn"))
        val (activity, client, web) = setupMain(port)
        val (handled, started) = invoke(activity, client, web, "http://127.0.0.1:$port/devices/dev-remote-1/")
        assertTrue(handled)
        assertNotNull("toast=${ShadowToast.getTextOfLatestToast()}", started)
        assertEquals(RemoteControlActivity::class.java.name, started!!.component?.className)
        assertEquals("https://code-rc.kimi.com/devices/dev-remote-1/?rc=1&from=kimi_code_cli", started.getStringExtra("url"))
        assertTrue("must CLEAR_TOP old RC instances so ‹ returns to MainActivity",
            started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)

        val (selfHandled, selfStarted) = invoke(activity, client, web, "http://127.0.0.1:$port/devices/self-local/?rc=1", expectLaunch = false)
        assertTrue(selfHandled)
        assertNull(selfStarted)
        assertFalse(invoke(activity, client, web, "http://127.0.0.1:$port/").first)
        assertFalse(invoke(activity, client, web, "http://127.0.0.1:$port/sessions/abc").first)
        assertFalse(
            com.kimbox.upstreamcompat.UpstreamCompat.shouldOverrideUrlLoading(
                activity, web, "http://127.0.0.1:1/devices/dev-remote-1/", true, false,
            )
        )
        assertFalse(
            com.kimbox.upstreamcompat.UpstreamCompat.shouldOverrideUrlLoading(
                activity, web, "http://localhost:1/devices/dev-remote-1/?rc=1", true, false,
            )
        )
    }

    @Test fun officialRcLinkOfflineBlockedAndOnlineKeptInternal() {
        val offPort = startFakeEngine(FakeConfig(selfId = "self-local", remoteDevices = listOf("dev-remote-1" to "offline"), region = "global"))
        val (activity, client, web) = setupMain(offPort)
        val (offHandled, offStarted) = invoke(
            activity, client, web,
            "https://code-rc.kimi.com/devices/dev-remote-1/?rc=1&return_origin=http%3A%2F%2F127.0.0.1%3A$offPort",
            expectLaunch = false,
        )
        assertTrue(offHandled)
        assertNull(offStarted)
        assertEquals("目标设备当前离线，请先在目标设备开启远程控制", ShadowToast.getTextOfLatestToast())

        servers.last().close()
        val onPort = startFakeEngine(FakeConfig(selfId = "self-local", remoteDevices = listOf("dev-remote-1" to "online"), region = "global"))
        KimiState.port = onPort
        val (onHandled, onStarted) = invoke(
            activity, client, web,
            "https://code-rc.kimi.ai/devices/dev-remote-1/?rc=1&return_origin=http%3A%2F%2F127.0.0.1%3A$onPort",
        )
        assertTrue(onHandled)
        assertNotNull("retry right after offline toast must not be swallowed; toast=${ShadowToast.getTextOfLatestToast()}", onStarted)
        assertEquals(RemoteControlActivity::class.java.name, onStarted!!.component?.className)
        assertEquals("https://code-rc.kimi.ai/devices/dev-remote-1/?rc=1&from=kimi_code_cli", onStarted.getStringExtra("url"))
    }

    @Test fun localFakeStrictOnlineRejectsStatusOrDevicesFailureOrMissingTarget() {
        val port1 = startFakeEngine(FakeConfig(statusHttp = 500))
        val (act1, client1, web1) = setupMain(port1)
        ShadowToast.reset()
        val r1 = invoke(act1, client1, web1, "http://127.0.0.1:$port1/devices/dev-remote-1/", expectLaunch = false)
        assertTrue(r1.first); assertNull(r1.second)
        assertEquals("无法确认目标设备在线状态，请稍后重试", ShadowToast.getTextOfLatestToast())
        assertEquals(0, inFlightSize())

        val port2 = startFakeEngine(FakeConfig(devicesHttp = 500))
        KimiState.port = port2
        ShadowToast.reset()
        val r2 = invoke(act1, client1, web1, "http://127.0.0.1:$port2/devices/dev-remote-1/", expectLaunch = false)
        assertTrue(r2.first); assertNull(r2.second)
        assertEquals("无法确认目标设备在线状态，请稍后重试", ShadowToast.getTextOfLatestToast())

        val port3 = startFakeEngine(FakeConfig(remoteDevices = listOf("dev-other" to "online")))
        KimiState.port = port3
        ShadowToast.reset()
        val r3 = invoke(act1, client1, web1, "http://127.0.0.1:$port3/devices/dev-not-in-list/", expectLaunch = false)
        assertTrue(r3.first); assertNull(r3.second)
        assertEquals("未找到目标设备，请刷新设备列表后重试", ShadowToast.getTextOfLatestToast())
        assertEquals(0, inFlightSize())
    }

    @Test fun officialLinkWithUnknownTargetNotBlockedByStrictOnlineButRegionLazyWhenTunnelKnown() {
        val cfg = FakeConfig(
            selfUrl = "https://code-rc.kimi.ai/relay-self",
            remoteDevices = listOf("dev-known" to "online"),
            region = "mainland-cn",
            devicesHttp = 500,
        )
        val port = startFakeEngine(cfg)
        val (activity, client, web) = setupMain(port)
        // strictOnline=false: 设备列表 500 且 officialHost=code-rc.kimi.ai 已知 -> 不额外误挡官方链接。
        val (handled, started) = invoke(activity, client, web, "https://code-rc.kimi.ai/devices/dev-unlisted/?rc=1")
        assertTrue(handled)
        assertNotNull(started)
        assertEquals("https://code-rc.kimi.ai/devices/dev-unlisted/?rc=1&from=kimi_code_cli", started!!.getStringExtra("url"))
        assertEquals(0, cfg.regionCalls.get())
        assertFalse(cfg.paths.contains("/api/v1/oauth/region"))

        // 本地假切换 strictOnline=true 但本机 status.url 已含隧道 host：不走 region，选择 .com 隧道域名。
        val cfg2 = FakeConfig(
            selfUrl = "https://code-rc.kimi.com/relay-self",
            remoteDevices = listOf("dev-known" to "online"),
            region = "global",
        )
        val port2 = startFakeEngine(cfg2)
        KimiState.port = port2
        val r2 = invoke(activity, client, web, "http://127.0.0.1:$port2/devices/dev-known")
        assertTrue(r2.first); assertNotNull(r2.second)
        assertEquals("https://code-rc.kimi.com/devices/dev-known/?rc=1&from=kimi_code_cli", r2.second!!.getStringExtra("url"))
        assertEquals(0, cfg2.regionCalls.get())
        assertFalse(cfg2.paths.contains("/api/v1/oauth/region"))
    }

    @Test fun crossTargetRaceSlowADoesNotOverwriteFastB() {
        val firstDevicesEntered = CountDownLatch(1)
        val cfg = FakeConfig(
            remoteDevices = listOf("dev-slow" to "online", "dev-fast" to "online"),
            devicesDelayMsForCall = { n -> if (n == 1) 800L else 0L },
            onDevicesCall = { n -> if (n == 1) firstDevicesEntered.countDown() },
        )
        val port = startFakeEngine(cfg)
        val (activity, client, web) = setupMain(port)

        val ra = invokeAsync(client, web, "http://127.0.0.1:$port/devices/dev-slow/")
        assertTrue(ra)
        assertTrue(firstDevicesEntered.await(3, TimeUnit.SECONDS))
        val rb = client.shouldOverrideUrlLoading(web, Req(Uri.parse("http://127.0.0.1:$port/devices/dev-fast/")))
        assertTrue(rb)
        val started = awaitStarted(activity, 3000)
        assertNotNull(started)
        assertEquals("https://code-rc.kimi.com/devices/dev-fast/?rc=1&from=kimi_code_cli", started!!.getStringExtra("url"))
        // 等 A 的迟到结果回来，必须被 latestIntentByActivity 丢弃。
        assertNoFurtherLaunch(activity, 1300)
        assertEquals(0, inFlightSize())
    }

    private fun invokeAsync(client: WebViewClient, web: WebView, url: String): Boolean {
        val handled = client.shouldOverrideUrlLoading(web, Req(Uri.parse(url)))
        shadowOf(Looper.getMainLooper()).idle()
        return handled
    }

    @Test fun switchBackAtoBtoAOnlyLatestAResultLaunches() {
        val entered = ConcurrentLinkedQueue<Int>()
        val allThree = CountDownLatch(3)
        val cfg = FakeConfig(
            remoteDevices = listOf("dev-a" to "online", "dev-b" to "online"),
            devicesDelayMsForCall = { n -> when (n) { 1 -> 500L; 2 -> 260L; else -> 0L } },
            onDevicesCall = { n -> entered.add(n); allThree.countDown() },
        )
        val port = startFakeEngine(cfg)
        val (activity, client, web) = setupMain(port)
        assertTrue(invokeAsync(client, web, "http://127.0.0.1:$port/devices/dev-a/"))
        assertTrue(invokeAsync(client, web, "http://127.0.0.1:$port/devices/dev-b/"))
        assertTrue(invokeAsync(client, web, "http://127.0.0.1:$port/devices/dev-a/?rc=1"))
        assertTrue("all three prechecks reached devices API", allThree.await(3, TimeUnit.SECONDS))
        assertEquals(listOf(1, 2, 3), entered.sorted())

        val started = awaitStarted(activity, 3000)
        assertNotNull(started)
        assertEquals("https://code-rc.kimi.com/devices/dev-a/?rc=1&from=kimi_code_cli", started!!.getStringExtra("url"))
        assertNoFurtherLaunch(activity, 900)
        assertEquals(0, inFlightSize())
    }

    @Test fun expiredPrecheckResultAfterTtlIsDroppedWithTimeoutToastAndRetryAllowed() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cfg = FakeConfig(
            devicesDelayMsForCall = { 0L },
            onDevicesCall = { if (it == 1) entered.countDown() },
            beforeDevicesRespond = { n -> if (n == 1) release.await(5, TimeUnit.SECONDS) },
        )
        val port = startFakeEngine(cfg)
        val (activity, client, web) = setupMain(port)
        assertTrue(invokeAsync(client, web, "http://127.0.0.1:$port/devices/dev-remote-1/"))
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        val before = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(11_000))
        assertTrue("elapsedRealtime must advance >= 10s", SystemClock.elapsedRealtime() - before >= 10_000)
        release.countDown()
        val deadline = System.currentTimeMillis() + 4000
        var toast: String? = null
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            toast = ShadowToast.getTextOfLatestToast()
            if (toast == "打开远程控制超时，请重试") break
            Thread.sleep(20)
        }
        assertEquals("打开远程控制超时，请重试", toast)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(0, inFlightSize())

        // 超时后立即可重试，不被去重吞掉。
        val retry = invoke(activity, client, web, "http://127.0.0.1:$port/devices/dev-remote-1/")
        assertTrue(retry.first)
        assertNotNull(retry.second)
    }

    @Test fun sameDeviceDifferentPolicyOrPortNotMergedButIdenticalTapMerges() {
        val firstDevicesEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val cfg = FakeConfig(
            selfUrl = "https://code-rc.kimi.com/relay-self",
            devicesHttp = 500,
            onDevicesCall = { n -> if (n == 1) firstDevicesEntered.countDown() },
            beforeDevicesRespond = { n -> if (n == 1) releaseFirst.await(5, TimeUnit.SECONDS) },
        )
        val port = startFakeEngine(cfg)
        val (activity, _, web) = setupMain(port)

        DeviceSwitchCompat.openRemote(activity, web, "dev-policy", null, false, false, strictOnline = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(firstDevicesEntered.await(3, TimeUnit.SECONDS))

        // 完全相同策略与端口的连点仍合并，不重复发预检。
        DeviceSwitchCompat.openRemote(activity, web, "dev-policy", null, false, false, strictOnline = true)
        Thread.sleep(150)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, cfg.devicesCalls.get())

        // 同设备但 strictOnline=false + 官方 host 的新意图不能被旧 strict 预检合并吞掉。
        DeviceSwitchCompat.openRemote(activity, web, "dev-policy", "code-rc.kimi.com", false, false, strictOnline = false)
        val started = awaitStarted(activity, 4000)
        assertNotNull("non-strict official request must not be merged into blocked strict request; toast=${ShadowToast.getTextOfLatestToast()}", started)
        assertEquals(RemoteControlActivity::class.java.name, started!!.component?.className)
        assertEquals("https://code-rc.kimi.com/devices/dev-policy/?rc=1&from=kimi_code_cli", started.getStringExtra("url"))

        releaseFirst.countDown()
        assertNoFurtherLaunch(activity, 900)
        assertEquals("被合并的同策略连点不额外请求，新策略独立请求一次，总计 2 次", 2, cfg.devicesCalls.get())
        assertEquals(0, inFlightSize())
    }

    @Test fun launchDedupKeysByTargetUrlSoSequentialDifferentViewsBothOpen() {
        val cfg = FakeConfig(selfUrl = "https://code-rc.kimi.com/relay-self", remoteDevices = listOf("dev-view" to "online"))
        val port = startFakeEngine(cfg)
        val (activity, client, web) = setupMain(port)
        val u1 = "https://code-rc.kimi.com/devices/dev-view/?mView=project&mId=p1&rc=1"
        val u2 = "https://code-rc.kimi.com/devices/dev-view/?mView=project&mId=p2&rc=1"
        assertTrue(invokeAsync(client, web, u1))
        val s1 = awaitStarted(activity, 3000)
        assertNotNull("first view p1 must launch before second tap", s1)
        // p1 已经拉起（仍在 1.5s 启动去重窗口内），紧接着点同设备另一视图 p2：
        // 不能被按 deviceId 去重的旧 lastStart 吞掉；同时也不再触发额外残留拉起。
        assertTrue(invokeAsync(client, web, u2))
        val s2 = awaitStarted(activity, 3000)
        assertNotNull("second view p2 within 1.5s must not be swallowed by device-only launch dedup", s2)
        val u1Launched = s1!!.getStringExtra("url")
        val u2Launched = s2!!.getStringExtra("url")
        assertTrue(u1Launched!!.startsWith("https://code-rc.kimi.com/devices/dev-view/?rc=1&from=kimi_code_cli"))
        assertTrue(u2Launched!!.startsWith("https://code-rc.kimi.com/devices/dev-view/?rc=1&from=kimi_code_cli"))
        assertTrue("mId=p1" in u1Launched)
        assertTrue("mId=p2" in u2Launched)
        assertNoFurtherLaunch(activity, 500)
        assertEquals(0, inFlightSize())
    }

    @Test fun deepLinksUnderDevicesAreNotTruncatedOrIntercepted() {
        val cfg = FakeConfig()
        val port = startFakeEngine(cfg)
        val (activity, client, web) = setupMain(port)
        for (suffix in listOf(
            "/devices/dev-remote-1/sessions/sid-1",
            "/devices/dev-remote-1/sessions/sid-1/",
            "/devices/dev-remote-1/settings",
            "/devices/%FF/",
        )) {
            val url = "http://127.0.0.1:$port$suffix"
            val (handled, started) = invoke(activity, client, web, url, expectLaunch = false)
            assertFalse("must not intercept deep/malformed link $suffix", handled)
            assertNull(started)
        }
        assertFalse(cfg.paths.any { it.startsWith("/api/v1/remote-control") })
    }
}
