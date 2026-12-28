package com.kimbox

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class MemoryWorkspaceTest {
    @Test fun createsAndConfirmsDedicatedTrustedWorkspace() {
        val server = MockWebServer()
        server.start()
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        try {
            val context = RuntimeEnvironment.getApplication()
            val root = File(context.filesDir, "home/memory")
            val responses = listOf(
                """{"code":0,"data":{"items":[]}}""",
                """{"code":0,"data":{"id":"wm_12345678-1234-1234-1234-123456789abc","root":"${root.path}"}}""",
                """{"code":0,"data":{"trusted":false}}""",
                """{"code":0,"data":{"trusted":true}}""",
                """{"code":0,"data":{"trusted":true}}""",
            )
            responses.forEach { body ->
                server.enqueue(MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/json").setBody(body))
            }
            val token = File(context.filesDir, "home/.kimi-code/server.token")
            token.parentFile!!.mkdirs()
            token.writeText("test-token")
            KimiState.running = true
            KimiState.port = server.port

            val id = MemoryWorkspace(EngineApi(context, server.port), root).ensureTrusted()

            assertEquals("wm_12345678-1234-1234-1234-123456789abc", id)
            val create = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("GET", create.method)
            val register = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("POST", register.method)
            val body = JSONObject(register.body.readUtf8())
            assertEquals(root.canonicalPath, body.getString("root"))
            assertEquals("记忆整理", body.getString("name"))
            assertTrue(body.getString("idempotency_key")
                .matches(Regex("^kimipocket-memory-workspace-v1-[0-9a-f]{64}$")))
            assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
            assertEquals("POST", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
            assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
        } finally {
            KimiState.running = oldRunning
            KimiState.port = oldPort
            server.shutdown()
        }
    }
}
