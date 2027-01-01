package com.kimbox

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.kimbox.Ui.dp
import com.kimbox.upstreamcompat.UpstreamCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var overlay: View
    private lateinit var statusText: TextView
    private lateinit var overlayRestartButton: android.widget.TextView
    private lateinit var guardBanner: TextView
    private lateinit var floating: Ui.FloatingEntry
    private val handler = Handler(Looper.getMainLooper())
    private var loadedUrl: String? = null
    private var renderOtg: (() -> Unit)? = null
    private val otg by lazy {
        OtgController(this, { refreshDot(); renderOtg?.invoke() },
            { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() })
    }

    // 网页外观：kimi web 把选择存在 localStorage「kimi-web.color-scheme」（light/dark/system，缺省 system）。
    // targetSdk 28 的 WebView 里 prefers-color-scheme 不可靠，「跟随系统」由原生判断明暗后写进
    // <html data-color-scheme>；网页再把实际底色报回来（console 消息），原生状态栏/面板跟着变色。
    private var webScheme = "system"
    private var palette: Ui.Palette = Ui.LIGHT
    // 钩子是否已在当前页面里跑起来（收到过回报才算）；没跑起来时的外观选择先存着，钩子就绪后补上
    private var themeHookReady = false
    private var pendingScheme: String? = null

    private var fileChooser: CameraFileChooser? = null
    private var pendingSession: String? = null
    private val remoteControl by lazy { RemoteControlSheet(this) { palette } }

    // SAF 导出：用户从 picker 选完目标 URI 后，onActivityResult 把暂存的文件写过去
    private var pendingExportFile: File? = null

    companion object {
        private const val EXPORT_PICKER_REQ = 43
        private const val STORAGE_PERMISSION_REQ = 100
        private const val THEME_MSG = "__kimbox_theme:"
        private const val RELEASES_URL = "https://api.github.com/repos/yang12535/kimipocket/releases?per_page=30"

        /**
         * 找到网页里打开着的弹层就关掉它：Esc、弹层外按下、点 body 三种常见关闭方式都发一遍，
         * 本地和 RC 共用：没有弹层时先收起会话标签面板，返回空串才回退 WebView 历史。
         */
        internal const val CLOSE_WEB_OVERLAY_JS = """
            (function(){
              var sel = '[role="dialog"],[role="menu"],[role="listbox"],[aria-modal="true"],[data-state="open"][data-side],[data-reka-popper-content-wrapper],[data-radix-popper-content-wrapper]';
              var els = document.querySelectorAll(sel);
              var open = null;
              for (var i = els.length - 1; i >= 0; i--) {
                var r = els[i].getBoundingClientRect();
                if (r.width > 0 && r.height > 0) { open = els[i]; break; }
              }
              if (!open) {
                // 会话面板不进 history。走网页的 hidePanel，保留标签并更新会话的可见状态。
                var bar = document.querySelector('aside.global-preview.mobile.open > .pt-shell > .panel-tab-bar');
                if (!bar || bar.closest('[inert],[aria-hidden="true"]')) return '';
                // 旧版远端 KCC 的收起按钮在标签栏尾部。不要点关闭标签或退出会话的按钮。
                var back = bar.querySelector(':scope > button.ptb-back') ||
                           bar.querySelector(':scope > .ptb-tail > button.ptb-hide');
                if (!back || back.disabled) return '';
                var box = back.getBoundingClientRect();
                var x = box.left + box.width / 2, y = box.top + box.height / 2;
                var viewport = document.documentElement;
                if (!box.width || !box.height || x < 0 || y < 0 || x >= viewport.clientWidth ||
                    y >= viewport.clientHeight || !back.contains(document.elementFromPoint(x, y))) return '';
                back.click();
                return 'session-panel';
              }
              var desc = open.tagName.toLowerCase() + '[' + (open.getAttribute('role') || '') + '] ' + String(open.className).slice(0, 60);
              var ev = {key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true};
              var t = document.activeElement && open.contains(document.activeElement) ? document.activeElement : open;
              t.dispatchEvent(new KeyboardEvent('keydown', ev));
              document.dispatchEvent(new KeyboardEvent('keydown', ev));
              // 在弹层外的左上角按下（不发 click，免得点到底下的按钮）
              var out = document.elementFromPoint(2, Math.round(innerHeight / 3)) || document.body;
              if (open.contains(out)) out = document.body;
              var pe = {bubbles: true, cancelable: true, composed: true, button: 0, pointerType: 'touch', isPrimary: true, clientX: 2, clientY: Math.round(innerHeight / 3)};
              out.dispatchEvent(new PointerEvent('pointerdown', pe));
              out.dispatchEvent(new MouseEvent('mousedown', pe));
              out.dispatchEvent(new PointerEvent('pointerup', pe));
              out.dispatchEvent(new MouseEvent('mouseup', pe));
              // kimi web 的菜单靠「点外面」关闭：click 发给 body 本身，不会落到任何按钮上
              document.body.dispatchEvent(new MouseEvent('click', pe));
              return desc;
            })()
        """

        /**
         * 注入网页的外观钩子（幂等，可反复执行以更新系统明暗）。
         * - 模式为 system（或从没选过）时，按原生给的系统明暗写 data-color-scheme；
         *   网页自己改模式时会先写 localStorage 再改属性，观察者据此重新落地，不会互相打架。
         * - 每次落地后把「模式|实际底色」经 console 报给原生。
         */
        private fun themeHookJs(sysDark: Boolean) = """
            (function(sysDark){
              var K='kimi-web.color-scheme', d=document.documentElement;
              window.__kimboxSysDark = sysDark;
              function mode(){ try { var v = localStorage.getItem(K); return (v==='light'||v==='dark') ? v : 'system'; } catch(e) { return 'system'; } }
              function apply(){
                var m = mode();
                var want = m === 'system' ? (window.__kimboxSysDark ? 'dark' : 'light') : m;
                if (d.dataset.colorScheme !== want) d.dataset.colorScheme = want;
                requestAnimationFrame(function(){
                  var bg = document.body ? getComputedStyle(document.body).backgroundColor : '';
                  console.log('$THEME_MSG' + m + '|' + want + '|' + bg);
                });
              }
              window.__kimboxSetScheme = function(m){ try { localStorage.setItem(K, m); } catch(e) {} apply(); };
              if (!window.__kimboxThemeHooked) {
                window.__kimboxThemeHooked = true;
                new MutationObserver(function(){ setTimeout(apply, 0); })
                  .observe(d, {attributes:true, attributeFilter:['data-color-scheme']});
              }
              apply();
            })($sysDark);
        """.trimIndent()
    }

    /** agent 把要导出的文件放这里，用户走 设置 → 高级设置 → 导出文件（SAF）保存到公共位置 */
    private fun exportsDir(): File = File(filesDir, "home/exports")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CameraFileChooser.discardRestored(this, savedInstanceState)
        pendingSession = savedInstanceState?.getString("pending_session")
        receiveSessionIntent(intent)

        startEngineService(Intent(this, KimiService::class.java))

        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // 页面只来自本机引擎，不需要 file:// / content:// 访问
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (UpstreamCompat.shouldOverrideUrlLoading(this@MainActivity, view, u.toString(), request.isForMainFrame, palette.dark)) {
                    return true
                }
                // 只有「当前引擎端口」的 loopback 地址留在站内；
                // 其他 loopback 端口（如同机恶意 App 开的仿冒页面）与外部链接一律交系统浏览器
                val enginePort = KimiState.port
                val isEngine = enginePort != null &&
                    u.scheme == "http" && u.userInfo == null &&
                    (u.host == "127.0.0.1" || u.host == "localhost") && u.port == enginePort
                return if (isEngine) {
                    false
                } else {
                    try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                    true
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                themeHookReady = false
            }

            override fun onPageFinished(view: WebView, url: String) {
                injectThemeHook()
                UpstreamCompat.onPageFinished(view, url)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                UpstreamCompat.onVisitedHistoryChanged(this@MainActivity, view, url, palette.dark)
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                val m = msg.message()
                if (m.startsWith(THEME_MSG)) {
                    onThemeReport(m.removePrefix(THEME_MSG))
                    return true
                }
                return false
            }

            override fun onShowFileChooser(
                wv: WebView,
                cb: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                val current = Uri.parse(wv.url.orEmpty())
                if (current.scheme != "http" || current.host !in setOf("127.0.0.1", "localhost") || current.port != KimiState.port) {
                    cb.onReceiveValue(null)
                    return true
                }
                fileChooser?.release()
                val chooser = CameraFileChooser(this@MainActivity, palette, cb)
                fileChooser = chooser
                try { chooser.show(params) } catch (_: Exception) { chooser.release(); fileChooser = null }
                return true
            }
        }

        statusText = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
        }
        val bar = ProgressBar(this).apply { isIndeterminate = true }
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(bar)
            addView(statusText, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 40; leftMargin = 60; rightMargin = 60 })
            addView(Ui.button(this@MainActivity, palette, "重启引擎", primary = true) {
                restartEngineManually()
            }.also { overlayRestartButton = it }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(28) })
        }

        val root = FrameLayout(this)
        root.addView(web, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        guardBanner = TextView(this).apply {
            text = "⚠️ OAuth 护栏未生效（引擎版本不兼容），退出时可能丢登录态 · 点此查看"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
            setOnClickListener { showOAuthGuardDialog() }
        }
        root.addView(guardBanner, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        floating = Ui.FloatingEntry(this, root,
            onTap = { showSettingsDialog() },
            onLongPress = { quickToggleTheme() })

        setContentView(root)
        // 网页报回实际底色之前，先按系统明暗上色，避免冷启动白闪/黑闪
        applyPalette(if (systemDark()) Ui.DARK else Ui.LIGHT, null)

        otg.start()
        loadCachedRelease()
        refreshDot()
        checkForUpdates(manual = false)

        handler.post(poller)
    }

    // ── 外观 ────────────────────────────────────────────────

    private fun systemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun injectThemeHook() {
        if (::web.isInitialized) web.evaluateJavascript(themeHookJs(systemDark()), null)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 系统切深色/浅色：manifest 声明了 uiMode，Activity 不重建，这里手动把新明暗告诉网页
        injectThemeHook()
        if (KimiState.url == null || overlay.visibility == View.VISIBLE) {
            applyPalette(if (systemDark()) Ui.DARK else Ui.LIGHT, null)
        }
    }

    /** 网页报回：「模式|实际明暗|body 底色」 */
    private fun onThemeReport(report: String) {
        val parts = report.split('|')
        themeHookReady = true
        pendingScheme?.let { pending ->
            // 页面没就绪时选的外观，钩子一就绪就补上；补上后会再回报一次，这次的回报直接丢掉
            pendingScheme = null
            setWebScheme(pending)
            return
        }
        webScheme = parts.getOrNull(0) ?: "system"
        val dark = parts.getOrNull(1) == "dark"
        applyPalette(if (dark) Ui.DARK else Ui.LIGHT, parseCssColor(parts.getOrNull(2)))
    }

    private fun parseCssColor(css: String?): Int? {
        val m = Regex("""rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)""").find(css ?: return null) ?: return null
        val alpha = m.groupValues[4].toFloatOrNull() ?: 1f
        if (alpha < 0.5f) return null // 透明底色说明 body 没设背景，退回调色板默认
        return Color.rgb(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
    }

    /** 状态栏、导航栏、加载页、悬浮钮统一换色；barColor 为网页真实底色（拿不到就用调色板） */
    @Suppress("DEPRECATION")
    private fun applyPalette(p: Ui.Palette, barColor: Int?) {
        palette = p
        val bg = barColor ?: if (p.dark) Color.rgb(18, 18, 18) else Color.WHITE
        window.statusBarColor = bg
        window.navigationBarColor = bg
        var flags = window.decorView.systemUiVisibility
        flags = if (p.dark) flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            else flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        flags = if (p.dark) flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            else flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.decorView.systemUiVisibility = flags
        web.setBackgroundColor(bg)
        overlay.setBackgroundColor(bg)
        statusText.setTextColor(p.text)
        if (::overlayRestartButton.isInitialized) {
            overlayRestartButton.setTextColor(p.onAccent)
            overlayRestartButton.background = Ui.rounded(p.accent, dp(12).toFloat())
        }
        if (::guardBanner.isInitialized) {
            guardBanner.setTextColor(if (p.dark) Color.rgb(30, 30, 33) else Color.WHITE)
            guardBanner.setBackgroundColor(p.danger)
        }
        floating.applyPalette(p)
    }

    private fun startEngineService(intent: Intent) {
        try {
            startForegroundService(intent)
        } catch (_: Throwable) {
            try { startService(intent) } catch (t: Throwable) { KimiState.lastError = t.message }
        }
    }

    /** 显式重启：走 KimiService 的 ACTION_RESTART（SIGTERM 让引擎保存 OAuth 凭据后交接新进程），不受自动节流限制 */
    private fun restartEngineManually() {
        startEngineService(Intent(this, KimiService::class.java).setAction(KimiService.ACTION_RESTART))
        Toast.makeText(this, "正在重启引擎（登录态保留）…", Toast.LENGTH_SHORT).show()
    }

    private var lastAutoRecoverAtMs: Long? = null

    /** 用户回到 App（点桌面图标触发 onNewIntent、切回前台触发 onResume）时，若引擎已非用户主动停止地退出则拉起 */
    private fun ensureEngineRunningOnForeground() {
        val now = SystemClock.elapsedRealtime()
        if (EngineRecoveryPolicy.shouldAutoRecover(
                engineThreadActive = KimiState.engineThreadActive,
                engineRunning = KimiState.running,
                lastAutoRecoverAtMs = lastAutoRecoverAtMs,
                nowMs = now,
            )) {
            lastAutoRecoverAtMs = now
            startEngineService(Intent(this, KimiService::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        otg.setForeground(true)
        refreshDot()
        ensureEngineRunningOnForeground()
    }

    override fun onPause() {
        otg.setForeground(false)
        super.onPause()
    }

    private fun setWebScheme(mode: String) {
        webScheme = mode
        if (themeHookReady && ::web.isInitialized) {
            web.evaluateJavascript("window.__kimboxSetScheme && window.__kimboxSetScheme('$mode')", null)
        } else {
            pendingScheme = mode
        }
    }

    /** 长按悬浮钮：在亮/暗之间一键切换（基于当前实际明暗取反，之后不再跟随系统） */
    private fun quickToggleTheme() {
        if (KimiState.url == null) {
            Toast.makeText(this, "引擎还没就绪，稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        val next = if (palette.dark) "light" else "dark"
        setWebScheme(next)
        Toast.makeText(this, if (next == "dark") "已切到暗色" else "已切到亮色", Toast.LENGTH_SHORT).show()
    }

    /** 引擎版本直接读运行时里的 package.json（agent 用 npm 自升级后也能显示真实版本） */
    private fun engineVersion(): String? = try {
        val f = File(filesDir, "usr/lib/node_modules/@moonshot-ai/kimi-code/package.json")
        Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(f.readText())?.groupValues?.get(1)
    } catch (_: Exception) { null }

    private fun isStoragePermissionGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            // Android 11+：READ/WRITE 拿不到 /sdcard 原始路径，唯一通道是所有文件访问（special appop）
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun showSettingsDialog() {
        val p = palette
        val engine = engineVersion()
        val sheet = Ui.Sheet(this, p, "口袋Kimi",
            "App $appVersion" + (if (engine != null) " · 引擎 $engine" else ""))
        sheet.maxBodyHeight(0.78f)

        sheet.sectionLabel("外观", topMarginDp = 2)
        val modes = listOf("system", "light", "dark")
        sheet.add(Ui.segmented(this, p, listOf("跟随系统", "亮色", "暗色"),
            modes.indexOf(webScheme).coerceAtLeast(0)) { i ->
            if (KimiState.url == null) {
                Toast.makeText(this, "引擎还没就绪，稍后再试", Toast.LENGTH_SHORT).show()
            } else {
                setWebScheme(modes[i])
                // 面板配色要跟着变，换色后重开一次面板最省事
                handler.postDelayed({ if (sheet.dialog.isShowing) { sheet.dismiss(); showSettingsDialog() } }, 250)
            }
        })

        // 供应商与模型统一从官方设置进入。保留原生 ProviderSheets，首页不再重复读配置。
        sheet.group(null,
            UpstreamCompat.settingsMenuRow(this, p, web) { sheet.dismiss() })

        val staged = StagingArea.list(this)
        val stagedBytes = StagingArea.totalSize(staged)
        sheet.group("工具",
            Ui.row(this, p, "⇄", "远程控制", "控制本机，或打开同账号的其他设备", inCard = true) {
                sheet.dismiss(); remoteControl.show()
            },
            Ui.row(this, p, "⇪", "文件中转站",
                if (staged.isEmpty()) "收纳从其他 App 分享来的文件"
                else "${staged.size} 个文件 · ${Ui.formatSize(stagedBytes)}",
                trailing = if (staged.isEmpty()) "›" else "管理 ›",
                trailingColor = if (staged.isEmpty()) p.sub else p.text,
                inCard = true) {
                sheet.dismiss(); showStagingManager()
            },
            Ui.row(this, p, ">_", "本机终端", "登录 Kimi、运行手动命令", inCard = true, dim = !KimiState.running) {
                sheet.dismiss()
                if (KimiState.running) startActivity(Intent(this, TerminalActivity::class.java))
                else Toast.makeText(this, "请等待运行环境启动完成", Toast.LENGTH_SHORT).show()
            },
            Ui.row(this, p, "⟳", "刷新页面", "页面卡住、一直转圈或断连时用", inCard = true) {
                sheet.dismiss(); refreshWebPage()
            })

        val notifications = getSystemService(android.app.NotificationManager::class.java)
        TaskCompletionMonitor.ensureChannel(this)
        val granted = isStoragePermissionGranted()
        sheet.group("权限",
            Ui.row(this, p, "◉", "任务完成通知", "点此设置通知、声音、振动与横幅提醒", inCard = true) {
                sheet.dismiss()
                val action = if (notifications.areNotificationsEnabled()) android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                    else android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
                startActivity(Intent(action)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, TaskCompletionMonitor.CHANNEL))
            },
            Ui.row(this, p, "▣", "手机存储", "读写下载、相册等公共目录", inCard = true,
                trailingView = Ui.pill(this, p, if (granted) "已开启" else "去开启",
                    if (granted) p.ok else p.danger)) {
                sheet.dismiss(); showStoragePermissionWarning()
            })

        val update = latestRelease
        val updateSub = when {
            update == null -> "从 GitHub 获取最新版本"
            !update.channelKnown -> "本地缓存缺少渠道信息，请重新检查更新"
            updateAvailable -> "有新版本 ${update.version}"
            isNewerVersion(appVersion, update.version) -> "本机 $appVersion 比线上 ${update.version} 新"
            else -> "已是最新 · $appVersion"
        }
        val advanced = liveOtgRow(sheet) {
            val backup = RuntimeEnvBackup.hasUnviewedBackup(this)
            val sub = when {
                otg.needsAttention && backup -> "实验室有设备待授权 · 有新的环境备份"
                otg.needsAttention -> "实验室检测到 USB 设备，点此查看"
                backup -> "有新的环境备份待查看"
                else -> "重启引擎、隐私、文件导出与备份"
            }
            Ui.row(this, p, "⌘", "高级设置", sub, inCard = true, dot = backup || otg.needsAttention) {
                sheet.dismiss(); showAdvancedSettingsDialog()
            }
        }
        sheet.group("维护",
            Ui.row(this, p, "↻", "检查更新", updateSub, inCard = true, dot = updateUnseen,
                trailingView = if (updateAvailable) Ui.pill(this, p, "NEW", p.danger, showDot = false) else null) {
                sheet.dismiss(); showUpdateDialog()
            },
            advanced)

        sheet.add(Ui.footnote(this, p, "提示：长按悬浮钮可快速切换亮 / 暗"), topMarginDp = 16)
        sheet.show()
    }

    /** 插拔时只刷新当前面板中的入口，不重建整张设置页。 */
    private fun liveOtgRow(sheet: Ui.Sheet, makeRow: () -> View): View {
        val slot = FrameLayout(this)
        observeOtg(sheet) {
            slot.removeAllViews()
            slot.addView(makeRow())
        }
        return slot
    }

    private fun observeOtg(sheet: Ui.Sheet, render: () -> Unit) {
        otg.scan()
        renderOtg = render
        render()
        sheet.dialog.setOnDismissListener { if (renderOtg === render) renderOtg = null }
    }

    private fun showLab() {
        val p = palette
        val sheet = Ui.Sheet(this, p, "实验室",
            "USB OTG 仍在实验阶段，部分外设可能无法使用。")
        sheet.maxBodyHeight(0.75f)
        sheet.add(Ui.switchRow(this, p, "检测 OTG 设备",
            "接入可授权的 USB 设备时，在设置上显示红点。不会自动授权。",
            otg.detectionEnabled, otg::enableDetection))
        observeOtg(sheet) {
            // 保留开关与其焦点，插拔时只重绘下面的设备列表。
            sheet.body.removeViews(1, sheet.body.childCount - 1)
            if (!otg.detectionEnabled) return@observeOtg
            if (otg.devices.isEmpty()) {
                sheet.add(Ui.footnote(this, p, "未检测到设备。请检查 OTG 转接线和手机的 OTG 开关。"), 10)
                return@observeOtg
            }
            sheet.sectionLabel("选择要授权给 Agent 的设备")
            for (d in otg.devices) {
                val socket = otg.endpoint(d)
                val title = "${d.label} · ${d.ids}"
                val action = when {
                    socket != null -> "停止共享"
                    otg.pending != null -> "等待确认"
                    else -> "授权"
                }
                val row = Ui.row(this, p, "↔", title, "总线 / 设备  " + d.name.substringAfterLast("/dev/bus/usb/"),
                    trailing = action, trailingColor = if (socket != null) p.danger else p.accent,
                    inCard = true, dot = otg.needsAttention(d)) {
                    if (socket != null) {
                        otg.stop(d)
                    } else if (otg.pending == null) {
                        Ui.confirm(this, p, "授权给 Agent？",
                            "$title\n本应用内的程序将可读写这台 USB 设备。停止共享会阻止新连接，拔出设备可中断已有连接。",
                            "授权此设备", destructive = false, onCancel = { otg.stop(d) }) { otg.allow(d) }
                    }
                }
                sheet.group(null, row, socket?.let { file ->
                    Ui.row(this, p, "↗", "复制给 Agent", "复制内部端点和接入说明", inCard = true) {
                        if (otg.endpoint(d) == file) copyEnvTextToClipboard("OTG 接入说明",
                            "已授权 USB 设备 ${d.ids}。连接应用私有 Unix 域套接字 ${file.path}（AF_UNIX、SOCK_STREAM）。" +
                            "无需发送请求，用 recvmsg 接收 1 字节 0x01 和 SCM_RIGHTS 携带的一个 USB 文件描述符，" +
                            "用完关闭描述符和连接。仅处理我指定的任务。")
                    }
                }, topMarginDp = 8)
            }
            if (otg.devices.any { otg.endpoint(it) != null }) {
                sheet.add(Ui.footnote(this, p, "关闭检测或停止共享只会阻止新连接。要中断已有连接，请拔出设备。"), 12)
            }
        }
        showWithBack(sheet, "返回高级设置", ::showAdvancedSettingsDialog)
    }

    // ── 环境迁移与备份（运行时重解压差量备份 + 复制 Agent 迁移提示词）─────────────────

    private fun copyEnvTextToClipboard(label: String, text: String) {
        try {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
            Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "复制失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showEnvMigrationDialog() {
        refreshDot()
        val p = palette
        val latest = RuntimeEnvBackup.readLatest(this)
        val backups = RuntimeEnvBackup.listBackups(this)
        val sheet = Ui.Sheet(this, p, "环境迁移与备份",
            if (latest == null) "运行时重解压前自动保护自装包与配置"
            else "最近备份 ${latest.createdAt} · ${Ui.formatSize(latest.archiveBytes)}")
        sheet.maxBodyHeight(0.78f)

        val intro = if (latest == null) {
            "默认工作目录 \$HOME（/data/data/com.kimbox/files/home）下的内容在运行时升级时不会被清空。\n\n" +
                "• 持久安装约定：让 Agent 把自装工具装进 `\$HOME/usr` 并把 bin/lib 目录写入 `\$HOME/path.json`（详见全局 AGENTS.md「安装环境」）。\n" +
                "• 老版本覆盖升级保护：以后当运行时版本（RUNTIME_VERSION）升级或变砖自愈需要重解压 `usr/` 时，App 会在替换前自动把非预装的自装 apt 包清单和 `etc/`、`local/` 配置打包到这里，并亮小红点提醒你迁移。\n\n" +
                "当前还没有差量备份记录（例如从旧版覆盖升级、本次运行时版本号未变化时不会重解压 usr/）。"
        } else {
            val reasonText = if (latest.reason == "self_heal") "运行时损坏自愈重解压" else "运行时版本升级"
            "最近一次原因：$reasonText\n" +
                "触发前非预装自装包：${latest.extraPackagesSummary}\n" +
                "归档路径：${latest.archiveFile.absolutePath}\n\n" +
                "说明：本备份是「包清单 + etc/local 配置」的差量包，不含几百 MB 旧二进制，不会自动回灌污染新引擎，也不会后台静默 apt install。把下方提示词发给 Agent，它会先和你确认后安全迁移。"
        }
        sheet.add(TextView(this).apply {
            text = intro
            textSize = 13f
            setTextColor(p.text)
            setLineSpacing(0f, 1.12f)
        })

        if (latest != null) {
            sheet.group("让 Agent 帮你迁移（推荐）",
                Ui.row(this, p, "⧉", "复制迁移提示词", "粘贴给口袋Kimi 里的 Agent 执行", inCard = true,
                    trailingView = Ui.pill(this, p, "复制", p.ok, showDot = false)) {
                    if (latest.prompt.isBlank()) {
                        Toast.makeText(this, "提示词为空，请查看备份目录里的 .prompt.txt", Toast.LENGTH_LONG).show()
                    } else {
                        copyEnvTextToClipboard("环境迁移提示词", latest.prompt)
                    }
                },
                Ui.row(this, p, "▤", "查看提示词全文", "确认内容后再决定发给谁", inCard = true) {
                    sheet.dismiss()
                    showEnvPromptPreview(latest.prompt, latest.archiveFile)
                },
            )
        }

        sheet.group("关于持久环境目录",
            Ui.row(this, p, "❯", "复制环境约定说明", "把 \$HOME/usr 与 path.json 规则复制给 Agent", inCard = true) {
                copyEnvTextToClipboard(
                    "持久环境约定",
                    "以后需要长期保留的命令行工具不要直接 apt install 进 \$PREFIX（运行时升级/自愈重解压会清空），请按全局 AGENTS.md 的「安装环境（持久保留约定）」安装到私有 \$HOME/usr/，并把 bin 和 lib 目录合并写入 \$HOME/path.json（JSON 格式 {\"version\":1,\"PATH\":[...],\"LD_LIBRARY_PATH\":[...]}，用运行时自带 node 解析），私有 .so 库在 \$HOME/usr/bin 配 wrapper export LD_LIBRARY_PATH。全程使用 App 普通 UID（非 root），不要装进外部公共存储目录。",
                )
            })

        if (backups.isNotEmpty()) {
            val rows = backups.take(10).map { f ->
                val sz = Ui.formatSize(f.length())
                val sub = "大小 $sz · 点按管理或删除"
                Ui.row(this, p, "▧", f.name.removeSuffix(".tar.gz"), sub, inCard = true,
                    trailing = "管理 ›") {
                    sheet.dismiss()
                    confirmDeleteEnvBackup(f)
                }
            }.toTypedArray()
            sheet.group("已保留的备份归档（最多保留最近 3 份，确认迁移完成后再删）", *rows)
        }

        showWithBack(sheet, "返回高级设置", ::showAdvancedSettingsDialog)
    }

    private fun showEnvPromptPreview(prompt: String, backArchive: File?) {
        val p = palette
        val sheet = Ui.Sheet(this, p, "迁移提示词", "发给 Agent 前可核对完整内容")
        sheet.maxBodyHeight(0.68f)
        sheet.add(TextView(this).apply {
            text = prompt
            textSize = 12.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(p.text)
            setTextIsSelectable(true)
        })
        sheet.addFooter(Ui.buttonRow(this,
            Ui.button(this, p, "返回", primary = false) {
                sheet.dismiss()
                showEnvMigrationDialog()
            },
            Ui.button(this, p, "复制提示词", primary = true) {
                copyEnvTextToClipboard("环境迁移提示词", prompt)
            },
        ))
        sheet.dialog.setOnCancelListener {
            if (!isFinishing && !isDestroyed) showEnvMigrationDialog()
        }
        sheet.show()
    }

    private fun confirmDeleteEnvBackup(file: File) {
        if (!file.isFile) {
            Toast.makeText(this, "备份文件已不存在", Toast.LENGTH_SHORT).show()
            showEnvMigrationDialog()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("删除这份环境备份？")
            .setMessage("将删除：\n${file.absolutePath}\n及其附属 manifest 与提示词文件。\n\n请确认自装包和配置已经恢复并验证可用。此操作不可撤销。")
            .setNegativeButton("取消") { _, _ -> showEnvMigrationDialog() }
            .setPositiveButton("删除备份") { _, _ ->
                val ok = RuntimeEnvBackup.deleteBackupFiles(this, file)
                refreshDot()
                Toast.makeText(this, if (ok) "已删除备份" else "删除失败，文件可能已被移除", Toast.LENGTH_SHORT).show()
                showEnvMigrationDialog()
            }
            .setOnCancelListener { showEnvMigrationDialog() }
            .show()
    }

    private fun showAdvancedSettingsDialog() {
        val p = palette
        val engineState = when {
            KimiState.running -> "引擎运行中"
            KimiState.engineThreadActive -> "引擎正在启动或重试"
            else -> "引擎已停止"
        }
        val sheet = Ui.Sheet(this, p, "高级设置", engineState)
        sheet.maxBodyHeight(0.78f)

        sheet.group("引擎",
            Ui.row(this, p, "↺", "重启引擎",
                "保留登录状态和工作目录，会中断当前任务",
                inCard = true) {
                sheet.dismiss(); restartEngineManually()
            }, topMarginDp = 10)

        sheet.group("隐私与权限",
            run {
                val cfgFile = File(filesDir, "home/.kimi-code/config.toml")
                val telemetryOn = TelemetryConfig.isEnabled(TelemetryConfig.readConfig(cfgFile))
                Ui.row(this, p, "⇧", "发送使用遥测",
                    "向 Kimi 发送使用统计，重启引擎后生效",
                    inCard = true, trailing = null,
                    trailingView = Ui.pill(this, p, if (telemetryOn) "已开启" else "已关闭",
                        if (telemetryOn) p.ok else p.sub, showDot = true)) {
                    val next = !TelemetryConfig.isEnabled(TelemetryConfig.readConfig(cfgFile))
                    try {
                        TelemetryConfig.writeEnabled(cfgFile, next)
                        sheet.dismiss()
                        promptRestartForTelemetry(!next)
                    } catch (e: Exception) {
                        Toast.makeText(this, "写入配置失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            },
            run {
                val trustUi = UpstreamCompat.getTrustUiState(this)
                val autoTrust = trustUi.autoTrustEnabled
                val optOut = trustUi.userOptOut
                val effectiveOn = autoTrust && !optOut
                val sub = when {
                    trustUi.pendingRevocation && trustUi.revokeStatus.name == "WAITING_ENGINE" -> "撤销已提交 · 等待引擎就绪执行或重试 · 点此查看"
                    trustUi.pendingRevocation -> "上次撤销未完成 · 点此查看或重试撤销"
                    optOut -> "已因撤销信任而暂停自动信任 · 点此恢复"
                    !autoTrust -> "已关闭后续自动信任（不会撤销引擎既有信任） · 点此查看"
                    else -> "信任自带 workspace 目录（会加载其中 MCP 与权限规则）"
                }
                Ui.row(this, p, "✓", "自动信任默认工作区", sub,
                    inCard = true, trailing = null,
                    trailingView = Ui.pill(this, p,
                        if (trustUi.pendingRevocation) "待撤销" else if (effectiveOn) "已开启" else if (optOut) "已暂停" else "已关闭",
                        if (effectiveOn) p.ok else p.sub, showDot = true)) {
                    showWorkspaceTrustDialog()
                }
            },
            run {
                val enabled = MemoryConsolidationSettings.isEnabled(this)
                Ui.row(this, p, "▤", "记忆整理",
                    if (enabled) "已开启 · 5 个未整理版本即触发" else "默认关闭 · 新会话与更新版本分批整理",
                    inCard = true, trailing = null,
                    trailingView = Ui.pill(this, p, if (enabled) "已开启" else "已关闭",
                        if (enabled) p.ok else p.sub, showDot = true)) {
                    sheet.dismiss(); showMemoryConsolidationDialog()
                }
            },
            liveOtgRow(sheet) {
                val status = when {
                    !otg.detectionEnabled -> "OTG 设备检测已关闭"
                    otg.needsAttention -> "有 USB 设备可授权给 Agent"
                    otg.pending != null -> "等待系统授权"
                    otg.devices.any { otg.endpoint(it) != null } -> "正在向 Agent 共享 USB 设备"
                    else -> "USB OTG 设备检测与授权"
                }
                Ui.row(this, p, "⚗", "实验室", status, inCard = true, dot = otg.needsAttention) {
                    sheet.dismiss(); showLab()
                }
            },
        )

        run {
            val backupState = RuntimeEnvBackup.readLatest(this)
            val sub = when {
                backupState == null -> "查看备份，恢复自装工具与配置"
                backupState.unviewed -> "有新备份待查看 · 自装包：${backupState.extraPackagesSummary}"
                else -> "最近备份 ${backupState.createdAt.take(10)} · 自装包 ${backupState.extraPackageCount} 个"
            }
            sheet.group("文件与环境",
                Ui.row(this, p, "▣", "环境迁移与备份", sub, inCard = true, dot = backupState?.unviewed == true,
                    trailingView = if (backupState?.unviewed == true) Ui.pill(this, p, "待处理", p.danger, showDot = false) else null) {
                    RuntimeEnvBackup.markLatestViewed(this)
                    refreshDot()
                    sheet.dismiss()
                    showEnvMigrationDialog()
                },
                Ui.row(this, p, "⇩", "导出文件", "把 ~/exports 里的文件存到手机", inCard = true) {
                    showExportDialog(sheet)
                })
        }

        sheet.group("登录诊断",
            run {
                val guardState = OAuthGuardStatus.stateFromFile(File(filesDir, "logs/kimi.log"))
                Ui.row(this, p, "◈", "OAuth 续期护栏", oauthGuardSubtitle(guardState),
                    inCard = true,
                    trailingView = Ui.pill(this, p,
                        if (guardState == OAuthGuardStatus.State.UNSUPPORTED) "未生效" else "详情",
                        if (guardState == OAuthGuardStatus.State.UNSUPPORTED) p.danger else p.sub)) {
                    showOAuthGuardDialog()
                }
            })

        showWithBack(sheet, "返回设置", ::showSettingsDialog)
    }

    private fun showMemoryConsolidationDialog() {
        val p = palette
        val enabled = MemoryConsolidationSettings.isEnabled(this)
        val sheet = Ui.Sheet(this, p, "记忆整理", "实验性 · 本地 session 计数 · 默认关闭")
        sheet.maxBodyHeight(0.76f)
        sheet.add(Ui.switchRow(this, p, "自动整理会话",
            "5 个不同会话有新消息或更新后自动整理，同一会话在一批只计一次。",
            enabled) { checked ->
            if (MemoryConsolidationSettings.setEnabled(this, checked)) {
                notifyMemorySettingsChanged()
                Toast.makeText(this,
                    if (checked) "已开启；首次只建立现有会话基线，不追溯旧会话" else "已关闭；不再启动新批次",
                    Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "设置保存失败，请重试", Toast.LENGTH_LONG).show()
            }
        })

        val (modelView, modelEdit) = Ui.field(this, p, "整理模型（可留空）",
            MemoryConsolidationSettings.model(this), "留空沿用引擎默认；推荐 K3.2 Flash")
        val (thinkingView, thinkingEdit) = Ui.field(this, p, "思考档位（可留空）",
            MemoryConsolidationSettings.thinking(this), "留空沿用模型默认；推荐 high")
        sheet.add(modelView, topMarginDp = 14)
        sheet.add(thinkingView, topMarginDp = 10)
        sheet.add(Ui.button(this, p, "保存模型设置", primary = false) {
            if (MemoryConsolidationSettings.setModelConfig(
                    this, modelEdit.text.toString(), thinkingEdit.text.toString())) {
                notifyMemorySettingsChanged()
                Toast.makeText(this, "已保存，下一批整理生效", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "模型设置保存失败", Toast.LENGTH_LONG).show()
            }
        }, topMarginDp = 10)

        val status = MemoryConsolidationController.statusSummary(this)
        sheet.add(Ui.footnote(this, p,
            "$status\n\n分批证据写入草稿箱，稳定事实合并进 ~/memory/MEMORY.md；曾整理但更新的会话会在提示词中单列。" +
                "可让 Kimi 用 memory-recall 查阅自动摘要、核对出处和更正。\n\n" +
                "整理会话使用 Auto 权限，模型留空时也沿用引擎默认思考档位。" +
                "入选会话正文会交给你选择的整理模型；Auto 与日常会话一样能访问应用内文件，不是安全沙箱。" +
                "关闭开关只停止新扫描和新批次，已经开始的整理不会强制中断。"),
            topMarginDp = 14)
        showWithBack(sheet, "返回高级设置", ::showAdvancedSettingsDialog)
    }

    private fun notifyMemorySettingsChanged() {
        if (KimiState.running || KimiState.engineThreadActive) {
            startService(Intent(this, KimiService::class.java).setAction(KimiService.ACTION_MEMORY_SETTINGS_CHANGED))
        }
    }

    private fun showWithBack(sheet: Ui.Sheet, label: String, back: () -> Unit) {
        sheet.addFooter(Ui.button(this, sheet.p, label, primary = false) {
            sheet.dismiss()
            back()
        }.apply { minimumHeight = dp(48) })
        sheet.dialog.setOnCancelListener {
            if (!isFinishing && !isDestroyed) back()
        }
        sheet.show()
    }

    private fun showWorkspaceTrustDialog() {
        val trustUi = UpstreamCompat.getTrustUiState(this)
        val autoTrust = trustUi.autoTrustEnabled
        val optOut = trustUi.userOptOut
        val stateText = when {
            trustUi.lastOutcome == "store_unavailable" ->
                "当前状态：本地偏好读取失败/状态不可用（写信任已 fail-closed 拦截；可尝试点击开关恢复提交，或重启 App）"
            trustUi.pendingRevocation && trustUi.revokeStatus.name == "WAITING_ENGINE" ->
                "撤销状态：撤销意图已记录，等待引擎就绪后优先执行（即使自动信任已关也会重试，确认未信任后才清除）"
            trustUi.pendingRevocation && trustUi.revokeStatus.name == "FAILED_RETRYABLE" ->
                "撤销状态：上次在线撤销请求失败（信任尚未确认解除），可点击下方「重试撤销信任」"
            trustUi.pendingRevocation -> "撤销状态：撤销请求已提交，正在处理中"
            optOut -> "当前状态：已因撤销信任而暂停自动信任（重启引擎也不会擅自改回）"
            !autoTrust -> "当前状态：已关闭后续自动信任（注意：这不会撤销引擎里已保存的信任）"
            else -> "当前状态：已开启自动信任"
        }
        val msg = "仅自动登记并信任 App 自带的默认工作目录 Android/data/com.kimbox/files/workspace" +
            "（跳过符号链接、只请求 127.0.0.1、不跟随重定向）。不会关闭全局 workspace.requireTrust，" +
            "也不会设置 KIMI_CODE_TRUST_WORKSPACE，其他目录仍需在网页里手动信任。\n\n" +
            "注意：目录一旦被信任，Kimi Code 会加载其中的项目级 .mcp.json、.kimi-code/mcp.json、" +
            ".kimi-code/local.toml 权限规则与项目说明。可先在「本机终端」用 ls -la 和 cat 检查这些文件。\n\n" + stateText
        val b = AlertDialog.Builder(this)
            .setTitle("自动信任默认工作区")
            .setMessage(msg)
            .setNegativeButton("取消", null)
        if (autoTrust && !optOut) {
            b.setPositiveButton("关闭自动信任") { _, _ ->
                if (UpstreamCompat.setAutoTrustEnabled(this, false)) {
                    Toast.makeText(this, "已关闭默认工作区自动信任", Toast.LENGTH_SHORT).show()
                } else {
                    android.util.Log.w("kimbox", "workspace trust auto-trust off not persisted")
                    Toast.makeText(this, "本地偏好保存失败，关闭未生效，请重试（若持续失败请重启 App）", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            b.setPositiveButton("开启并恢复信任") { _, _ ->
                if (UpstreamCompat.setAutoTrustEnabled(this, true)) {
                    try {
                        startService(Intent(this, KimiService::class.java).setAction(KimiService.ACTION_TRUST_WORKSPACE))
                    } catch (_: Exception) {}
                    Toast.makeText(this, "已恢复自动信任；引擎运行中会立即补做信任", Toast.LENGTH_SHORT).show()
                } else {
                    android.util.Log.w("kimbox", "workspace trust auto-trust on not persisted")
                    Toast.makeText(this, "本地偏好保存失败，未恢复自动信任，请重试（若持续失败请重启 App）", Toast.LENGTH_LONG).show()
                }
            }
        }
        val revokeLabel = if (trustUi.pendingRevocation) "重试撤销信任" else "撤销当前信任"
        b.setNeutralButton(revokeLabel) { _, _ ->
            AlertDialog.Builder(this)
                .setTitle("撤销当前工作区信任？")
                .setMessage("会先持久化记录撤销意图与待撤销状态（同时阻止自动信任），再请求引擎调用官方接口撤销并复核。" +
                    "若引擎当前未运行，撤销会在下次引擎启动就绪后优先执行；只有确认 trusted=false 后才算完成。")
                .setPositiveButton("撤销信任") { _, _ ->
                    // 先在本线程同步持久化撤销意图（纯 SharedPreferences commit、无网络、不等 ioLock），确认落盘后再发服务 Action。
                    UpstreamCompat.revokeDefaultWorkspace(this, null, null)
                    val persisted = UpstreamCompat.getTrustUiState(this)
                        .let { it.userOptOut && it.pendingRevocation }
                    if (!persisted) {
                        android.util.Log.w("kimbox", "workspace trust revoke intent persist failed from settings")
                        Toast.makeText(
                            this,
                            "本地撤销意图保存失败，未提交撤销，请重试（若持续失败请重启 App）",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        val engineRunning = KimiState.running && KimiState.port != null
                        var serviceDispatched = false
                        try {
                            serviceDispatched = startService(
                                Intent(this, KimiService::class.java)
                                    .setAction(KimiService.ACTION_UNTRUST_WORKSPACE)
                                    .putExtra(KimiService.EXTRA_PENDING_ONLY_REVOKE, true),
                            ) != null
                        } catch (e: Exception) {
                            android.util.Log.w("kimbox", "workspace untrust service start failed: ${e.javaClass.simpleName}")
                        }
                        Toast.makeText(
                            this,
                            when {
                                !serviceDispatched -> "撤销意图已持久化，但撤销服务未启动；将在下次引擎就绪时优先撤销，也可稍后重试"
                                engineRunning -> "撤销意图已持久化并提交撤销服务，后台撤销并复核"
                                else -> "撤销意图已持久化并提交服务；引擎就绪后优先撤销"
                            },
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
        b.show()
    }

    private fun oauthGuardSubtitle(state: OAuthGuardStatus.State): String = when (state) {
        OAuthGuardStatus.State.ENABLED -> "并发刷新与退出排空保护已生效"
        OAuthGuardStatus.State.ENABLED_NO_DIAG -> "排空保护已生效（缺少响应诊断观测锚点）"
        OAuthGuardStatus.State.UNSUPPORTED -> "引擎锚点不匹配，护栏未加载（unsupported_engine）"
        OAuthGuardStatus.State.UNKNOWN -> "尚未从当前日志读到护栏加载记录"
    }

    private fun promptRestartForTelemetry(enabled: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (enabled) "已开启使用遥测" else "已关闭使用遥测")
            .setMessage("已写入 config.toml（telemetry ${if (enabled) "默认开启" else "= false"}），不影响其它模型/密钥配置。重启引擎后生效。")
            .setPositiveButton("立即重启引擎") { _, _ -> restartEngineManually() }
            .setNegativeButton("稍后手动重启") { _, _ -> showAdvancedSettingsDialog() }
            .setOnCancelListener { if (!isFinishing && !isDestroyed) showAdvancedSettingsDialog() }
            .show()
    }

    private fun showOAuthGuardDialog() {
        val logFile = File(filesDir, "logs/kimi.log")
        val tail = OAuthGuardStatus.readTail(logFile)
        val state = OAuthGuardStatus.stateFromLog(tail)
        val detail = when (state) {
            OAuthGuardStatus.State.ENABLED -> "护栏保护中（guard_enabled）：正常退出会先等待进行中的凭据换发落盘。"
            OAuthGuardStatus.State.ENABLED_NO_DIAG -> "护栏核心保护已生效（guard_enabled_no_diag）：并发刷新与退出排空正常，仅 HTTP 状态诊断事件因锚点差异未注入。"
            OAuthGuardStatus.State.UNSUPPORTED ->
                "护栏未生效（unsupported_engine）：当前引擎 bundle 与护栏锚点不匹配，引擎已原样运行（fail-open）。\n\n" +
                    "风险：退出/重启时若恰有 OAuth 凭据换发在途，刷新令牌可能未落盘导致下次掉登录（取决于服务端轮换策略，非 100% 必现）。\n\n" +
                    "建议：不要在 App 内随意 npm i -g 自升级引擎。若刚手动升级引擎后失配，可在「本机终端」执行 " +
                    "npm i -g @moonshot-ai/kimi-code@2.12.0 回到已验证版本后重启引擎；回退前请勿频繁退出登录。"
            OAuthGuardStatus.State.UNKNOWN -> "暂未在 kimi.log 尾部读到 [kimbox-oauth] 加载记录（引擎可能尚未启动或日志已被截断）。"
        }
        val logs = OAuthGuardStatus.recentGuardLines(tail)
        val logText = if (logs.isEmpty()) "\n\n（最近暂无 [kimbox-oauth] 日志行）" else "\n\n最近护栏日志：\n" + logs.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("OAuth 续期护栏 · ${oauthGuardSubtitle(state)}")
            .setMessage(detail + logText)
            .setPositiveButton("重启引擎") { _, _ -> restartEngineManually() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private var lastGuardBannerCheckMs = 0L

    /**
     * 手动刷新页面：WS 断连/页面卡「请求中」无响应时的用户自救入口（issue #22）。
     * 不能用 web.reload()——引擎重启后端口会变，reload 只会重复请求旧端口；
     * 始终加载 KimiState.url 里的最新地址。同步复位 loadedUrl 与遮罩，
     * 与 poller 的加载分支行为保持一致。
     */
    private fun refreshWebPage() {
        val url = KimiState.url
        if (url == null) {
            Toast.makeText(this, "引擎未就绪，暂无页面可刷新", Toast.LENGTH_SHORT).show()
            return
        }
        loadedUrl = url
        web.loadUrl(url)
        overlay.visibility = View.GONE
    }

    /**
     * 存储权限：先弹醒目风险警告，确认后再走系统授权流程。
     * Android 11+（API 30+）：跳系统「所有文件访问权限」开关页（MANAGE_EXTERNAL_STORAGE，special appop）。
     * Android 10 及以下：READ/WRITE 运行时权限弹窗；已永久拒绝时直接跳系统应用详情页。
     */
    private fun showStoragePermissionWarning() {
        if (isStoragePermissionGranted()) {
            Toast.makeText(this, "存储权限已开启", Toast.LENGTH_SHORT).show()
            return
        }
        val warning = android.text.SpannableStringBuilder(
            "授予此权限后，Kimi（AI agent）可以读写手机公共存储中的全部文件" +
            "（照片、下载、文档等）。\n\n" +
            "⚠️ 风险说明：\n" +
            "• 误操作或恶意指令可能损坏或泄露你的数据\n" +
            "• 建议仅在需要时开启，用完可到系统设置关闭\n" +
            "• Kimi 将能直接访问 /sdcard/ 下的所有公共目录"
        ).apply {
            setSpan(android.text.style.ForegroundColorSpan(Color.RED), 0, length,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        AlertDialog.Builder(this)
            .setTitle("⚠️ 存储权限 — 风险警告")
            .setMessage(warning)
            .setPositiveButton("我已了解，继续授权") { _, _ -> requestStoragePermission() }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 存储权限请求状态机（仅 Android 10 及以下；API 30+ 走 special appop 跳设置页，不经过这里）。
     * 三态，由 SharedPreferences "storageRequested" + shouldShowRequestPermissionRationale 联合判定：
     *
     * ┌─────────────────────────────────────────────────────────────────────────────────────┐
     * │ 状态          │ storageRequested │ shouldShowRationale │ 行为                       │
     * ├─────────────────────────────────────────────────────────────────────────────────────┤
     * │ A. 首次未问过 │ false             │ false（系统首次）    │ 调 requestPermissions，    │
     * │               │                   │                      │ 并置标记 true              │
     * │ B. 问过被拒    │ true              │ true                 │ 再次 requestPermissions   │
     * │ （可重试）     │                   │ （用户未勾选不再询问）│ （系统仍弹窗）             │
     * │ C. 永久拒绝    │ true              │ false                │ 跳系统应用详情页，让用户  │
     * │ （不再询问）    │                   │                      │ 手动开启                  │
     * └─────────────────────────────────────────────────────────────────────────────────────┘
     *
     * 关键：storageRequested 标记只从 false → true，被拒时绝不清回 false。
     * 否则永久拒绝后会死循环：每次点击都重新走 requestPermissions（系统静默拒绝、无弹窗），
     * 永远到不了跳系统设置的分支。
     */
    private fun requestStoragePermission() {
        if (isStoragePermissionGranted()) return
        if (Build.VERSION.SDK_INT >= 30) {
            // Android 11+：special appop，系统不弹运行时对话框，
            // 只能把用户带到「所有文件访问权限」开关页手动开；无「永久拒绝」概念，每次点击都跳。
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                })
                Toast.makeText(this, "请在打开的页面中允许「所有文件访问权限」，然后返回", Toast.LENGTH_LONG).show()
            } catch (e: ActivityNotFoundException) {
                // 个别 ROM 没有直达页，退到总列表页
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    Toast.makeText(this, "请在列表中找到口袋Kimi并允许「所有文件访问权限」", Toast.LENGTH_LONG).show()
                } catch (e2: ActivityNotFoundException) {
                    Toast.makeText(this, "无法打开授权页，请手动到系统设置 → 特殊权限设置 → 所有文件访问权限", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        val prefs = getPreferences(MODE_PRIVATE)
        val askedBefore = prefs.getBoolean("storageRequested", false)
        val canShowDialog = shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)

        if (!askedBefore && !canShowDialog) {
            // 状态 A：首次未问过 — shouldShowRequestPermissionRationale 首次固定返回 false，
            // 必须调一次 requestPermissions 让系统弹窗；同时落盘标记，后续不再走此分支
            prefs.edit().putBoolean("storageRequested", true).apply()
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        Manifest.permission.READ_EXTERNAL_STORAGE),
                STORAGE_PERMISSION_REQ
            )
            return
        }
        if (askedBefore && !canShowDialog) {
            // 状态 C：永久拒绝 — 用户勾选了「不再询问」或系统不再弹窗，
            // 再 requestPermissions 只会被静默拒绝，直接跳系统应用详情页
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                })
                Toast.makeText(this, "请在应用权限中开启「存储」或「文件和媒体」权限", Toast.LENGTH_LONG).show()
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "无法打开应用设置页，请手动到系统设置 → 应用 → 口袋Kimi → 权限", Toast.LENGTH_LONG).show()
            }
            return
        }
        // 状态 B：问过被拒但可重试 — shouldShowRequestPermissionRationale=true，
        // 系统仍会弹授权弹窗，直接 requestPermissions
        requestPermissions(
            arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE),
            STORAGE_PERMISSION_REQ
        )
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == STORAGE_PERMISSION_REQ) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                Toast.makeText(this, "已授权，Kimi 现在可以访问公共目录", Toast.LENGTH_LONG).show()
            } else if (grantResults.isEmpty()) {
                // 空数组 = 用户取消/交互被打断（Android 官方契约）。
                // 系统尚未记下拒绝、rationale 仍为 false，恢复 storageRequested 标记
                // 允许下次正常弹授权窗而不是直接跳系统设置页。
                getPreferences(MODE_PRIVATE).edit().putBoolean("storageRequested", false).apply()
                Toast.makeText(this, "授权已取消，可稍后在设置中重新开启", Toast.LENGTH_SHORT).show()
            } else {
                // 真正的拒绝（数组非空且全 denied）：保留 storageRequested 标记。
                // 标记只记录「是否问过」，用于区分首次与永久拒绝。
                // 清回 false 会导致永久拒绝后死循环（每次点击都重走 requestPermissions 而非跳系统设置）
                Toast.makeText(this, "权限被拒绝，可稍后在设置中重新开启", Toast.LENGTH_LONG).show()
            }
        } else {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    // ── 检查更新（GitHub Releases）────────────────────────────
    // release 简介约定：开头可带 [标签] 分类（如 [apk底层更新-只能从更新升级]），
    // 这里解析出来原样展示；红点缓存进 SharedPreferences，下次启动立即显示
    private data class ReleaseInfo(
        val version: String,
        val url: String,
        val notes: String,
        val tags: List<String>,
        val prerelease: Boolean = false,
        val channelKnown: Boolean = true,
    )

    private var latestRelease: ReleaseInfo? = null
    private var updateAvailable = false
    private var updateUnseen = false
    private var envBackupUnseen = false
    private var checkingUpdate = false

    // 不用 BuildConfig（会多出 Java 编译任务踩 AGP 的 JDK 坑），PackageManager 直取
    @Suppress("DEPRECATION")
    private val appVersion: String
        get() = packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"

    /** 三种红点互不清除，读屏同时报出当前原因。 */
    private fun refreshDot() {
        updateUnseen = updateAvailable &&
            latestRelease?.version != getPreferences(MODE_PRIVATE).getString("seenVersion", null)
        envBackupUnseen = RuntimeEnvBackup.hasUnviewedBackup(this)
        val hint = when {
            updateUnseen && envBackupUnseen -> "有新版本与环境迁移备份"
            envBackupUnseen -> "有环境迁移备份可恢复"
            else -> "有新版本"
        }
        val reasons = listOfNotNull(
            hint.takeIf { updateUnseen || envBackupUnseen },
            "有 USB 设备可授权".takeIf { otg.needsAttention },
        )
        floating.setDot(reasons.isNotEmpty(), reasons.joinToString("，"))
    }

    private fun markUpdateSeen() {
        val v = latestRelease?.version ?: return
        getPreferences(MODE_PRIVATE).edit().putString("seenVersion", v).apply()
        refreshDot()
    }

    private fun loadCachedRelease() {
        val p = getPreferences(MODE_PRIVATE)
        try {
            val v = p.getString("latestVersion", null)
            if (v == null) {
                latestRelease = null
                updateAvailable = false
                return
            }
            val hasPrereleaseFlag = p.contains("latestPrerelease")
            latestRelease = ReleaseInfo(
                v,
                p.getString("latestUrl", "") ?: "",
                p.getString("latestNotes", "") ?: "",
                p.getString("latestTags", "")?.split("|")?.filter { it.isNotEmpty() }?.distinct() ?: emptyList(),
                hasPrereleaseFlag && p.getBoolean("latestPrerelease", false),
                channelKnown = hasPrereleaseFlag)
            // 旧版本写下的缓存没有 latestPrerelease 字段：无法判断渠道归属，红点/维护页/弹窗全部 fail-closed，直到成功刷新
            updateAvailable = hasPrereleaseFlag &&
                UpdatePolicy.isUpgradeAvailable(appVersion, v, latestRelease!!.prerelease)
        } catch (_: ClassCastException) {
            // 缓存键值类型损坏：清空展示态并 fail-closed，不沿用任何降级值
            latestRelease = null
            updateAvailable = false
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        if (checkingUpdate) return
        checkingUpdate = true
        if (manual) Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
        Thread {
            var info: ReleaseInfo? = null
            var selectedUpgrade = false
            var error: String? = null
            try {
                // 拉发布列表并按 UpdatePolicy 选通道内最高版本：spdev 预发布既能看到后续 spdev，
                // 也不会把更旧的正式版（如 0.5.1）误判成升级；正式版用户只匹配正式版候选。
                val conn = URL(RELEASES_URL)
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "kimipocket/" + appVersion)
                if (conn.responseCode != 200) throw Exception("HTTP " + conn.responseCode)
                val bodyText = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val arr = org.json.JSONArray(bodyText)
                val candidates = ArrayList<UpdatePolicy.Candidate>()
                for (i in 0 until arr.length()) {
                    val json = arr.optJSONObject(i) ?: continue
                    if (json.optBoolean("draft", false)) continue
                    val notes = json.optString("body", "")
                    val tags = Regex("\\[([^\\]]+)\\]").findAll(notes.take(300))
                        .map { it.groupValues[1] }.distinct().toList()
                    candidates.add(UpdatePolicy.Candidate(
                        version = json.getString("tag_name"),
                        url = json.getString("html_url"),
                        notes = notes,
                        tags = tags,
                        prerelease = json.optBoolean("prerelease", false),
                    ))
                }
                val selection = UpdatePolicy.selectBest(appVersion, candidates)
                if (selection != null) {
                    val chosen = selection.candidate
                    info = ReleaseInfo(
                        SemVersion.parse(chosen.version)?.let { chosen.version.trim().removePrefix("v").removePrefix("V") } ?: chosen.version,
                        chosen.url, chosen.notes, chosen.tags, chosen.prerelease)
                    selectedUpgrade = selection.isUpgrade
                } else {
                    error = "线上暂无匹配当前通道的发布版本"
                }
            } catch (t: Throwable) {
                error = t.message
            }
            val manualFlag = manual
            runOnUiThread {
                checkingUpdate = false
                if (info != null) {
                    latestRelease = info
                    updateAvailable = selectedUpgrade
                    getPreferences(MODE_PRIVATE).edit()
                        .putString("latestVersion", info.version)
                        .putString("latestUrl", info.url)
                        .putString("latestNotes", info.notes)
                        .putString("latestTags", info.tags.joinToString("|"))
                        .putBoolean("latestPrerelease", info.prerelease)
                        .apply()
                    refreshDot()
                    if (manualFlag) showUpdateDialog()
                } else if (manualFlag) {
                    Toast.makeText(this, "检查更新失败：$error", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        return UpdatePolicy.isNewerVersion(latest, current)
    }

    private fun showUpdateDialog() {
        val info = latestRelease
        if (info == null) {
            // 还没有任何检查结果：现场拉一次，拉回来自动再弹
            checkForUpdates(manual = true)
            return
        }
        val hasUpdate = info.channelKnown &&
            UpdatePolicy.isUpgradeAvailable(appVersion, info.version, info.prerelease)
        val p = palette
        val sheet = Ui.Sheet(this, p,
            when {
                hasUpdate -> "发现新版本 ${info.version}"
                !info.channelKnown -> "更新渠道信息待确认"
                isNewerVersion(appVersion, info.version) -> "本机版本比线上最新版新"
                else -> "已是最新版本"
            },
            if (hasUpdate) "当前 $appVersion → 最新 ${info.version}"
            else if (!info.channelKnown) "当前 $appVersion · 缓存缺少渠道标记，请联网重新检查"
            else "当前 $appVersion · 线上最新 ${info.version}")

        if (info.tags.isNotEmpty()) {
            val chips = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for (t in info.tags) {
                chips.addView(Ui.chip(this, p, t), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) })
            }
            sheet.add(chips, topMarginDp = 2)
        }
        val notes = info.notes.trim()
        if (notes.isNotEmpty()) {
            sheet.add(TextView(this).apply {
                text = MarkdownLite.render(notes, p) { dp(it) }
                textSize = 14.5f
                setTextColor(p.text)
                setLineSpacing(dp(3).toFloat(), 1f)
                movementMethod = LinkMovementMethod.getInstance()
                setPadding(dp(14), dp(12), dp(14), dp(14))
                background = Ui.rounded(if (p.dark) p.surface else Color.rgb(250, 250, 250), dp(14).toFloat(),
                    p.divider, dp(1))
            }, topMarginDp = 6)
            sheet.maxBodyHeight(0.55f)
        }

        val close = Ui.button(this, p, "关闭", primary = false) { sheet.dismiss() }
        val action = if (hasUpdate) {
            markUpdateSeen()
            Ui.button(this, p, "前往下载", primary = true) {
                sheet.dismiss()
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.url)))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this, "打不开浏览器，请手动访问：\n" + info.url, Toast.LENGTH_LONG).show()
                }
            }
        } else {
            // 没更新时也给个手动刷新入口，防止缓存太旧
            Ui.button(this, p, "重新检查", primary = true) { sheet.dismiss(); checkForUpdates(manual = true) }
        }
        sheet.addFooter(Ui.buttonRow(this, close, action))
        sheet.show()
    }

    private val poller = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastGuardBannerCheckMs >= 2_000L) {
                lastGuardBannerCheckMs = now
                val guardState = OAuthGuardStatus.stateFromFile(File(filesDir, "logs/kimi.log"), maxBytes = 128 * 1024)
                guardBanner.visibility = if (guardState == OAuthGuardStatus.State.UNSUPPORTED) View.VISIBLE else View.GONE
                if (UpstreamCompat.consumeFirstTrustNotice(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "已自动信任默认工作目录：其中的 .mcp.json、.kimi-code/mcp.json、.kimi-code/local.toml 权限规则与项目说明可被加载（可在设置 → 高级设置中关闭或撤销）", Toast.LENGTH_LONG).show()
                }
            }
            val url = KimiState.url
            if (url != loadedUrl) {
                if (url == null) {
                    // 引擎重启后新 URL 往往与旧的逐字符相同（同端口同 token）：
                    // 不清掉 loadedUrl 的话既不重载页面也不撤遮罩，界面永久卡在加载页
                    loadedUrl = null
                    overlay.visibility = View.VISIBLE
                    // 停机窗口卸载旧前端文档，终止其带 bearer 子协议的 WS 自动重连，防止连到抢占端口的本机仿冒进程
                    web.loadUrl("about:blank")
                } else {
                    loadedUrl = url
                    web.loadUrl(sessionUrl(url))
                    overlay.visibility = View.GONE
                }
            }
            val err = KimiState.lastError
            statusText.text = KimiState.status + if (err != null) "\n\n$err" else ""
            handler.postDelayed(this, 500)
        }
    }

    private fun showExportDialog(parent: Ui.Sheet) {
        val dir = exportsDir()
        val files = if (dir.isDirectory) dir.listFiles()?.filter { it.isFile } ?: emptyList() else emptyList()
        if (files.isEmpty()) {
            Toast.makeText(this, "没有可导出的文件\n让 Kimi 先把文件放到 ~/exports/ 目录", Toast.LENGTH_LONG).show()
            return
        }
        val p = palette
        parent.dismiss()
        val sheet = Ui.Sheet(this, p, "导出文件", "选一个文件，再选保存位置")
        for (f in files.sortedByDescending { it.lastModified() }) {
            sheet.add(Ui.row(this, p, "▤", f.name, Ui.formatSize(f.length())) {
                sheet.dismiss(); launchExportPicker(f)
            })
        }
        sheet.maxBodyHeight(0.6f)
        showWithBack(sheet, "返回高级设置", ::showAdvancedSettingsDialog)
    }

    // ── 文件中转站 ──────────────────────────────────────────

    private fun showStagingManager() {
        val p = palette
        val files = StagingArea.list(this)
        val bytes = StagingArea.totalSize(files)
        val sheet = Ui.Sheet(this, p, "文件中转站",
            if (files.isEmpty()) "从其他 App 分享文字或文件，会先保存在本机"
            else "${files.size} 个文件 · 共 ${Ui.formatSize(bytes)}；上传后仍会保留")
        sheet.maxBodyHeight(0.6f)
        if (files.isEmpty()) {
            sheet.add(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(16), dp(20), dp(16), dp(18))
                background = Ui.rounded(p.surface, dp(14).toFloat())
                addView(TextView(this@MainActivity).apply {
                    text = "↑"
                    textSize = 22f
                    gravity = Gravity.CENTER
                    minimumWidth = dp(48)
                    minimumHeight = dp(48)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setTextColor(p.text)
                    background = Ui.rounded(p.bg, dp(12).toFloat())
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ))
                addView(TextView(this@MainActivity).apply {
                    text = "还没有文件"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(p.text)
                    setPadding(0, dp(12), 0, 0)
                })
                addView(TextView(this@MainActivity).apply {
                    text = resources.getString(R.string.staging_local_only)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(p.sub)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(4), 0, 0)
                })
            }, topMarginDp = 4)
            fun guideStep(label: String, title: String, body: String) {
                sheet.add(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    setPadding(dp(14), dp(11), dp(14), dp(11))
                    background = Ui.rounded(p.surface, dp(12).toFloat())
                    addView(TextView(this@MainActivity).apply {
                        text = label
                        textSize = 12f
                        gravity = Gravity.CENTER
                        minimumWidth = dp(28)
                        minimumHeight = dp(28)
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(p.text)
                        background = Ui.rounded(p.bg, dp(12).toFloat())
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(1) })
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), 0, 0, 0)
                        addView(TextView(this@MainActivity).apply {
                            text = title
                            textSize = 14f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            setTextColor(p.text)
                        })
                        addView(TextView(this@MainActivity).apply {
                            text = body
                            textSize = 13f
                            setTextColor(p.sub)
                            setLineSpacing(dp(2).toFloat(), 1f)
                            setPadding(0, dp(3), 0, 0)
                        })
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                }, topMarginDp = 10)
            }
            guideStep("1", "从其他 App 分享",
                "从相册、文件管理器直接分享，或在微信中多选聊天记录后点「邮件发送」，再选择「口袋Kimi」。分享正文会另存为 TXT 文件。")
            guideStep("2", "在对话里上传",
                if (Build.VERSION.SDK_INT < 28) {
                    "回到本机对话，点击添加文件时选择「文件中转站」。\nAndroid 8 的外部浏览器远程控制页无法使用中转站。"
                } else {
                    "回到本机或内置远程控制对话，点击添加文件时选择「文件中转站」。"
                })
            sheet.add(TextView(this).apply {
                text = "上传后仍会保留，直到手动删除。"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(p.sub)
                setPadding(dp(6), dp(8), dp(6), 0)
            }, topMarginDp = 6)
            sheet.addFooter(Ui.button(this, p, "关闭", primary = true) { sheet.dismiss() }.apply {
                minimumHeight = dp(48)
            })
        } else {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
            for (group in StagingGroups.list(this, files)) {
                if (group.grouped) {
                    StagingViews.groupRow(sheet, group, group.files) {
                        sheet.dismiss()
                        showStagedGroup(group)
                    }
                    continue
                }
                val f = group.files.single()
                sheet.group(null, Ui.row(this, p, "▤", f.name,
                    "${Ui.formatSize(f.length())} · ${fmt.format(java.util.Date(f.lastModified()))}",
                    trailing = null, inCard = true) {
                    sheet.dismiss()
                    showStagedFileActions(f)
                }, topMarginDp = 4)
            }
            val clear = Ui.button(this, p, "清空全部", primary = false) {
                sheet.dismiss(); confirmClearStaging(files)
            }
            val clearTint = Color.argb(if (p.dark) 44 else 24, Color.red(p.danger), Color.green(p.danger), Color.blue(p.danger))
            val clearFill = Ui.rounded(clearTint, dp(12).toFloat(), p.danger, dp(1))
            clear.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(clearTint), clearFill,
                Ui.rounded(Color.WHITE, dp(12).toFloat()))
            clear.setTextColor(if (p.dark) p.danger else Color.rgb(174, 35, 35))
            clear.minimumHeight = dp(48)
            sheet.addFooter(Ui.buttonRow(this, clear,
                Ui.button(this, p, "关闭", primary = true) { sheet.dismiss() }.apply {
                    minimumHeight = dp(48)
                }))
        }
        sheet.add(Ui.footnote(this, p,
            "删除中转站文件不会影响工作区、会话附件或其他 App 数据"), topMarginDp = 12)
        sheet.show()
    }

    private fun showStagedGroup(group: StagingGroup) {
        val sheet = Ui.Sheet(this, palette, group.title, "${group.date} · ${group.files.size} 个文件")
        sheet.maxBodyHeight(0.6f)
        StagingViews.detail(sheet, group, group.files) { file ->
            sheet.group(null, Ui.row(this, palette, "▤", file.name, Ui.formatSize(file.length()),
                trailing = null, inCard = true) {
                sheet.dismiss()
                showStagedFileActions(file) { showStagedGroup(group) }
            }, topMarginDp = 4)
        }
        sheet.addFooter(Ui.button(this, palette, "返回中转站", true) {
            sheet.dismiss()
            showStagingManager()
        }.apply { minimumHeight = dp(48) })
        sheet.dialog.setOnCancelListener { showStagingManager() }
        sheet.show()
    }

    private fun showStagedFileActions(file: File, back: () -> Unit = ::showStagingManager) {
        if (!file.isFile) {
            Toast.makeText(this, "文件已不存在", Toast.LENGTH_SHORT).show()
            showStagingManager()
            return
        }
        val p = palette
        val sheet = Ui.Sheet(this, p, "文件详情", Ui.formatSize(file.length()))
        sheet.maxBodyHeight(0.58f)
        sheet.add(TextView(this).apply {
            text = file.name
            textSize = 16f
            setTextColor(p.text)
            setTextIsSelectable(true)
        })
        sheet.add(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(13))
            background = Ui.rounded(p.surface, dp(12).toFloat(), p.divider, dp(1))
            addView(TextView(this@MainActivity).apply {
                text = "文件路径"
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(p.sub)
            })
            addView(TextView(this@MainActivity).apply {
                text = file.absolutePath
                textSize = 12.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(p.text)
                setTextIsSelectable(true)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(6), 0, 0)
            })
        }, topMarginDp = 10)
        sheet.add(Ui.pill(this, p, "本机暂存 · 不自动上传", p.sub, showDot = false), topMarginDp = 10)
        val copy = Ui.button(this, p, "复制路径", primary = false) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(
                android.content.ClipData.newPlainText("文件路径", file.absolutePath))
            sheet.dismiss()
            Toast.makeText(this, "路径已复制，可粘贴给本机 Agent", Toast.LENGTH_SHORT).show()
            back()
        }
        val delete = Ui.button(this, p, "删除", primary = false) {
            sheet.dismiss()
            confirmDeleteStaged(file)
        }
        val dangerTint = Color.argb(if (p.dark) 44 else 24, Color.red(p.danger), Color.green(p.danger), Color.blue(p.danger))
        val deleteFill = Ui.rounded(dangerTint, dp(12).toFloat(), p.danger, dp(1))
        delete.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(dangerTint), deleteFill,
            Ui.rounded(Color.WHITE, dp(12).toFloat()))
        delete.setTextColor(if (p.dark) p.danger else Color.rgb(174, 35, 35))
        copy.minimumHeight = dp(48)
        delete.minimumHeight = dp(48)
        sheet.addFooter(Ui.buttonRow(this, copy, delete))
        val backButton = Ui.button(this, p, "返回", primary = true) {
            sheet.dismiss()
            back()
        }
        backButton.minimumHeight = dp(48)
        sheet.addFooter(backButton)
        sheet.dialog.setOnCancelListener { back() }
        sheet.show()
    }

    private fun confirmDeleteStaged(file: File) {
        Ui.confirm(this, palette, "删除文件",
            "从文件中转站删除「${file.name}」？\n\n" +
                "只会删除中转站里的这个文件，不影响工作区、会话附件或其他 App 的数据。",
            "删除",
            onConfirm = {
                val deleted = StagingArea.delete(this, file)
                Toast.makeText(this,
                    if (deleted) "已删除 ${file.name}" else "文件已不存在或无法删除",
                    Toast.LENGTH_SHORT).show()
                showStagingManager()
            },
            onCancel = { showStagingManager() })
    }

    private fun confirmClearStaging(files: List<File>) {
        val snapshot = StagingFiles.snapshot(files)
        val bytes = snapshot.sumOf { it.size }
        Ui.confirm(this, palette, "清空中转站",
            "将删除中转站里的 ${snapshot.size} 个文件（共 ${Ui.formatSize(bytes)}）。\n\n" +
                "不影响工作区、会话附件或其他 App 的数据；已上传到会话的文件也不受影响。",
            "清空",
            onConfirm = {
                val current = StagingArea.list(this)
                val unchanged = current.size == snapshot.size && current.zip(snapshot).all { (now, before) ->
                    StagingFiles.matchesSnapshot(now, before)
                }
                if (!unchanged) {
                    Toast.makeText(this, "中转站内容已变化，请重新确认", Toast.LENGTH_SHORT).show()
                } else {
                    val result = StagingArea.clear(this, files)
                    val messages = mutableListOf<String>()
                    if (result.failed > 0) messages.add("已删除 ${result.deleted} 个，${result.failed} 个未能删除")
                    if (result.skippedDirectories > 0) {
                        messages.add("${result.skippedDirectories} 个子目录未处理（不会递归删除）")
                    }
                    if (messages.isEmpty()) messages.add("已清空中转站")
                    Toast.makeText(this, messages.joinToString("；"), Toast.LENGTH_LONG).show()
                }
                showStagingManager()
            },
            onCancel = { showStagingManager() })
    }

    private fun launchExportPicker(file: File) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_TITLE, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            pendingExportFile = file
            startActivityForResult(intent, EXPORT_PICKER_REQ)
        } catch (e: ActivityNotFoundException) {
            pendingExportFile = null
            Toast.makeText(this, "系统没有可用的文件保存器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun writeExportToUri(file: File, uri: Uri) {
        Thread {
            try {
                val out = contentResolver.openOutputStream(uri)
                    ?: throw java.io.IOException("无法打开目标文件（openOutputStream 返回 null）")
                out.use { file.inputStream().use { src -> src.copyTo(it) } }
                handler.post {
                    Toast.makeText(this, "已导出：${file.name}", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                handler.post {
                    Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                pendingExportFile = null
            }
        }.start()
    }

    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("WrongConstant") // Persisted flags are masked to READ/WRITE below.
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (fileChooser?.onActivityResult(requestCode, resultCode, data) == true) {
            fileChooser = null
            return
        }
        if (requestCode == EXPORT_PICKER_REQ) {
            val file = pendingExportFile
            pendingExportFile = null
            if (resultCode == RESULT_OK && data?.data != null && file != null) {
                // 持久化 URI 权限以备异步写入——只请求 picker 实际授予的权限（data.flags 掩码），
                // 固定传 READ|WRITE 会在只授予一种权限的 picker 上抛 SecurityException
                try {
                    val persistFlags = data!!.flags and
                        (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    if (persistFlags != 0) {
                        contentResolver.takePersistableUriPermission(data.data!!, persistFlags)
                    }
                } catch (_: Exception) { /* 部分 picker 不支持持久化，不影响当次写入 */ }
                writeExportToUri(file, data.data!!)
            }
        } else {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!::web.isInitialized) { moveTaskToBack(true); return }
        UpstreamCompat.handleBackPressed(web) { settingsConsumed ->
            if (settingsConsumed || isFinishing || isDestroyed) return@handleBackPressed
            // 网页里开着弹层（模型列表、设置面板等）时先替它按 Esc 关掉；
            // 这些弹层不进 WebView 历史，以前一按返回整个 App 就退到后台了
            web.evaluateJavascript(CLOSE_WEB_OVERLAY_JS) { r ->
                val desc = r?.trim('"').orEmpty()
                if (desc.isNotEmpty() && r != "null") {
                    android.util.Log.i("kimbox", "back: closed web overlay $desc")
                    return@evaluateJavascript
                }
                if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        fileChooser?.saveState(outState)
        outState.putString("pending_session", pendingSession)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveSessionIntent(intent)
        ensureEngineRunningOnForeground()
        val base = KimiState.url
        if (pendingSession != null && base != null) {
            loadedUrl = base
            web.loadUrl(sessionUrl(base))
            overlay.visibility = View.GONE
        }
    }

    private fun receiveSessionIntent(intent: Intent?) {
        if (intent?.action != TaskCompletionMonitor.ACTION_OPEN_SESSION) return
        val id = intent.getStringExtra(TaskCompletionMonitor.EXTRA_SESSION).orEmpty()
        if (CompletionTracker.validSessionId(id)) pendingSession = id
        intent.removeExtra(TaskCompletionMonitor.EXTRA_SESSION)
    }

    private fun sessionUrl(base: String): String {
        val id = pendingSession ?: return base
        pendingSession = null
        // Construct from the verified local engine origin; never open an URL from an Intent.
        return Uri.parse(base).buildUpon().path("/sessions/$id").build().toString()
    }

    override fun onDestroy() {
        fileChooser?.release()
        fileChooser = null
        handler.removeCallbacks(poller)
        renderOtg = null
        otg.close()
        if (isFinishing && ::web.isInitialized) web.destroy()
        super.onDestroy()
    }
}
