package com.kimbox.upstreamcompat

import android.app.Activity
import android.content.Context
import android.view.View
import android.webkit.WebView
import com.kimbox.KimiState
import com.kimbox.Ui

/** 上游 KCC 移动端兼容补丁统一入口。拆除步骤见仓库 upstream-compat/README.md。 */
object UpstreamCompat {
    @JvmStatic
    fun shouldOverrideUrlLoading(
        activity: Activity,
        webView: WebView,
        url: String,
        isMainFrame: Boolean,
        dark: Boolean,
    ): Boolean {
        if (!isMainFrame) return false
        return when (val nav = DeviceRoute.classify(url, KimiState.port)) {
            is DeviceNav.LocalFakeDevice -> {
                DeviceSwitchCompat.openRemote(activity, webView, nav.deviceId, null, dark, false, true)
                true
            }
            is DeviceNav.OfficialRcDevice -> {
                DeviceSwitchCompat.openRemote(activity, webView, nav.deviceId, nav.originHost, dark, false, false, nav.safeQuery)
                true
            }
            null -> false
        }
    }

    @JvmStatic
    fun onVisitedHistoryChanged(
        activity: Activity,
        webView: WebView,
        url: String?,
        dark: Boolean,
    ) {
        url ?: return
        val nav = DeviceRoute.classify(url, KimiState.port) as? DeviceNav.LocalFakeDevice ?: return
        val committed = DeviceRoute.classify(webView.url.orEmpty(), KimiState.port) as? DeviceNav.LocalFakeDevice ?: return
        if (committed.deviceId != nav.deviceId) return
        DeviceSwitchCompat.openRemote(activity, webView, nav.deviceId, null, dark, true, true)
    }

    @JvmStatic
    fun openOfficialSettings(activity: Activity, webView: WebView) {
        DesktopSettingsCompat.openOfficialSettings(activity, webView)
    }

    @JvmStatic
    fun onPageFinished(webView: WebView, url: String?) {
        KeyboardSwipeCompat.onPageFinished(webView, url)
        DraftSlashCompat.onPageFinished(webView, url)
        DesktopSettingsCompat.onPageFinished(webView, url)
    }

    @JvmStatic
    fun settingsMenuRow(activity: Activity, p: Ui.Palette, webView: WebView, beforeOpen: () -> Unit): View {
        return Ui.row(
            activity, p, "⚙", "官方完整设置",
            "账户、供应商与模型、SSH、插件等",
            inCard = true,
        ) {
            beforeOpen()
            openOfficialSettings(activity, webView)
        }
    }

    @JvmStatic
    fun handleBackPressed(webView: WebView, onResult: (consumed: Boolean) -> Unit) {
        DesktopSettingsCompat.handleBack(webView, onResult)
    }

    @JvmStatic
    fun ensureDefaultWorkspaceTrusted(
        context: Context,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        return WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, port, token, isEngineAlive)
    }

    @JvmStatic
    fun isAutoTrustEnabled(context: Context): Boolean = WorkspaceTrustCompat.isAutoTrustEnabled(context)

    @JvmStatic
    fun setAutoTrustEnabled(context: Context, enabled: Boolean): Boolean {
        return WorkspaceTrustCompat.setAutoTrustEnabled(context, enabled)
    }

    @JvmStatic
    fun isUserOptOut(context: Context): Boolean = WorkspaceTrustCompat.isUserOptOut(context)

    @JvmStatic
    fun consumeFirstTrustNotice(context: Context): Boolean = WorkspaceTrustCompat.consumeFirstTrustNotice(context)

    @JvmStatic
    fun untrustDefaultWorkspace(
        context: Context,
        port: Int,
        token: String,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        return WorkspaceTrustCompat.untrustDefaultWorkspace(context, port, token, isEngineAlive)
    }

    @JvmStatic
    fun getLastOutcome(context: Context): String = WorkspaceTrustCompat.getLastOutcome(context)

    @JvmStatic
    fun getLastDurationMs(context: Context): Long = WorkspaceTrustCompat.getLastDurationMs(context)

    @JvmStatic
    fun revokeDefaultWorkspace(
        context: Context,
        port: Int?,
        token: String?,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        return WorkspaceTrustCompat.revokeDefaultWorkspace(context, port, token, isEngineAlive)
    }

    @JvmStatic
    fun isPendingRevocation(context: Context): Boolean = WorkspaceTrustCompat.isPendingRevocation(context)

    @JvmStatic
    fun revokePendingWorkspace(
        context: Context,
        port: Int?,
        token: String?,
        isEngineAlive: () -> Boolean = { true },
    ): Boolean {
        return WorkspaceTrustCompat.revokePendingWorkspace(context, port, token, isEngineAlive)
    }

    @JvmStatic
    fun getTrustUiState(context: Context): WorkspaceTrustCompat.TrustUiState =
        WorkspaceTrustCompat.getTrustUiState(context)
}
