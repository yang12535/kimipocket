package com.kimbox.upstreamcompat

import android.webkit.WebView
import com.kimbox.KimiState
import java.net.URI

internal object DraftSlashCompat {
    private const val ASSET = "upstream-compat/draft-slash-menu-guard.js"
    @Volatile private var script: String? = null

    private fun origin(url: String?): String? {
        val uri = runCatching { URI(url ?: return null) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null) return null
        return when {
            uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") &&
                KimiState.running && uri.port == KimiState.port -> "http://${uri.host}:${uri.port}"
            uri.scheme == "https" && uri.host in setOf("code-rc.kimi.com", "code-rc.kimi.ai") &&
                uri.port in setOf(-1, 443) -> "https://${uri.host}"
            else -> null
        }
    }

    fun onPageFinished(webView: WebView, url: String?) {
        val expected = origin(url) ?: return
        if (origin(webView.url) != expected) return
        runCatching {
            val js = script ?: webView.context.assets.open(ASSET).bufferedReader().use { it.readText() }
                .also { script = it }
            // 导航可能发生在回调与 JS 真正执行之间。来源只由上面的白名单生成。
            webView.evaluateJavascript("if (location.origin === '$expected') {\n$js\n}", null)
        }
    }
}
