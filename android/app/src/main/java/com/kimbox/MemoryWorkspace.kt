package com.kimbox

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest

internal class MemoryWorkspace(
    private val api: EngineApi,
    private val root: File,
) {
    fun ensureTrusted(): String {
        val canonicalRoot = root.canonicalFile
        if (java.nio.file.Files.isSymbolicLink(root.toPath()) ||
            (canonicalRoot.exists() && !canonicalRoot.isDirectory) ||
            (!canonicalRoot.exists() && !canonicalRoot.mkdirs())
        ) {
            throw IOException("记忆工作区不可用")
        }
        val expectedPath = canonicalRoot.path.trimEnd('/')
        val existing = api.request("/api/v1/workspaces")
            .optJSONArray("items")?.let { items ->
                (0 until items.length()).mapNotNull(items::optJSONObject)
                    .firstOrNull { it.optString("root").trimEnd('/') == expectedPath }
            }
        val workspace = existing ?: api.request("/api/v1/workspaces", JSONObject()
            .put("root", expectedPath)
            .put("name", "记忆整理")
            .put("idempotency_key", "kimipocket-memory-workspace-v1-${sha256(expectedPath)}"))
        val id = workspace.optString("id")
        if (!SAFE_ID.matches(id) || workspace.optString("root").trimEnd('/') != expectedPath) {
            throw IOException("记忆工作区登记信息无效")
        }
        val path = "/api/v1/workspaces/${URLEncoder.encode(id, "UTF-8")}/trust"
        if (!api.request(path).optBoolean("trusted", false)) {
            api.request(path, JSONObject())
        }
        if (!api.request(path).optBoolean("trusted", false)) {
            throw IOException("记忆工作区信任未确认")
        }
        return id
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        private val SAFE_ID = Regex("^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,199}$")
    }
}
