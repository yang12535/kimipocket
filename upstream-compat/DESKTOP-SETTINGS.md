# 官方完整设置（电脑版）桥接说明（Issue #36.3）

> 归属：`upstream-compat/` 下的**上游 UI 兼容补丁**，官方修复手机完整设置入口后可整组拆除。
> 原生悬浮齿轮面板里的入口菜单项、面板布局与文案属于 **KimiPocket 自有 UI 入口**（仅点击行为调用本桥接）。

## 1. 背景与上游根因

- 内置 KCC 2.11.0（tag commit `5ee2c92e`）的设置**不是 URL 路由**，而是 `App.vue` 内的局部状态弹层，没有 `/settings` 地址或 URL 参数可直接加载。
- `useIsMobile()`（`packages/app-client/src/composables/useIsMobile.ts`）只在 `setup` 时按 **UA**（以及 `window.kimiDesktop`、iPad 触点数）判断一次，**不随窗口宽度缩放变化**。手机 UA 下 `isMobile=true`，因此：
  - 原生设置入口与快捷键 `Ctrl+,` 在 `App.vue` `runShortcutAction('openSettings')` 中被硬编码分支到 `showMobileSettings`（`MobileSettingsSheet`）。
  - `MobileSettingsSheet` 主页实测只有：登录、外观、语言、对话（及账户/用量/标签页标题/供应商等少数子页），缺少全局 `AGENTS.md`、SSH、插件、工作树、实验室、已归档会话等大量完整设置。
- 关键事实：`App.vue` 模板中的 `<SettingsDialog v-if="showSettings">` **没有 `!isMobile` 限制**，props 与事件回调齐全，`SettingsDialog.vue` 自带 `@media (max-width: 640px)` 单列底部弹层样式（顶部横向可滑 tab 条）。而 `App.vue` 通过 `provideInternalPage` 注入的 `Symbol('internal-page')` navigator 提供 `open('settings/general')` → `openSettingsAt` → `showSettings.value = true`，同样不检查 `isMobile`。
- 因此桥接只需在原手机页 WebView 内调用官方 `internal-page` navigator，把官方桌面版 `SettingsDialog` 作为弹层打开，**不需要**切桌面 UA、不需要独立宽 viewport WebView。

### 上游修复状态（截至 2026-12-24）

- 引入改版的 PR：`MoonshotAI/kimi-code#6489`（2026-12-17 合入，merge `b337b00811`），包含在 `2.11.0` 中。
- npm `latest` 仍为 `2.11.0`；检索上游 issue/PR/commit 及当前 `main`（`22f1646d2ca412858f4ecb8ac7ba0a3b5e9a1592`），**未发现恢复手机完整设置项或统一桌面/手机设置页的已合入修复**。`main` 上 `MobileSettingsSheet.vue` 子页类型未扩充，`SettingsDialog` 仍保留且 `Symbol('internal-page')` 结构未变。
- 上游核查时间：**2026-12-24 17:01（UTC+8，09:01 UTC）**；npm `latest` 仍为 `2.11.0`。本补丁不依赖任何仓库外调研文件即可理解或拆除。

### 为什么不采用“切桌面 UA”或“独立 1100px 宽 WebView”

已在本地真实 KCC 2.11.0 引擎 + 手机 UA Chromium 实测对比过两种替代方案（反例截图属开发期临时产物，不随补丁分发）：

- 主聊天 WebView 改桌面 UA：虽能打开同一个 `SettingsDialog`，但**关闭弹层后底层桌面聊天壳在 393px 宽下挤压错位**。
- `meta viewport width=1100` 宽视口：实测 `innerWidth=1101, innerHeight=2422`，弹层落在 `x=111, y=871` 偏右下且整体缩小难读。
- 原页桥接的优势：保留 `isMobile=true` 与原生手机壳（`.ms-chrome` 留在背景）、`#token=` 认证与 localStorage 不变、WebSocket/会话草稿不动、`themeHookJs`（监听 `data-color-scheme`）自动跟随设置里修改的明暗主题、文件选择器沿用原 WebView 的 `onShowFileChooser`、网络层“只放行当前引擎端口”的安全约束完全不变。

## 2. 文件清单与接口契约

本功能仅包含以下 6 个文件（全部在 `upstream-compat/` 内，便于拆除）：

| 文件 | 作用 |
| --- | --- |
| `assets/upstream-compat/desktop-settings-open.js` | 打开官方完整设置。返回字符串：`opened` / `already-open` / `not-ready` / `unsupported` / `error`。已打开 `.ui-dialog.settings-dialog` 时直接返回 `already-open`（不重置当前 tab 或子页）。若网页自身的 `MobileSettingsSheet` 开着，**只匹配 `.m-pref-sheet` 根节点**（`BottomSheet` 的 fallthrough class 落在根 `div.sheet-root.m-pref-sheet` 上），跳过 `.settings-dialog` 内部节点，且只在其自身 `.sheet-panel` 可见时点击所属 `.sheet-root` 内的 `.sheet-scrim`（无 scrim 时回退 `.pref-close` 或 `.sheet-grab`）走官方 `close()`，再打开完整设置；**绝不触碰** `.ms-ws-sheet`（如项目重命名等含未保存草稿的其他 `BottomSheet`），**绝不发送全局 Escape**。 |
| `assets/upstream-compat/desktop-settings-guard.js` | `Ctrl+,` / `Cmd+,` 护栏。用 `window.__kimboxDesktopSettingsGuard` 幂等；在 `window` 捕获阶段拦截，**仅当完整设置弹层可见时** `preventDefault() + stopImmediatePropagation()`，防止手机模式 `Ctrl+,` 叠加打开 `MobileSettingsSheet`。设置未打开时不拦截（原生网页快捷键保持原行为）。返回 `installed` / `already-installed`。 |
| `assets/upstream-compat/desktop-settings-back.js` | 返回键分发。设置未开返回 `''`；有比设置晚挂载且可见的其他 `[role="dialog"]`（如未保存确认框）时向该顶层弹层派发一次 `Escape` 并返回 `subdialog`；否则点击 `.settings-region-header button` 走官方 `requestClose() → confirmDiscard()` 并返回 `close-settings`。不使用模拟外部点击。 |
| `android/com/kimbox/upstreamcompat/DesktopSettingsCompat.kt` | `object DesktopSettingsCompat`，三个 `@JvmStatic` 方法（已由 Kotlin 2.0.21 编译器 + `android-35.jar` 独立编译验证，`javap` 核对静态签名）。 |
| `tests/desktop_settings_verify.cjs` | Node + `playwright-core` + `/usr/bin/google-chrome` 真引擎隔离实测脚本（不参与 Android 编译）。 |
| `DESKTOP-SETTINGS.md` | 本文档。 |

### `DesktopSettingsCompat.kt` 方法签名与行为

```kotlin
object DesktopSettingsCompat {
    @JvmStatic fun onPageFinished(webView: WebView, url: String?)
    @JvmStatic fun openOfficialSettings(activity: Activity, webView: WebView)
    @JvmStatic fun handleBack(webView: WebView, onResult: (consumed: Boolean) -> Unit)
}
```

- `onPageFinished`：仅 `http://` / `https://` 页面注入 `upstream-compat/desktop-settings-guard.js`；asset 读取带内存缓存，内部 `runCatching` 兜底，自动切主线程执行 `evaluateJavascript`。
- `openOfficialSettings`：
  - 返回值解析用 `raw?.trim()?.removeSurrounding("\"")`，不依赖 `org.json`。
  - `opened` / `already-open`：静默成功。
  - `not-ready`：`Handler(Looper.getMainLooper()).postDelayed(..., 500L)` 重试最多 3 次（共 4 次尝试），每次重试与 Toast 前均检查 `!activity.isFinishing && !activity.isDestroyed`。
  - 重试耗尽或 `unsupported`：Toast `当前引擎版本不支持官方完整设置页`。
  - `error` / 执行异常 / 空返回：Toast `打开官方设置失败，请刷新页面后重试`。
- `handleBack`：执行 `desktop-settings-back.js`，回调参数为 Boolean（非空字符串且非 `"null"` → `true`；空字符串、`null` 等 → `false`）。执行异常或 asset 读取失败回调 `false`。**一次性与超时兜底**：内部用 `AtomicBoolean` + `finishOnce`（`compareAndSet(false, true)` 后 `try { onResult(value) } catch (_: Exception) {}`）。Kotlin 先读取并缓存 back 脚本，再取**同一个墙钟截止时间** `deadlineMs = System.currentTimeMillis() + 600`，立刻用 `Handler(Looper.getMainLooper()).postDelayed({ finishOnce(false) }, (deadlineMs - now).coerceAtLeast(1))` 挂兜底，并把同一个 `deadlineMs` 拼进 `window.__kpBackDeadlineMs = <deadlineMs>` 发给 WebView——原生超时与 JS 自查共享同一截止点，没有先挂 600ms 定时器再读脚本导致的时钟起点偏差；脚本开始前也会先查 `finished` 与 `System.currentTimeMillis() < deadlineMs`。若 WebView 渲染器卡死/未触发回调，600ms 后按 `false` 交还原生返回逻辑；晚到的 JS 回调被 `finishOnce` 忽略，保证 `onResult` **恰好调用一次**。**迟到脚本副作用防护（deadline 自查）**：`AtomicBoolean` 只能保证 Kotlin 回调一次，若 600ms 外层已走通用返回兜底，而渲染线程卡顿恢复后队列里早已排入的设置返回脚本才执行，单靠回调去重拦不住它的 `click()`/Escape。JS 进入时读取并清零 `window.__kpBackDeadlineMs`，在 `deadline > 0 && Date.now() > deadline` 时立即返回 `''`，并在每次 `dispatchEscape` / `closeBtn.click()` 前再查一次 deadline：超过截止时间就不再产生点击或键盘副作用，避免「通用返回兜底 + 迟到脚本」双重执行。**诚实残余边界**：若脚本已在截止前执行并点击了关闭按钮，但 `evaluateJavascript` 的结果 IPC 回调晚于原生 600ms 超时才回到主线程，则原生兜底已先投递了一次 `onResult(false)`（通用返回已执行），此后无法撤回——`onResult` 本身仍只调用一次，只是不能绝对保证页面动作与兜底返回永不重合。回调在主线程执行，调用方无需自行切线程。

## 3. 主线实际接入方式（主线已按此接线）

原生层只调用 `com.kimbox.upstreamcompat.UpstreamCompat` 门面，不直接 import `DesktopSettingsCompat`：

- `MainActivity` 的 `WebViewClient.onPageFinished` 调用 `UpstreamCompat.onPageFinished(view, url)`，由它同时转发给 `KeyboardSwipeCompat.onPageFinished` 和 `DesktopSettingsCompat.onPageFinished`（只挂这一条，不要重复调）。
- `MainActivity.showSettingsDialog()` 在外观选项下单独展示官方入口，原生供应商编辑器保留但隐藏：
  ```kotlin
  UpstreamCompat.settingsMenuRow(this, p, web) { sheet.dismiss() }
  ```
  该行由 `UpstreamCompat.settingsMenuRow` 构造（文案「官方完整设置」，副标题「账户、供应商与模型、SSH、插件等」），点击时先执行 `beforeOpen()`（即 `sheet.dismiss()`，原生 `Ui.Sheet` 是 Android Dialog，网页 JS 看不到也关不掉），再调 `UpstreamCompat.openOfficialSettings(activity, webView)` → `DesktopSettingsCompat.openOfficialSettings(...)`。
- `MainActivity.onBackPressed` 用 `UpstreamCompat.handleBackPressed(web) { settingsConsumed -> ... }`（转发 `DesktopSettingsCompat.handleBack`）包裹原有返回逻辑：收到 `true` 直接消费返回，收到 `false` 才继续跑原有 `CLOSE_WEB_OVERLAY_JS` → `web.canGoBack()` → `moveTaskToBack(true)`。
- `RemoteControlActivity` 的 `onPageFinished` 末尾也有一行 `com.kimbox.upstreamcompat.UpstreamCompat.onPageFinished(view, url)`（主要为键盘护栏挂载，顺带注入设置 `guard.js`；`guard.js` 仅在 `.settings-dialog` 可见时拦 `Ctrl+,`，对 RC 页无副作用）。`RemoteControlActivity` 的菜单**不挂** `settingsMenuRow`（菜单行只在 `MainActivity.showSettingsDialog()`），返回键也不走 `UpstreamCompat.handleBackPressed`（内置 RC 页只挂问题 1 键盘护栏与无害的 `guard.js`）。

注意：网页内设置项的保存仍由 KCC 官方前端自己调本地引擎 API，**不经桥接写配置**；设置桥接本身不新增 `shouldOverrideUrlLoading` 拦截。`MainActivity` 的 `shouldOverrideUrlLoading` 保留了 `UpstreamCompat` 的前置设备路由分支（属问题 2 补丁，与设置无关，非当前引擎端口的其他链接仍交系统浏览器）；`RemoteControlActivity` 不调用 `UpstreamCompat.shouldOverrideUrlLoading`，官方 RC 站内部的 `/devices/` 站内切设备路由由 `validEntry(uri)` 放行留在 `RemoteControlActivity` 内部正常跳转，不会被再次拦截新开 Activity（详见 `upstream-compat/README.md`《问题 2 拆除后的产品取舍》）。

## 4. 实测结果（2026-12-24，真实 KCC 2.11.0 引擎 + 手机 UA Chromium）

### 运行方式与隔离边界

```bash
# 在仓库根目录执行；KIMI_BIN 指向要验证的 kimi CLI（.mjs/.js 经 node 启动，其他可执行文件直接 spawn）
KIMI_BIN=/path/to/kimi PLAYWRIGHT_CORE=/path/to/node_modules/playwright-core CHROME_BIN=/usr/bin/google-chrome node upstream-compat/tests/desktop_settings_verify.cjs
```

不传环境变量时的默认值：`KIMI_BIN` 取 `PATH` 上的 `kimi`（脚本自行解析 PATH 目录），`PLAYWRIGHT_CORE` 取模块名 `'playwright-core'`（走标准 Node `require` 解析），`CHROME_BIN=/usr/bin/google-chrome`，`SETTINGS_VERIFY_DIR` 默认 `os.tmpdir()/kimipocket-settings-verify`。脚本不依赖任何写死的开发机目录。

- **引擎**：`@moonshot-ai/kimi-code@2.11.0`（本地隔离安装）。`spawn` 参数为 `['server', '--port', <自动分配端口>]`（偏好 34831 → 34832/34833 → 系统临时空闲端口，**显式跳过 17234**），`detached: true` 独立进程组；`stdio: ['ignore', 'ignore', 'ignore']`——引擎启动 banner 含 bearer token，**绝不把 stdout/stderr 写进 `server.log` 等日志文件**。
- **目录隔离**：`SETTINGS_VERIFY_DIR`（`TMP_PARENT`）只作为父目录；脚本拒绝 `TMP_PARENT` 位于 kimipocket 仓库内、等于外层工作目录或 `/` 根目录。每次运行用 `fs.mkdtempSync(path.join(TMP_PARENT, 'run-'))` 新建独立 `run-*` 子目录，`HOME_DIR`（`HOME`、`KIMI_CODE_HOME`、`XDG_*` 全部指向其中）、`shots/`、`results.json` 全部放在各自的 `RUN_DIR` 下，**绝不预删或覆盖已有的 `home/`、`shots/`**。
- **网络与写入隔离**：浏览器 `page.route` 只放行本地引擎 origin（外域请求一律 `abort` 并记录 origin+pathname），禁 Service Worker；手机 UA + 393×865 移动触控 viewport。非 GET API 记录只保存 `method`、`path` 与解析后的 `bodyJson`（且仅 `/api/v1/ui-preferences` 解析 JSON body，其余请求 `bodyJson = null`），不保存原始请求体字符串。未保存的 AGENTS.md 测试文本只走官方「放弃修改」确认丢弃，不落盘。
- **日志与结果脱敏**：公共 `redact()` 替换 `#token=…`、`?token=`/`access_token`/`auth`/`api_key=`、`Bearer …`，并把内存中收集到的真实 token 及其 `encodeURIComponent` 形式全部替换为 `<redacted>`。`record(name, ok, detail)` 对 `name` 和 JSON 往返后的 `detail` 同时脱敏，既写控制台也写 `results.json`；页面跳转失败抛出的错误同样经 `redact()` 处理。
- **`finally` 清理边界（不碰任何其他进程）**：若浏览器存在先关闭；只对**本脚本自己 spawn 的 `serverChild`** 执行清理：先 `POST /api/v1/shutdown`（带 token）→ `waitForExit` 2.5s → 未退则 `signalOwnGroup`（只向 `-child.pid` 本进程组与 `child.pid` 发信号）`SIGTERM` → 再等 3s → 仍未退才 `SIGKILL` → 再等 2s。**没有 `/proc` cmdline 扫描，也没有无条件末尾补刀杀进程**。随后删除临时 `HOME_DIR/.kimi-code/server.token` 并记录 `cleanup.serverTokenFileRemoved`，TCP 探测确认端口关闭（`cleanup.portClosed=false` 时强制 `pass=false`）。
- **Kotlin 编译验证**：完整 Android 工程由 `./gradlew testDebugUnitTest lintDebug assembleRelease` 编译（非仅凭 kotlinc 单文件编译），并有 Robolectric `SettingsBridgeIssue36Test` 覆盖 asset 读取、`not-ready` 重试、`unsupported` Toast、token 映射、600ms 超时单次回调与迟到回调忽略、菜单入口弹出与消失。

### 检查项结果（脚本记录 10/10 PASS：9 项功能/token 检查 + `cleanup-port-closed`；`results.pass: true`）

本次实测 `cleanup`：`browserClosed: true`、`serverExitCode: 0`、`serverSignal: null`、`serverTokenFileRemoved: true`、`portClosed: true`。运行包装器另在内存中持有本次临时 `server.token` 原文，核对它**未出现在 `results.json` 或脚本 stdout/stderr 中**（断言通过）；脚本运行结束后临时 `HOME` 下不再残留 `server.token`。

| 检查（`results.checks` 顺序） | 实测结果 |
| --- | --- |
| `kotlin-token-parser-parity` | 模拟 `evaluateJavascript` JSON 编码串（`"opened"`/`"close-settings"`/`"subdialog"`/`""`/`"null"`/`null`）解析全部符合契约 |
| 1. `1-open-and-already-open` | 第一次 `opened`，第二次 `already-open`，页面唯一 `.settings-dialog` |
| 2. `2-ten-tabs-no-overflow-mobile-shell-behind` | 393×865 下 10 个 tab（通用、账户、智能体与会话、模型供应商、SSH、工作树、插件、关于、实验室、已归档的会话）逐个切换全部 `docOverflowX <= 1`、`dlgOverflowX <= 1`、`bodyContentOverflowX <= 1`、`badCount = 0`；`.ms-chrome` 手机壳在背景且 UA 仍为 Mobile（截图 `tab-00.png`…`tab-09.png`） |
| 3. `3-guard-idempotent-and-blocks-ctrl-comma-stacking` | 两次注入返回 `installed` / `already-installed`；设置开着按真实 `Ctrl+,` 后 `MobileSettingsSheet` 可见数为 `0`、设置仍唯一存在、拦截计数恰好 `+1` |
| 4. `4-back-unsaved-confirm-subdialog-discard-clean-empty` | 输入 `probe-unsaved-marker` 出现“有未保存的修改” → ① `back.js` 返回 `close-settings` 且弹出官方“放弃未保存的修改”确认框、设置未关 → ② 再调返回 `subdialog`，只关确认框、设置仍开且草稿仍脏 → ③ 再调返回 `close-settings` 重现确认框，点“放弃修改”后设置干净关闭 → ④ 重新打开干净设置后先测**已过期 deadline**（`Date.now()-1000`）：返回 `''` 且 `.settings-dialog` 保持打开（无点击/Esc 副作用），再测**未过期 deadline**（`Date.now()+60000`）：返回 `close-settings` 直接关闭且无确认框 → ⑤ 再调返回 `''`（交还原生返回逻辑）。Robolectric `SettingsBridgeIssue36Test` 另断言原生下发的 `evaluateJavascript` 字符串含数字型 `window.__kpBackDeadlineMs = <ms>;` 且相对调用前墙钟约在 595–605ms 区间。 |
| 5. `5-320x720-narrow-no-overflow` | 320×720 下通用与智能体与会话两个 tab 弹层 `docOverflowX=0`、`dlgOverflowX=0`、`bodyContentOverflowX=0`、`badCount=0` |
| 6. `6-bonus-web-mobile-sheet-replaced-by-full-settings` | 设置未开时 `Ctrl+,` 正常打开网页 `MobileSettingsSheet`（证明 guard 不误伤正常快捷键）；此时调 `open.js` 返回 `opened`，`.m-pref-sheet` 关闭、完整设置打开且不叠两层 |
| 6b. `6b-non-settings-bottomsheet-not-touched` | 页面预置模拟 `BottomSheet.vue` DOM 结构的 `div.sheet-root.ms-ws-sheet`（带 `.sheet-scrim` 点击计数与 `.sheet-panel` 草稿输入框）：`open.js` 返回 `opened` 且完整设置打开，但 `.ms-ws-sheet` 仍在 DOM 中、`scrimClicked` 保持 `'0'`（未点它的遮罩、未关闭它的草稿面板） |
| 7. `7-read-only-persistence-guard` | 全程非 GET API 请求仅测试脚本跳过新手引导产生的 `PATCH /api/v1/ui-preferences`（`bodyJson.ops` 全为 `onboarding.completed=true`）；`POST /api/v1/config` 为 `0`，`PUT /api/v1/fs:content` 为 `0`，临时 HOME 磁盘 `AGENTS.md` 不含测试标记 |
| `cleanup-port-closed`（`finally` 后追加记录） | 端口 TCP 探测已关闭；`results.cleanup` 各项清理标志全部为 `true` / 正常退出 |

### 哪些设置可用 / 保存调用哪些 API（结合真实 KCC 2.11.0 引擎 + 手机 UA Chromium 实测及前期隔离引擎 API 探测记录）

- 可见 10 个 tab（`desktopBridge=false` 的 Web 端官方隐藏 `browser`（浏览器）、`shortcuts`（快捷键）、`remoteControl`（远程控制）3 个桌面专属 tab——桌面 Chrome 访问本地引擎时同样隐藏，属上游 Web/桌面边界，不是本桥接限制。远程控制在 KimiPocket 已由原生 `RemoteControlSheet` + 设备 Tab 覆盖）：
  1. 通用：外观、语言、标签页标题、字体大小/界面/对话/代码字体、系统通知与提示音、数据与隐私。
  2. 账户：账户信息、套餐用量、配额重置卡等。
  3. 智能体与会话：**全局 AGENTS.md**（手机原生 sheet 没有）、子智能体候选模型/选择规则、运行中发送消息、粘贴图片自动提及、`/` 唤起技能、消息自动折叠、工具调用汇总、自动生成标题。
  4. 模型供应商：Kimi 订阅登录、自定义供应商增删改、添加供应商、模型表与高级参数。
  5. SSH：`~/.ssh/config` 导入、手动添加/测试/编辑主机。
  6. 工作树：worktree 管理。
  7. 插件：官方/市场/已安装插件管理（插件 tab 内图标外链图片在本测试中被网络隔离拦截，不影响设置功能本身；真机联网时正常加载）。
  8. 关于：版本、服务器地址、调试模式、日志导出、协议。
  9. 实验室：Beta 总开关及上下文用量等实验开关。
  10. 已归档的会话：搜索、按工作区分组、恢复归档。
- 保存 API（前期在独立临时 HOME 的隔离引擎探测实测；本次桥接自检刻意不发这些写请求）：
  - 后端配置开关：`POST /api/v1/config`（如 `{"experimental":{"cli":{"context_inspector":true}}}`），返回 `200 {"code":0,...}`，reload 后持久生效（测试后已恢复）。
  - 全局 AGENTS.md：`GET` 文件内容接口读取（带 revision）+ `PUT /api/v1/fs:content?path=...&revision=...` 保存；本次桥接验证未点保存、未发任何写文件请求。

### 实测产物位置（无开发机绝对路径依赖）

每次运行结果都写在本次独立 `run-*` 目录内，互不覆盖：

- `results.json`：本次全部检查项（含脱敏 `detail`）、`apiWrites`、`blockedExternal`、`cleanup`（`browserClosed`、`serverExitCode`/`serverSignal`、`serverTokenFileRemoved`、`portClosed`）与 `pass` 布尔汇总。验证脚本结束后可直接查看脚本末尾打印的 `Results JSON: <path>` 与 `Screenshots dir: <dir>`。
- `shots/`（在各自 `run-*` 目录下）：
  - `01-opened-already-open-393.png`：手机 UA 下打开完整设置
  - `tab-00.png` … `tab-09.png`：10 个标签逐个截图（背景可见原生手机壳）
  - `03-guard-ctrl-comma-no-stacking.png`：设置开着按 `Ctrl+,` 无叠加
  - `04-agentsmd-dirty.png`、`04-back-1-unsaved-confirm.png`、`04-back-2-confirm-dismissed.png`、`04-back-3-after-discard.png`、`04-back-clean-closed.png`：未保存返回链全过程
  - `05-320-general.png`、`05-320-agent.png`：320×720 窄屏
  - `06-mobile-sheet-before-open.png`、`06-mobile-sheet-after-open.png`：网页 `MobileSettingsSheet` 被完整设置替换

## 5. 已知边界与注意事项

1. **上游自身未保存保护范围**：`SettingsDialog.confirmDiscard()` 只检查 `globalAgentsMdOpen`。在“模型供应商”的自定义供应商表单里输入未保存内容再点右上角 X 或按返回，会直接关闭整个设置而不弹未保存确认——官方桌面版同样如此。本次桥接与上游保持一致，不自行拦截或改写。
2. 设置子页（如全局 AGENTS.md 编辑页）内按返回走的是“关闭整个设置（带未保存确认）”而不是只退回上一级列表；子页左上角 `< 智能体与会话` 仍由用户点击走官方子页返回。这是本返回桥接的既定行为。
3. 依赖的上游未公开内部契约：`#app.__vue_app__._container._vnode.component.provides` 中的 `Symbol('internal-page')` navigator（`canOpen`/`open`）、`.ui-dialog.settings-dialog`、`.settings-region-header button`、手机设置面板专属类 `.m-pref-sheet` 与 BottomSheet 的 `.sheet-root` / `.sheet-scrim`。若未来 KCC 改动这些内部结构，本桥接会返回 `unsupported`（提示不支持）或 `not-ready`（重试 3 次后提示不支持），不会崩溃或把页面切成错位的桌面 UA。每次升级内置 KCC 版本后应重跑 `tests/desktop_settings_verify.cjs`。
4. Kotlin 单测/Robolectric 若在未挂载真实 JS 引擎的环境直接调用，请 mock `WebView.evaluateJavascript` 回调返回 `"\"opened\""` 这类 JSON 字符串。

## 6. 官方修复后的拆除条件与步骤

### 拆除判定条件（同时满足）

1. 官方在**手机 UI（`isMobile=true`）**内提供直达完整 `SettingsDialog` 的原生入口（例如：`MobileSettingsSheet` 内提供“全部设置/更多设置”入口，或 `runShortcutAction('openSettings')` 在移动端不再硬编码只切 `showMobileSettings`），且该入口覆盖全局 `AGENTS.md`、SSH、插件、实验室等完整标签。
2. KimiPocket 升级内置 KCC 到包含该修复的版本后，在手机 UA 真机（或 393×865 手机 WebView）验证上述原生入口可用、窄屏无溢出、未保存确认与返回键正常。

### 拆除步骤

1. 删除本目录下本桥接的 6 个文件：
   - `assets/upstream-compat/desktop-settings-open.js`
   - `assets/upstream-compat/desktop-settings-guard.js`
   - `assets/upstream-compat/desktop-settings-back.js`
   - `android/com/kimbox/upstreamcompat/DesktopSettingsCompat.kt`
   - `tests/desktop_settings_verify.cjs`
   - `DESKTOP-SETTINGS.md`
2. 清理 `UpstreamCompat.kt` 中桥接相关方法：`openOfficialSettings` 方法、`settingsMenuRow` 方法、`handleBackPressed` 方法，以及 `onPageFinished` 里的 `DesktopSettingsCompat.onPageFinished(webView, url)` 一行（若 `KeyboardSwipeCompat` 也已拆导致 `onPageFinished` 为空，把整个 `UpstreamCompat.onPageFinished` 与 `MainActivity`/`RemoteControlActivity` 对它的调用一起删掉）。
3. 从 `MainActivity.kt` 移除三处挂点：菜单 `"模型"` 分组末尾的 `UpstreamCompat.settingsMenuRow(this, p, web) { sheet.dismiss() }`（同时把上一行末尾逗号去掉，恢复单一 `Ui.row` 括号）；`onBackPressed` 恢复成未包 `UpstreamCompat.handleBackPressed` 的原样（原样代码块见 `upstream-compat/README.md`）；`onPageFinished` 按第 2 步决定。
4. 不影响 `upstream-compat/` 下其他独立补丁（如 `KeyboardSwipeCompat`、设备路由等），它们按各自的官方修复进度单独拆除。
