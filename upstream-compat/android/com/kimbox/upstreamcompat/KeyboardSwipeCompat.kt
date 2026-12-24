package com.kimbox.upstreamcompat

import android.webkit.WebView

/**
 * Issue #36.1：微信输入法左右滑光标触发 WebView 空间导航，把焦点推出 ProseMirror
 * 输入框（落到上下文环/附件/发送按钮）并收起键盘。该滑动走输入法的外接键盘式
 * 按键下发通道（模拟键盘候选适配），`sendKeyEvent(DPAD_*)` 绕过输入法候选处理
 * 直达 WebView；组合态边界或组合结束后的积压连发同样会触发空间导航。
 *
 * 只需在 WebViewClient.onPageFinished 调用 [onPageFinished]。
 * 护栏挂在 window 冒泡阶段，统一拦截所有未被上游消费的水平方向键并用
 * Selection.modify 移动光标（候选窗内的翻页方向键由输入法自身消费，不进 DOM）；
 * SPA 内部路由切换与 composer 重建均持续生效；
 * 页面 reload / 跨域跳转后由 onPageFinished 重新注入，脚本自身幂等。
 */
object KeyboardSwipeCompat {
    private const val ASSET_PATH = "upstream-compat/composer-arrow-guard.js"

    @Volatile
    private var cachedScript: String? = null

    @JvmStatic
    fun onPageFinished(webView: WebView, url: String?) {
        install(webView)
    }

    @JvmStatic
    fun install(webView: WebView) {
        val js = cachedScript ?: runCatching {
            webView.context.applicationContext.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.onSuccess { cachedScript = it }.getOrNull() ?: return
        runCatching { webView.evaluateJavascript(js, null) }
    }
}
