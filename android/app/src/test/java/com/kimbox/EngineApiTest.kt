package com.kimbox

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class EngineApiTest {
    @Test fun putSubmitsIdempotentPromptWithoutChangingResponseContract() {
        val server = MockWebServer()
        server.start()
        val oldRunning = KimiState.running
        val oldPort = KimiState.port
        try {
            server.enqueue(MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":0,"data":{"submitted":true,"prompt_id":"memory-batch"}}"""))
            val context = RuntimeEnvironment.getApplication()
            val token = File(context.filesDir, "home/.kimi-code/server.token")
            token.parentFile!!.mkdirs()
            token.writeText("test-token")
            KimiState.running = true
            KimiState.port = server.port

            val result = EngineApi(context, server.port).request(
                "/api/v1/sessions/session_a/prompts/memory-batch",
                JSONObject().put("content", org.json.JSONArray().put(JSONObject()
                    .put("type", "text").put("text", "organize"))),
                method = "PUT",
            )

            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("PUT", request.method)
            assertEquals("Bearer test-token", request.getHeader("Authorization"))
            assertEquals("/api/v1/sessions/session_a/prompts/memory-batch", request.path)
            assertEquals("organize", JSONObject(request.body.readUtf8())
                .getJSONArray("content").getJSONObject(0).getString("text"))
            assertEquals("memory-batch", result.getString("prompt_id"))
        } finally {
            KimiState.running = oldRunning
            KimiState.port = oldPort
            server.shutdown()
        }
    }
}
