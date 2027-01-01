package com.kimbox

import android.content.Context
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** KCC 2.11.0 的远控注册名来自 hostname()。由主进程通过引擎改名，不依赖远控网页的登录态。 */
internal class RemoteDeviceNamer(
    desiredAlias: String,
    private val expectedLocalDeviceId: String,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val alias = cleanAlias(desiredAlias)

    enum class Outcome { RENAMED, ALREADY_NAMED, INVALID_ALIAS, TUNNEL_OFF, DEVICE_MISMATCH, CANCELLED, RETRY_EXHAUSTED }

    fun runWithRetries(
        port: Int,
        tokenProvider: () -> String,
        isCancelled: () -> Boolean,
    ): Outcome {
        if (alias.isEmpty() || alias.equals("localhost", ignoreCase = true)) return Outcome.INVALID_ALIAS
        if (!DEVICE_ID.matches(expectedLocalDeviceId)) return Outcome.DEVICE_MISMATCH
        for (delay in listOf(0L, 1000L, 2000L, 4000L, 8000L)) {
            if (delay > 0) sleeper(delay)
            if (isCancelled()) return Outcome.CANCELLED
            val result = try {
                attempt(port, tokenProvider, isCancelled)
            } catch (_: java.io.IOException) {
                null
            } catch (_: org.json.JSONException) {
                null
            }
            if (result != null) return result
        }
        return Outcome.RETRY_EXHAUSTED
    }

    /** 列表可能迟于 register_ack 更新。每次重试都重新查本机与当前别名，避免覆盖期间的改名。 */
    private fun attempt(port: Int, tokenProvider: () -> String, isCancelled: () -> Boolean): Outcome? {
        fun request(suffix: String, body: JSONObject? = null): JSONObject? {
            if (isCancelled()) return null
            val token = tokenProvider().trim()
            if (token.isEmpty()) return null
            val request = Request.Builder()
                .url("http://127.0.0.1:$port/api/v1/remote-control$suffix")
                .header("Authorization", "Bearer $token")
            if (body != null) request.patch(body.toString().toRequestBody(JSON))
            client.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val json = JSONObject(response.body?.string().orEmpty())
                return if (json.optInt("code", -1) == 0) json.optJSONObject("data") else null
            }
        }
        val status = request("") ?: return null
        when (status.optString("state")) {
            "starting" -> return null
            "on" -> if (!status.optBoolean("enabled")) return Outcome.TUNNEL_OFF
            else -> return Outcome.TUNNEL_OFF
        }
        if (status.optString("device_id") != expectedLocalDeviceId) return Outcome.DEVICE_MISMATCH
        val devices = request("/devices")?.optJSONArray("devices") ?: return null
        val self = (0 until devices.length()).mapNotNull(devices::optJSONObject)
            .singleOrNull { it.optString("device_id") == expectedLocalDeviceId } ?: return null
        val current = (self.opt("alias") as? String)?.trim() ?: return null
        if (!isDefaultAlias(current)) return Outcome.ALREADY_NAMED
        if (self.optString("status") != "online") return null
        val result = request("/devices/$expectedLocalDeviceId", JSONObject().put("alias", alias))
        return if (result?.optBoolean("ok") == true) Outcome.RENAMED else null
    }

    companion object {
        private val DEVICE_ID = Regex("[A-Za-z0-9_-]{1,160}")
        private val inFlight = AtomicBoolean(false)
        private val JSON = "application/json; charset=utf-8".toMediaType()
        // JVM HttpURLConnection 不支持 PATCH。禁止代理、重定向和自动重试，每次调用前复核引擎。
        private val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(3, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()

        private fun cleanAlias(raw: String) = raw.replace(Regex("\\s+"), " ").trim().take(50).trim()

        fun isDefaultAlias(value: String?): Boolean =
            value.isNullOrBlank() || value.trim().equals("localhost", ignoreCase = true)

        fun brandModelAlias(brandName: String?, model: String?): String {
            val brand = brandName.orEmpty().trim()
            val name = model.orEmpty().trim()
            return cleanAlias(if (name.startsWith(brand, ignoreCase = true)) name else "$brand $name")
        }

        fun launchInBackground(context: Context, port: Int) {
            if (!inFlight.compareAndSet(false, true)) return
            val app = context.applicationContext
            val engineUrl = KimiState.url
            kotlin.concurrent.thread(name = "remote-device-rename", isDaemon = true) {
                try {
                    val idFile = File(app.filesDir, "home/.kimi-code/device_id")
                    val id = idFile.readText().trim()
                    val api = EngineApi(app, port)
                    val brand = Build.BRAND.takeUnless { it.isBlank() || it == Build.UNKNOWN } ?: Build.MANUFACTURER
                    RemoteDeviceNamer(brandModelAlias(brand, Build.MODEL), id)
                        .runWithRetries(port, api::token) {
                            !KimiState.running || KimiState.port != port || engineUrl == null ||
                                KimiState.url !== engineUrl || idFile.readText().trim() != id
                        }
                } catch (_: Exception) {
                    // 文件缺失、服务关闭等情况等下次用户打开面板再试，避免记录凭据。
                } finally {
                    inFlight.set(false)
                }
            }
        }
    }
}
