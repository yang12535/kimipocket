package com.kimbox.upstreamcompat

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.security.MessageDigest

/** 纯 Kotlin 决策核心：不引用 android.* 或 org.json，可在无 Robolectric 的单测中直接运行。 */
internal object WorkspaceTrustCore {
    const val WORKSPACE_NAME = "默认工作目录"
    private const val IDEMPOTENCY_PREFIX = "kimipocket-default-workspace-v1-"
    private val SAFE_WORKSPACE_ID = Regex("^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,199}$")

    data class WorkspaceItem(val id: String, val dirPath: String)

    interface Gateway {
        fun listWorkspaces(): List<WorkspaceItem>
        fun createWorkspace(dirPath: String, name: String, idempotencyKey: String): WorkspaceItem
        fun getTrust(workspaceId: String): Boolean
        fun trustWorkspace(workspaceId: String): Boolean
    }

    data class EnsureResult(
        val workspaceId: String,
        val createdWorkspace: Boolean,
        val wroteTrust: Boolean,
        val trusted: Boolean,
    )

    /**
     * 纯路径字符串归一化（对齐上游 POSIX workspaceRootKey 的字符串格式）：反斜杠转正斜杠、去尾部多余斜杠。
     * 仅用于比较目录路径字符串；上游 API 的 JSON 字段名固定叫 "root"（含义是目录路径字符串，与 Linux root 用户无关），
     * 本补丁实际只传 App 私有 workspace/ 目录，并在 ensureDefaultWorkspace 中明确拒绝文件系统根目录 "/"。
     */
    fun normalizeDirPath(dirPath: String): String {
        val slashed = dirPath.replace('\\', '/')
        val stripped = slashed.trimEnd('/')
        return stripped.ifEmpty { "/" }
    }

    /**
     * 按规范化工作区目录路径派生幂等键：上游按键命中后直接返回旧 id、不核对该项的目录路径，
     * 若固定同一个 key，外部目录与内部回退目录切换后会永久命中旧目录项而失败。
     */
    fun idempotencyKey(normalizedDirPath: String): String {
        val hex = MessageDigest.getInstance("SHA-256")
            .digest(normalizedDirPath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return IDEMPOTENCY_PREFIX + hex.take(16)
    }

    /** 首字符必须是字母/数字/_/-，从而排除 "."、".." 及任何点开头的路径段；总长 1..200。 */
    fun isSafeWorkspaceId(id: String): Boolean = SAFE_WORKSPACE_ID.matches(id)

    /**
     * 兼容层结束后是否允许发布引擎 UI 状态：必须 token 已就绪、服务未停止、当前进程未被替换且进程仍存活。
     * 任一不满足时调用方不得发布 url/running，也不得提前 break，必须落入原有统一退出清理/重启流程。
     */
    fun shouldPublishEngineUi(
        hasToken: Boolean,
        stopped: Boolean,
        processIdentityMatches: Boolean,
        processAlive: Boolean,
    ): Boolean = hasToken && !stopped && processIdentityMatches && processAlive

    /**
     * 只对 [rawDirPath] 这一个 App 私有默认目录登记并信任；绝不触碰或信任列表里的其他工作目录，
     * 也绝不把文件系统根目录 "/" 当作工作区。
     * list 失败直接抛出由上层重试，绝不盲建重复工作区。
     */
    fun ensureDefaultWorkspace(gateway: Gateway, rawDirPath: String): EnsureResult {
        require(rawDirPath.isNotBlank()) { "workspace directory path must not be blank" }
        val normalized = normalizeDirPath(rawDirPath)
        require(normalized.startsWith('/') && normalized.length > 1) {
            "workspace directory must be an absolute non-root directory path"
        }

        val existing = gateway.listWorkspaces().firstOrNull { normalizeDirPath(it.dirPath) == normalized }
        val item = existing ?: gateway.createWorkspace(normalized, WORKSPACE_NAME, idempotencyKey(normalized))
        if (!isSafeWorkspaceId(item.id) || normalizeDirPath(item.dirPath) != normalized) {
            throw IOException("workspace item invalid")
        }

        if (gateway.getTrust(item.id)) {
            return EnsureResult(item.id, createdWorkspace = existing == null, wroteTrust = false, trusted = true)
        }
        val posted = gateway.trustWorkspace(item.id)
        val confirmed = gateway.getTrust(item.id)
        return EnsureResult(
            workspaceId = item.id,
            createdWorkspace = existing == null,
            wroteTrust = true,
            trusted = posted && confirmed,
        )
    }
}

/**
 * 问题 5 兼容：上游 KCC 默认开启 workspace.requireTrust=true，且新装 kimi web 不预登记工作区，
 * 导致默认工作目录不在工作区列表里、发送消息被要求“请先选择工作空间”，手动加目录后又被“信任此项目”拦截。
 * 在 WebView 加载前（引擎健康检查与 server token 就绪后）调官方 REST 自动登记并信任 App 自带默认工作目录。
 * 不关闭全局信任门槛、不设 KIMI_CODE_TRUST_WORKSPACE，其他用户自加目录仍需手动信任。
 */
object WorkspaceTrustCompat {
    private const val TAG = "kimbox"
    private const val MAX_ATTEMPTS = 3
    private const val OVERALL_BUDGET_MS = 8_000L
    private const val CONNECT_TIMEOUT_CAP_MS = 1_500L
    private const val READ_TIMEOUT_CAP_MS = 3_000L
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    private class EngineInactiveException : Exception("engine process inactive")
    private class BudgetExceededException : Exception("workspace trust time budget exhausted")

    private fun isEngineAliveSafe(isEngineAlive: () -> Boolean): Boolean =
        try { isEngineAlive() } catch (_: Throwable) { false }

    private fun remainingMs(deadlineNanos: Long): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L

    @JvmStatic
    fun ensureDefaultWorkspaceTrusted(
        context: Context,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        return try {
            if (port !in 1..65535 || token.isBlank() || !isEngineAliveSafe(isEngineAlive)) {
                false
            } else {
                val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "workspace")
                ensureDefaultWorkspaceDir(dir, port, token, isEngineAlive)
            }
        } catch (t: Throwable) {
            if (t is InterruptedException || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            Log.w(TAG, "default workspace trust entry failed: ${t.javaClass.simpleName ?: "unknown"}")
            false
        }
    }

    internal fun ensureDefaultWorkspaceDir(
        dir: File,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
        budgetMs: Long = OVERALL_BUDGET_MS,
    ): Boolean {
        if (port !in 1..65535 || token.isBlank() || budgetMs <= 0) return false
        val deadline = System.nanoTime() + budgetMs * 1_000_000L
        return try {
            if (!isEngineAliveSafe(isEngineAlive)) return false
            if (Files.isSymbolicLink(dir.toPath())) {
                Log.w(TAG, "default workspace trust skipped: symlink dir")
                return false
            }
            if (!dir.isDirectory && !dir.mkdirs()) {
                Log.w(TAG, "default workspace trust skipped: mkdir failed")
                return false
            }

            val gateway = HttpGateway(port, token, isEngineAlive, deadline)
            var lastError = "unknown"
            repeat(MAX_ATTEMPTS) { attempt ->
                if (!isEngineAliveSafe(isEngineAlive)) return false
                if (remainingMs(deadline) <= 0) {
                    Log.w(TAG, "default workspace trust aborted: time budget exhausted")
                    return false
                }
                try {
                    val res = WorkspaceTrustCore.ensureDefaultWorkspace(gateway, dir.absolutePath)
                    if (res.trusted) {
                        if (!isEngineAliveSafe(isEngineAlive) || remainingMs(deadline) <= 0) return false
                        Log.i(TAG, "default workspace ready (created=${res.createdWorkspace}, wroteTrust=${res.wroteTrust})")
                        return true
                    }
                    lastError = "trust unconfirmed"
                } catch (e: EngineInactiveException) {
                    Log.w(TAG, "default workspace trust aborted: engine inactive")
                    return false
                } catch (e: BudgetExceededException) {
                    Log.w(TAG, "default workspace trust aborted: time budget exhausted")
                    return false
                } catch (t: Throwable) {
                    if (t is InterruptedException || Thread.currentThread().isInterrupted) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                    lastError = t.javaClass.simpleName ?: "unknown"
                }
                if (attempt < MAX_ATTEMPTS - 1 &&
                    !sleepWithChecks(400L * (attempt + 1), isEngineAlive, deadline)
                ) {
                    Log.w(TAG, "default workspace trust aborted during backoff")
                    return false
                }
            }
            // 不打印 token、URL query 或响应原文；只记录异常类名。
            Log.w(TAG, "default workspace trust failed after $MAX_ATTEMPTS attempts: $lastError")
            false
        } catch (t: Throwable) {
            if (t is InterruptedException || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            Log.w(TAG, "default workspace trust failed: ${t.javaClass.simpleName ?: "unknown"}")
            false
        }
    }

    /** 把退避拆成 <=100ms 小片，引擎退出/停止/替换后最多 100ms 内中止，不再发任何带 token 的请求。 */
    private fun sleepWithChecks(
        totalMs: Long,
        isEngineAlive: () -> Boolean,
        deadlineNanos: Long,
    ): Boolean {
        var left = minOf(totalMs, remainingMs(deadlineNanos))
        while (left > 0) {
            if (!isEngineAliveSafe(isEngineAlive) || remainingMs(deadlineNanos) <= 0) return false
            val slice = minOf(100L, left)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            left -= slice
        }
        return isEngineAliveSafe(isEngineAlive) && remainingMs(deadlineNanos) > 0
    }

    private class HttpGateway(
        private val port: Int,
        private val token: String,
        private val isEngineAlive: () -> Boolean,
        private val deadlineNanos: Long,
    ) : WorkspaceTrustCore.Gateway {
        override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
            val data = request("GET", "/api/v1/workspaces", null)
            val arr = data.optJSONArray("items") ?: throw IOException("workspaces items missing")
            val out = ArrayList<WorkspaceTrustCore.WorkspaceItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val dirPath = obj.optString("root", "")
                if (id.isNotEmpty() && dirPath.isNotEmpty()) out.add(WorkspaceTrustCore.WorkspaceItem(id, dirPath))
            }
            return out
        }

        override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String): WorkspaceTrustCore.WorkspaceItem {
            val body = JSONObject()
                // 上游 workspaceCreateSchema 的字段名固定为 "root"，值是目录绝对路径字符串（非超级用户含义）
                .put("root", dirPath)
                .put("name", name)
                .put("idempotency_key", idempotencyKey)
            val data = request("POST", "/api/v1/workspaces", body)
            return toItem(data)
        }

        override fun getTrust(workspaceId: String): Boolean {
            val data = request("GET", trustPath(workspaceId), null)
            if (!data.has("trusted")) throw IOException("trusted field missing")
            return data.optBoolean("trusted", false)
        }

        override fun trustWorkspace(workspaceId: String): Boolean {
            val data = request("POST", trustPath(workspaceId), JSONObject())
            if (!data.has("trusted")) throw IOException("trusted field missing")
            return data.optBoolean("trusted", false)
        }

        private fun toItem(data: JSONObject): WorkspaceTrustCore.WorkspaceItem {
            val id = data.optString("id", "")
            val dirPath = data.optString("root", "")
            if (id.isEmpty() || dirPath.isEmpty()) throw IOException("workspace id or directory path missing")
            return WorkspaceTrustCore.WorkspaceItem(id, dirPath)
        }

        private fun trustPath(workspaceId: String): String {
            if (!WorkspaceTrustCore.isSafeWorkspaceId(workspaceId)) throw IOException("unsafe workspace id")
            return "/api/v1/workspaces/${URLEncoder.encode(workspaceId, "UTF-8")}/trust"
        }

        private fun request(method: String, path: String, body: JSONObject?): JSONObject {
            if (!isEngineAliveSafe(isEngineAlive)) throw EngineInactiveException()
            val budget = remainingMs(deadlineNanos)
            if (budget <= 0) throw BudgetExceededException()
            val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = minOf(CONNECT_TIMEOUT_CAP_MS, budget).coerceAtLeast(100L).toInt()
                connection.readTimeout = minOf(READ_TIMEOUT_CAP_MS, budget).coerceAtLeast(100L).toInt()
                connection.requestMethod = method
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept", "application/json")
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                if (code != 200) {
                    try { connection.errorStream?.close() } catch (_: Throwable) {}
                    throw IOException("HTTP $code")
                }
                val text = connection.inputStream.use { it.readLimited(MAX_RESPONSE_BYTES).toString(Charsets.UTF_8) }
                val envelope = JSONObject(text)
                if (envelope.optInt("code", -1) != 0) {
                    throw IOException("envelope code ${envelope.optInt("code", -1)}")
                }
                return envelope.optJSONObject("data") ?: JSONObject()
            } finally {
                connection.disconnect()
            }
        }

        private fun InputStream.readLimited(limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                if (!isEngineAliveSafe(isEngineAlive)) throw EngineInactiveException()
                if (remainingMs(deadlineNanos) <= 0) throw BudgetExceededException()
                val n = read(buffer)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > limit) throw IOException("response too large")
                out.write(buffer, 0, n)
            }
        }
    }
}
