package com.kimbox.upstreamcompat

import java.io.ByteArrayOutputStream
import java.net.URI

/** 本地 Web UI 的 /devices/<id> 与官方 RC 设备链接分类。纯 Kotlin，不依赖 android.net.Uri。 */
internal sealed class DeviceNav {
    data class LocalFakeDevice(val deviceId: String) : DeviceNav()
    data class OfficialRcDevice(val deviceId: String, val originHost: String, val safeQuery: String = "") : DeviceNav()
}

internal object DeviceRoute {
    private val rcHosts = setOf("code-rc.kimi.com", "code-rc.kimi.ai")

    fun classify(url: String, enginePort: Int?): DeviceNav? {
        val uri = try { URI(url) } catch (_: Exception) { return null }
        if (uri.userInfo != null) return null
        val rawPath = uri.rawPath ?: return null
        if (!rawPath.startsWith("/devices/")) return null
        val rest = rawPath.removePrefix("/devices/")
        val rawSegment = if (rest.endsWith("/")) rest.dropLast(1) else rest
        if (rawSegment.isEmpty() || '/' in rawSegment) return null
        val deviceId = decodeSegment(rawSegment) ?: return null
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        if (scheme == "http" && host in setOf("127.0.0.1", "localhost") &&
            enginePort != null && uri.port == enginePort
        ) {
            return DeviceNav.LocalFakeDevice(deviceId)
        }
        if (scheme == "https" && host in rcHosts && uri.port in setOf(-1, 443)) {
            return DeviceNav.OfficialRcDevice(deviceId, host!!, sanitizeMobileQuery(uri.rawQuery))
        }
        return null
    }

    private val allowedMobileKeys = setOf("mView", "mId", "mTab")
    private val safeQueryValue = Regex("^[A-Za-z0-9_.~%+-]{1,200}$")

    /**
     * 官方 RC 链接只放行官方移动端视图键 mView/mId/mTab（值限安全字符且 % 后必须跟两位 hex），
     * 绝不透传 token/access_token/return_origin/fragment；结果幂等可复算。
     */
    fun sanitizeMobileQuery(rawQuery: String?): String {
        if (rawQuery.isNullOrEmpty()) return ""
        val picked = linkedMapOf<String, String>()
        for (part in rawQuery.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq)
            val value = part.substring(eq + 1)
            if (key !in allowedMobileKeys || key in picked) continue
            if (!safeQueryValue.matches(value) || !hasValidPercents(value)) continue
            picked[key] = value
            if (picked.size == allowedMobileKeys.size) break
        }
        return picked.entries.joinToString("&") { (k, v) -> "$k=$v" }
    }

    private fun hasValidPercents(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            if (s[i] == '%') {
                if (i + 2 >= s.length || s[i + 1].digitToIntOrNull(16) == null || s[i + 2].digitToIntOrNull(16) == null) {
                    return false
                }
                i += 3
            } else {
                i++
            }
        }
        return true
    }

    fun encodeSegment(value: String): String {
        val out = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
            ) out.append(c.toChar()) else out.append('%').append("%02X".format(c))
        }
        return out.toString()
    }

    private fun decodeSegment(raw: String): String? {
        if (raw.isEmpty() || raw.length > 512) return null
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                bytes.write((hi shl 4) or lo)
                i += 3
            } else {
                if (ch.code > 0x7F) return null
                bytes.write(ch.code)
                i++
            }
        }
        val decoded = try {
            java.nio.charset.Charset.forName("UTF-8").newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            return null
        }
        if (decoded.isBlank() || decoded == "." || decoded == ".." || decoded.length > 128) return null
        if (decoded.any { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }) return null
        return decoded
    }
}

/** 远程页目标地址决策：绝不把本机 loopback 或 token 拼进远程 URL。 */
internal object DeviceTarget {
    fun chooseOrigin(ownTunnelUrl: String?, officialHost: String?, region: String?): String? {
        if (officialHost == "code-rc.kimi.com" || officialHost == "code-rc.kimi.ai") {
            return "https://$officialHost"
        }
        val tunnelHost = ownTunnelUrl?.let { raw ->
            try {
                val u = URI(raw)
                if (u.scheme.equals("https", true) && u.userInfo == null && u.port in setOf(-1, 443) &&
                    u.host?.lowercase() in setOf("code-rc.kimi.com", "code-rc.kimi.ai")
                ) u.host?.lowercase() else null
            } catch (_: Exception) { null }
        }
        if (tunnelHost != null) return "https://$tunnelHost"
        return when (region) {
            "global" -> "https://code-rc.kimi.ai"
            "mainland-cn" -> "https://code-rc.kimi.com"
            else -> null
        }
    }

    fun remotePageUrl(origin: String, deviceId: String, safeQuery: String = ""): String {
        require(origin == "https://code-rc.kimi.com" || origin == "https://code-rc.kimi.ai")
        val q = DeviceRoute.sanitizeMobileQuery(safeQuery)
        val suffix = if (q.isEmpty()) "" else "&$q"
        return "$origin/devices/${DeviceRoute.encodeSegment(deviceId)}/?rc=1&from=kimi_code_cli$suffix"
    }
}
