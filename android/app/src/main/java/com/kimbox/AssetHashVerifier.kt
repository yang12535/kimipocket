package com.kimbox

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** 安装前按可信清单 runtime.sha256 校验 runtime.pkg / kimihome.pkg，防坏包破坏现有运行环境。 */
internal object AssetHashVerifier {
    const val MANIFEST_ASSET = "runtime.sha256"

    fun parseExpectedHash(manifestText: String, fileName: String): String? {
        var found: String? = null
        for (rawLine in manifestText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val tokens = line.split(Regex("\\s+"))
            if (tokens.size < 2) continue
            val hash = tokens[0].lowercase()
            val name = tokens[1].removePrefix("*")
            if (name != fileName) continue
            if (!hash.matches(Regex("[0-9a-f]{64}"))) return null
            if (found != null && found != hash) return null
            found = hash
        }
        return found
    }

    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyStream(input: InputStream, expectedSha256: String): Boolean {
        return sha256Hex(input) == expectedSha256.lowercase()
    }

    fun verifyAsset(ctx: Context, assetName: String, inputOpener: (() -> InputStream)? = null) {
        val manifestText = try {
            ctx.assets.open(MANIFEST_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (t: Exception) {
            throw IOException("缺少运行时可信哈希清单资产 $MANIFEST_ASSET，拒绝安装未校验包", t)
        }
        val expected = parseExpectedHash(manifestText, assetName)
            ?: throw IOException("清单 $MANIFEST_ASSET 中缺少 $assetName 的有效 SHA-256，拒绝安装")
        val actual = try {
            val input = inputOpener?.invoke() ?: ctx.assets.open(assetName)
            input.use { sha256Hex(it) }
        } catch (t: Exception) {
            throw IOException("无法读取运行时资产 $assetName 进行哈希校验", t)
        }
        if (actual != expected) {
            throw IOException("$assetName SHA-256 与可信清单不符（期望 $expected，实际 $actual），已中止解压以保护现有数据")
        }
    }
}
