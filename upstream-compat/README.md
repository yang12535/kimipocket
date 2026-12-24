# 上游兼容补丁（`upstream-compat/`）

本目录集中存放**替上游官方“擦屁股”的临时兼容补丁**，方便后期官方修复后按清单整体或单项拆除。

- 对应追踪 issue：`yang12535/kimipocket#36`（正文问题 1 键盘 + 评论问题 2 切设备 + 评论体验项问题 3 完整设置 + 引用会话追加的问题 5 默认工作目录/信任门槛）。
- **编号说明**：问题 4 是 issue #36 评论 3 的微信导出 `messages.jsonl` 串行/误挂附件——它是 KimiPocket 自己的 `ChatTranscript.parse` 解析错误（本仓库自有 bug），属于永久修复，直接落在原生 `android/app/src/main/java/com/kimbox/ChatTranscript.kt` 等文件中，**故意不放进本目录、不需要日后拆除**。若合并转发卡片的内层文字与图片不在微信分享给出的 `EXTRA_TEXT` / `EXTRA_STREAM` 中（如本机实测的微信「邮件发送」空卡），本仓库无法从分享数据里凭空补回。问题 5 修的是上游 KCC 的工作区登记与目录信任门槛，属于上游兼容，故放在本目录。
- 原生文件（`MainActivity.kt`、`RemoteControlActivity.kt`、`KimiService.kt`、`android/app/build.gradle.kts`）里**只保留极薄的挂点**，所有补丁实现、JS 脚本、测试与文档都在本目录。

## 目录内容

```text
upstream-compat/
├── README.md                         # 本文件：总览、拆除条件、精确拆除步骤
├── KEYBOARD-SWIPE.md                 # 问题 1（键盘滑光标）根因、边界与真机验收清单
├── DESKTOP-SETTINGS.md               # 问题 3（官方完整设置）桥接细节与验证记录
├── WORKSPACE-TRUST.md                # 问题 5（默认工作区登记与目录信任）根因、契约与安全边界
├── android/com/kimbox/upstreamcompat/
│   ├── UpstreamCompat.kt             # 统一入口（原生层只调这一个对象）
│   ├── KeyboardSwipeCompat.kt        # 问题 1：加载并注入键盘护栏 JS
│   ├── DeviceRoute.kt                # 问题 2：本地假 /devices/<id> 与官方 RC 链接分类（纯 Kotlin）
│   ├── DeviceSwitchCompat.kt         # 问题 2：校验在线态后打开 RemoteControlActivity
│   ├── DesktopSettingsCompat.kt      # 问题 3：打开官方 SettingsDialog / 防双开守卫 / 返回键分支
│   └── WorkspaceTrustCompat.kt       # 问题 5：纯 Kotlin 决策核心 + 官方 REST 登记/信任默认工作区
├── assets/upstream-compat/
│   ├── composer-arrow-guard.js       # 问题 1：ProseMirror 水平方向键护栏
│   ├── desktop-settings-open.js      # 问题 3：通过 Symbol('internal-page') 导航器打开设置
│   ├── desktop-settings-guard.js     # 问题 3：设置弹层可见时拦截 Ctrl+, 防双弹层
│   └── desktop-settings-back.js      # 问题 3：返回键优先关子确认框/走官方 requestClose()
└── tests/
    ├── com/kimbox/upstreamcompat/
    │   ├── DeviceRouteTest.kt                       # 问题 2 纯 JVM 单测（挂入 test sourceSet）
    │   └── WorkspaceTrustCompatTest.kt              # 问题 5 纯 JVM 单测（不依赖 Robolectric/org.json）
    ├── keyboard_swipe_verify.cjs                    # 问题 1 Chromium 复现 + 护栏验证
    └── desktop_settings_verify.cjs                  # 问题 3 真引擎 Chromium 验证
```

## 上游状态与逐项拆除条件

核查时间：**2026-12-24 17:01（UTC+8，即 09:01 UTC）**。当时 npm dist-tags 为 `latest=2.11.0`、`canary=2.12.0-canary.20261224025742-024c2ec`。

| 项 | 上游出处与当前状态 | 何时可以拆（必须实测确认，不只看版本号） |
| --- | --- | --- |
| **1. 键盘左右滑光标焦点逃逸** | 上游**未修复**。`2.11.0`、`main`（核查时 `22f1646`）的 composer 对未越界裸 `ArrowLeft/Right` 返回 `false`；Chromium WebView `AwContents` 收到 IME `sendKeyEvent` 或 View 分发的 `DPAD_*` 方向键会开启 `spatialNavigationEnabled`（触摸按下时关闭，但每次键盘按键连发会重新开启并贯穿该次连发），`ThreadedInputConnection` 对 `sendKeyEvent` 队列无背压且立即向输入法返回 `true`（绕过输入法候选处理直达 WebView）。详见 `KEYBOARD-SWIPE.md`。 | 升级引擎并在真机用微信输入法实测：长按滑到底松手后焦点仍在 `.ProseMirror`、软键盘不收起、上下文/附件/发送按钮未获焦；模拟键盘候选翻页与上屏正常。或者 Chromium/上游 composer 已消费边界方向键。 |
| **2. 官方手机 UI 切设备“假切换”** | 上游 PR `MoonshotAI/kimi-code#6959`（merge commit `9e224dfc7faeecc81c8f55881db8d14f5cff06a0`，2026-12-24 03:28:57 UTC 合入；后续 `#7003` 于 04:49:13 UTC 合入 merge `946b74f9e0458b9cb3415d5e659752ee21697687`，标题 `test(desktop): expect device links to open the official remote control site`，仅改测试期望）已合并**但尚未发布进任何 npm 版本**：`2.11.0` 早于它，最新 canary `2.12.0-canary.20261224025742-024c2ec` 对应提交 `024c2ecae8560e660b3dfadb1578e2c87a697605` 正是 #6959 merge 的第一父提交。官方方案改为跳 `https://code-rc.kimi.com`（`global` 区为 `.ai`）`/devices/<id>/?rc=1&return_origin=<本机origin>`。不要写死“`2.12.0` 一定首个包含”，以实际发布包 bundle 为准。 | 新引擎 bundle 中确认包含 #6959 的官方跳转代码（如 `return_origin` / `buildOfficialRcDeviceUrl`，不能只搜版本号），并在真机验证：本机页点「切换」直接打开官方 RC 绝对地址，目标设备在线/离线状态正确，不再停留本地假 `/devices/<id>/`。 |
| **3. 手机缺少官方完整设置项** | 源自 PR `MoonshotAI/kimi-code#6489`（`b337b00811`）把手机设置精简为 `MobileSettingsSheet`。上游 `main` 仍未给手机恢复全量设置入口（属于上游产品信息架构取舍），上游未提修复 issue/PR。 | 官方手机 UI 自带入口能直接打开完整 `SettingsDialog`（检查 `MobileSettingsSheet` 是否增加全量入口、或手机分支 `openSettings` 不再只开精简 sheet），且真机验证常用项（供应商、AGENTS.md、实验室、插件）都能改并保存。 |
| **5. 新装默认工作目录缺失 + 目录信任门槛拦截** | 上游 `2.11.0` 已默认开启 `workspace.requireTrust = true`（`projectTrust/configSection.ts`），且实测全新 `HOME` 启动 `kimi web` 时 `GET /api/v1/workspaces` 返回 `{"items": []}`（进程 cwd 不会预登记进可选工作区）。手机网页新建会话的项目 chip 直接变成「添加项目」而非默认工作目录（登录后无工作区发送还会弹「请先选择工作空间 / 发送消息前，需要先选择一个文件夹作为工作区」）；手动添加目录后初始 `trusted=false`，立即弹出「信任此项目」面板拦截输入与发送，并停用项目级 AGENTS/MCP/权限规则。详见 `WORKSPACE-TRUST.md`（含真引擎 A/B 截图级对照）。 | 在全新临时 `HOME` 下实测内置 `kimi web`：启动后 `GET /api/v1/workspaces` 自带可用的默认工作目录（或官方默认 cwd 自动入列），手机网页直接打开新建会话即默认选中该目录、无需手动添加也不弹默认目录的「信任此项目」。拆本项前仍需确认上游默认行为变化本身符合移动端预期，不能只看版本号。 |

### 问题 2 拆除后的产品取舍（请先读再决定）

- **临时补丁部分**：拦截本机 `http://127.0.0.1:<当前引擎端口>/devices/<id>` 假路径（2.11.0 的 `location.assign` 全部能被 `shouldOverrideUrlLoading` 截获；`pushState` 由 `doUpdateVisitedHistory` 兜底清掉假前缀）。官方 #6959 生效后这条假路径不再产生，可以安全拆。
- **长期原生集成（可选保留）**：`MainActivity` 拦截官方 `https://code-rc.kimi.com|.ai/devices/<id>` 并交给内置 `RemoteControlActivity`。这条分支是为了满足 issue #36 评论 1 的原话诉求「拦截到之前做好的远程浏览器页面」，同时覆盖“用户只机内升级 KCC、不升级 APK”的场景：如果**把这部分也一起拆掉**，引擎升到含 #6959 的版本后，本地页点「切换」会 `location.assign` 到 `code-rc` 域名，被 `MainActivity` 原有外链逻辑交给**外部 Chrome** 打开——独立 RC profile 的登录态、内置「文件中转站」上传桥接和通知转发都不会带上。
  - 为什么不把官方 URL 原样（含 `return_origin`）传给 `RemoteControlActivity`：官方 #6959 的 `return_origin` 是 `http://127.0.0.1:<port>` 不带 `#token=`，而 `RemoteControlActivity` 用独立 WebView profile（`remote-control`）且 `http` 链接会丢外部浏览器（401）。所以统一重拼为 `?rc=1&from=kimi_code_cli` 不带 `return_origin` 与 token，回本机靠原生顶栏 `‹` / 系统返回键（且启动时带 `FLAG_ACTIVITY_CLEAR_TOP`，栈里最多一个远控实例，`‹` 必回 `MainActivity`）。
  - 两条分支的拆除节奏可以不同：`LocalFakeDevice`（本地假 `/devices/`）在引擎含 #6959 后自然不再触发，属纯临时补丁；`OfficialRcDevice` 若你希望保留「官方链接在内置 RC 页打开」可长期留着，只当普通原生路由维护。
- 所有跳给 `RemoteControlActivity` 的 URL 均不带 `return_origin`（避免在独立 profile 里跳无 `#token=` 的本机 `http://127.0.0.1` 导致 401）、不带 token，固定带 `?rc=1&from=kimi_code_cli`，并对官方链接额外只透传经严格字符/%编码校验的 `mView`/`mId`/`mTab` 视图参数（不丢 `mView=project&mId=...` 等业务定位，不带 token/`return_origin`）；返回本机用内置 RC 页顶栏 `‹` 或系统返回键。目标设备离线时只弹 Toast，且**不占用启动去重额度**，网络恢复/设备上线后立刻重试不会被静默吞掉。
- **在线预检强度区分（`strictOnline`）**：
  - 本地假 `/devices/<id>` 切换（`LocalFakeDevice`，`strictOnline=true`）：必须 `/api/v1/remote-control`（status）与 `/api/v1/remote-control/devices`（列表）都请求成功，且列表中找到目标且 `status == "online"` 才拉起。status/列表请求失败 Toast `无法确认目标设备在线状态，请稍后重试`；列表成功但未收录目标 Toast `未找到目标设备，请刷新设备列表后重试`；均不启动页面，并清掉本地假 URL 的 `/devices/...` 前缀。若目标恰好是本机（`device_id == selfId`）Toast `当前已经是本机` 且不重复开远控。
  - 官方 RC 链接（`OfficialRcDevice`，`strictOnline=false`）：列表里明确查到目标且非 `online` 仍拦截并 Toast `目标设备当前离线，请先在目标设备开启远程控制`；列表接口失败或未收录目标时不额外误挡官方链接（已知 `officialHost` 时 origin 直接取该官方域名）。
- **并发、竞态与 TTL 兜底（时间均用 `SystemClock.elapsedRealtime()`）**：
  - 预检去重表 `inFlight: MutableMap<String, Pending>`（`Pending(id, startedAt, port, strictOnline, officialHost, safeQuery)`，`id` 由单调递增 `nextIntentId` 分配）与按 Activity 记录的最新意图 `latestIntentByActivity: WeakHashMap<Activity, Pending>`。
  - **仅当** `deviceId` 已有在途请求、该请求同时仍是此 Activity 的最新意图，且 `port` / `strictOnline` / `officialHost` / `safeQuery` **完全相同**时才合并连点；切到别的目标、`A → B → A` 切回同一目标、同一设备改用不同预检策略/视图参数、或引擎端口已变时，生成新 `id` 覆盖对应 `inFlight[deviceId]` 槽位并更新 `latestIntentByActivity`（旧回调凭 id 不匹配被丢弃，不会被不同策略的请求合并吞掉）。
  - 预检线程结果回主线程统一经 `claimInFlightResult` 校验（通过后释放自己的槽位）：
    1. Activity 未 finishing / destroyed；
    2. `inFlight[deviceId]` 当前仍是自己的 `id + startedAt`（否则静默丢弃）；
    3. `elapsedRealtime() - startedAt < IN_FLIGHT_TTL_MS`（10s；超期移除自己的槽位并 Toast `打开远程控制超时，请重试`，超时后立即可重试）；
    4. `latestIntentByActivity[activity]?.id == pending.id`（不是最新意图则静默丢弃——因此 **A 慢 B 快时 A 迟到不会覆盖 B、不弹迟到离线 Toast；`A → B → A` 第一次 A 迟到也不会覆盖第二次 A**）；
    5. `KimiState.running && KimiState.port == expectedPort`（引擎状态/端口变了 Toast `引擎状态已变化，请重试` 并丢弃）。
  - 入口清理 `inFlight` 过期项也用 `>= IN_FLIGHT_TTL_MS`，真实 TTL 拦截发生在结果回来的时刻（后台请求线程晚完成也逃不掉校验）。
  - 残余边界（如实说明）：已经在 `EngineApi.request` 内阻塞等待的后台线程仍受该请求 socket 超时（连接 ≤3s、读 ≤20s）约束，可能到 TTL 之后才结束本轮阻塞读，但结果回主线程时会被 `claimInFlightResult` 的 TTL/槽位/id 检查拦下，不会在超时后拉起页面；同理，引擎若在 10s TTL 内**原端口重启**且 `server.token` 与 `KimiState` 均未变化，旧预检结果无法仅靠端口号区分新旧进程实例（API 26/27 外部浏览器回退亦未真机测）。
  - 启动去重 `lastStart`（1.5s，键为完整 `targetUrl`，含目标设备与清洗后的 `mView`/`mId`/`mTab` 视图参数）只在 `claimInFlightResult` 通过、真正 `startActivity` 之前调用 `markLaunching`：同一目标同一视图防双开，同设备不同 `mView`/`mId` 视图的快速跳转不被误吞；离线/失败/过期不写 `lastStart`，启动异常 `rollbackLaunch` 移除，失败重试不被吞。Toast 单实例替换（先 `cancel` 再 `show`）。
  - `region` **真按需**：先算 `DeviceTarget.chooseOrigin(status?.optString("url"), officialHost, null)`（`status.url` 已是官方隧道 host 或 `officialHost` 已知时直接得出），结果为 `null` 时才请求 `/api/v1/oauth/region`（避免 Kotlin 参数默认值/`by lazy` 被提前求值导致假 lazy）。origin 仍无法确定时 Toast `暂时无法确定账号地区，请检查 Kimi 登录与网络` 且不启动。
- **本地假路由清理（`cleanLocalRoute`）与严格路由匹配（`DeviceRoute`）**：
  - `cleanLocalRoute` 先由原生核对当前 `webView.url` 确为同一 `deviceId` 的 `LocalFakeDevice`，再在 JS 内二次校验 `/^\/devices\/([^/]+)\/?$/`、`decodeURIComponent(m[1]) === expectedDeviceId`（Kotlin 侧用 `JSONObject.quote` 安全嵌入字符串字面量）后，用 `URLSearchParams` 删除 `rc` 参数并 `history.replaceState(history.state, '', '/' + (q ? '?' + q : '') + location.hash)`，随后 `window.dispatchEvent(new PopStateEvent('popstate', { state: history.state }))` 通知 KCC 组件重读 URL。**不调用 `webView.stopLoading()`**（避免打断正常页面/资源）。`fromCommittedPage=true`（`doUpdateVisitedHistory` 已提交路径）在入口立即清理一次；预检失败与拉起前也会再清理一次。
  - `DeviceRoute.classify` 只接管单段 `/devices/<id>`（允许一个尾 `/`）：**拒绝** `/devices/<id>/sessions/...`、`/devices/<id>/settings` 等深链（不截断丢后缀）；用 `CharsetDecoder` + `CodingErrorAction.REPORT` 严格解码 UTF-8，拒绝 `%FF`、`%C3%28` 等畸形字节与 `%2F`、`%0A` 等解码后含 `/` 或控制字符的段；拒绝 `.`、`..`、反斜杠、空 id、原始段 >512 或解码后 >128 字符、`userInfo` 非空、非 `http` loopback 当前引擎端口、非 `https` 官方 `code-rc.kimi.com|.ai`（443 默认端口）及 query 不影响路径匹配但原样丢弃（重拼目标 URL 时只透传官方移动端视图白名单 `mView`/`mId`/`mTab`，其余原 query 如 token/`return_origin` 一律丢弃）。
- **低版本回退（`launchRemote`）**：API ≥ 28 启动内置 `RemoteControlActivity`（带 `FLAG_ACTIVITY_CLEAR_TOP` 与 `url`/`dark` extra）；API 26/27（保留 `minSdk 26`）回退 `Intent(ACTION_VIEW, targetUrl)` 交系统浏览器（未安装/安全异常分别 Toast `没有可用的浏览器` / `无法打开远程控制页` 并回滚 `lastStart`）。Android 8.x 外部浏览器回退路径未真机实测。
- `RemoteControlActivity` 内**不拦截** `/devices/` 路由（官方 RC 站内部切设备是正常路由，让它自己走）；`RemoteControlActivity` 只挂了问题 1 的键盘护栏与问题 3 的无害守卫注入（对远程会话页的输入框同样防焦点逃逸）。

### 问题 1 的已知局限（不要过度承诺）

JS 护栏对编辑器内所有未被上游消费的水平方向键统一 `preventDefault()`，保证**不进入空间导航、焦点不逃逸到附件/上下文/发送按钮**（组合态边界与上屏后积压连发同样覆盖，已在真机 Chromium 等价环境验证）。它不能撤回 Android `ThreadedInputConnection` Handler 里已经排队的位移任务——极快长滑松手后光标可能在文本内部短时继续走完剩余积压位移（但钳制在文本首尾，不会跳出输入框、不会把焦点交给按钮；触摸点击/按键事件在 Android 输入管线的默认消费行为仍以系统为准）。若真机手感验收认为“松手后文本内惯性位移”仍需消除，再按 `KEYBOARD-SWIPE.md` 的草案评估原生 `InputConnectionWrapper`（默认未启用，避免未抓包就改变微信输入法契约）。

### 问题 3 的已知上游小瑕疵（不额外拦）

- 自定义供应商表单有未保存修改时点右上角 `X` 会直接关掉整个设置弹层、不弹未保存确认（上游 `confirmDiscard` 只检查全局 `AGENTS.md` 子页；桌面版官方行为也一样）。硬件返回键走官方关闭按钮，保留 `AGENTS.md` 的未保存确认。
- 硬件返回键**不走**原 `CLOSE_WEB_OVERLAY_JS` 处理设置弹层：那个脚本会向 `(2, innerHeight/3)` 发模拟外部按下/抬起，可能误触未保存确认框按钮。`desktop-settings-back.js` 只点官方关闭按钮或对顶层子对话框发一次 Esc，不模拟坐标点击。
- Web 端（无桌面桥）官方本身就隐藏 `browser`、`shortcuts`、`remoteControl` 3 个桌面专属 tab；可见 10 个标签（通用、账户、智能体与会话、模型供应商、SSH、工作树、插件、关于、实验室、已归档的会话）。远程控制 KimiPocket 已有原生 `RemoteControlSheet`。

### 问题 5 的安全边界（不降低目录信任保护）

- 只在 `KimiService` 引擎就绪并验证过 banner 端口/token、WebView 尚未加载前，调官方 REST（`GET/POST /api/v1/workspaces`、`GET/POST .../trust`）把 App 自带的 `workspace/` 目录登记并信任。
- **只信任 `workspace/` 这一个目录**；不设置 `KIMI_CODE_TRUST_WORKSPACE`、不改 `workspace.requireTrust`（若关全局信任或设全局信任环境变量，会让任意目录的项目级 `AGENTS.md`/MCP 免确认加载，风险大得多）。用户后续自己添加的其他目录仍需按官方提示手动信任。
- **运行身份为普通 App 用户（不需要 root）**：兼容层随 `KimiService` 在 App 自己的 Linux UID（`u0_a<appid>`）下运行，只操作 App 自带 `workspace/` 私有目录；上游接口 JSON 字段 `"root"` 是上游 schema 固定键名，仅表示「工作区目录路径字符串」，与 Linux root 超级用户无关；内部代码统一称 `dirPath`，且核心逻辑硬拒绝文件系统根目录 `/`（0 次 HTTP 请求）。
- 若用户主动对默认工作区 `/untrust`，下次引擎启动会再次确保它被信任（保证默认工作区开箱即用）；其他目录完全不受影响。完整代码证据、REST 幂等与持久化格式、真引擎实测记录见 `WORKSPACE-TRUST.md`。

## 整目录一次拆净（官方全部修复后）

按下面 5 步操作，即可把原生文件恢复到未挂补丁的样子。

### 1. 删除整个 `upstream-compat/` 目录

连同本目录所有 `.kt`、`.js`、`.cjs`、`.md` 一起删除。

### 2. 还原 `android/app/build.gradle.kts`

删除文件末尾这一整块（保留它上面的 `preBuild` 原行不动）：

```kotlin

// 上游兼容补丁独立放在 upstream-compat/，官方修复后按该目录 README 整目录拆除。
val upstreamCompat = rootProject.file("../upstream-compat")
android.sourceSets.getByName("main").apply {
    java.srcDir(upstreamCompat.resolve("android"))
    assets.srcDir(upstreamCompat.resolve("assets"))
}
android.sourceSets.getByName("test").java.srcDir(upstreamCompat.resolve("tests"))
```

### 3. 还原 `android/app/src/main/java/com/kimbox/MainActivity.kt`（共 6 处）

1. 删除 import：
   ```kotlin
   import com.kimbox.upstreamcompat.UpstreamCompat
   ```
2. `shouldOverrideUrlLoading` 里删除：
   ```kotlin
                   if (UpstreamCompat.shouldOverrideUrlLoading(this@MainActivity, view, u.toString(), request.isForMainFrame, palette.dark)) {
                       return true
                   }
   ```
3. `onPageFinished` 里删除 `UpstreamCompat.onPageFinished(view, url)`，恢复为：
   ```kotlin
               override fun onPageFinished(view: WebView, url: String) {
                   injectThemeHook()
               }
   ```
4. 删除整个 `doUpdateVisitedHistory` override：
   ```kotlin
               override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                   super.doUpdateVisitedHistory(view, url, isReload)
                   UpstreamCompat.onVisitedHistoryChanged(this@MainActivity, view, url, palette.dark)
               }
   ```
5. `showSettingsDialog()` 中 `"模型"` 分组恢复为：
   ```kotlin
           sheet.group("模型",
               Ui.row(this, p, "◇", "供应商与模型",
                   if (provCount.isEmpty()) "接入 OpenAI / Anthropic 兼容接口"
                   else "${provCount.size} 个供应商 · ${provCount.sumOf { it.models.size }} 个模型",
                   inCard = true) { sheet.dismiss(); providerSheets.showList() })
   ```
6. `onBackPressed` 恢复为原样：
   ```kotlin
       @Deprecated("Deprecated in Java")
       override fun onBackPressed() {
           if (!::web.isInitialized) { moveTaskToBack(true); return }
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
   ```

### 4. 还原 `android/app/src/main/java/com/kimbox/RemoteControlActivity.kt`（仅 1 行）

`WebViewClient.onPageFinished` 末尾删除（无需清理 import，这里用的就是全限定名）：

```kotlin
                com.kimbox.upstreamcompat.UpstreamCompat.onPageFinished(view, url)
```

### 5. 还原 `KimiService.kt`、清理根 `README.md` 并跑验证确认零残留

1. 还原 `android/app/src/main/java/com/kimbox/KimiService.kt`（问题 5 唯一挂点，全限定名调用无新增 import；下方 `else` 与循环尾 `p.waitFor()` 清理/重启逻辑均保持 HEAD 原样未改）。在 `startKimiLoop()` 的 `val token = ...` 下方，找到这段连续 6 行：
   ```kotlin
               if (token != null) {
                   currentToken = token
                   com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(applicationContext, port, token) { !stopped && process === p && p.isAlive }
               }
               val engineUiReady = com.kimbox.upstreamcompat.WorkspaceTrustCore.shouldPublishEngineUi(token != null, stopped, process === p, p.isAlive)
               if (engineUiReady) {
   ```
   整段替换回 HEAD 原文这两行：
   ```kotlin
               if (token != null) {
                   currentToken = token
   ```

2. 清理根 `README.md` 的 2 处说明块（原生文本/TXT 功能段落属于自有功能，**保留**）：
   - 目录树下方多出的整块（含前导空行共 4 行）：
     ```text

     upstream-compat/             # 替上游 KCC 打的临时兼容补丁独立目录（键盘滑光标护栏、
                                  #   本地假设备切换拦截到内置 RC 页、手机内叠层打开官方完整设置、
                                  #   默认工作区自动登记并信任）。官方修复后按 upstream-compat/README.md 拆除
     ```
   - `## 技术` 下的 `- **上游兼容补丁隔离**：…` 那一整条 bullet（连同其后的空行，恢复相邻段落）。

3. 然后运行验证：

```bash
(cd android && ./gradlew testDebugUnitTest assembleRelease)
rg -n "upstreamcompat|UpstreamCompat|upstream-compat" android/app/src android/app/build.gradle.kts README.md   # 期望无输出（仓库 README 里这句命令本身除外；在干净仓库跑 rg）
```


## 只拆其中一项（不必整目录一起拆）

下面步骤均可**独立按字符串精确替换执行并编译通过**，不依赖其他项是否已拆（交叉引用均明确写成「《整目录一次拆净》→ 第 N 步 → 第 M 小项」，指「整目录一次拆净」小节里的步骤编号，不是本文档的「上游状态」表或段落号）。

### 只拆问题 1（键盘左右滑光标护栏）

1. 删除 4 个文件：
   - `android/com/kimbox/upstreamcompat/KeyboardSwipeCompat.kt`
   - `assets/upstream-compat/composer-arrow-guard.js`
   - `tests/keyboard_swipe_verify.cjs`
   - `KEYBOARD-SWIPE.md`
2. 在 `UpstreamCompat.kt` 的 `onPageFinished` 里删除这一行：
   ```kotlin
           KeyboardSwipeCompat.onPageFinished(webView, url)
   ```
3. 检查 `UpstreamCompat.kt` 的 `onPageFinished`：
   - 若里面仍有 `DesktopSettingsCompat.onPageFinished(webView, url)`（问题 3 未拆），**保留 `UpstreamCompat.onPageFinished` 与两处 Activity 挂点不动，本步无需任何操作**。
   - 若方法体已变空（问题 3 也已拆或本就无调用），执行下面 3 个清理动作：
     - 把整个 `UpstreamCompat.onPageFinished` 方法删掉：
       ```kotlin
           @JvmStatic
           fun onPageFinished(webView: WebView, url: String?) {
           }
       ```
     - 把 `MainActivity.kt` 的 `onPageFinished` 恢复为：
       ```kotlin
                   override fun onPageFinished(view: WebView, url: String) {
                       injectThemeHook()
                   }
       ```
     - 删除 `RemoteControlActivity.kt` 里的 `com.kimbox.upstreamcompat.UpstreamCompat.onPageFinished(view, url)` 一行（见上文《整目录一次拆净》→ 第 4 步）。
   注意：未使用的 import 只是警告，不影响编译；只要问题 2 还在就**不要删 `import android.webkit.WebView`**。

### 只拆问题 3（官方完整设置桥接）

1. 删除 6 个文件：
   - `android/com/kimbox/upstreamcompat/DesktopSettingsCompat.kt`
   - `assets/upstream-compat/desktop-settings-open.js`
   - `assets/upstream-compat/desktop-settings-guard.js`
   - `assets/upstream-compat/desktop-settings-back.js`
   - `tests/desktop_settings_verify.cjs`
   - `DESKTOP-SETTINGS.md`
2. 在 `UpstreamCompat.kt` 中删除以下 3 个方法（注意**包括 `openOfficialSettings`**，漏删会因 `DesktopSettingsCompat` 已删而编译失败）：
   - `openOfficialSettings(activity: Activity, webView: WebView)` 整个方法
   - `handleBackPressed(webView: WebView, onResult: (consumed: Boolean) -> Unit)` 整个方法
   - `settingsMenuRow(activity: Activity, p: Ui.Palette, webView: WebView, beforeOpen: () -> Unit): View` 整个方法
3. 在 `UpstreamCompat.kt` 的 `onPageFinished` 里删除这一行：
   ```kotlin
           DesktopSettingsCompat.onPageFinished(webView, url)
   ```
   随后检查 `UpstreamCompat.kt` 的 `onPageFinished`（与「只拆问题 1」第 3 步规则对称，无论先拆 1 再拆 3 还是先拆 3 再拆 1 都按当前文件实际内容判断）：
   - 若里面仍有 `KeyboardSwipeCompat.onPageFinished(webView, url)`（问题 1 未拆），**保留 `UpstreamCompat.onPageFinished` 与两处 Activity 挂点不动，无需再动 `onPageFinished`**。
   - 若方法体已变空（问题 1 也已拆），执行下面 3 个清理动作（直接写全，无需跳转别的章节）：
     - 把整个 `UpstreamCompat.onPageFinished` 方法删掉：
       ```kotlin
           @JvmStatic
           fun onPageFinished(webView: WebView, url: String?) {
           }
       ```
     - 把 `MainActivity.kt` 的 `onPageFinished` 恢复为：
       ```kotlin
                   override fun onPageFinished(view: WebView, url: String) {
                       injectThemeHook()
                   }
       ```
     - 删除 `RemoteControlActivity.kt` 里的 `com.kimbox.upstreamcompat.UpstreamCompat.onPageFinished(view, url)` 一行（见上文《整目录一次拆净》→ 第 4 步）。
   注意：未使用的 import 只是警告，不影响编译；只要问题 2 还在就**不要删 `import android.webkit.WebView`**。
4. 还原 `MainActivity.kt` 两处挂点（精确代码见《整目录一次拆净》）：
   - `showSettingsDialog()` 的 `"模型"` 分组按第 3 步第 5 小项恢复（删掉 `UpstreamCompat.settingsMenuRow(...)` 参数并去掉上一行 `Ui.row` 末尾逗号）。
   - `onBackPressed` 按第 3 步第 6 小项恢复原样（去掉 `UpstreamCompat.handleBackPressed` 包裹，缩进回到原层级）。

### 只拆问题 2 的临时「本地假切换」部分（官方已含 #6959；保留 `OfficialRcDevice` 长期路由）

这是最稳的最小改法：`when` 表达式保持穷尽、`DeviceRouteTest` 无需改动、`DeviceSwitchCompat`/`cleanLocalRoute` 保留不报错：

1. 在 `UpstreamCompat.kt` 的 `shouldOverrideUrlLoading` 中把：
   ```kotlin
               is DeviceNav.LocalFakeDevice -> {
                   DeviceSwitchCompat.openRemote(activity, webView, nav.deviceId, null, dark, false, true)
                   true
               }
   ```
   替换为：
   ```kotlin
               is DeviceNav.LocalFakeDevice -> false
   ```
2. 删除 `UpstreamCompat.kt` 里的整个 `onVisitedHistoryChanged` 方法：
   ```kotlin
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
   ```
3. 删除 `MainActivity.kt` 的整个 `doUpdateVisitedHistory` override（按《整目录一次拆净》→ 第 3 步 → 第 4 小项）。保留 `shouldOverrideUrlLoading` 前置分支（供 `OfficialRcDevice` 使用）。
4. **保留** `DeviceRoute.kt`、`DeviceSwitchCompat.kt`、`tests/com/kimbox/upstreamcompat/DeviceRouteTest.kt`（`OfficialRcDevice` 分支仍依赖前两者；`DeviceRouteTest` 只测纯函数分类与原样拼接，照常通过）。不要只删 `DeviceSwitchCompat.kt` 却留 `OfficialRcDevice` 分支——那会在 `DeviceSwitchCompat.openRemote` 处编译失败。

### 整组拆问题 2（临时本地假切换 + 官方链接进内置远控页都不要）

1. 删除 3 个文件：
   - `android/com/kimbox/upstreamcompat/DeviceRoute.kt`
   - `android/com/kimbox/upstreamcompat/DeviceSwitchCompat.kt`
   - `tests/com/kimbox/upstreamcompat/DeviceRouteTest.kt`
2. 删除 `UpstreamCompat.kt` 中的 `shouldOverrideUrlLoading` 与 `onVisitedHistoryChanged` 两个完整方法，以及顶部不再使用的 `import com.kimbox.KimiState`（若 `import android.webkit.WebView` 已无其他方法使用也可删，非必须）。
3. 还原 `MainActivity.kt` 两处挂点：按《整目录一次拆净》→ 第 3 步 → **第 2 小项**（删 `shouldOverrideUrlLoading` 里的 `UpstreamCompat.shouldOverrideUrlLoading` 前置 `if`）和 **第 4 小项**（删整个 `doUpdateVisitedHistory`）。注意不是「上游状态」表的第 2、4 行，也不是本节「只拆问题 2」段落。
4. 拆后效果提醒：引擎升到含 #6959 的版本后，本地页点「切换」会跳官方 `code-rc` 绝对地址，被 `MainActivity` 原有外链策略交给**系统外部浏览器**打开（见上文《问题 2 拆除后的产品取舍》）。

### 只拆问题 5（默认工作区自动登记并信任）

不依赖问题 1/2/3 是否保留，独立可编译：

1. 删除 3 个文件：
   - `android/com/kimbox/upstreamcompat/WorkspaceTrustCompat.kt`
   - `tests/com/kimbox/upstreamcompat/WorkspaceTrustCompatTest.kt`
   - `WORKSPACE-TRUST.md`
2. 在 `KimiService.kt` 的 `startKimiLoop()` 中，把下面这段连续 6 行：
   ```kotlin
               if (token != null) {
                   currentToken = token
                   com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(applicationContext, port, token) { !stopped && process === p && p.isAlive }
               }
               val engineUiReady = com.kimbox.upstreamcompat.WorkspaceTrustCore.shouldPublishEngineUi(token != null, stopped, process === p, p.isAlive)
               if (engineUiReady) {
   ```
   整段替换回 HEAD 原文这两行（`currentToken = token` 与下方 `else`、循环尾清理/重启逻辑均保持 HEAD 原样，无新增 import 需清理）：
   ```kotlin
               if (token != null) {
                   currentToken = token
   ```

3. 在 `UpstreamCompat.kt` 中删除整个 `ensureDefaultWorkspaceTrusted` 方法：
   ```kotlin
       @JvmStatic
       fun ensureDefaultWorkspaceTrusted(
           context: Context,
           port: Int,
           token: String,
           isEngineAlive: () -> Boolean = { true },
       ): Boolean {
           return WorkspaceTrustCompat.ensureDefaultWorkspaceTrusted(context, port, token, isEngineAlive)
       }
   ```
   可顺手删除顶部 `import android.content.Context`（不删也只是未使用 import 警告，不影响编译）。
4. 拆后效果：代码不再自动登记/信任默认工作区；上游已写入的 `workspace-trust` 记录会保留（合法上游数据，无副作用）。官方未修复前新装设备会回到手动「添加项目 + 信任此项目」。若需撤销已写入的信任，可用官方 `POST /api/v1/workspaces/{workspace_id}/untrust`。

## 验证与真机未测边界

本机（Linux + JVM/Robolectric + 真实 KCC 2.11.0 引擎 + Chromium Playwright）已验证，**口径严格分三层，不混算**：

### 1. 补丁自带、下游可直接复现的仓内测试（97 项）

- 由 `android/app/src/test` **76 项**（含 `ChatTranscriptTest` 15、`TextPackageTest` 11 等）与本目录挂入的 `upstream-compat/tests` **21 项**（`DeviceRouteTest` 7 + `WorkspaceTrustCompatTest` 14）组成。
- 在干净 `HEAD`（`git archive HEAD`）+ 补丁、**不带任何仓库外测试脚手架、无 `signing.properties`** 的目录中执行 `./gradlew testDebugUnitTest lintDebug assembleRelease`：97 项全过（0 失败 0 跳过），lint 为 **`0 errors, 16 warnings`**（与 HEAD 基线一致），unsigned release APK 打包成功。

### 2. 本地仓库外脚手架扩展测试（67 项，不进补丁）

- 开发机本地仓库外脚手架中的 Robolectric/JVM 测试 8 个类共 **67 项**（`ChatArchiveIssue36Test` 3、`DeviceSwitchIssue36Test` 10、`RealWeChat12VerifyTest` 12 包回放 1、`SettingsBridgeIssue36Test` 5、`ShareFlowTest` 11、`TextStagingIssue36Test` 15、`UiPreviewTest` 9、`WorkspaceTrustIssue36Test` HTTP/安全边界 13），**仅本地验证用，不随补丁发布**（含本机私有样本路径）。
- 工作树 `./gradlew testDebugUnitTest lintDebug assembleRelease`（挂入上述外部源码）合计 **164 项全过（97 + 67，0 失败 0 跳过）**，lint `0 errors, 16 warnings`。

### 3. 干净副本整拆与单拆矩阵（9 个场景，真实 Gradle 编译验证）

每个场景均从 `git archive HEAD` 全新解包 + 应用补丁，按《只拆…》/《整目录一次拆净》对应删除文件与代码块，再执行真实 `./gradlew`（脚本断言各场景单测数精确等于预期值、0 失败）：

| 场景 | Gradle 任务 | 单测结果与关键静态断言 |
| --- | --- | --- |
| `clean_self_contained` | `testDebugUnitTest lintDebug assembleRelease` | 97 项全过；lint `0 errors, 16 warnings`；无 `signing.properties` 打包通过；补丁文件与工作树逐字节一致 |
| `remove_all_5_steps` | `testDebugUnitTest assembleRelease` | 保留的自有永久修复测试 **76 项**全过；`MainActivity.kt`、`RemoteControlActivity.kt`、`KimiService.kt`、`android/app/build.gradle.kts` 与 `HEAD` **逐字节一致**；根 README 无 upstream 补丁残留；`assembleRelease` 通过 |
| `remove_problem_1_only` | `testDebugUnitTest` | 97 项全过；键盘护栏单独移除，其余保留 |
| `remove_problem_3_only` | `testDebugUnitTest` | 97 项全过；完整设置单独移除，`UpstreamCompat.onPageFinished` 仍为键盘保留 |
| `remove_problem_2_local_fake_only` | `testDebugUnitTest` | 97 项全过；本地假切换停用，`OfficialRcDevice` 与 `DeviceRouteTest` 保留 |
| `remove_problem_2_entirely` | `testDebugUnitTest` | 90 项全过（97 减 `DeviceRouteTest` 7 项）；问题 2 整组拆净 |
| `remove_problem_1_then_3_sequentially` | `testDebugUnitTest` | 97 项全过；先拆 1 再拆 3 后 `MainActivity` 无 `UpstreamCompat.onPageFinished`，远控页恢复 HEAD 原样 |
| `remove_problem_3_then_1_sequentially` | `testDebugUnitTest` | 97 项全过；先拆 3 再拆 1 同样收敛到仅剩问题 2 与问题 5 |
| `remove_problem_5_only` | `testDebugUnitTest assembleRelease` | 83 项全过（97 减 `WorkspaceTrustCompatTest` 14 项）；`KimiService.kt` 恢复为与 `HEAD` 逐字节一致；`assembleRelease` 通过 |

### 4. 专项验证脚本与真引擎 A/B

> 独立只读顾问复审后的安全加固（问题 5 引擎退出存活闸门且不跳过原循环尾清理/重启、按目录路径派生幂等键、含响应体分块循环的 8s 总预算、`workspace_id` 拒 `.`/`..`、硬拒绝文件系统根目录 `/`、官方链接 `mView`/`mId`/`mTab` 白名单透传、TXT 严格 UTF-8 与首次勾选快照绑定/原序合并/跨页 prune、ZIP 选择时快照绑定、设置返回脚本原生超时与 JS 同源 deadline 副作用自查、设置脚本结果全字符串脱敏与 token 清理硬检查）落地后，以下验证均已对最终代码重跑通过；问题 1 键盘护栏在真机「模拟键盘候选」联调中按实测证据去掉了组合态放行与 30ms 宽限期并同步更新了回归测试，`keyboard_swipe_verify.cjs` 已在最终代码上重跑 PASS。

- `keyboard_swipe_verify.cjs`（问题 1，已在最终代码重跑 PASS）在 `--enable-spatial-navigation` 下复现无护栏焦点逃逸；验证连发/越界钳制、Shift 扩选、修饰键、**无组合静音状态（即使 IME 漏发 `compositionend` 且目标节点脱离 DOM 也不会卡住护栏）**，以及 **CDP `Input.imeSetComposition` 真组合态回归 A–E**：A 30 右（`compositionend=0`/`focusout=0`，随后 `insertText('你好')` 精确得 `abcdefghij你好`、全程仅 1 次 `compositionend`）、B `insertText` 上屏后立即 20 右（精确 `abcdefghij你好`）、C 组合中 20 左（文本保持、`compositionend=0`/`focusout=0`）、D 组合串内 `selectionStart=2` 左 3 次后 `insertText('CD')` 再 20 右（精确 `abcdefghijCD`、后续文本不变）、E 预编辑选区 `[0,3)` 3 右后 `insertText('你好')`（精确 `abcdefghij你好`）；无护栏对照同样逃逸到按钮。复杂 ProseMirror 文档与原生的正反向光标轨迹 0 差异（含跨段落 1 步跨过、字素簇不拆分、SPA `pushState` 后护栏仍有效）；脚本清理项（端口关闭、`server.token` 先删、临时 HOME 删除、进程退出码）全过。
- `desktop_settings_verify.cjs`（问题 3）在真实 KCC 2.11.0 引擎验证 `RESULT: PASS (10/10 checks)`（含只关 `.m-pref-sheet` 不动其他底部弹层草稿的 `6b` 检查，以及 **已过期 back deadline 返回 `''` 且不关闭设置/无 Esc 副作用、未过期 deadline 正常 `close-settings`**），引擎 stdout/stderr 丢弃不落盘、`results.json` 所有字符串经 `redact` 二次脱敏，token 不落 `results.json` 与 stdout/stderr，端口关闭与 `server.token` 已删除同为一项硬性检查（任一失败则整体验收失败）。
- **纯文本入站与 TXT 打包回归**（自有功能，不进 `upstream-compat` 拆除范围）：`TextPackageTest`（11 项纯 JVM）+ `TextStagingIssue36Test`（15 项 Robolectric）+ `ChatArchiveIssue36Test`（3 项）覆盖单段原样 UTF-8 字节、多段空行拼接、非法 UTF-8 原子拒绝、`files/` 直传（URI 形状不变）与 `texts/` 成品包 Provider 边界；加固后覆盖：mtime 倒序与分享顺序相反时仍按持久化 `position` 的原始顺序（`正文→A→B`）合并；picker 渲染后点击前同名替换拒绝交付并提示重选；`TextPackage.create` 与 `ChatArchive.create` 均绑定调用方传入的首次勾选 `expectedSnapshots`（读取前/中/后与 rename 前复核 size/mtime/`fileKey` inode，ZIP 还核对实际拷贝字节数等于快照 size），即使同名替换保持相同 size 与 mtime 也因 inode 变化拒绝且不留半成品；**跨页面重绘**以 `StagingSelection` 首次勾选快照逐项 `prune`，旧 A 被同名重导后再进 B 详情不会被新页面快照认领进勾选，重绘刷新前先 `dismissSheet()` 不叠旧弹窗；**整组打包完整性单一口径**：`packable`/`textPackable`/`canPack`/`canPackText`/`packages()`/`textPackages()` 只包含 `completeBatch`（`batchSize` 非空且等于现存成员数，仅 `complete=true` 导入会写 `batchSize`）且成员数 >1 的组，残缺批次、导入不完整批次与无 `batchSize` 旧非微信批次一律只提供符合 `accept` 的散件，单选详情整组按钮也走同一过滤；散件直传前再强制 `matchesAccept`（worker 散件分支同样 `require`），ZIP-only 输入框绝不会收到残缺微信组的 `.txt`/`.jpg` 散件；过期临时文件只清实际 UUID 规则的 `.packing-<uuid>.tmp`；删除正文时 `StagingGroups.forget` 只针对「本次被删条目含正文」的批次把剩余成员私有索引标题改写为「分享文件」（原本无正文的文件组删掉普通附件仍保留原 `subject` 主题）；`StagingTooLargeException` 在界面提示具体容量上限。**已披露残余**：散件直传 `files/` URI 形状保持与 HEAD 一致，身份快照核验截至选择器交付回调，若文件在 WebView 随后延迟打开该私有 URI 前再次被替换，Provider 仍按路径打开当时文件（中转站位于 App 私有 `filesDir/staging`，其他 App 无权限写入，选择器面板为模态且新分享只编号新增、不覆盖旧名）。
- **问题 5 真引擎闭环**（脚本实测记录见 `WORKSPACE-TRUST.md`）：真实 KCC 2.11.0 + 编译后的 `WorkspaceTrustCompat` 完成登记与官方信任落盘、会话 `cwd` 绑定、幂等与重启持久化；手机 UA Chromium A/B 对照确认：无补丁时新会话 chip 为「添加项目」、手动加目录后 `/trust=false` 且「信任此项目」面板遮挡输入框；打补丁后直接选中「默认工作目录 / 本地」、`/trust=true`、无信任/选目录弹窗、`.ProseMirror` 正常键入草稿。
- 微信 12 个真实导出包回放（详见交付说明）：`type="message"` 865→867（净 +2），新增 `body_missing` 共 3 条（2 个位置），10 个非目标包 `messages.jsonl` 原始字节完全相等，`original.txt` 与 `attachments/` 不变。`runtime/` 源码本轮未改，收尾时重新实测：`node --test runtime/tests/oauth-guard.test.mjs` 汇总 `tests 5, pass 5, fail 0`（5 过 / 0 败，纠正早先误写的 7）、`bash runtime/tests/run-hook-tests.sh` 127 过 / 0 败 / 0 跳过。

**仍需真机补测（本机模拟/Chromium 不能替代的部分）**：

1. 微信输入法**真手指在键盘面板上物理左右滑动**的原始手势轨迹与松手后文本内残余位移体感（测试机 `10.0.0.211` 已装机并用 `input keyevent` 注入键事件序列实测了按键通道与模拟键盘候选窗行为，但 shell 注入不等同于手指在屏幕上的物理滑动速度曲线；且 IME 内部 Binder `sendKeyEvent` 调用栈未抓包，仅按结果确认）。
2. 真机外接实体蓝牙/USB 键盘打字候选翻页（本机通过输入法模拟键盘候选窗验证了 IME 内部消费方向键 0 条进 DOM；实体键盘硬件扫描码组合未配真键盘实测），以及 `Selection.modify` 混合 RTL 文本视觉方向。
3. 真机 `RemoteControlActivity` 独立 WebView profile 内的云端登录态、目标设备真实隧道连接、`‹` 返回体验（上游 #6959 作者也注明未验证两台真实主机云端登录态端到端隧道）。
4. 真机 `MainActivity` 官方 `SettingsDialog` 已实测单次系统返回由设置返回桥在 600ms 内自行消费关闭（无 `back: closed web overlay` 兜底日志、不退出 Activity）；未真机连续操作「未保存确认子框 → 脏设置 → 原生底部设置面板」三层连续返回链（该链路的子框 Esc 与 `requestClose` 行为已在真引擎 Chromium `desktop_settings_verify.cjs` 第 4 项通过）。`RemoteControlActivity` 不接问题 3 返回桥，其原生返回键连续行为未专项真机测。
5. 问题 5 真机已在登录态覆盖安装下验证默认 `workspace` 选中与 `trusted=true`（未在真机切换/取消信任 `/untrust` 用户目录做破坏性测试，也未真机向模型发送付费消息）；新装无 `wd_` 记录的全新设备首启自动建 `managed` 目录流程在隔离真引擎 live 测试通过（测试机为老用户已有 implicit 目录复用路径 `created=false`）。`minSdk 26/27`（Android 8.x）设备切换 `ACTION_VIEW` 外部浏览器回退未真机实测。
