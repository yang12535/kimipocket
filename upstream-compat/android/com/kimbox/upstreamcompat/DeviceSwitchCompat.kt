package com.kimbox.upstreamcompat

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebView
import android.widget.Toast
import com.kimbox.EngineApi
import com.kimbox.KimiState
import com.kimbox.RemoteControlActivity
import java.util.WeakHashMap
import org.json.JSONObject

internal object DeviceSwitchCompat {
    private const val IN_FLIGHT_TTL_MS = 10_000L
    private const val LAUNCH_DEDUP_MS = 1_500L

    private data class Pending(
        val id: Long,
        val startedAt: Long,
        val port: Int,
        val strictOnline: Boolean,
        val officialHost: String?,
        val safeQuery: String,
    ) {
        fun matchesRequest(port: Int, strictOnline: Boolean, officialHost: String?, safeQuery: String): Boolean =
            this.port == port && this.strictOnline == strictOnline &&
                this.officialHost == officialHost && this.safeQuery == safeQuery
    }

    private val lock = Any()
    private val inFlight = mutableMapOf<String, Pending>()
    private val lastStart = mutableMapOf<String, Long>()
    private val latestIntentByActivity = WeakHashMap<Activity, Pending>()
    private var nextIntentId = 0L
    private var currentToast: Toast? = null

    /**
     * @param strictOnline true 用于本地假切换（必须确认设备列表里目标明确在线才拉起）；
     * false 用于官方 RC 链接（列表明确显示离线仍拦截，列表接口失败/未收录时不额外误挡官方链接）。
     */
    fun openRemote(
        activity: Activity,
        webView: WebView,
        deviceId: String,
        officialHost: String?,
        dark: Boolean,
        fromCommittedPage: Boolean,
        strictOnline: Boolean = true,
        safeQuery: String = "",
    ) {
        runOnUi(activity) {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUi
            if (fromCommittedPage) cleanLocalRoute(webView, deviceId)

            val port = KimiState.port
            if (port == null || !KimiState.running) {
                toast(activity, "引擎未就绪，请稍后重试")
                return@runOnUi
            }

            val pending: Pending
            synchronized(lock) {
                val now = SystemClock.elapsedRealtime()
                inFlight.entries.removeAll { now - it.value.startedAt >= IN_FLIGHT_TTL_MS }
                val existing = inFlight[deviceId]
                val latest = latestIntentByActivity[activity]
                if (existing != null && latest != null && latest.id == existing.id &&
                    latest.startedAt == existing.startedAt &&
                    existing.matchesRequest(port, strictOnline, officialHost, safeQuery)
                ) {
                    // 同一目标、同一引擎端口、同一预检策略与视图参数且仍是该 Activity 最新意图：才合并连点。
                    return@runOnUi
                }
                // 新目标或“切走后又切回”的新意图：替换旧槽位并记录为最新意图，旧回调凭 id 自动失效。
                nextIntentId += 1
                pending = Pending(nextIntentId, now, port, strictOnline, officialHost, safeQuery)
                inFlight[deviceId] = pending
                latestIntentByActivity[activity] = pending
            }

            toast(activity, "正在打开远程控制…")
            val expectedPort = port
            Thread {
                val api = EngineApi(activity.applicationContext, expectedPort)
                val status = runCatching { api.request("/api/v1/remote-control") }.getOrNull()
                val selfId = status?.optString("device_id").orEmpty()
                if (selfId.isNotBlank() && selfId == deviceId) {
                    runOnUi(activity) {
                        if (!claimInFlightResult(activity, deviceId, pending, expectedPort)) return@runOnUi
                        cleanLocalRoute(webView, deviceId)
                        toast(activity, "当前已经是本机")
                    }
                    return@Thread
                }

                val devices = runCatching {
                    api.request("/api/v1/remote-control/devices").optJSONArray("devices")
                }.getOrNull()
                var foundTarget = false
                if (devices != null) {
                    for (i in 0 until devices.length()) {
                        val d = devices.optJSONObject(i) ?: continue
                        if (d.optString("device_id") == deviceId) {
                            foundTarget = true
                            if (d.optString("status") != "online") {
                                runOnUi(activity) {
                                    if (!claimInFlightResult(activity, deviceId, pending, expectedPort)) return@runOnUi
                                    cleanLocalRoute(webView, deviceId)
                                    toast(activity, "目标设备当前离线，请先在目标设备开启远程控制")
                                }
                                return@Thread
                            }
                            break
                        }
                    }
                }

                if (strictOnline && (status == null || devices == null || !foundTarget)) {
                    runOnUi(activity) {
                        if (!claimInFlightResult(activity, deviceId, pending, expectedPort)) return@runOnUi
                        cleanLocalRoute(webView, deviceId)
                        toast(
                            activity,
                            if (devices != null && !foundTarget) "未找到目标设备，请刷新设备列表后重试"
                            else "无法确认目标设备在线状态，请稍后重试",
                        )
                    }
                    return@Thread
                }

                // 只有本机隧道与官方域名都无法确定 origin 时才额外请求 region（避免 Kotlin 实参提前求值让 lazy 失效）。
                var origin = DeviceTarget.chooseOrigin(status?.optString("url"), officialHost, null)
                if (origin == null) {
                    val region = runCatching { api.request("/api/v1/oauth/region").optString("region") }.getOrNull()
                    origin = DeviceTarget.chooseOrigin(status?.optString("url"), officialHost, region)
                }
                val resolvedOrigin = origin
                if (resolvedOrigin == null) {
                    runOnUi(activity) {
                        if (!claimInFlightResult(activity, deviceId, pending, expectedPort)) return@runOnUi
                        cleanLocalRoute(webView, deviceId)
                        toast(activity, "暂时无法确定账号地区，请检查 Kimi 登录与网络")
                    }
                    return@Thread
                }

                val targetUrl = DeviceTarget.remotePageUrl(resolvedOrigin, deviceId, if (officialHost != null) safeQuery else "")
                runOnUi(activity) {
                    if (!claimInFlightResult(activity, deviceId, pending, expectedPort)) return@runOnUi
                    if (!markLaunching(targetUrl)) return@runOnUi
                    cleanLocalRoute(webView, deviceId)
                    if (!launchRemote(activity, targetUrl, dark)) {
                        rollbackLaunch(targetUrl)
                    }
                }
            }.start()
        }
    }

    // 只接受「仍是当前槽位、未超过 TTL、仍是该 Activity 最新意图、引擎端口未变」的结果；释放自己的槽位。
    private fun claimInFlightResult(
        activity: Activity,
        deviceId: String,
        pending: Pending,
        expectedPort: Int,
    ): Boolean {
        if (activity.isFinishing || activity.isDestroyed) {
            finishInFlight(deviceId, pending)
            return false
        }
        val failMessage: String?
        val ok: Boolean
        synchronized(lock) {
            val cur = inFlight[deviceId]
            when {
                cur == null || cur.id != pending.id || cur.startedAt != pending.startedAt -> {
                    ok = false; failMessage = null
                }
                SystemClock.elapsedRealtime() - pending.startedAt >= IN_FLIGHT_TTL_MS -> {
                    inFlight.remove(deviceId)
                    ok = false; failMessage = "打开远程控制超时，请重试"
                }
                latestIntentByActivity[activity]?.id != pending.id -> {
                    inFlight.remove(deviceId)
                    ok = false; failMessage = null
                }
                !KimiState.running || KimiState.port != expectedPort -> {
                    inFlight.remove(deviceId)
                    ok = false; failMessage = "引擎状态已变化，请重试"
                }
                else -> {
                    inFlight.remove(deviceId)
                    ok = true; failMessage = null
                }
            }
        }
        if (failMessage != null) toast(activity, failMessage)
        return ok
    }

    private fun finishInFlight(deviceId: String, pending: Pending) {
        synchronized(lock) {
            val cur = inFlight[deviceId]
            if (cur != null && cur.id == pending.id && cur.startedAt == pending.startedAt) inFlight.remove(deviceId)
        }
    }

    // 只在真正拉起页面前去重：并发回调或瞬时双击不会双开；离线/失败不写，重试不被静默吞掉。
    // 按完整 targetUrl 去重：同一目标同一视图防双开，但不同 mView/mId/mTab 视图参数不被误吞。
    private fun markLaunching(launchKey: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        return synchronized(lock) {
            lastStart.entries.removeAll { now - it.value > 10_000L }
            val previous = lastStart[launchKey]
            if (previous != null && now - previous < LAUNCH_DEDUP_MS) {
                false
            } else {
                lastStart[launchKey] = now
                true
            }
        }
    }

    private fun rollbackLaunch(launchKey: String) {
        synchronized(lock) { lastStart.remove(launchKey) }
    }

    private fun launchRemote(activity: Activity, targetUrl: String, dark: Boolean): Boolean {
        return try {
            if (Build.VERSION.SDK_INT < 28) {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
            } else {
                // RemoteControlActivity 默认 launchMode=standard：CLEAR_TOP 清掉栈里旧远控实例，
                // 保证按顶栏 ‹ 或 finish 回的是 MainActivity，而不是另一个残留远控页。
                activity.startActivity(
                    Intent(activity, RemoteControlActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        .putExtra("url", targetUrl)
                        .putExtra("dark", dark),
                )
            }
            true
        } catch (_: ActivityNotFoundException) {
            toast(activity, "没有可用的浏览器")
            false
        } catch (_: SecurityException) {
            toast(activity, "无法打开远程控制页")
            false
        }
    }

    private fun cleanLocalRoute(webView: WebView, expectedDeviceId: String) {
        val current = webView.url ?: return
        val nav = DeviceRoute.classify(current, KimiState.port) as? DeviceNav.LocalFakeDevice ?: return
        if (nav.deviceId != expectedDeviceId) return
        val expectedJs = JSONObject.quote(expectedDeviceId)
        val js = "(function(){try{" +
            "var m=/^\\/devices\\/([^/]+)\\/?$/.exec(location.pathname);if(!m)return;" +
            "var id;try{id=decodeURIComponent(m[1]);}catch(e){return;}if(id!==$expectedJs)return;" +
            "var p=new URLSearchParams(location.search);p.delete('rc');" +
            "var q=p.toString();history.replaceState(history.state,'','/'+(q?'?'+q:'')+location.hash);" +
            "window.dispatchEvent(new PopStateEvent('popstate',{state:history.state}));" +
            "}catch(e){}})()"
        webView.evaluateJavascript(js, null)
    }

    private fun runOnUi(activity: Activity, block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            activity.runOnUiThread(block)
        }
    }

    private fun toast(activity: Activity, message: String) {
        runOnUi(activity) {
            currentToast?.cancel()
            currentToast = Toast.makeText(activity.applicationContext, message, Toast.LENGTH_SHORT)
            currentToast?.show()
        }
    }
}
