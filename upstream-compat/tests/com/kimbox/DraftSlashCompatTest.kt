package com.kimbox

import android.webkit.ValueCallback
import android.webkit.WebView
import com.kimbox.upstreamcompat.UpstreamCompat
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DraftSlashCompatTest {
    @Test fun guardOnlyRunsOnMatchingTrustedWebViewOrigins() {
        val previous = KimiState.port to KimiState.running
        val calls = mutableListOf<String>()
        val web = object : WebView(RuntimeEnvironment.getApplication()) {
            var current = ""
            override fun getUrl() = current
            override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                if ("__kimboxDraftSlashGuardV1" in script) calls.add(script.substringBefore('\n'))
            }
        }
        fun visit(url: String, current: String = url) {
            web.current = current
            UpstreamCompat.onPageFinished(web, url)
        }
        try {
            KimiState.port = 19001
            KimiState.running = true
            visit("http://127.0.0.1:19001/#token=synthetic")
            visit("http://localhost:19001/")
            visit("http://127.0.0.1:17234/")
            visit("http://127.0.0.1:19001/", "http://127.0.0.1:19002/")
            KimiState.running = false
            visit("http://localhost:19001/")
            visit("https://code-rc.kimi.com/devices/phone/")
            visit("https://code-rc.kimi.ai:443/")
            visit("https://code-rc.kimi.com:444/")
            visit("https://x@code-rc.kimi.com/")
            visit("https://code-rc.kimi.com.example.org/")
            visit("https://code-rc.kimi.com/", "https://example.org/")
            assertEquals(listOf("http://127.0.0.1:19001", "http://localhost:19001",
                "https://code-rc.kimi.com", "https://code-rc.kimi.ai").map { "if (location.origin === '$it') {" }, calls)
        } finally {
            KimiState.port = previous.first
            KimiState.running = previous.second
            web.destroy()
        }
    }
}
