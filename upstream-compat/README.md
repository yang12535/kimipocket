# 上游兼容补丁（`upstream-compat/`）

本目录集中存放**替上游官方“擦屁股”的临时兼容补丁**，方便后期官方修复后按清单整体或单项拆除。

- 对应追踪 issue：`yang12535/kimipocket#36`（正文问题 1 键盘 + 评论问题 2 切设备 + 评论体验项问题 3 完整设置 + 引用会话追加的问题 5 默认工作目录/信任门槛）。
- **编号说明**：问题 4 是 issue #36 评论 3 的微信导出 `messages.jsonl` 串行/误挂附件——它是 KimiPocket 自己的 `ChatTranscript.parse` 解析错误（本仓库自有 bug），属于永久修复，直接落在原生 `android/app/src/main/java/com/kimbox/ChatTranscript.kt` 等文件中，**故意不放进本目录、不需要日后拆除**。若合并转发卡片的内层文字与图片不在微信分享给出的 `EXTRA_TEXT` / `EXTRA_STREAM` 中（如本机实测的微信「邮件发送」空卡），本仓库无法从分享数据里凭空补回。问题 5 修的是上游 KCC 的工作区登记与目录信任门槛，属于上游兼容，故放在本目录。
- 原生文件（`MainActivity.kt`、`RemoteControlActivity.kt`、`KimiService.kt`、`android/app/build.gradle.kts`）里**只保留极薄的挂点**，所有补丁实现、JS 脚本、测试与文档都在本目录。

## 目录内容

```text
upstream-compat/
├── README.md                         # 本文件：总览、拆除条件、精确手工拆除步骤与自动化拆除说明
├── manifest.json                     # 机读清单：文件归属、原生/根 README 挂点锚点、8 个拆除 profile 的精确操作
├── WORKSPACE-TRUST.md                # 问题 5（默认工作区登记、自动信任与撤销恢复）根因、契约与安全边界
├── KEYBOARD-SWIPE.md                 # 问题 1（键盘滑光标）根因、边界与真机验收清单
├── DESKTOP-SETTINGS.md               # 问题 3（官方完整设置）桥接细节与验证记录
├── android/com/kimbox/upstreamcompat/
│   ├── UpstreamCompat.kt             # 统一门面（原生层只调这一个对象；问题 5 的 12 个方法亦透传到这里）
│   ├── KeyboardSwipeCompat.kt        # 问题 1：加载并注入键盘护栏 JS
│   ├── DeviceRoute.kt                # 问题 2：本地假 /devices/<id> 与官方 RC 链接分类（纯 Kotlin）
│   ├── DeviceSwitchCompat.kt         # 问题 2：校验在线态后打开 RemoteControlActivity
│   ├── DesktopSettingsCompat.kt      # 问题 3：打开官方 SettingsDialog / 防双开守卫 / 返回键分支
│   └── WorkspaceTrustCompat.kt       # 问题 5：纯 Kotlin 决策核心（WorkspaceTrustCore）+ 官方 REST 网关 + SharedPreferences 策略存储
├── assets/upstream-compat/
│   ├── composer-arrow-guard.js       # 问题 1：ProseMirror 水平方向键护栏
│   ├── desktop-settings-open.js      # 问题 3：通过 Symbol('internal-page') 导航器打开设置
│   ├── desktop-settings-guard.js     # 问题 3：设置弹层可见时拦截 Ctrl+, 防双弹层
│   └── desktop-settings-back.js      # 问题 3：返回键优先关子确认框/走官方 requestClose()
└── tests/
    ├── verify_manifest.py            # manifest 校验、原子内存预检后应用 profile、拆后零残留核验（仅标准库，带 -B 不写 pyc）
    ├── package.json                  # 精确锁定 playwright-core 1.66.1（private: true），P2-4 一键验证脚本入口
    ├── package-lock.json             # npm lockfileVersion 3（含 integrity）
    ├── run-verify.cjs                # .cjs 预检与一键 runner（desktop-settings / keyboard / --preflight）
    ├── keyboard_swipe_verify.cjs     # 问题 1 Chromium 复现 + 护栏验证
    ├── desktop_settings_verify.cjs   # 问题 3 真引擎 Chromium 验证
    ├── com/kimbox/
    │   ├── DeviceSwitchIssue36Test.kt              # Robolectric：问题 2 路由/门面行为（10 项，拆问题 2 时删除）
    │   ├── SettingsBridgeIssue36Test.kt            # Robolectric：问题 1+3 门面与 JS 资产注入（5 项，拆问题 1 或 3 时删除）
    │   ├── WorkspaceTrustIssue36Test.kt            # Robolectric：问题 5 HTTP 网关/预算/安全边界（13 项，拆问题 5 时删除）
    │   ├── WorkspaceTrustSettingsIssue36Test.kt    # Robolectric：问题 5 开关/撤销/恢复/提示与竞态契约（22 项，拆问题 5 时删除）
    │   └── OfflineRevocationNativeIssue36Test.kt   # Robolectric：原生服务离线撤销与设置弹窗 pending 重试链路（2 项，拆问题 5 时删除）
    └── com/kimbox/upstreamcompat/
        ├── DeviceRouteTest.kt                     # 问题 2 纯 JVM 分类器单测（7 项，整拆问题 2 时删除）
        └── WorkspaceTrustCompatTest.kt            # 问题 5 纯 JVM 决策核心单测（52 项，拆问题 5 时删除）
```

### 目录外的上游相关护栏（`externalUpstreamWorkarounds`，不随本目录删除）

- `runtime/hooks/usr/libexec/kimbox-oauth-guard.mjs` 及其测试属于 OAuth 刷新/停机排空的运行时护栏，位于 `runtime/` 而非本目录。它在 `manifest.json` 的 `externalUpstreamWorkarounds` 中仅作**存在性与说明登记（tracked-only）**，所有 `removalProfiles`（包括 `remove_all_5_steps`）都**不会删除它**。
- **切勿只删文件而留挂载参数**：引擎是通过 `KimiService` 的 `NODE_OPTIONS` / `--import` 挂载该文件的，若手动删除 `kimbox-oauth-guard.mjs` 而保留 `--import` 路径，Node 进程会因找不到模块直接启动失败。要退役它必须同时清理启动参数与对应测试。
- 同理，`com.termux` → `com.kimbox` 等长 deb 重写与 `patch_runtime.py`（包管理地基）、微信解析（问题 4）、P0-1 通知协议、P0-2 引擎恢复与自愈收紧、P0-3 SemVer 更新检查、P1 遥测开关/`about:blank` 停机窗口缓解、P2-6 资产哈希门禁都属于 App 自有修复或永久集成，**不在本目录也不随本目录拆除**（见 `manifest.json` 的 `appOwnedOrPermanentExclusions`）。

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

### 问题 5 的安全边界（不降低目录信任保护，尊重用户撤销）

- **执行时机与预算**：`KimiService` 在引擎就绪并验证过 banner 端口/token 后、发布 WebView 加载 URL 前（引擎工作线程上），调官方 REST（`GET/POST /api/v1/workspaces`、`GET/POST .../trust`）把 App 自带的 `workspace/` 目录登记并信任，避免前端先缓存 `trusted=false` 或闪出信任弹窗。总预算上限约 **8s**（单次 connect ≤1.5s、read ≤3s、响应体 ≤2MB、退避切片 ≤100ms 且持续检查进程活性/开关/撤销状态）；超时或预算耗尽只记录 `outcome`/`elapsedMs`/`attempts` 并返回 `false`，`engineUiReady` 仍按 `token != null && !stopped && process 存活` 判定（经 `WorkspaceTrustCore.shouldPublishEngineUi` 纯函数收敛）——**引擎子进程不会被杀，也不会被无限阻塞 UI 就绪**。
- **只信任 `workspace/` 这一个目录**：优先 `getExternalFilesDir` 回退 `filesDir`；拒绝文件系统根路径 `/`、跳过符号链接、`workspace_id` 拒 `.`/`..`、只向 `127.0.0.1` 引擎端口发请求、`instanceFollowRedirects=false` 不跟随重定向；不修改全局 `workspace.requireTrust`、不设置 `KIMI_CODE_TRUST_WORKSPACE`，也不需要 root。其他自加目录仍需在网页里手动信任。
- **信任意味着什么（项目配置加载面）**：目录被信任后，KCC 会加载其中的项目级 `.mcp.json`、`.kimi-code/mcp.json` 配置与 `.kimi-code/local.toml` 权限规则及项目说明。该目录位于外部应用私有存储（旧存储策略或用户授予存储权限场景下可写面更大），不要把未检查的来路不明项目文件放进 `workspace/`。
- **持久化撤销（`userOptOut` / `pendingRevocation`）与存储 fail-closed**：上游撤销信任（官方 REST `POST /api/v1/workspaces/{id}/untrust`，KCC 2.11.0 bundle 内无字面量 `/untrust` 斜杠命令字符串）**直接删除持久化信任记录文件、不留“曾被撤销”墓碑**。App 用私有 SharedPreferences（文件名 `kimipocket_upstream_compat`，键前缀 `workspace_trust.*`）维护自己的 12 键状态：
  - 仅在服务端确认 `trusted == true` 后写入 `everAutoTrusted=true` 与 `observedRoot`（规范化目录路径）基线；网络异常、HTTP 5xx、预算耗尽或引擎退出绝不误写 `userOptOut`。
  - 若已有 `observedRoot` 基线，后续启动对同一目录通过 HTTP 200 明确读到 `trusted=false`，同步 `.commit()` 持久化 `userOptOut=true`；此后所有启动/重启在入口直接短路返回 `false`、**0 次 HTTP 请求、绝不自动改回信任**（同时覆盖官方 UI 撤销、untrust REST 与外部删除信任记录三类外部撤销）。引擎未就绪时若存在 `pendingRevocation=true`，`ensureDefaultWorkspaceTrusted` 最优先处理待撤销（即使 `autoTrustEnabled=false` 或 `userOptOut=true`），只有 `POST .../untrust` 且 `GET` 复核 `trusted=false` 后才清 `pendingRevocation`（保留 `userOptOut=true`）。
  - **撤销入口身份分离（Round 4 root 裁定）**：公开 `revokeDefaultWorkspace`（三参/四参）与 `untrustDefaultWorkspace` 是 **fresh direct** 入口——每次显式在线调用都在 `ioLock` 外同步落盘一次全新撤销意图（`userOptOut=true, pendingRevocation=true`），绝不因历史 re-enable 或旧 `last_revoke_cancelled` 键而吞掉本次调用。后台延迟 worker 一律走专用 **pending-only** 入口 `revokePendingWorkspace`——只处理调用时仍存在的 `pendingRevocation=true`，绝不创建或重建意图；`pendingRevocation=false` 时 **0 HTTP（连 `listWorkspaces` 都不发）、0 prefs 写入**并返回 `false`。`last_revoke_cancelled` 仅作旧磁盘键兼容写入保留，**任何决策代码都不读取它**。
  - **并发取消收敛**：`ioLock` 内统一 `persistIntent=false` 不重放意图；在线撤销在 list 前、紧邻 `POST untrust` 前、复核 GET 后落盘前均检查当前 `userOptOut`/`pendingRevocation`。若用户在撤销执行期间调用了恢复，落盘阶段原样保留恢复后的状态（不回填 `observedRoot`）并返回 `DISABLED`（`revocation_cancelled_after_untrust`），后续 `ensure` 按最新恢复意图补做信任。
  - **手动恢复与开关持久化真实性**：`setAutoTrustEnabled(context, enabled): Boolean` 只做本地同步 `.commit()`（无网络）并返回持久化是否真实成功；`enabled=true` 走 `reEnableState`（清 `userOptOut` 与 `pendingRevocation`、重置 `observedRoot` 基线为 `null` 防旧基线误判、保留 `everAutoTrusted=true` 不重复弹首次 Toast）。`MainActivity` 设置弹窗只在返回 `true` 时弹成功 Toast（且仅 `true` 分支发送 `ACTION_TRUST_WORKSPACE`），失败提示「本地偏好保存失败…请重试」。`autoTrustEnabled=false` 仅暂停后续自动信任，不强行改动引擎当前信任状态。
  - **`commit=false` 内存污染 fail-closed（poison 机制）**：AOSP `SharedPreferencesImpl.commit()` 先改内存 `mMap` 再写盘，写盘失败返回 `false` 时内存不回滚。`SharedPrefsPolicyStore` 在任一实例 `commit=false` 后按实例身份标记 poison 并保存最后一次一致提交前基线：poison 期间 `load()` 抛 `IOException`（`isAutoTrustEnabled` 返回 false、`ensure` 在发 HTTP 前返回 `FAILED`/`store_read_failed`、0 HTTP），UI 状态返回 `lastOutcome="store_unavailable"` 并在弹窗显示本地状态不可用而非误报开关状态；只有用户重试且基于一致基线的全量 12 键 `commit()` 真正成功才解除 poison。新进程读磁盘旧状态仍保持 `userOptOut=true` fail-closed。
  - **UI 撤销与服务的精确链路**：设置弹窗确认「撤销信任」先在本调用线程同步调 `revokeDefaultWorkspace(context, null, null)` 纯离线落盘并复核 `userOptOut && pendingRevocation`（落盘失败直接报「本地撤销意图保存失败，未提交撤销」且不发服务 Intent），随后发 `ACTION_UNTRUST_WORKSPACE` 并附 `EXTRA_PENDING_ONLY_REVOKE=true`。`KimiService` 在启动任何后台 `Thread` **之前**于 `onStartCommand` 调用线程同步确定/落盘状态：`pendingOnly=true` 只确认 `pendingRevocation` 仍存在（若用户已抢先点恢复则直接返回、不启动后台线程），`pendingOnly=false`（外部不带 extra 直接发服务 Action）先同步调 `revokeDefaultWorkspace(app, null, null)` 落盘 fresh 意图。两条路径的后台 worker 一律调用 `revokePendingWorkspace` 执行，0 参 `revokeDefaultWorkspaceTrust()` 保留为委托给 `pendingOnly=false` 的兼容入口。
  - **如实披露的残余边界**：App 策略只管默认 `workspace/`；极小概率“服务端已落盘 trust 但进程在 HTTP 200 返回与本地 `.commit()` 之间崩溃”窗口内，下次启动看到 `observedRoot` 为空且 `trusted=true` 会按“已信任”收养基线（`trusted_existing`），不会反向撤销用户信任。
- **首次轻提示**：首次自动信任写入成功时持久化 `pendingFirstTrustNotice=true`，`MainActivity` poller 通过 `UpstreamCompat.consumeFirstTrustNotice` 原子消费一次并弹 Toast 告知已信任默认工作区及会加载的配置类型。完整代码证据、状态键表与 REST 格式见 `WORKSPACE-TRUST.md`。

## 自动化拆除与核验（推荐，`manifest.json` + `tests/verify_manifest.py`）

清单文件 `upstream-compat/manifest.json`（`schemaVersion: 1`）记录：
- `components` / `selfManagedFiles`：目录内全部文件的归属与拆除条件（`--check` 会扫描目录内是否存在未登记孤儿文件）；
- `nativeHooks`（15 处）与 `rootDocsHooks`（根 `README.md` 的 R1/R2/R3 三块）：精确锚点、所在行号、所属特性与 `count == 1` 校验；
- `sourceSets.exactBlock`：`android/app/build.gradle.kts` 的 sourceSet 挂载块；
- `removalProfiles`：8 个可独立执行的拆除 profile 的精确有序操作（`deleteFile` / `deleteDirectory` / `replaceOnce`）。

校验脚本 `tests/verify_manifest.py` 只用 Python 标准库（不写 `__pycache__` 请统一带 `-B`），提供三个动作：

```bash
# 1. 未拆主树上校验清单完整性（文件齐、无孤儿、所有锚点 count==1、已知原生钩剥离后无未登记符号残留）
python3 -B upstream-compat/tests/verify_manifest.py --root . --check

# 2. 应用某个 profile：先在内存中模拟全部操作并断言每个 old 锚点 count==1，
#    任一失败立即退出码 2 且磁盘零写入（原子内存预检）；全部通过后才一次性落盘。
python3 -B upstream-compat/tests/verify_manifest.py --root /tmp/copy --apply remove_problem_5_only

# 3. 拆后核验：禁用 token 零残留 + 所有 deleteFile/deleteDirectory 目标已不存在 + 所有 replaceOnce 后态就位。
python3 -B upstream-compat/tests/verify_manifest.py --root /tmp/copy --check-removed remove_problem_5_only
```

8 个 `removalProfiles` 一览（测试数相对未拆基线 `N_base` 的期望差值，0.5.5-spdev.6 环境迁移与持久种子测试后 `N_base = 408`（43 类），其中应用测试 297 项（36 类），兼容层测试 111 项（7 类）。上一轮冻结矩阵见下文《验证与真机未测边界》第 3 节）：

| Profile 名 | 范围 | 操作数与删除测试类 / 测试数变化 |
| --- | --- | --- |
| `remove_problem_1_only` | 只拆问题 1（键盘护栏），保留 `UpstreamCompat.onPageFinished` 给问题 3 用 | 6 个操作（5 `deleteFile` + 1 `replaceOnce`）；删 `SettingsBridgeIssue36Test.kt`（首用例断言键盘护栏资产注入），`N_base - 5` |
| `remove_problem_3_only` | 只拆问题 3（完整设置桥），保留键盘护栏 | 13 个操作（7 `deleteFile` + 6 `replaceOnce`）；删 `SettingsBridgeIssue36Test.kt`（引用已删设置门面方法），`N_base - 5` |
| `remove_problem_1_then_3` | 先 1 后 3 组合拆 | 21 个操作（11 `deleteFile` + 10 `replaceOnce`）；删问题 1/3 文件与 `SettingsBridgeIssue36Test.kt`，清空门面 `onPageFinished` 及两处 Activity 挂点，`N_base - 5` |
| `remove_problem_3_then_1` | 先 3 后 1 组合拆（已实测 apply 后与上一 profile 全目录源文件 SHA-256 逐字节一致） | 21 个操作（11 `deleteFile` + 10 `replaceOnce`）；同上，`N_base - 5` |
| `remove_problem_2_local_fake_only` | 只停用本地假 `/devices/<id>` 切换（`LocalFakeDevice -> false`），保留官方 RC 链接进内置远控 | 4 个操作（1 `deleteFile` + 3 `replaceOnce`）；删 `DeviceSwitchIssue36Test.kt`（含本地假切换行为断言），保留 `DeviceRouteTest.kt` 7 项，`N_base - 10` |
| `remove_problem_2_entirely` | 整组拆问题 2（本地假切换 + 官方 RC 链接内置路由） | 8 个操作（4 `deleteFile` + 4 `replaceOnce`）；删 `DeviceRouteTest.kt`（7）+ `DeviceSwitchIssue36Test.kt`（10），`N_base - 17` |
| `remove_problem_5_only` | 只拆问题 5（默认工作区自动信任/撤销/开关/提示），问题 1/2/3 保留 | 19 个操作（6 `deleteFile` + 13 `replaceOnce`）；删 `WorkspaceTrustCompat.kt` + 4 个信任测试类（`WorkspaceTrustCompatTest` 52 + `WorkspaceTrustIssue36Test` 13 + `WorkspaceTrustSettingsIssue36Test` 22 + `OfflineRevocationNativeIssue36Test` 2 = 89）+ `WORKSPACE-TRUST.md`，移除门面 12 个信任方法与 KS/MA 全部信任挂点，并更新根 `README.md` 4 处，`N_base - 89` |
| `remove_all_5_steps` | 整目录一次拆净（含上表全部内容 + 问题 2 + `.cjs` 依赖三件套记账） | 24 个操作（3 `deleteFile` + 1 `deleteDirectory` + 20 `replaceOnce`）；删除整个 `upstream-compat/`，清理 Gradle sourceSet、MA/RC/KS 全部挂点与根 `README.md` 6 处，`N_base - 111`（只剩 `app/src/test` 的 36 类 297 项自有测试） |

注意：
- 若 profile 已把 `upstream-compat/` 整目录删掉，请从未拆副本引用脚本并通过 `--manifest` 传入清单路径：
  `python3 -B <intact>/upstream-compat/tests/verify_manifest.py --root <target> --manifest <intact>/upstream-compat/manifest.json --check-removed remove_all_5_steps`
- `check_removed` 会核对：profile 禁用 token 在原生挂点文件/根 `README.md`（p5/full 还含门面与 `build.gradle.kts`）零残留、所有 `deleteFile`/`deleteDirectory` 目标不存在、所有 `replaceOnce` 的 `new` 已就位且 `old` 不再残留（当 `old` 不属于 `new` 子串时）、`profileMeta.expectedRemovedTests` 已登记。`--apply` 与 `--check-removed` 均可用 `--manifest <path>` 指定外部清单。
- 手工单拆时若想组合拆 1 和 3，直接跑 `remove_problem_1_then_3` 或 `remove_problem_3_then_1` 即可保证 `UpstreamCompat.onPageFinished` 与两处 Activity 挂点收敛干净。

## 整目录一次拆净（官方全部修复后）

推荐直接使用上文《自动化拆除与核验》的 `--apply remove_all_5_steps`（内存全量预检通过后才落盘，`remove_all_5_steps` 共 **24 个操作**：3 个 `deleteFile` + 1 个 `deleteDirectory` + 20 个 `replaceOnce`）。若需手工操作，严格按下面 5 步执行即可；以下每个 `old`/`new` 文本块都由 `manifest.json` 的 `remove_all_5_steps` 直接渲染生成，代码块内容即精确字符串（含首尾换行，不在块内额外增删空行）。

### 1. 删除整个 `upstream-compat/` 目录

手工执行 `rm -rf upstream-compat` 即可连同本目录所有 `.kt`、`.js`、`.cjs`、`.py`、`.json`、`.md` 一起删除。`manifest.json` 在 `deleteDirectory upstream-compat` 前先对 `tests/package.json`、`tests/package-lock.json`、`tests/run-verify.cjs` 做 3 个显式 `deleteFile` 记账，效果与整目录删除完全相同。

### 2. 还原 `android/app/build.gradle.kts`

删除以下精确块（保留它上面的 `preBuild` / P2-6 `verify-assets.sh` 门禁配置不动）：

```kotlin

// 上游兼容补丁独立放在 upstream-compat/，官方修复后按该目录 README 整目录拆除。
val upstreamCompat = rootProject.file("../upstream-compat")
android.sourceSets.getByName("main").apply {
    java.srcDir(upstreamCompat.resolve("android"))
    assets.srcDir(upstreamCompat.resolve("assets"))
}
android.sourceSets.getByName("test").java.srcDir(upstreamCompat.resolve("tests"))
```

### 3. 还原 `android/app/src/main/java/com/kimbox/MainActivity.kt`（8 个替换操作，覆盖全部 9 处挂点）

覆盖：`UpstreamCompat` import、URL 拦截、`onPageFinished` + `doUpdateVisitedHistory`（合并为 1 个替换块，含两处挂点）、设置「模型」分组、onBackPressed、维护组「自动信任默认工作区」行、`showWorkspaceTrustDialog()` 整函数、poller 首次信任 Toast 块——共 9 处原生挂点、8 个 `replaceOnce`：

**1. `android/app/src/main/java/com/kimbox/MainActivity.kt` — remove MA import**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
import com.kimbox.upstreamcompat.UpstreamCompat
```

**2. `android/app/src/main/java/com/kimbox/MainActivity.kt` — remove MA URL interception**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
                if (UpstreamCompat.shouldOverrideUrlLoading(this@MainActivity, view, u.toString(), request.isForMainFrame, palette.dark)) {
                    return true
                }
```

**3. `android/app/src/main/java/com/kimbox/MainActivity.kt` — restore MA onPageFinished and remove visited history**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
            override fun onPageFinished(view: WebView, url: String) {
                injectThemeHook()
                UpstreamCompat.onPageFinished(view, url)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                UpstreamCompat.onVisitedHistoryChanged(this@MainActivity, view, url, palette.dark)
            }
```
替换为：
```kotlin
            override fun onPageFinished(view: WebView, url: String) {
                injectThemeHook()
            }
```

**4. `android/app/src/main/java/com/kimbox/MainActivity.kt` — restore MA model group**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
        sheet.group("模型",
            Ui.row(this, p, "◇", "供应商与模型",
                if (provCount.isEmpty()) "接入 OpenAI / Anthropic 兼容接口"
                else "${provCount.size} 个供应商 · ${provCount.sumOf { it.models.size }} 个模型",
                inCard = true) { sheet.dismiss(); providerSheets.showList() },
            UpstreamCompat.settingsMenuRow(this, p, web) { sheet.dismiss() })
```
替换为：
```kotlin
        sheet.group("模型",
            Ui.row(this, p, "◇", "供应商与模型",
                if (provCount.isEmpty()) "接入 OpenAI / Anthropic 兼容接口"
                else "${provCount.size} 个供应商 · ${provCount.sumOf { it.models.size }} 个模型",
                inCard = true) { sheet.dismiss(); providerSheets.showList() })
```

**5. `android/app/src/main/java/com/kimbox/MainActivity.kt` — restore MA onBackPressed**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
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
```
替换为：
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

**6. `android/app/src/main/java/com/kimbox/MainActivity.kt` — remove MA settings autoTrust row**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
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
```

**7. `android/app/src/main/java/com/kimbox/MainActivity.kt` — remove MA showWorkspaceTrustDialog**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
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

```

**8. `android/app/src/main/java/com/kimbox/MainActivity.kt` — remove MA poller first-trust toast**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
                if (UpstreamCompat.consumeFirstTrustNotice(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "已自动信任默认工作目录：其中的 .mcp.json、.kimi-code/mcp.json、.kimi-code/local.toml 权限规则与项目说明可被加载（可在设置 → 维护中关闭或撤销）", Toast.LENGTH_LONG).show()
                }
```

### 4. 还原 `android/app/src/main/java/com/kimbox/RemoteControlActivity.kt`（仅 1 行挂点，1 个替换操作）

`WebViewClient.onPageFinished` 末尾的全限定名调用（无 import 需清理）：

**1. `android/app/src/main/java/com/kimbox/RemoteControlActivity.kt` — remove RC onPageFinished hook**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
                com.kimbox.upstreamcompat.UpstreamCompat.onPageFinished(view, url)
```

### 5. 还原 `KimiService.kt`（4 个替换）、清理根 `README.md`（6 个替换）并验证零残留

`KimiService.kt` 共 4 个替换操作：companion 信任 Action 常量与 `EXTRA_PENDING_ONLY_REVOKE` 块、`onStartCommand` 的 `when` 信任分支、`triggerDefaultWorkspaceTrust` 与 `revokeDefaultWorkspaceTrust`（含 0 参与 `pendingOnly` 重载）方法块、`startKimiLoop` 信任调用与 `engineUiReady` 判定。

**1. `android/app/src/main/java/com/kimbox/KimiService.kt` — remove KimiService trust action constants**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
        // 设置页手动恢复/撤销默认工作区信任（不重启引擎，复用当前进程 token）
        const val ACTION_TRUST_WORKSPACE = "com.kimbox.action.TRUST_WORKSPACE"
        const val ACTION_UNTRUST_WORKSPACE = "com.kimbox.action.UNTRUST_WORKSPACE"
        // true 表示 UI 已同步落盘的 pending-only 撤销 worker；缺省/false 表示外部服务请求的全新 fresh 撤销
        const val EXTRA_PENDING_ONLY_REVOKE = "com.kimbox.extra.PENDING_ONLY_REVOKE"
```

**2. `android/app/src/main/java/com/kimbox/KimiService.kt` — remove KimiService when trust branch**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
        when (intent?.action) {
            ACTION_TRUST_WORKSPACE -> triggerDefaultWorkspaceTrust()
            ACTION_UNTRUST_WORKSPACE -> revokeDefaultWorkspaceTrust(intent?.getBooleanExtra(EXTRA_PENDING_ONLY_REVOKE, false) ?: false)
        }
```

**3. `android/app/src/main/java/com/kimbox/KimiService.kt` — remove KimiService trust helper functions**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
    /** 手动恢复开关后，若当前引擎已就绪则在后台线程立即补做信任；否则留待下次引擎启动生效。 */
    private fun triggerDefaultWorkspaceTrust() {
        val port = KimiState.port ?: return
        val token = currentToken ?: return
        val p = process ?: return
        if (!KimiState.running || !p.isAlive) return
        Thread {
            com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(
                applicationContext, port, token
            ) { !stopped && process === p && p.isAlive }
        }.start()
    }

    /** 无 extra 的服务撤销请求默认按 fresh revoke 处理；保留显式 0 参方法供反射/兼容调用。 */
    private fun revokeDefaultWorkspaceTrust() = revokeDefaultWorkspaceTrust(pendingOnly = false)

    /**
     * 手动撤销默认工作区信任：在任何后台 Thread 启动前于本调用线程同步确定并落盘请求状态。
     * - pendingOnly=false（fresh service 请求）：先同步落盘一次全新撤销意图（userOptOut=true + pendingRevocation=true）；
     * - pendingOnly=true（UI 已预落盘的 pending-only 请求）：只读取确认 pendingRevocation 仍存在，绝不创建或重建撤销意图。
     * 若已无 pending 或引擎离线则不启动后台线程；后台 worker 一律走 pending-only 入口处理仍存在的撤销，绝不重放已被取消的意图。
     */
    private fun revokeDefaultWorkspaceTrust(pendingOnly: Boolean) {
        if (!pendingOnly) {
            com.kimbox.upstreamcompat.UpstreamCompat.revokeDefaultWorkspace(applicationContext, null, null)
        }
        if (!com.kimbox.upstreamcompat.UpstreamCompat.isPendingRevocation(applicationContext)) {
            return
        }
        val port = KimiState.port
        val token = currentToken
        val p = process
        if (port == null || token == null || p == null || !p.isAlive || !KimiState.running) {
            return
        }
        Thread {
            com.kimbox.upstreamcompat.UpstreamCompat.revokePendingWorkspace(
                applicationContext, port, token
            ) { !stopped && process === p && p.isAlive }
        }.start()
    }

```

**4. `android/app/src/main/java/com/kimbox/KimiService.kt` — restore KimiService startKimiLoop inline engineUiReady**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
            if (token != null) {
                currentToken = token
                com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(applicationContext, port, token) { !stopped && process === p && p.isAlive }
            }
            val engineUiReady = com.kimbox.upstreamcompat.WorkspaceTrustCore.shouldPublishEngineUi(token != null, stopped, process === p, p.isAlive)
            if (engineUiReady) {
```
替换为：
```kotlin
            if (token != null) {
                currentToken = token
            }
            val engineUiReady = token != null && !stopped && process === p && p.isAlive
            if (engineUiReady) {
```

根 `README.md` 共 6 处（R1 目录树块、R2 `## 技术` 下「上游兼容补丁隔离」整条 bullet、R3 默认工作区信任说明块、「原生设置信息层级」bullet 里的 `自动信任默认工作区、` 列表项，以及拆除矩阵交叉引用短语与白名单注记里的 `upstream-compat` 提及；其余自有功能文本一律保留）：

**1. `README.md` — remove root README tree block**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin

upstream-compat/             # 替上游 KCC 打的临时兼容补丁独立目录（键盘滑光标护栏、
                             #   本地假设备切换与官方 code-rc 链接进内置远控、手机叠层完整设置、
                             #   可撤销的默认工作区自动信任）。官方修复后按 upstream-compat/README.md 拆除
```

**2. `README.md` — remove root README tech bullet**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin

- **上游兼容补丁隔离**：替上游官方问题临时补的兼容代码独立放在 `upstream-compat/`，原生代码只留薄挂点，统一门面 `UpstreamCompat`，拆除条件、可机读清单 `upstream-compat/manifest.json`、原子预检脚本 `upstream-compat/tests/verify_manifest.py` 与原样恢复步骤见 [`upstream-compat/README.md`](upstream-compat/README.md)。当前包含：① 输入法左右滑光标防焦点逃逸护栏（`MainActivity` 与 `RemoteControlActivity` 均生效）；② 本机手机页 `/devices/<id>` 假切换与官方 `code-rc` 设备链接拦截进内置 `RemoteControlActivity`（独立 `remote-control` profile，含离线 Toast 与立即重试；其中本地假路径拦截为临时补丁，官方链接进内置远控属可选长期产品集成）；③ 原生设置「模型」分组「官方完整设置」入口，在手机页内叠层打开官方 `SettingsDialog`；④ 引擎就绪后、WebView 加载前经官方 REST 登记 App 默认 `workspace/` 工作区并自动信任（只信任该目录，不改全局 `workspace.requireTrust`、不设 `KIMI_CODE_TRUST_WORKSPACE`；持久化尊重用户撤销 opt-out，支持设置页开关/恢复/撤销与首次一次性提示）。
```

**3. `README.md` — remove root README defaultTrust section**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
- **默认工作区自动信任与撤销（边界与开关明示）**：
  - 自动范围严格限定为 App 自带的唯一默认目录 `Android/data/com.kimbox/files/workspace`（优先 `getExternalFilesDir`，回退 `filesDir`）：拒绝根路径 `/`、跳过符号链接、只向 `127.0.0.1` 引擎端口发请求、不跟随重定向，不修改全局 `workspace.requireTrust`、不设置 `KIMI_CODE_TRUST_WORKSPACE`，也不需要 root。其他自加目录仍需在网页里手动信任。
  - 信任意味着什么：目录被信任后，KCC 会加载其中的项目级 `.mcp.json`、`.kimi-code/mcp.json`、`.kimi-code/local.toml` 权限规则与项目说明。该目录位于外部应用私有存储（旧存储策略或用户授予存储权限场景下可写面更大），不要在未检查的情况下把来路不明的项目文件放进 `workspace/`。可在「本机终端」用 `ls -la` / `cat` 查看上述配置文件。
  - 开关、撤销与恢复：原生设置「维护 → 自动信任默认工作区」提供自动信任开关、「开启并恢复信任」（手动恢复按钮，引擎运行中后台立即补做信任）以及「撤销当前信任」。开关 `setAutoTrustEnabled` 同步 `.commit()` 持久化并返回真实结果（保存失败只提示失败、不伪报成功也不发恢复 Intent）；「关闭自动信任」只停后续自动写入，不改引擎当前信任也不动撤销标记。撤销走独立的持久化意图 `userOptOut` + `pendingRevocation`：UI 确认撤销先在本线程同步离线落盘这两个标记（**不改 `autoTrustEnabled` 开关值**）并复核落盘成功后，才发带 `EXTRA_PENDING_ONLY_REVOKE=true` 的服务 Intent；`KimiService` 在任何后台线程启动前同步检查 pending 仍存在（若已被用户恢复则直接返回、0 线程 0 HTTP），后台 pending-only worker（`revokePendingWorkspace`）调官方 `POST /api/v1/workspaces/{id}/untrust` 并经 `GET` 复核 `trusted=false` 后才清 `pendingRevocation`（保留 `userOptOut=true`）。**引擎未运行/离线时同样保留持久化撤销意图、不关自动开关**，下次引擎就绪 `ensure` 最优先处理 pending 撤销（即使自动开关关闭）。公开 `revokeDefaultWorkspace`/`untrustDefaultWorkspace` 是 fresh direct 入口，每次显式调用先同步落盘新撤销意图，不受旧恢复影响；后台 `revokePendingWorkspace` 只处理仍存在的 pending（无 pending 时 0 HTTP、0 prefs 写入）。上游撤销信任直接删除信任记录文件、本身不写“曾撤销”墓碑，因此 App 在曾确认该路径已信任（`observedRoot` 基线）后，若后续启动通过 HTTP 200 明确读到 `trusted=false`（网络异常/超时绝不误判），同步持久化 `userOptOut=true`，后续启动 0 HTTP 短路、不再擅自改回（尊重 untrust 撤销语义）；若用户在官方 UI 手动重新信任，上游信任立即生效，App 在恢复自动管理（点「开启并恢复信任」或开启开关）前保持暂停写入状态，也不反向撤销。撤销在途若用户点恢复，复核落盘原子保留恢复状态（不回填 `observedRoot`）并取消本轮撤销。
  - 首次轻提示与启动预算：首次自动信任写入并复核成功后只弹一次轻量 Toast 告知已信任及会加载的配置类型（设置项中仍可随时关闭）。自动登记/信任在服务后台线程、WebView 加载 URL 前执行（避免前端先缓存 `trusted=false` 或闪出信任弹窗），总预算上限约 8s（单次 connect ≤1.5s、read ≤3s，退避切片 ≤100ms 检查进程活性与开关/撤销状态）；超时/预算耗尽只记录 `outcome`/`elapsedMs`/`attempts` 并返回 `false`，不影响后续 `engineUiReady` 判定——只要 token 与进程仍健康就照常发布 UI，引擎子进程不会被杀也不被无限阻塞。
```

**4. `README.md` — remove root README removal-matrix cross ref**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
（如 `upstream-compat` 拆除矩阵）
```

**5. `README.md` — remove root README upstream-compat mention in whitelist note**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
OAuth 护栏与 `upstream-compat/` 页面注入均只在 **KCC 2.11.0** 上验证通过
```
替换为：
```kotlin
OAuth 护栏与前端兼容逻辑均只在 **KCC 2.11.0** 上验证通过
```

**6. `README.md` — remove settings hierarchy bullet mention of autoTrust row**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
发送使用遥测、自动信任默认工作区、检查更新
```
替换为：
```kotlin
发送使用遥测、检查更新
```

然后运行验证（注意：`remove_all_5_steps` 会删掉目标副本内的 `verify_manifest.py` 与 `manifest.json`，若要用脚本核验须从**另一个未拆的仓库副本**里拿脚本和 `manifest.json` 并用 `--manifest` 指定外部清单路径）：

```bash
python3 -B /path/to/intact-repo/upstream-compat/tests/verify_manifest.py \
  --root . --manifest /path/to/intact-repo/upstream-compat/manifest.json \
  --check-removed remove_all_5_steps
(cd android && flock /tmp/issue36-gradle.lock ./gradlew :app:testDebugUnitTest :app:lintDebug \
  --no-daemon --no-build-cache --offline --max-workers=2 --no-parallel)
rg -n "UpstreamCompat|upstreamcompat|WorkspaceTrustCompat|WorkspaceTrustCore|revokePendingWorkspace|EXTRA_PENDING_ONLY_REVOKE" \
  android/app/src android/app/build.gradle.kts README.md  # 期望无输出
```

> **为什么整拆后不与当时冻结基线提交 `2830de7` 逐字节一致？** 当前源码在 `2830de7` 之上叠加了 App 自有且独立签字的 P0/P1 修复、wakelock 保护、staging/运行时更新修复与设置 UI 改进（以及后续 issue #36 复审返修），且 `startKimiLoop` 的 `engineUiReady` 恢复为内联 `token != null && !stopped && process === p && p.isAlive`（而非 `2830de7` 的旧表达式）。这些自有改动**必须保留**。因此验收标准是：原生文件、`build.gradle.kts` 与根 `README.md` 对上游兼容补丁符号零引用、`--check-removed` 通过、`testDebugUnitTest` 与 `lintDebug` 全绿，而不是与 `2830de7` 逐字节相等。

## 只拆其中一项（不必整目录一起拆）

以下手工步骤全部由 `manifest.json` 对应 profile 的 `ops` 直接渲染生成（路径为仓库根相对路径），代码块内容即精确 `old`/`new` 字符串。实际执行更推荐自动化 `verify_manifest.py --apply <profile>`。

### 只拆问题 1（键盘左右滑光标护栏）

对应 manifest profile `remove_problem_1_only`（共 **6 个操作**：5 个 `deleteFile`、0 个 `deleteDirectory`、1 个 `replaceOnce`）。以下按类型分组列出：删除列表对应全部 `deleteFile`/`deleteDirectory`，替换块逐一对应 profile 内的 `replaceOnce`（各 `old` 互不重叠，内存预检通过后一次落盘）：

**删除 5 个路径**（`deleteFile` / `deleteDirectory`）：

- `upstream-compat/android/com/kimbox/upstreamcompat/KeyboardSwipeCompat.kt`
- `upstream-compat/assets/upstream-compat/composer-arrow-guard.js`
- `upstream-compat/tests/keyboard_swipe_verify.cjs`
- `upstream-compat/KEYBOARD-SWIPE.md`
- `upstream-compat/tests/com/kimbox/SettingsBridgeIssue36Test.kt`

**1. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p1 remove keyboard facade call**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
        KeyboardSwipeCompat.onPageFinished(webView, url)
```

说明：
- `SettingsBridgeIssue36Test.kt` 共 5 项（第 1 项同时断言 `__kimboxImeArrowGuardV1` 键盘护栏与桌面设置护栏经 `UpstreamCompat.onPageFinished` 注入，后 4 项测问题 3 设置桥）：保留它而拆问题 1 会让第 1 项断言失败；为避免单方法删改脆弱性采用整文件 `deleteFile`（因此拆问题 1 会顺带移除该文件内 4 项问题 3 用例，测试数减少 5 而非 1）。
- 只拆问题 1 后 `UpstreamCompat.onPageFinished` 内仍保留问题 3 的 `DesktopSettingsCompat.onPageFinished(webView, url)`，因此**保留**门面 `onPageFinished` 方法与 `MainActivity`/`RemoteControlActivity` 两处挂点不动。
- 若之后还要拆问题 3，直接用组合 profile `remove_problem_1_then_3` 或 `remove_problem_3_then_1`（或在其后按「只拆问题 3」执行并把已变空的门面 `onPageFinished` 及两处 Activity 挂点清掉——组合 profile 已自动包含这些清理）。

### 只拆问题 3（官方完整设置桥接）

对应 manifest profile `remove_problem_3_only`（共 **13 个操作**：7 个 `deleteFile`、0 个 `deleteDirectory`、6 个 `replaceOnce`）。以下按类型分组列出：删除列表对应全部 `deleteFile`/`deleteDirectory`，替换块逐一对应 profile 内的 `replaceOnce`（各 `old` 互不重叠，内存预检通过后一次落盘）：

**删除 7 个路径**（`deleteFile` / `deleteDirectory`）：

- `upstream-compat/android/com/kimbox/upstreamcompat/DesktopSettingsCompat.kt`
- `upstream-compat/assets/upstream-compat/desktop-settings-open.js`
- `upstream-compat/assets/upstream-compat/desktop-settings-guard.js`
- `upstream-compat/assets/upstream-compat/desktop-settings-back.js`
- `upstream-compat/tests/desktop_settings_verify.cjs`
- `upstream-compat/DESKTOP-SETTINGS.md`
- `upstream-compat/tests/com/kimbox/SettingsBridgeIssue36Test.kt`

**1. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p3 openOfficialSettings**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
    @JvmStatic
    fun openOfficialSettings(activity: Activity, webView: WebView) {
        DesktopSettingsCompat.openOfficialSettings(activity, webView)
    }

```

**2. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p3 settingsMenuRow**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
    @JvmStatic
    fun settingsMenuRow(activity: Activity, p: Ui.Palette, webView: WebView, beforeOpen: () -> Unit): View {
        return Ui.row(
            activity, p, "⚙", "官方完整设置",
            "通用、账户、模型供应商、SSH、插件、实验室等完整设置",
            inCard = true,
        ) {
            beforeOpen()
            openOfficialSettings(activity, webView)
        }
    }

```

**3. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p3 handleBackPressed**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
    @JvmStatic
    fun handleBackPressed(webView: WebView, onResult: (consumed: Boolean) -> Unit) {
        DesktopSettingsCompat.handleBack(webView, onResult)
    }

```

**4. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p3 facade onPageFinished line**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
        DesktopSettingsCompat.onPageFinished(webView, url)
```

**5. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p3 restore model group**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
        sheet.group("模型",
            Ui.row(this, p, "◇", "供应商与模型",
                if (provCount.isEmpty()) "接入 OpenAI / Anthropic 兼容接口"
                else "${provCount.size} 个供应商 · ${provCount.sumOf { it.models.size }} 个模型",
                inCard = true) { sheet.dismiss(); providerSheets.showList() },
            UpstreamCompat.settingsMenuRow(this, p, web) { sheet.dismiss() })
```
替换为：
```kotlin
        sheet.group("模型",
            Ui.row(this, p, "◇", "供应商与模型",
                if (provCount.isEmpty()) "接入 OpenAI / Anthropic 兼容接口"
                else "${provCount.size} 个供应商 · ${provCount.sumOf { it.models.size }} 个模型",
                inCard = true) { sheet.dismiss(); providerSheets.showList() })
```

**6. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p3 restore onBackPressed**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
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
```
替换为：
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

说明：
- 必须连同 `openOfficialSettings` / `settingsMenuRow` / `handleBackPressed` 3 个门面方法及门面 `onPageFinished` 里的 `DesktopSettingsCompat.onPageFinished(webView, url)` 一行一起删，漏删任一处都会编译失败。
- 拆后 `UpstreamCompat.onPageFinished` 内仍剩 `KeyboardSwipeCompat.onPageFinished(webView, url)`（问题 1 未拆），所以**保留** `UpstreamCompat.onPageFinished` 方法与 `MainActivity`/`RemoteControlActivity` 两处挂点不动；`SettingsBridgeIssue36Test.kt` 因引用已删的问题 3 门面方法而整文件删除（5 项）。
- 若问题 1 也要一起拆，用 `remove_problem_1_then_3` 或 `remove_problem_3_then_1` 自动把已清空的门面 `onPageFinished` 与两处 Activity 挂点一次收敛干净。

### 只拆问题 2 的临时「本地假切换」部分（官方已含 #6959；保留 `OfficialRcDevice` 长期路由）

对应 manifest profile `remove_problem_2_local_fake_only`（共 **4 个操作**：1 个 `deleteFile`、0 个 `deleteDirectory`、3 个 `replaceOnce`）。以下按类型分组列出：删除列表对应全部 `deleteFile`/`deleteDirectory`，替换块逐一对应 profile 内的 `replaceOnce`（各 `old` 互不重叠，内存预检通过后一次落盘）：

**删除 1 个路径**（`deleteFile` / `deleteDirectory`）：

- `upstream-compat/tests/com/kimbox/DeviceSwitchIssue36Test.kt`

**1. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p2 local branch disabled**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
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

**2. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p2 remove facade onVisitedHistoryChanged**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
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

**3. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p2 remove MA doUpdateVisitedHistory**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                UpstreamCompat.onVisitedHistoryChanged(this@MainActivity, view, url, palette.dark)
            }
```

说明：
- `LocalFakeDevice -> false` 是停用入口而非删除分类器——`DeviceRoute`/`DeviceSwitchCompat`/`cleanLocalRoute` 代码保留在仓内（供 `OfficialRcDevice` 分支继续使用的类与方法一并保留），`DeviceRouteTest`（7 项纯分类器测试）保留并照常通过。
- `DeviceSwitchIssue36Test.kt`（10 项）含本地假切换拉起远控的行为断言，停用后会失败，故在本 profile 整文件删除（减少 10 项）。

### 整组拆问题 2（临时本地假切换 + 官方链接进内置远控页都不要）

对应 manifest profile `remove_problem_2_entirely`（共 **8 个操作**：4 个 `deleteFile`、0 个 `deleteDirectory`、4 个 `replaceOnce`）。以下按类型分组列出：删除列表对应全部 `deleteFile`/`deleteDirectory`，替换块逐一对应 profile 内的 `replaceOnce`（各 `old` 互不重叠，内存预检通过后一次落盘）：

**删除 4 个路径**（`deleteFile` / `deleteDirectory`）：

- `upstream-compat/android/com/kimbox/upstreamcompat/DeviceRoute.kt`
- `upstream-compat/android/com/kimbox/upstreamcompat/DeviceSwitchCompat.kt`
- `upstream-compat/tests/com/kimbox/upstreamcompat/DeviceRouteTest.kt`
- `upstream-compat/tests/com/kimbox/DeviceSwitchIssue36Test.kt`

**1. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p2 remove facade shouldOverrideUrlLoading**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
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

```

**2. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p2 remove facade onVisitedHistoryChanged**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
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

**3. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p2 remove MA shouldOverrideUrlLoading hook**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
                if (UpstreamCompat.shouldOverrideUrlLoading(this@MainActivity, view, u.toString(), request.isForMainFrame, palette.dark)) {
                    return true
                }
```

**4. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p2 remove MA doUpdateVisitedHistory**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                UpstreamCompat.onVisitedHistoryChanged(this@MainActivity, view, url, palette.dark)
            }
```

说明：
- 同时删除 `DeviceRoute.kt`、`DeviceSwitchCompat.kt` 及对应测试 `DeviceRouteTest.kt`（7）+ `DeviceSwitchIssue36Test.kt`（10），共减少 17 项测试。
- 拆后引擎升到含 #6959 的版本后，本地页点「切换」会跳官方 `code-rc` 绝对地址，被 `MainActivity` 原有外链策略交给**系统外部浏览器**打开（产品取舍见上文《问题 2 拆除后的产品取舍》）。

### 只拆问题 5（默认工作区自动登记、信任与撤销/恢复）

对应 manifest profile `remove_problem_5_only`（共 **19 个操作**：6 个 `deleteFile`、0 个 `deleteDirectory`、13 个 `replaceOnce`）。以下按类型分组列出：删除列表对应全部 `deleteFile`/`deleteDirectory`，替换块逐一对应 profile 内的 `replaceOnce`（各 `old` 互不重叠，内存预检通过后一次落盘）：

**删除 6 个路径**（`deleteFile` / `deleteDirectory`）：

- `upstream-compat/android/com/kimbox/upstreamcompat/WorkspaceTrustCompat.kt`
- `upstream-compat/tests/com/kimbox/upstreamcompat/WorkspaceTrustCompatTest.kt`
- `upstream-compat/tests/com/kimbox/WorkspaceTrustIssue36Test.kt`
- `upstream-compat/tests/com/kimbox/WorkspaceTrustSettingsIssue36Test.kt`
- `upstream-compat/tests/com/kimbox/OfflineRevocationNativeIssue36Test.kt`
- `upstream-compat/WORKSPACE-TRUST.md`

**1. `android/app/src/main/java/com/kimbox/KimiService.kt` — p5 remove KimiService trust action constants**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
        // 设置页手动恢复/撤销默认工作区信任（不重启引擎，复用当前进程 token）
        const val ACTION_TRUST_WORKSPACE = "com.kimbox.action.TRUST_WORKSPACE"
        const val ACTION_UNTRUST_WORKSPACE = "com.kimbox.action.UNTRUST_WORKSPACE"
        // true 表示 UI 已同步落盘的 pending-only 撤销 worker；缺省/false 表示外部服务请求的全新 fresh 撤销
        const val EXTRA_PENDING_ONLY_REVOKE = "com.kimbox.extra.PENDING_ONLY_REVOKE"
```

**2. `android/app/src/main/java/com/kimbox/KimiService.kt` — p5 remove KimiService when trust branch**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
        when (intent?.action) {
            ACTION_TRUST_WORKSPACE -> triggerDefaultWorkspaceTrust()
            ACTION_UNTRUST_WORKSPACE -> revokeDefaultWorkspaceTrust(intent?.getBooleanExtra(EXTRA_PENDING_ONLY_REVOKE, false) ?: false)
        }
```

**3. `android/app/src/main/java/com/kimbox/KimiService.kt` — p5 remove KimiService trust helper functions**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
    /** 手动恢复开关后，若当前引擎已就绪则在后台线程立即补做信任；否则留待下次引擎启动生效。 */
    private fun triggerDefaultWorkspaceTrust() {
        val port = KimiState.port ?: return
        val token = currentToken ?: return
        val p = process ?: return
        if (!KimiState.running || !p.isAlive) return
        Thread {
            com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(
                applicationContext, port, token
            ) { !stopped && process === p && p.isAlive }
        }.start()
    }

    /** 无 extra 的服务撤销请求默认按 fresh revoke 处理；保留显式 0 参方法供反射/兼容调用。 */
    private fun revokeDefaultWorkspaceTrust() = revokeDefaultWorkspaceTrust(pendingOnly = false)

    /**
     * 手动撤销默认工作区信任：在任何后台 Thread 启动前于本调用线程同步确定并落盘请求状态。
     * - pendingOnly=false（fresh service 请求）：先同步落盘一次全新撤销意图（userOptOut=true + pendingRevocation=true）；
     * - pendingOnly=true（UI 已预落盘的 pending-only 请求）：只读取确认 pendingRevocation 仍存在，绝不创建或重建撤销意图。
     * 若已无 pending 或引擎离线则不启动后台线程；后台 worker 一律走 pending-only 入口处理仍存在的撤销，绝不重放已被取消的意图。
     */
    private fun revokeDefaultWorkspaceTrust(pendingOnly: Boolean) {
        if (!pendingOnly) {
            com.kimbox.upstreamcompat.UpstreamCompat.revokeDefaultWorkspace(applicationContext, null, null)
        }
        if (!com.kimbox.upstreamcompat.UpstreamCompat.isPendingRevocation(applicationContext)) {
            return
        }
        val port = KimiState.port
        val token = currentToken
        val p = process
        if (port == null || token == null || p == null || !p.isAlive || !KimiState.running) {
            return
        }
        Thread {
            com.kimbox.upstreamcompat.UpstreamCompat.revokePendingWorkspace(
                applicationContext, port, token
            ) { !stopped && process === p && p.isAlive }
        }.start()
    }

```

**4. `android/app/src/main/java/com/kimbox/KimiService.kt` — p5 restore KimiService startKimiLoop inline engineUiReady**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
            if (token != null) {
                currentToken = token
                com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(applicationContext, port, token) { !stopped && process === p && p.isAlive }
            }
            val engineUiReady = com.kimbox.upstreamcompat.WorkspaceTrustCore.shouldPublishEngineUi(token != null, stopped, process === p, p.isAlive)
            if (engineUiReady) {
```
替换为：
```kotlin
            if (token != null) {
                currentToken = token
            }
            val engineUiReady = token != null && !stopped && process === p && p.isAlive
            if (engineUiReady) {
```

**5. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p5 remove MainActivity settings autoTrust row**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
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
```

**6. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p5 remove MainActivity showWorkspaceTrustDialog**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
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

```

**7. `android/app/src/main/java/com/kimbox/MainActivity.kt` — p5 remove MainActivity poller first-trust toast**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
                if (UpstreamCompat.consumeFirstTrustNotice(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "已自动信任默认工作目录：其中的 .mcp.json、.kimi-code/mcp.json、.kimi-code/local.toml 权限规则与项目说明可被加载（可在设置 → 维护中关闭或撤销）", Toast.LENGTH_LONG).show()
                }
```

**8. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p5 remove UpstreamCompat 12 WorkspaceTrust facade methods**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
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
```

**9. `upstream-compat/android/com/kimbox/upstreamcompat/UpstreamCompat.kt` — p5 remove unused Context import in UpstreamCompat**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
import android.content.Context
```

**10. `README.md` — p5 remove root README defaultTrust section**
删除以下精确文本（代码块内容即完整 `old` 字符串，含其首尾换行）：
```kotlin
- **默认工作区自动信任与撤销（边界与开关明示）**：
  - 自动范围严格限定为 App 自带的唯一默认目录 `Android/data/com.kimbox/files/workspace`（优先 `getExternalFilesDir`，回退 `filesDir`）：拒绝根路径 `/`、跳过符号链接、只向 `127.0.0.1` 引擎端口发请求、不跟随重定向，不修改全局 `workspace.requireTrust`、不设置 `KIMI_CODE_TRUST_WORKSPACE`，也不需要 root。其他自加目录仍需在网页里手动信任。
  - 信任意味着什么：目录被信任后，KCC 会加载其中的项目级 `.mcp.json`、`.kimi-code/mcp.json`、`.kimi-code/local.toml` 权限规则与项目说明。该目录位于外部应用私有存储（旧存储策略或用户授予存储权限场景下可写面更大），不要在未检查的情况下把来路不明的项目文件放进 `workspace/`。可在「本机终端」用 `ls -la` / `cat` 查看上述配置文件。
  - 开关、撤销与恢复：原生设置「维护 → 自动信任默认工作区」提供自动信任开关、「开启并恢复信任」（手动恢复按钮，引擎运行中后台立即补做信任）以及「撤销当前信任」。开关 `setAutoTrustEnabled` 同步 `.commit()` 持久化并返回真实结果（保存失败只提示失败、不伪报成功也不发恢复 Intent）；「关闭自动信任」只停后续自动写入，不改引擎当前信任也不动撤销标记。撤销走独立的持久化意图 `userOptOut` + `pendingRevocation`：UI 确认撤销先在本线程同步离线落盘这两个标记（**不改 `autoTrustEnabled` 开关值**）并复核落盘成功后，才发带 `EXTRA_PENDING_ONLY_REVOKE=true` 的服务 Intent；`KimiService` 在任何后台线程启动前同步检查 pending 仍存在（若已被用户恢复则直接返回、0 线程 0 HTTP），后台 pending-only worker（`revokePendingWorkspace`）调官方 `POST /api/v1/workspaces/{id}/untrust` 并经 `GET` 复核 `trusted=false` 后才清 `pendingRevocation`（保留 `userOptOut=true`）。**引擎未运行/离线时同样保留持久化撤销意图、不关自动开关**，下次引擎就绪 `ensure` 最优先处理 pending 撤销（即使自动开关关闭）。公开 `revokeDefaultWorkspace`/`untrustDefaultWorkspace` 是 fresh direct 入口，每次显式调用先同步落盘新撤销意图，不受旧恢复影响；后台 `revokePendingWorkspace` 只处理仍存在的 pending（无 pending 时 0 HTTP、0 prefs 写入）。上游撤销信任直接删除信任记录文件、本身不写“曾撤销”墓碑，因此 App 在曾确认该路径已信任（`observedRoot` 基线）后，若后续启动通过 HTTP 200 明确读到 `trusted=false`（网络异常/超时绝不误判），同步持久化 `userOptOut=true`，后续启动 0 HTTP 短路、不再擅自改回（尊重 untrust 撤销语义）；若用户在官方 UI 手动重新信任，上游信任立即生效，App 在恢复自动管理（点「开启并恢复信任」或开启开关）前保持暂停写入状态，也不反向撤销。撤销在途若用户点恢复，复核落盘原子保留恢复状态（不回填 `observedRoot`）并取消本轮撤销。
  - 首次轻提示与启动预算：首次自动信任写入并复核成功后只弹一次轻量 Toast 告知已信任及会加载的配置类型（设置项中仍可随时关闭）。自动登记/信任在服务后台线程、WebView 加载 URL 前执行（避免前端先缓存 `trusted=false` 或闪出信任弹窗），总预算上限约 8s（单次 connect ≤1.5s、read ≤3s，退避切片 ≤100ms 检查进程活性与开关/撤销状态）；超时/预算耗尽只记录 `outcome`/`elapsedMs`/`attempts` 并返回 `false`，不影响后续 `engineUiReady` 判定——只要 token 与进程仍健康就照常发布 UI，引擎子进程不会被杀也不被无限阻塞。
```

**11. `README.md` — p5 update root README tree block without p5 mention**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin

upstream-compat/             # 替上游 KCC 打的临时兼容补丁独立目录（键盘滑光标护栏、
                             #   本地假设备切换与官方 code-rc 链接进内置远控、手机叠层完整设置、
                             #   可撤销的默认工作区自动信任）。官方修复后按 upstream-compat/README.md 拆除
```
替换为：
```kotlin

upstream-compat/             # 替上游 KCC 打的临时兼容补丁独立目录（键盘滑光标护栏、
                             #   本地假设备切换与官方 code-rc 链接进内置远控、手机叠层完整设置）。
                             #   官方修复后按 upstream-compat/README.md 拆除
```

**12. `README.md` — p5 update root README tech bullet without p5 item**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin

- **上游兼容补丁隔离**：替上游官方问题临时补的兼容代码独立放在 `upstream-compat/`，原生代码只留薄挂点，统一门面 `UpstreamCompat`，拆除条件、可机读清单 `upstream-compat/manifest.json`、原子预检脚本 `upstream-compat/tests/verify_manifest.py` 与原样恢复步骤见 [`upstream-compat/README.md`](upstream-compat/README.md)。当前包含：① 输入法左右滑光标防焦点逃逸护栏（`MainActivity` 与 `RemoteControlActivity` 均生效）；② 本机手机页 `/devices/<id>` 假切换与官方 `code-rc` 设备链接拦截进内置 `RemoteControlActivity`（独立 `remote-control` profile，含离线 Toast 与立即重试；其中本地假路径拦截为临时补丁，官方链接进内置远控属可选长期产品集成）；③ 原生设置「模型」分组「官方完整设置」入口，在手机页内叠层打开官方 `SettingsDialog`；④ 引擎就绪后、WebView 加载前经官方 REST 登记 App 默认 `workspace/` 工作区并自动信任（只信任该目录，不改全局 `workspace.requireTrust`、不设 `KIMI_CODE_TRUST_WORKSPACE`；持久化尊重用户撤销 opt-out，支持设置页开关/恢复/撤销与首次一次性提示）。
```
替换为：
```kotlin

- **上游兼容补丁隔离**：替上游官方问题临时补的兼容代码独立放在 `upstream-compat/`，原生代码只留薄挂点，统一门面 `UpstreamCompat`，拆除条件、可机读清单 `upstream-compat/manifest.json`、原子预检脚本 `upstream-compat/tests/verify_manifest.py` 与原样恢复步骤见 [`upstream-compat/README.md`](upstream-compat/README.md)。当前包含：① 输入法左右滑光标防焦点逃逸护栏（`MainActivity` 与 `RemoteControlActivity` 均生效）；② 本机手机页 `/devices/<id>` 假切换与官方 `code-rc` 设备链接拦截进内置 `RemoteControlActivity`（独立 `remote-control` profile，含离线 Toast 与立即重试；其中本地假路径拦截为临时补丁，官方链接进内置远控属可选长期产品集成）；③ 原生设置「模型」分组「官方完整设置」入口，在手机页内叠层打开官方 `SettingsDialog`。
```

**13. `README.md` — remove settings hierarchy bullet mention of autoTrust row**
将以下原文（`old`）替换为右侧新文本（`new`），代码块内容即精确字符串：
```kotlin
发送使用遥测、自动信任默认工作区、检查更新
```
替换为：
```kotlin
发送使用遥测、检查更新
```

说明：
- 必须完整执行全部 **19 个操作**（6 个 `deleteFile` + 13 个 `replaceOnce`），不是只删 `startKimiLoop` 一处；删除 `WorkspaceTrustCompat.kt` 后漏删任何门面方法、`KimiService`/`MainActivity` 挂点或根 `README.md` 段落都会编译失败或留下原生残留。
- 门面 `UpstreamCompat.kt` 中删除的是**全部 12 个 WorkspaceTrust 透传方法块**（含 `revokePendingWorkspace`）及随后不再使用的 `import android.content.Context`，保留问题 1/2/3 的门面方法不动。
- 删除的 4 个测试类合计减少 `52 + 13 + 22 + 2 = 89` 项测试（`N_base - 89`）；问题 1/2/3 及其余 `app/src/test` 测试全部保留并实跑通过。
- 代码不再自动登记/信任默认工作区，也不再响应设置页的信任/撤销 Action；上游已写入的 `$KIMI_CODE_HOME/workspace-trust/` 信任记录与 catalog 工作区记录属合法上游数据，保留不删。App 私有 SharedPreferences `kimipocket_upstream_compat.xml` 里的 `workspace_trust.*` 键留在设备私有数据目录不再被读取（卸载 App 或清除应用数据即消失）。

### 组合拆问题 1 与问题 3（两种顺序等价）

组合拆问题 1 和问题 3 时，手工顺序执行上面的「只拆问题 1」与「只拆问题 3」容易遗漏已清空的门面 `onPageFinished` 空壳方法与 Activity 挂点，推荐直接使用机读 profile：

- `remove_problem_1_then_3`（先 1 后 3）与 `remove_problem_3_then_1`（先 3 后 1）：各 **21 个操作**（11 个 `deleteFile` + 10 个 `replaceOnce`）。两者删除文件集相同（`SettingsBridgeIssue36Test.kt` 去重后 11 个文件），替换覆盖门面键盘/设置方法、门面 `onPageFinished` 空壳整体移除、`MainActivity` 的 `onPageFinished`/`doUpdateVisitedHistory`/`model`/`onBackPressed` 与 `RemoteControlActivity` 挂点清理。
- 已实测两个 profile `--apply` 后全目录逐文件 SHA-256 **完全一致**，`--check-removed` 均 PASS，测试数均为 `N_base - 5`。

## 验证与真机未测边界

本节第 1 小节记录当前基线（408 项）实测；下方 376 项矩阵表与 `baselineMeasured` 保留上一轮 376 项冻结时的历史实测数据（相对该 376 基线，当前源码 App 自有测试净增 28 项：`EngineWakeLockControllerTest` +6、`SelfHealRollbackIssue36Test` +2、`TaskNotificationClientTest` +3、0.5.5-spdev.6 环境备份/升级/UI 新增 3 个测试类 +17；兼容层测试净增 4 项：`WorkspaceTrustCompatTest` +3、`WorkspaceTrustSettingsIssue36Test` +1；合计净增 32 项，408 - 32 = 376）。当前拆除预期减少数见上文与 `manifest.json` 的 `expectedRemovedTests`（`5/5/5/5/10/17/89/111`，未随新增 App 自有测试改变）。

以下按「默认无 `-I` 套件」「私有 opt-in 回放」「`/home` 干净隔离副本拆除矩阵」三层口径分开报告，不混算。本次数据均为 RW SOURCE FREEZE 最终冻结源码上的实测（lead 主树结果与 `upstream_compat` `/home` 隔离矩阵交叉核对一致）。

### 1. 默认无 `-I` 仓内测试与静态门禁（全部公开确定性，0 skipped）

- 默认 `:app:testDebugUnitTest`（不带 `-I`、不带 `-P`、不带 `--tests`，当前 408 基线工作树实测）：**408 tests / 43 个测试类 XML / 0 failures / 0 errors / 0 skipped**。构成如下：
  - `app/src/test`：**36 个测试类 / 297 tests**（纯 App 自有测试，含 `AppVersionTest` 11、`ChatArchiveIssue36Test` 2、`SettingsHierarchyIssue36Test` 5、`SelfHealRollbackIssue36Test` 23、`EngineWakeLockControllerTest` 25、`TaskNotificationClientTest` 19、`KimiServiceWakeLockLifecycleTest` 3、`UpdateCachePolicyIssue36Test` 4、`StagingIoRunnerRaceTest` 23 与独立顶层类 `StagingAreaSourceOpenedCallbackTest` 4 等；全部不引用 `UpstreamCompat` 或上游兼容被拆类，在**所有 8 个拆除 profile 中逐个测试类、逐个测试数保持不变并实跑通过**）。
  - `upstream-compat/tests`（经 test sourceSet 挂载）：**7 个测试类 / 111 tests**——纯 JVM 2 类 59 项（`DeviceRouteTest` 7 + `WorkspaceTrustCompatTest` 52），Robolectric 5 类 52 项（`DeviceSwitchIssue36Test` 10 + `SettingsBridgeIssue36Test` 5 + `WorkspaceTrustIssue36Test` 13 + `WorkspaceTrustSettingsIssue36Test` 22 + `OfflineRevocationNativeIssue36Test` 2）。
- 引用 `UpstreamCompat` / 上游兼容类的测试全部放在 `upstream-compat/tests/com/kimbox/` 而非 `app/src/test`：正常 CI（无 `-I`）直接覆盖；拆除对应上游补丁时由 profile 一并 `deleteFile`（或整拆 `deleteDirectory`），不会在 `app/src/test` 留下对已删门面/类的编译引用，也不留下行为断言失败的测试。
- `:app:lintDebug`：冻结工作树实测 **0 errors, 0 fatal, 16 warnings**；单拆问题 5 与整拆 profile 同步加跑 `lintDebug` 实测均为 **0 errors, 0 fatal, 16 warnings**。P2-6 资产完整性门禁只挂在 `preReleaseBuild` 上：`testDebugUnitTest` 与 `lintDebug` 完全不受门禁影响；若在无 `.pkg` 的 assetless 源码包上跑 `assembleRelease`，需显式传 `-PallowMissingRuntimeAssets=true`（只放行缺失包，**错误哈希仍拒绝打包**）。本轮冻结与矩阵**均未运行 `assembleRelease`**（留待 root 写 `RW BUILD GO` 后由 lead 用真实签名与真实资产执行）。
- 非 Gradle 基线（RW SOURCE FREEZE 实测，lead 证据日志在 `/tmp/issue36-rw-freeze-evidence/`）：`test_p26_asset_integrity.py` **26/26 OK**；OAuth 护栏 Node 测试带 KCC 2.11.0 bundle **8/8 pass**、不带 bundle **7/7 pass**；deb hooks `run-hook-tests.sh` **127 通过 / 0 失败 / 0 跳过**；`generate-build-input-snapshot.py --check` 核对一致。159 个冻结源文件 SHA-256 在本清单/README 收尾后复核 **0 偏差**。

### 2. 仓外私有样本 opt-in 回放（不进 git、不进默认套件）

- 仓外 `work/integration`（通过 `-I work/integration.gradle` 显式挂载）只剩 2 个私有 opt-in 测试类：`RealWeChat12VerifyTest`（12 个真实微信导出包回放，1 项）与 `ChatArchivePrivateSamplesVerifyTest`（本地私有样本回放，1 项）。
- 二者都需要本机私有 zip 数据，默认故意 fail-closed 不跳过；RW SOURCE FREEZE 时 lead 以显式样本路径运行实测 **2/2 PASS、0 skipped**（2 个测试类 XML，`/tmp/issue36-rw-freeze-evidence/xml-private-optin`）。它们不在默认 `testDebugUnitTest` 中，也不写入 `manifest.json` 的 `deleteFile`，因此下文 `N_base` 不含它们。

### 3. `/home` 干净隔离副本拆除矩阵（基线 + 8 个 profile，真实 Gradle 编译与测试）

全部在 `/home/yangtim/rw-freeze-matrix/<scenario>` 独立副本中**串行**执行（每个场景从干净模板新建副本；模板复制自冻结工作树、排除 `.git`/`build`/`.gradle`/`node_modules`/`__pycache__`，仅把单测从不引用的 `runtime/staging-final`（255MB）以只读符号链接指向源目录以节省拷贝）。统一包裹 `flock /tmp/issue36-gradle.lock`，Gradle 参数精确为：

```text
./gradlew --no-daemon --max-workers=2 --no-parallel --offline --no-build-cache --rerun-tasks   -Dkotlin.incremental=false -Dkotlin.compiler.execution.strategy=in-process   :app:testDebugUnitTest [:app:lintDebug]     # 无 -I、无 -P、无 --tests 过滤
```

- **防缓存与临时目录措施**：必须加 `--no-build-cache`（本机实测过全局构建缓存会把已删测试类的旧 `.class` 恢复进测试运行时导致假失败）；9 次 Gradle 运行日志中 `FROM-CACHE` 计数均为 **0**。因宿主根文件系统 `/`（含 `/tmp`）曾 99% 满，所有副本与构建输出放在 `/home`，同时设 `TMPDIR` 与 `JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=/home/yangtim/rw-freeze-tmp/tmp"` 使 Gradle/JVM/Robolectric 临时目录也落在 `/home`。
- **计数与核验口径**：每个场景都是全新副本（不存在上一轮残留 XML）；测试数汇总自 `build/test-results/testDebugUnitTest/TEST-*.xml`，除核对总数等于 `N_base - 期望减少数` 外，还逐类比对「保留测试类的集合与每类测试数 == baseline 减去已删测试类」（`perClassExactMatch` 全为 `true`）。每个 profile 在 `--apply` 后（Gradle 前）和 Gradle 跑完后各执行一次 `--check-removed` 均 PASS；矩阵结束后又用主仓**最终版 `manifest.json`** 对 8 个落盘目录再跑一遍 `--check-removed` 全部 PASS，且 8 个 `removalProfiles` 与矩阵快照逐字节相等。

| 场景 | Gradle 任务 | 实测测试数（类数与公式） | 失败/错误/跳过 | Lint | 清单与缓存核验 |
| --- | --- | --- | --- | --- | --- |
| `baseline`（上一轮 376 历史冻结基线，非当前 408） | `testDebugUnitTest lintDebug` | **376**（40 类，历史公式基准 `N_base`） | 0/0/0 | 0 errors, 0 fatal, 16 warnings | 源码 `--check` PASS；FROM-CACHE 0 |
| `remove_problem_1_only` | `testDebugUnitTest` | **371**（39 类，`N_base - 5`） | 0/0/0 | 未跑 | apply 0 + 前后 `--check-removed` PASS；FROM-CACHE 0 |
| `remove_problem_3_only` | `testDebugUnitTest` | **371**（39 类，`N_base - 5`） | 0/0/0 | 未跑 | 同上 |
| `remove_problem_1_then_3` | `testDebugUnitTest` | **371**（39 类，`N_base - 5`） | 0/0/0 | 未跑 | 同上 |
| `remove_problem_3_then_1` | `testDebugUnitTest` | **371**（39 类，`N_base - 5`） | 0/0/0 | 未跑 | 同上 |
| `remove_problem_2_local_fake_only` | `testDebugUnitTest` | **366**（39 类，`N_base - 10`） | 0/0/0 | 未跑 | 同上 |
| `remove_problem_2_entirely` | `testDebugUnitTest` | **359**（38 类，`N_base - 17`） | 0/0/0 | 未跑 | 同上 |
| `remove_problem_5_only` | `testDebugUnitTest lintDebug` | **291**（36 类，`N_base - 85`） | 0/0/0 | 0 errors, 0 fatal, 16 warnings | apply 0 + 前后 `--check-removed` PASS；FROM-CACHE 0 |
| `remove_all_5_steps` | `testDebugUnitTest lintDebug` | **269**（33 类，`N_base - 107` = 纯 `app/src/test`） | 0/0/0 | 0 errors, 0 fatal, 16 warnings | 同上 |

- **1/3 顺序交换一致性**：`remove_problem_1_then_3` 与 `remove_problem_3_then_1` 在 `--apply` 后整目录全部文件递归 SHA-256 **完全相等**（diff 0 文件）；跑完 Gradle 后排除 `build`/`.gradle` 运行产物再比，160 个源文件 SHA-256 仍 **100% 相等**。
- **原子预检负例（最终清单）**：在 `/home` 隔离副本中对最终 `manifest.json` 的 `remove_all_5_steps` **最后一个操作（op#23/共 24 个操作）**的 `old` 锚点故意篡改后执行 `--apply`（`--manifest` 指向篡改副本），脚本返回退出码 **`2`** 并输出 `APPLY FAILED (no files modified): op#23 ... expected old count==1, got 0 in README.md`；副本内 **2878 个文件**前后 SHA-256 逐一比对 **100% 相等（0 文件被改动）**。
- **整拆磁盘零残留实测**：`remove_all_5_steps` 落盘并跑完测试/lint 后，副本内 `upstream-compat/` 目录不存在，`README.md`、`android/app/build.gradle.kts`、`MainActivity.kt`、`KimiService.kt`、`RemoteControlActivity.kt` 五处连**不区分大小写的 `upstream` 子串都为 0**，`UpstreamCompat`/`WorkspaceTrustCompat`/`revokePendingWorkspace`/`EXTRA_PENDING_ONLY_REVOKE` 等符号均为 0。与当时冻结基线提交 `2830de7` 不逐字节一致属预期（保留 App 自有 P0/P1/wakelock/staging/更新缓存等修复及内联 `engineUiReady`）。
- 证据归档路径：汇总 `/home/yangtim/rw-freeze-matrix-evidence/matrix-summary.json`、各场景日志与 XML `/home/yangtim/rw-freeze-matrix-evidence/<scenario>/`（含 `gradle.log`、`apply.log`、前后 `check-removed*.log`、`per-class.json`）、负例 JSON `/home/yangtim/rw-freeze-matrix-evidence/atomic-negative-final.json`。矩阵结束后各副本的 `android/app/build` 已删除以节省磁盘。

### 4. 专项验证脚本与真引擎 A/B

> 独立只读顾问复审后的安全加固（问题 5 引擎退出存活闸门且不跳过原循环尾清理/重启、按目录路径派生幂等键、含响应体分块循环的 8s 总预算、`workspace_id` 拒 `.`/`..`、硬拒绝文件系统根目录 `/`、官方链接 `mView`/`mId`/`mTab` 白名单透传、TXT 严格 UTF-8 与首次勾选快照绑定/原序合并/跨页 prune、ZIP 选择时快照绑定、设置返回脚本原生超时与 JS 同源 deadline 副作用自查、设置脚本结果全字符串脱敏与 token 清理硬检查）落地后，以下验证均已对最终代码重跑通过；问题 1 键盘护栏在真机「模拟键盘候选」联调中按实测证据去掉了组合态放行与 30ms 宽限期并同步更新了回归测试，`keyboard_swipe_verify.cjs` 已在最终代码上重跑 PASS。

- `keyboard_swipe_verify.cjs`（问题 1，已在最终代码重跑 PASS）在 `--enable-spatial-navigation` 下复现无护栏焦点逃逸；验证连发/越界钳制、Shift 扩选、修饰键、**无组合静音状态（即使 IME 漏发 `compositionend` 且目标节点脱离 DOM 也不会卡住护栏）**，以及 **CDP `Input.imeSetComposition` 真组合态回归 A–E**：A 30 右（`compositionend=0`/`focusout=0`，随后 `insertText('你好')` 精确得 `abcdefghij你好`、全程仅 1 次 `compositionend`）、B `insertText` 上屏后立即 20 右（精确 `abcdefghij你好`）、C 组合中 20 左（文本保持、`compositionend=0`/`focusout=0`）、D 组合串内 `selectionStart=2` 左 3 次后 `insertText('CD')` 再 20 右（精确 `abcdefghijCD`、后续文本不变）、E 预编辑选区 `[0,3)` 3 右后 `insertText('你好')`（精确 `abcdefghij你好`）；无护栏对照同样逃逸到按钮。复杂 ProseMirror 文档与原生的正反向光标轨迹 0 差异（含跨段落 1 步跨过、字素簇不拆分、SPA `pushState` 后护栏仍有效）；脚本清理项（端口关闭、`server.token` 先删、临时 HOME 删除、进程退出码）全过。
- `desktop_settings_verify.cjs`（问题 3）在真实 KCC 2.11.0 引擎验证 `RESULT: PASS (10/10 checks)`（含只关 `.m-pref-sheet` 不动其他底部弹层草稿的 `6b` 检查，以及 **已过期 back deadline 返回 `''` 且不关闭设置/无 Esc 副作用、未过期 deadline 正常 `close-settings`**），引擎 stdout/stderr 丢弃不落盘、`results.json` 所有字符串经 `redact` 二次脱敏，token 不落 `results.json` 与 stdout/stderr，端口关闭与 `server.token` 已删除同为一项硬性检查（任一失败则整体验收失败）。
- **纯文本入站与 TXT 打包回归**（自有功能，不进 `upstream-compat` 拆除范围）：`TextPackageTest`（11 项纯 JVM）+ `TextStagingIssue36Test`（15 项 Robolectric）+ `ChatArchiveIssue36Test`（公开确定性 2 项，私有样本方法已拆至仓外 opt-in 类）覆盖单段原样 UTF-8 字节、多段空行拼接、非法 UTF-8 原子拒绝、`files/` 直传（URI 形状不变）与 `texts/` 成品包 Provider 边界；加固后覆盖：mtime 倒序与分享顺序相反时仍按持久化 `position` 的原始顺序（`正文→A→B`）合并；picker 渲染后点击前同名替换拒绝交付并提示重选；`TextPackage.create` 与 `ChatArchive.create` 均绑定调用方传入的首次勾选 `expectedSnapshots`（读取前/中/后与 rename 前复核 size/mtime/`fileKey` inode，ZIP 还核对实际拷贝字节数等于快照 size），即使同名替换保持相同 size 与 mtime 也因 inode 变化拒绝且不留半成品；**跨页面重绘**以 `StagingSelection` 首次勾选快照逐项 `prune`，旧 A 被同名重导后再进 B 详情不会被新页面快照认领进勾选，重绘刷新前先 `dismissSheet()` 不叠旧弹窗；**整组打包完整性单一口径**：`packable`/`textPackable`/`canPack`/`canPackText`/`packages()`/`textPackages()` 只包含 `completeBatch`（`batchSize` 非空且等于现存成员数，仅 `complete=true` 导入会写 `batchSize`）且成员数 >1 的组，残缺批次、导入不完整批次与无 `batchSize` 旧非微信批次一律只提供符合 `accept` 的散件，单选详情整组按钮也走同一过滤；散件直传前再强制 `matchesAccept`（worker 散件分支同样 `require`），ZIP-only 输入框绝不会收到残缺微信组的 `.txt`/`.jpg` 散件；过期临时文件只清实际 UUID 规则的 `.packing-<uuid>.tmp`；删除正文时 `StagingGroups.forget` 只针对「本次被删条目含正文」的批次把剩余成员私有索引标题改写为「分享文件」（原本无正文的文件组删掉普通附件仍保留原 `subject` 主题）；`StagingTooLargeException` 在界面提示具体容量上限。**已披露残余**：散件直传 `files/` URI 形状保持与 HEAD 一致，身份快照核验截至选择器交付回调，若文件在 WebView 随后延迟打开该私有 URI 前再次被替换，Provider 仍按路径打开当时文件（中转站位于 App 私有 `filesDir/staging`，其他 App 无权限写入，选择器面板为模态且新分享只编号新增、不覆盖旧名）。
- **问题 5 真引擎闭环**（脚本实测记录见 `WORKSPACE-TRUST.md`）：真实 KCC 2.11.0 + 编译后的 `WorkspaceTrustCompat` 完成登记与官方信任落盘、会话 `cwd` 绑定、幂等与重启持久化；手机 UA Chromium A/B 对照确认：无补丁时新会话 chip 为「添加项目」、手动加目录后 `/trust=false` 且「信任此项目」面板遮挡输入框；打补丁后直接选中「默认工作目录 / 本地」、`/trust=true`、无信任/选目录弹窗、`.ProseMirror` 正常键入草稿。
- 微信 12 个真实导出包回放（详见交付说明）：`type="message"` 865→867（净 +2），新增 `body_missing` 共 3 条（2 个位置），10 个非目标包 `messages.jsonl` 原始字节完全相等，`original.txt` 与 `attachments/` 不变。`runtime/` 源码本轮未改，收尾时重新实测：P1-1 已将 OAuth 护栏核心 `track`/`drain` 锚点与诊断 `RESPONSE`/`GRANT_HELPER` 锚点解耦（`patchBundle` 返回 `{source, diagnostics}`；状态 `guard_enabled` / `guard_enabled_no_diag` / `unsupported_engine` fail-open 并在原生 UI 红横幅告警）。冻结工作树实测 `node --test runtime/tests/oauth-guard.test.mjs`：带 `KIMBOX_TEST_BUNDLES`（KCC 2.11.0 `main.mjs`）**8 过 / 0 败**、不带 bundle **7 过 / 0 败**；`bash runtime/tests/run-hook-tests.sh` **127 过 / 0 败 / 0 跳过**。

#### `.cjs` 一键运行与依赖锁定（人工 Chromium / KCC 分层，不进默认无头 CI）

`tests/package.json` 与 `tests/package-lock.json` 精确锁定 `playwright-core@1.66.1`（lockfileVersion 3，含完整 integrity），`tests/run-verify.cjs` 提供环境预检与一键运行入口。**分层边界**：无头默认 CI 门禁跑 `testDebugUnitTest`（含 `app/src/test` 的全部测试，以及本目录 `tests/` 下挂入 test sourceSet 的纯 JVM 测试与上游兼容 Robolectric 测试）、OAuth Node 测试、deb 钩子测试与 `lintDebug`；下面两个 `.cjs` 依赖真实 Chrome/Chromium 与可运行的 Kimi Code 引擎（已验证基线 **KCC 2.11.0**，其他版本预检只告警不硬拦，结果由脚本行为断言判定），属于**本地/人工验证层**，不进默认 push CI 门禁。

```bash
cd upstream-compat/tests
npm ci                           # 严格按 lockfile 安装 playwright-core 1.66.1（不会改动 lockfile）
npm run preflight                # 环境预检：Node>=20 / playwright-core 版本 / Chrome / 4 个护栏 JS / kimi CLI 与版本

npm run verify:desktop-settings  # 问题 3：自起隔离临时 HOME + 非 17234 loopback 端口的 KCC 实例，跑 10 项检查后自清理
npm run verify:keyboard          # 问题 1：不指定 ENGINE_BASE 时自动拉起隔离临时 KCC 跑完整回归，结束校验端口与 token 清理
npm run verify:all               # 预检通过后依次运行 desktop-settings 与 keyboard（均为自起隔离实例）

# keyboard 也可挂载你自己预先启动的“隔离”引擎（两变量必须同时提供；严格校验 loopback 且拒绝 17234）：
ENGINE_BASE=http://127.0.0.1:<port> \
TOKEN_FILE=<隔离HOME>/.kimi-code/server.token \
npm run verify:keyboard
```

- **可选环境变量**：`KIMI_BIN`（`kimi` CLI 二进制或 `main.mjs` 路径，默认取 `PATH` 上的 `kimi`）；`CHROME_BIN`（默认 `/usr/bin/google-chrome`）；`PLAYWRIGHT_CORE`（默认本目录 `node_modules/playwright-core`，runner 会自动以绝对路径传给两个 `.cjs`）；`SETTINGS_VERIFY_DIR`（desktop 脚本临时目录父路径）与 `KEYBOARD_VERIFY_DIR`（runner 自起键盘测试实例的临时目录父路径，默认均在系统临时目录下且拒绝仓库内路径）。
- **安全与清理硬检查**：runner 与脚本只连 `127.0.0.1` loopback，runner 对 `ENGINE_BASE` 硬拒端口 `17234`（防误连本机生产引擎）且拒绝 URL 内嵌凭据；自起引擎使用全新 `mkdtemp` HOME 并关闭模型目录联网刷新，stdout/stderr 丢弃不落盘；结束只关闭本进程拉起的进程组，显式删除 `server.token` 并验证端口已关闭（任一不满足整趟判失败）。本地 `npm ci` 生成的 `node_modules/` 已被仓库根 `.gitignore` 忽略，不应提交。
- **私有现场数据回放（显式 opt-in，绝不入库也不进默认 CI）**：默认 `testDebugUnitTest` 全公开确定性、0 skipped。仓外私有入口仅通过 `work/integration.gradle` 显式运行：`RealWeChat12VerifyTest`（12 个真实微信导出包回放，默认挂载本机路径，可用 `-Dkimipocket.wechat12.dir=<attachments目录>` 与 `-Dkimipocket.wechat12.outDir=<输出目录>` 覆盖，找不到 12 个 zip 直接断言失败）；`ChatArchivePrivateSamplesVerifyTest`（本地私有样本非空消息不变回放，需 `-Dkimipocket.extraSamplesDir=<zip文件或目录，多个用路径分隔符分隔>` 显式挂载，未挂载直接断言失败）。两者均绝不放进 git。
**仍需真机补测（本机模拟/Chromium 不能替代的部分）**：

1. 微信输入法**真手指在键盘面板上物理左右滑动**的原始手势轨迹与松手后文本内残余位移体感（测试机 `10.0.0.211` 已装机并用 `input keyevent` 注入键事件序列实测了按键通道与模拟键盘候选窗行为，但 shell 注入不等同于手指在屏幕上的物理滑动速度曲线；且 IME 内部 Binder `sendKeyEvent` 调用栈未抓包，仅按结果确认）。
2. 真机外接实体蓝牙/USB 键盘打字候选翻页（本机通过输入法模拟键盘候选窗验证了 IME 内部消费方向键 0 条进 DOM；实体键盘硬件扫描码组合未配真键盘实测），以及 `Selection.modify` 混合 RTL 文本视觉方向。
3. 真机 `RemoteControlActivity` 独立 WebView profile 内的云端登录态、目标设备真实隧道连接、`‹` 返回体验（上游 #6959 作者也注明未验证两台真实主机云端登录态端到端隧道）。
4. 真机 `MainActivity` 官方 `SettingsDialog` 已实测单次系统返回由设置返回桥在 600ms 内自行消费关闭（无 `back: closed web overlay` 兜底日志、不退出 Activity）；未真机连续操作「未保存确认子框 → 脏设置 → 原生底部设置面板」三层连续返回链（该链路的子框 Esc 与 `requestClose` 行为已在真引擎 Chromium `desktop_settings_verify.cjs` 第 4 项通过）。`RemoteControlActivity` 不接问题 3 返回桥，其原生返回键连续行为未专项真机测。
5. 问题 5 真机已在登录态覆盖安装下验证默认 `workspace` 选中与 `trusted=true`（未在真机切换/取消信任 `/untrust` 用户目录做破坏性测试，也未真机向模型发送付费消息）；新装无 `wd_` 记录的全新设备首启自动建 `managed` 目录流程在隔离真引擎 live 测试通过（测试机为老用户已有 implicit 目录复用路径 `created=false`）。`minSdk 26/27`（Android 8.x）设备切换 `ACTION_VIEW` 外部浏览器回退未真机实测。
