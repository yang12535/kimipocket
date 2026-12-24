package com.kimbox.upstreamcompat

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.widget.Toast

/**
 * Issue #36.3：在手机 UI 内桥接打开 KCC 官方完整 `SettingsDialog`（桌面设置页）。
 *
 * 属于上游兼容补丁：官方若在移动端原生提供完整设置入口，按
 * `upstream-compat/DESKTOP-SETTINGS.md` 的拆除条件整组移除即可。
 */
object DesktopSettingsCompat {
    private const val GUARD_ASSET = "upstream-compat/desktop-settings-guard.js"
    private const val OPEN_ASSET = "upstream-compat/desktop-settings-open.js"
    private const val BACK_ASSET = "upstream-compat/desktop-settings-back.js"

    private const val MAX_OPEN_RETRIES = 3
    private const val OPEN_RETRY_DELAY_MS = 500L
    private const val BACK_CALLBACK_TIMEOUT_MS = 600L

    private const val TOAST_UNSUPPORTED = "当前引擎版本不支持官方完整设置页"
    private const val TOAST_OPEN_FAILED = "打开官方设置失败，请刷新页面后重试"

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var cachedGuardJs: String? = null

    @Volatile
    private var cachedOpenJs: String? = null

    @Volatile
    private var cachedBackJs: String? = null

    @JvmStatic
    fun onPageFinished(webView: WebView, url: String?) {
        if (url.isNullOrEmpty()) return
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return
        }
        runCatching {
            webView.post {
                runCatching {
                    val js = loadScript(webView, GUARD_ASSET, cachedGuardJs)
                    if (cachedGuardJs == null && js != null) cachedGuardJs = js
                    if (js != null) webView.evaluateJavascript(js, null)
                }
            }
        }
    }

    @JvmStatic
    fun openOfficialSettings(activity: Activity, webView: WebView) {
        runOnMain {
            attemptOpen(activity, webView, retryCount = 0)
        }
    }

    @JvmStatic
    fun handleBack(webView: WebView, onResult: (consumed: Boolean) -> Unit) {
        val mainHandlerLocal = Handler(Looper.getMainLooper())
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val finishOnce: (Boolean) -> Unit = { value ->
            if (finished.compareAndSet(false, true)) {
                try {
                    onResult(value)
                } catch (_: Exception) {
                    // Never let caller exceptions re-enter fallback and call onResult a second time.
                }
            }
        }
        val js = try {
            loadScript(webView, BACK_ASSET, cachedBackJs).also {
                if (cachedBackJs == null && it != null) cachedBackJs = it
            }
        } catch (_: Exception) {
            null
        }
        if (js == null) {
            finishOnce(false)
            return
        }
        // 原生超时与 JS 自查共用同一个墙上时钟截止点，消除读脚本耗时与两次取时钟的偏差。
        val deadlineMs = System.currentTimeMillis() + BACK_CALLBACK_TIMEOUT_MS
        val timeoutDelayMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
        mainHandlerLocal.postDelayed({ finishOnce(false) }, timeoutDelayMs)
        val guardedJs = "window.__kpBackDeadlineMs = $deadlineMs;\n$js"

        val task = Runnable {
            try {
                if (finished.get()) return@Runnable
                if (System.currentTimeMillis() >= deadlineMs) {
                    finishOnce(false)
                } else {
                    webView.evaluateJavascript(guardedJs) { raw ->
                        finishOnce(parseToken(raw).let { it.isNotEmpty() && it != "null" })
                    }
                }
            } catch (_: Exception) {
                finishOnce(false)
            }
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                task.run()
            } else {
                webView.post(task)
            }
        } catch (_: Exception) {
            finishOnce(false)
        }
    }

    private fun attemptOpen(activity: Activity, webView: WebView, retryCount: Int) {
        if (activity.isFinishing || activity.isDestroyed) return
        val js = loadScript(webView, OPEN_ASSET, cachedOpenJs)
        if (cachedOpenJs == null && js != null) cachedOpenJs = js
        if (js == null) {
            showToastSafely(activity, TOAST_UNSUPPORTED)
            return
        }
        try {
            webView.evaluateJavascript(js) { raw ->
                runCatching {
                    if (activity.isFinishing || activity.isDestroyed) return@runCatching
                    when (val token = parseToken(raw)) {
                        "opened", "already-open" -> Unit
                        "not-ready" -> {
                            if (retryCount < MAX_OPEN_RETRIES) {
                                mainHandler.postDelayed({
                                    if (!activity.isFinishing && !activity.isDestroyed) {
                                        attemptOpen(activity, webView, retryCount + 1)
                                    }
                                }, OPEN_RETRY_DELAY_MS)
                            } else {
                                showToastSafely(activity, TOAST_UNSUPPORTED)
                            }
                        }
                        "error" -> showToastSafely(activity, TOAST_OPEN_FAILED)
                        "unsupported" -> showToastSafely(activity, TOAST_UNSUPPORTED)
                        else -> {
                            if (token.isEmpty()) {
                                showToastSafely(activity, TOAST_OPEN_FAILED)
                            } else {
                                showToastSafely(activity, TOAST_UNSUPPORTED)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            showToastSafely(activity, TOAST_OPEN_FAILED)
        }
    }

    private fun loadScript(webView: WebView, assetPath: String, cached: String?): String? {
        cached?.let { return it }
        return runCatching {
            webView.context.applicationContext.assets.open(assetPath)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }.getOrNull()
    }

    private fun parseToken(raw: String?): String {
        if (raw == null) return ""
        return raw.trim().removeSurrounding("\"").trim()
    }

    private fun showToastSafely(activity: Activity, message: String) {
        runCatching {
            if (!activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post { runCatching { block() } }
            }
        } catch (_: Exception) {
            // Never crash caller on WebView/Activity teardown.
        }
    }
}
