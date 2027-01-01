package com.kimbox

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDeviceNamerTest {
    private class FakeEngine(
        var state: String = "on",
        var deviceId: String = "self-device-id",
        var ownAlias: String = "localhost",
        var otherAlias: String = "我的电脑",
        var failPatchTimes: Int = 0,
        var emptyListTimes: Int = 0,
        var redirect: String? = null,
    ) {
        val patches = mutableListOf<Pair<String, String>>()
        val requests = mutableListOf<RecordedRequest>()

        fun server(): MockWebServer {
            val s = MockWebServer()
            s.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    synchronized(this@FakeEngine) {
                        requests.add(request)
                        val path = request.requestUrl?.encodedPath.orEmpty()
                        return when {
                            redirect != null -> MockResponse().setResponseCode(307).setHeader("Location", redirect!!)
                            path == "/api/v1/remote-control" && request.method == "GET" -> json(
                                """{"code":0,"data":{"state":"$state","enabled":${state == "on"},"device_id":"$deviceId"}}"""
                            )
                            path == "/api/v1/remote-control/devices" && request.method == "GET" -> json(
                                if (emptyListTimes > 0) {
                                    emptyListTimes--
                                    """{"code":0,"data":{"devices":[{"device_id":"other-device","alias":${JSONObject.quote(otherAlias)},"status":"online"}]}}"""
                                } else {
                                    """{"code":0,"data":{"devices":[{"device_id":"$deviceId","alias":${JSONObject.quote(ownAlias)},"status":"online"},{"device_id":"other-device","alias":${JSONObject.quote(otherAlias)},"status":"offline"}]}}"""
                                }
                            )
                            path.startsWith("/api/v1/remote-control/devices/") && request.method == "PATCH" -> {
                                if (failPatchTimes > 0) {
                                    failPatchTimes--
                                    MockResponse().setResponseCode(500).setBody("""{"code":50001,"msg":"retry"}""")
                                } else {
                                    val target = path.removePrefix("/api/v1/remote-control/devices/")
                                    val alias = JSONObject(request.body.readUtf8()).getString("alias")
                                    patches.add(target to alias)
                                    if (target == deviceId) ownAlias = alias
                                    json("""{"code":0,"data":{"ok":true}}""")
                                }
                            }
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                }
            }
            s.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            return s
        }

        private fun json(body: String) = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
    }

    private fun runNamer(
        engine: FakeEngine,
        alias: String = "Firebat U4E",
        expectedLocalDeviceId: String = "self-device-id",
        isCancelled: () -> Boolean = { false },
    ): Pair<RemoteDeviceNamer.Outcome, List<Long>> {
        val server = engine.server()
        try {
            val delays = mutableListOf<Long>()
            val outcome = RemoteDeviceNamer(
                desiredAlias = alias,
                expectedLocalDeviceId = expectedLocalDeviceId,
                sleeper = { delays.add(it) },
            ).runWithRetries(
                port = server.port,
                tokenProvider = { "synthetic-token" },
                isCancelled = isCancelled,
            )
            assertTrue(engine.requests.all { it.getHeader("Authorization") == "Bearer synthetic-token" })
            return outcome to delays
        } finally {
            server.shutdown()
        }
    }

    @Test fun localhostSelfIsRenamedToBrandModelWithoutTouchingOtherDevices() {
        val engine = FakeEngine(ownAlias = "localhost", otherAlias = "localhost")
        val (outcome, delays) = runNamer(engine)
        assertEquals(RemoteDeviceNamer.Outcome.RENAMED, outcome)
        assertTrue(delays.isEmpty())
        assertEquals("Firebat U4E", engine.ownAlias)
        assertEquals("localhost", engine.otherAlias)
        assertEquals(1, engine.patches.size)
        assertEquals("self-device-id", engine.patches.single().first)
        assertFalse(engine.requests.any { it.requestUrl?.encodedPath?.contains("other-device") == true })
    }

    @Test fun customNameAndCaseInsensitiveHostnameVariantAreHandledSeparately() {
        val custom = FakeEngine(ownAlias = "妈妈的手机")
        assertEquals(RemoteDeviceNamer.Outcome.ALREADY_NAMED, runNamer(custom).first)
        assertTrue(custom.patches.isEmpty())

        val uppercase = FakeEngine(ownAlias = "  LocalHost ")
        assertEquals(RemoteDeviceNamer.Outcome.RENAMED, runNamer(uppercase).first)
        assertEquals("Firebat U4E", uppercase.ownAlias)
    }

    @Test fun invalidDesiredAliasNeverPatches() {
        val engine = FakeEngine(ownAlias = "localhost")
        assertEquals(RemoteDeviceNamer.Outcome.INVALID_ALIAS, runNamer(engine, alias = "   ").first)
        assertEquals(RemoteDeviceNamer.Outcome.INVALID_ALIAS, runNamer(engine, alias = "localhost").first)
        assertTrue(engine.patches.isEmpty())
    }

    @Test fun retriesCoverTransientPatchFailureWithBoundedAttempts() {
        val engine = FakeEngine(ownAlias = "localhost", failPatchTimes = 2)
        val (outcome, delays) = runNamer(engine)
        assertEquals(RemoteDeviceNamer.Outcome.RENAMED, outcome)
        assertEquals(1, engine.patches.size)
        assertEquals(listOf(1_000L, 2_000L), delays)

        val failing = FakeEngine(ownAlias = "localhost", failPatchTimes = 99)
        val (exhausted, backoff) = runNamer(failing)
        assertEquals(RemoteDeviceNamer.Outcome.RETRY_EXHAUSTED, exhausted)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L), backoff)
        assertTrue(failing.patches.isEmpty())
    }

    @Test fun retriesWhenOwnDeviceNotYetListedByCloud() {
        val engine = FakeEngine(ownAlias = "localhost", emptyListTimes = 2)
        assertEquals(RemoteDeviceNamer.Outcome.RENAMED, runNamer(engine).first)
        assertEquals("Firebat U4E", engine.ownAlias)
    }

    @Test fun stopsEarlyWhenTunnelOffDeviceMismatchOrCancelled() {
        val off = FakeEngine(state = "off")
        assertEquals(RemoteDeviceNamer.Outcome.TUNNEL_OFF, runNamer(off).first)
        assertTrue(off.patches.isEmpty())

        val mismatch = FakeEngine(deviceId = "someone-elses-device")
        assertEquals(
            RemoteDeviceNamer.Outcome.DEVICE_MISMATCH,
            runNamer(mismatch, expectedLocalDeviceId = "expected-self-id").first,
        )
        assertTrue(mismatch.patches.isEmpty())

        val cancelled = FakeEngine()
        assertEquals(RemoteDeviceNamer.Outcome.CANCELLED, runNamer(cancelled, isCancelled = { true }).first)
        assertTrue(cancelled.requests.isEmpty())
    }

    @Test fun brandModelFormattingAvoidsDuplicateManufacturerAndCapsLength() {
        assertEquals("Firebat U4E", RemoteDeviceNamer.brandModelAlias("Firebat", "U4E"))
        assertEquals("Xiaomi 14", RemoteDeviceNamer.brandModelAlias("Xiaomi", "Xiaomi 14"))
        assertEquals("Google Pixel 8", RemoteDeviceNamer.brandModelAlias("Google", "Pixel 8"))
        assertEquals("ModelOnly", RemoteDeviceNamer.brandModelAlias("  ", " ModelOnly "))
        assertEquals("BrandOnly", RemoteDeviceNamer.brandModelAlias("BrandOnly", ""))
        val long = RemoteDeviceNamer.brandModelAlias("A", "B".repeat(100))
        assertEquals(50, long.length)
    }

    @Test fun redirectsNeverReceiveTheEngineToken() {
        MockWebServer().use { other ->
            other.start()
            val engine = FakeEngine(redirect = other.url("/unexpected").toString())
            assertEquals(RemoteDeviceNamer.Outcome.RETRY_EXHAUSTED, runNamer(engine).first)
            assertEquals(0, other.requestCount)
        }
    }

    @Test fun rechecksBeforePatchAndRejectsInvalidIds() {
        val engine = FakeEngine()
        assertEquals(RemoteDeviceNamer.Outcome.DEVICE_MISMATCH, runNamer(engine, expectedLocalDeviceId = "..").first)
        assertTrue(engine.requests.isEmpty())
        assertEquals(RemoteDeviceNamer.Outcome.CANCELLED, runNamer(engine, isCancelled = { engine.requests.size >= 2 }).first)
        assertEquals(2, engine.requests.size)
        assertTrue(engine.patches.isEmpty())
    }
}
