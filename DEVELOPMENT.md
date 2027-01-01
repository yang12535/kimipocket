# 口袋 Kimi 开发指南

[首页](README.md) · [构建](#构建) · [架构](#架构) · [安全](#安全) · [遥测与网络外联](#遥测与网络外联) · [升级与数据保留](#升级与数据保留) · [发版约定](#发版约定)

## 构建

在仓库根目录执行以下命令。需要 JDK 17、Android SDK 35 和与源码版本匹配的运行时包。

```bash
./fetch-assets.sh
cd android
./gradlew assembleDebug
```

产物位于 `android/app/build/outputs/apk/debug/`。下载脚本从已发布版本获取运行时包。未发布分支请先将匹配的 `runtime.pkg` 和 `kimihome.pkg` 放到 `android/app/src/main/assets/`，在仓库根目录执行 `bash runtime/verify-assets.sh` 校验，然后从上面的 `cd android` 开始。

### 1. 运行时包（可选——也可以直接下载）

不想从头做运行时，推荐直接运行 `./fetch-assets.sh [版本号]`（默认取 `versionName`；可设 `GITHUB_TOKEN` 避免未认证 API 限额）。**默认模式绝不修改可信清单**：下载包既要匹配 Release 自带的 `.sha256`/`SHA256SUMS`（且二者一致、无 CRLF/同名冲突），其 SHA-256 还必须等于已跟踪的 `runtime/runtime.sha256` 中对应条目；两包都通过后才成对替换到 `android/app/src/main/assets/`（中途失败自动回滚并保留恢复备份）。拉旧 tag 或不配套 Release 会失败退出并保留旧包与旧清单（防止被下载对象“自证”改写信任根）。只有正式发布准备新运行时、已先把源码 `versionName` 改为对应版本并核对 `RUNTIME_VERSION`/`SEED_VERSION` 后，才显式执行 `./fetch-assets.sh --update-manifest [版本号]`（强制校验 tag 与 `versionName` 一致，更新两份清单并打印 `git diff` 提醒）。也可手动放置两个 `.pkg`，确保与 `runtime/runtime.sha256` 一致。

**运行时构建输入与可复现边界（P2-6）**：`runtime/build-input-snapshot.json` 记录了当前 `runtime.pkg` 实际装入的 81 个 apt 包精确版本/架构、npm 包根版本清单与 `@moonshot-ai/kimi-code` 官方 tarball 实测 SHA-256/SHA-512 SRI。日常核对无需下载 tarball：`python3 -B runtime/generate-build-input-snapshot.py --check`（本地有 `runtime.pkg` 时逐项比对，无 `runtime.pkg` 时核对入库快照内部一致性；未传 tarball 时绝不把已核实的 `kimi_code_tarball` 抹成 `null`）。若要从零实测 tarball 哈希，先按快照 JSON 里 `npm.kimi_code_tarball.tarball_url` 下载（`curl -fLO <tarball_url>`），用 `sha256sum` 对照 JSON 中的 `sha256` 后加 `--kimi-npm-tarball ./kimi-code-2.11.0.tgz --check` 核对。**限制如实说明**：Termux apt 源是滚动镜像（未按日期快照冻结），`add-pkg-manager.sh` 每次拉实时 `Packages.gz`，且手机端重跑制作流程不承诺产出逐字节相同的 `runtime.pkg`；快照锁定的是「已装版本」而非不可变镜像源。下次真正升级 `RUNTIME_VERSION` 重抽运行时，`extract-phone-runtime.sh` 已改为只过滤 html/changelog 等大文档而保留 `/share/doc/` 下的 `copyright`/`LICENSE`/`COPYING`/`NOTICE` 等许可文件（本次未重打 `runtime.pkg`、未改 `RUNTIME_VERSION`）。

<details>
<summary>从零制作（需要一台已跑通 kimi-code 的 Termux 手机 + ssh 访问）</summary>

```bash
cd runtime
#   1) ssh 到手机执行 extract-phone-runtime.sh > phone-runtime.tar.gz
#      （同时从手机 scp 回 dpkg-meta.tar.gz 解到 phone-dpkg-info/）
#   2) python3 patch_runtime.py        # 解包 → 补丁 com.termux→com.kimbox → staging-final/usr
#   3) ./add-pkg-manager.sh            # 从清华源抽 apt/dpkg/keyring 等 21 个包合并进 staging-final
#                                       # + 安装 deb 重写钩子（hooks/ → staging-final/usr/libexec/）
#   4) ./merge-phone-dpkg-info.sh      # 合并手机 dpkg 元数据，补齐 .list/.md5sums/.conffiles
#                                       # （md5sums 基于重写后的 staging 实算，dpkg -V 干净）
#   5) ./pre-tar-check.sh              # 前置校验：钩子、apt 配置、包清单齐全才放行
#   6) tar --numeric-owner --owner=0 --group=0 -czf runtime.pkg -C staging-final usr
#   7) 制作 kimihome.pkg（tar czf，内容是一个 .kimi-code/ 目录：
#      config.toml 选默认模型、region 标记；不要放任何 token/凭据）
cp runtime.pkg kimihome.pkg ../android/app/src/main/assets/
```

</details>

**只升级引擎**（v0.3.0 起的做法，不用重新从手机抽运行时）：解开上一版 `runtime.pkg`，只替换 `usr/lib/node_modules/@moonshot-ai/kimi-code/`（PC 上 `npm i -g --prefix <临时目录> --omit=optional @moonshot-ai/kimi-code@<版本>` 装出来的整个目录，删掉 `node_modules/@mariozechner` 和 `native/darwin`、`native/win32`），钩子有改动就把 `hooks/usr/libexec/*` 一并覆盖进去，跑一遍 `pre-tar-check.sh`，再按上面第 6 步打包。打包后核对：除引擎目录外的文件列表和权限应与旧包逐一相同。kimi-code 是纯 JS，不含 `com.termux` 路径，不需要过 `patch_runtime.py`。**版本白名单约束**：当前仅验证 **KCC 2.11.0**（OAuth 护栏核心锚点、`session.activity` 通知协议、前端私有 DOM/Vue 兼容注入均按它适配）；换其他版本前必须用 `KIMBOX_TEST_BUNDLES=<main.mjs 路径> node --test runtime/tests/oauth-guard.test.mjs` 实测护栏锚点与真实退出换发测试通过，否则可能出现 `unsupported_engine` 护栏失效或任务通知静默失效。

### 2. APK

```bash
cd android
echo "sdk.dir=$ANDROID_HOME" > local.properties

# 开发自测（debug 签名）
./gradlew assembleDebug     # 产物: app/build/outputs/apk/debug/app-debug.apk

# 发布（release 签名）：先准备签名配置
keytool -genkeypair -keystore release.keystore -alias kimipocket \
  -keyalg RSA -keysize 2048 -validity 10950
cat > signing.properties <<EOF
storeFile=release.keystore
storePassword=...
keyAlias=kimipocket
keyPassword=...
EOF
./gradlew assembleRelease   # 产物: app/build/outputs/apk/release/app-release.apk
```

**release 运行时资产强校验与未签名产物边界（P2-6）**：
- `assembleRelease` 只挂 `preReleaseBuild` 门禁调用 `runtime/verify-assets.sh`，校验 `runtime.pkg` 与 `kimihome.pkg` 存在且 SHA-256 匹配已跟踪的 `runtime/runtime.sha256`（按文件名解析）。干净源码缺包或哈希不符会直接失败并打印 `./fetch-assets.sh` 指引，**不会悄悄打出缺运行时的壳 APK**；`testDebugUnitTest` 与 `lintDebug` 不依赖 `.pkg` 资产、不受此门禁影响。
- `RuntimeInstaller` 升级顺序为 **先查剩余空间 → 再校验 `runtime.pkg` SHA-256（单次哈希读取）→ 最后才退役旧 `usr/`**，低空间或坏哈希包不会先删掉现有运行环境；`kimihome.pkg` 整包解压与 `ensureAgentsMd` 读取种子前也会各自按打进 assets 的 `runtime.sha256` 校验一次。`assets/runtime.sha256` 是 `runtime/runtime.sha256` 的字节级同步副本（默认 fetch 不改清单，仅 `--update-manifest` 同步更新两份清单），由 `verify-assets.sh`（`cmp -s`）与 Robolectric 单测（`assertArrayEquals` 直接比对仓库文件与 assets 字节）强制核对一致，防手改漏同步。
- 未配置 `signing.properties` 时 Gradle 生成的是 `app-release-unsigned.apk`（**未签名，不可当正式 release 分发**，正式包必须配签名后产出 `app-release.apk` 并核对证书指纹）。仅用于验证纯原生代码、明确不需要可运行 APK 的拆除回放任务，可显式传 `-PallowMissingRuntimeAssets=true`（只放行**缺失**的 `.pkg`，已存在但哈希错误的包仍硬拒，且打印醒目警告）；若回放要验证真实完整 `assembleRelease`（如 `upstream-compat` 拆除矩阵），优先把本地真实 `runtime.pkg`/`kimihome.pkg` 拷入回放副本 `assets/` 后正常打包。注意 `~/.gradle/gradle.properties` 或 `ORG_GRADLE_PROJECT_allowMissingRuntimeAssets` 也可全局注入该开关，用后请确认未遗留。

`release.keystore` / `signing.properties` 已在 .gitignore 中，不会进库。

> [!WARNING]
> **升级安装要求签名一致**——换签名后旧用户必须卸载重装（数据会丢），正式发布后请固定使用同一 keystore。

## 架构

```text
APK
├── assets/runtime.pkg       # gzip tar：从真实跑通的 Termux 环境抽取的最小运行时
│                            #   (node + npm + bash/coreutils/git + kimi-code 2.11.0)
│                            #   + apt/dpkg 包管理器（清华源，81 个包）
├── assets/kimihome.pkg      # 初始 ~/.kimi-code（config.toml + region + 记忆模块提示词
│                            #   AGENTS.md + kimipocket-update skill，无凭据）
└── Kotlin App (无 androidx)
    ├── KimiService          # 前台服务：解压 runtime → 起 kimi web(127.0.0.1:17234)
    │                        #   + 变砖自愈（检测到运行时被破坏自动重解压，不动登录态）
    ├── RuntimeInstaller     # .pkg 解压器（符号链接/可执行位保留，路径逃逸防护）
    ├── MainActivity         # WebView 壳 + 首次部署进度 + 文件选择器/系统相机
    ├── TerminalActivity     # 原生本机终端
    ├── RemoteControlActivity # RC 远程控制入口
    ├── ShareReceiveActivity # 接收系统分享，原子写入 files/staging
    ├── StagingProvider      # 中转站文件的只读 content:// 出口
    └── BootReceiver         # 开机自启（尽力而为）

upstream-compat/             # 替上游 KCC 打的临时兼容补丁独立目录（键盘滑光标护栏、
                             #   本地假设备切换与官方 code-rc 链接进内置远控、手机叠层完整设置、
                             #   可撤销的默认工作区自动信任）。官方修复后按 upstream-compat/README.md 拆除
```

## 技术

- **上游兼容补丁隔离**：替上游官方问题临时补的兼容代码独立放在 `upstream-compat/`，原生代码只留薄挂点，统一门面 `UpstreamCompat`，拆除条件、可机读清单 `upstream-compat/manifest.json`、原子预检脚本 `upstream-compat/tests/verify_manifest.py` 与原样恢复步骤见 [`upstream-compat/README.md`](upstream-compat/README.md)。当前包含：① 输入法左右滑光标防焦点逃逸护栏（`MainActivity` 与 `RemoteControlActivity` 均生效）；② 本机手机页 `/devices/<id>` 假切换与官方 `code-rc` 设备链接拦截进内置 `RemoteControlActivity`（独立 `remote-control` profile，含离线 Toast 与立即重试；其中本地假路径拦截为临时补丁，官方链接进内置远控属可选长期产品集成）；③ 原生设置首页的「官方完整设置」入口，在手机页内叠层打开官方 `SettingsDialog`；④ 引擎就绪后、WebView 加载前经官方 REST 登记 App 默认 `workspace/` 工作区并自动信任（只信任该目录，不改全局 `workspace.requireTrust`、不设 `KIMI_CODE_TRUST_WORKSPACE`；持久化尊重用户撤销 opt-out，支持设置页开关/恢复/撤销与首次一次性提示）。
- **原生设置信息层级**：设置首页提供外观、远程控制、文件中转站、本机终端、刷新页面、任务通知、手机存储和检查更新。供应商与模型从官方设置管理，保留原生编辑器代码，隐藏独立入口。「高级设置」收纳重启引擎、发送使用遥测、自动信任默认工作区、环境迁移与备份、导出文件和 OAuth 续期护栏。

- **运行时来源**：不是从官方 bootstrap 闭门组装，而是从一台已验证能跑 kimi-code 的 Termux 手机上按 dpkg 依赖闭包抽取（`runtime/extract-phone-runtime.sh`；当前 `staging-final/usr` 内 dpkg `install ok installed` 为 **81 个包**、`usr/` 解压后 `du` 实测约 **255 MB**，旧文案「60 个包，233MB」是早期快照口径）。
- **Prefix 补丁**：Termux 二进制硬编码 `/data/data/com.termux/...`。本应用包名 `com.kimbox`（与 `com.termux` 同为 10 字符），对全部文件做等长字节替换（`runtime/patch_runtime.py`），无需重新编译任何 Termux 包。
- **termux-exec**：启动引擎时必须 `LD_PRELOAD=$PREFIX/lib/libtermux-exec.so`，否则 `#!/usr/bin/env node` 之类的 shebang 在 Android 上无法执行。
- **包管理器**：内置 apt/dpkg（清华镜像源），App 内可 `pkg install <包>` 装软件。deb 内的路径硬编码 `com.termux`，由 `DPkg::Pre-Install-Pkgs` 钩子（`usr/libexec/kimbox-deb-rewrite`）在 dpkg 解包前等长重写为 `com.kimbox`——apt 下载时已按签名索引校验 deb 哈希，重写发生在校验之后，不破坏安全模型。首次 `pkg upgrade` 会刷新全部 81 个包（打包时点与源有几天版本差），属正常现象。
- **变砖自愈**：agent 有能力改坏自家运行时（比如手工下载 Termux bootstrap 覆盖系统库——真实发生过，见 [issue #1](https://github.com/yang12535/kimipocket/issues/1)）。KimiService 在引擎退出后取本次进程新增的 8KB 日志尾做判定（`RuntimeHealPolicy`），必须同时满足：① 退出码非 0；② **连续 ≥2 次**启动后在 120 秒内非 0 失败；③ 命中原生链接器错误（`CANNOT LINK EXECUTABLE`/`cannot locate symbol`），或命中**栈帧/`requireStack` 落在 `@moonshot-ai/kimi-code` 包目录内**的模块缺失错误（工作区用户脚本 `import` 缺包不会触发）。满足后先检查空间和资产哈希，再备份完整旧树。新树的 Node 执行权限与必需库检查通过且版本写入成功后才清理备份，失败则尝试回滚。中断后普通启动若恢复了可用的同版本备份，直接复用并保留用户包。自愈不重置 `home/` 登录态；每次引擎启动/重启周期最多自愈一次（手动「重启引擎」开启新周期），防死循环。**代价明示**：重建 `usr/` 会重置直接装进 `$PREFIX` 的用户自装 apt/pkg 包（预装运行时和 `$HOME/usr` 持久环境不变）；自愈重解压前除写 `files/logs/self-heal-packages.txt`（root/调试可读）外，还会自动生成差量备份归档并在有自装包时通过「环境迁移与备份」小红点提示普通用户查看和复制 Agent 迁移提示词（用户改在 `$HOME/usr` 里的工具不受影响）。历史破坏性测试：删掉 `libcrypto.so.3` 后可自动恢复（当时为单次触发旧规则，现为连续 2 次确认）。
- **targetSdk 28**：规避 Android 10+ 对应用私有目录 exec 的限制（与 Termux 同策略；纯侧载分发，不受 Play targetSdk 要求约束）。这是明确的平台取舍与长期维护债：系统会按旧 targetSdk 兼容行为运行本 App，新平台能力/权限模型升级不能白拿，且 `MANAGE_EXTERNAL_STORAGE` 等权限仍受各 ROM 限制——故刻意不升 targetSdk，也不引 androidx/Material。
- **登录**：不烘凭据。kimi web 未登录时内置设备码页面（去登录/复制链接/设备码），授权方在任意设备打开链接、输入设备码完成授权，手机端自动轮询完成。
- **OAuth 续期保护**：前台 Web 引擎退出时，先等待正在进行的续期及凭据保存（最多 105 秒）；关闭模型目录启动/定时后台刷新，保留对话与账号信息读取时的按需续期。应用私有日志只记录刷新 HTTP 状态、受限错误码及退出等待结果，不记录 token。系统强杀、断电或服务端撤销凭据仍可能要求重新登录。
  - **锚点分级与 `unsupported_engine` 告警**：`track`/`drain` 核心保护只依赖 `REFRESH`/`SHUTDOWN`/`REFRESH_FUNCTION` 三个核心锚点唯一匹配；纯诊断用途的 `RESPONSE`/`GRANT_HELPER` 锚点失配不再拖垮核心保护，降级为 `guard_enabled_no_diag`（排空保护仍在，仅不注入 HTTP 状态观测）。若**核心锚点**失配（例如手动 npm 自升级到未验证的新引擎），钩子记 `unsupported_engine` 并**原样放行引擎（fail-open，不阻断可用性）**：App 会在顶部显示持续红色横幅，原生设置「高级设置 → OAuth 续期护栏」也会标红「未生效」，点开可看原因、最近 `[kimbox-oauth]` 日志与回退指引。自升级风险与回退见「升级与数据保留」。
- **工作目录**：`Android/data/com.kimbox/files/workspace`（外部应用私有目录）。注意 **Android 11+ 手机自带「文件」App 通常进不去 `Android/data`**，需用电脑 MTP/ADB 查看，或把文件放入 `~/exports` 后用 App 内「设置 → 高级设置 → 导出文件」导出到公共目录；`/sdcard` 是 FUSE 不支持直接 exec 二进制。
- **`HOME` 与凭据边界（同 UID 是关键）**：`HOME` 留在应用私有目录 `files/home`，`server.token`（0600）、OAuth 凭据文件都在私有目录。**对正常不同 UID 的非 root App**，Android 系统沙箱能挡住读取；但 **Agent 工具执行的 shell 与 App 同 UID**，天然能读 `server.token`、`~/.kimi-code` 下的 OAuth 凭据和 `config.toml` 里的明文 `api_key`。默认手动审批能拦一部分，一旦开启 `auto`/`yolo` 自动执行，一次提示注入就可能让 Agent 自行读走并外发凭据。**降低暴露建议**：不要在 `config.toml` 放高权限/不限额的第三方明文 `api_key`（优先官方订阅 OAuth，或单独建低权限限额 key）；非必要不开 `yolo`；怀疑泄露时及时到供应商后台轮换 key。
- **空闲唤醒锁释放与厂商杀后台边界**：不再在 `KimiService.onStartCommand` 无条件永久持有 `kimbox:engine` partial wakelock（实测 realme/OPlus OGuard 在息屏、未充电场景下对持续持锁约 300s 会触发 `reason=wakelock` 并走 Athena `o-kill(502)` 外部清除，前台服务不豁免）。现由单个 `EngineWakeLockController` 串行管理非引用计数锁，所有底层 `acquire` 都带超时上限：启动/显式重启有界保护（120s 上限）、自愈独立有界保护（180s 上限）；崩溃退避、5 次崩溃熔断放弃重启、引擎进程退出即释放运行期持有。通知链路独立维护活跃主 turn 集合（`activity=turn` 或兼容 `main_turn_active=true` 为活跃，`idle`/`background`/`main_turn_active=false`/`archived=true`/`change=archived` 清除，独立于有 512 条淘汰的通知历史），任一活跃即持锁、最后一个结束进入约 45s grace（期间重新活跃取消 grace）；首份全 idle 完整 REST 快照到达后启动保护立即收敛释放（`total > items` 分页不全时不把未知会话当全 idle，进入有界 45s 宽限后释放）；WS 断线时活跃持锁最多保留约 45s 断线宽限，超时未确认即释放，重连后再经 WS 事件与 REST 快照评估；服务销毁时主锁立即释放，销毁期 OAuth 凭据保存等待另用独立关闭锁（Android 超时 115s，覆盖最多 110s 进程等待）并在子进程退出/超时后 `finally` 释放。
  - **重连与多线程一致性约束**：断线前的旧活跃集合在 WS 重连后先视为「未确认」，只给一次有界重连对账宽限（默认与断线宽限同为约 45s，重复 `onOpen`/回调不后推，客户端对失败 REST 另有最多 3 次尝试的有限退避重试），须由重连后的新鲜 WS 会话事件或 REST 快照确认才转为持续活跃持锁。分页时只确认本页明确活跃且未被后续事件覆盖的任务，未出现在本页的旧任务仍受宽限限制。未确认的持锁到期释放，不会因持续 REST 500/超时/解析失败无限续期。客户端连接与活跃集合事件在状态锁内统一分配单调序号，锁外回调携带序号上下文，控制器丢弃迟到旧序号事件，避免跨线程乱序导致「客户端在线而控制器误判断线」或「旧 REST 集合晚到覆盖新 WS idle」；底层 OS `acquire` 超时取当前各持有窗口剩余时间的下界，进入断线/结束宽限时用更短超时收紧底层锁。
  - **取舍与未承诺项（如实说明）**：全 idle 释放后 CPU 可能进入休眠，外部新建 turn 或远端消息的及时处理时延会受 Doze/网络/系统调度影响（本 App 没有厂商推送通道，无法保证“息屏深度休眠 + 外部新任务毫秒级到达”同时成立）。活动 turn 期间持锁用于保障本轮模型回合与完成通知处理，但**单个息屏活跃 turn 持续超过 300 秒仍可能被 OGuard 按厂商策略杀死**；厂商统计窗口内多次短持锁是否累计命中阈值同样不作承诺。本修复只消除“70 个全 idle 会话仍永久持锁”的持续触发源，**不承诺绕过厂商 OGuard 策略**，也不使用 root 看门狗、系统设置篡改或白名单伪装规避。

### USB OTG 句柄交接（实验性）

- 「设置 → 高级设置 → 实验室」的 OTG 检测默认开启。仅在前台补查 USB Host 列表，插拔广播和返回前台时刷新。关闭时持久保存开关，取消授权请求、监听与轮询，关闭全部端点。系统授权与向 Agent 开放分开处理。每次连接都要在手机上选设备，即使 Android 已授过权。回调使用单次、不可变的 PendingIntent，按本次请求重新核实设备和 `hasPermission`。
- 引擎与终端的 `KIMBOX_OTG_DIR` 指向应用私有的 `files/otg`。每台已共享设备对应一个 `<vid>-<pid>-<随机值>.sock`，前两段是四位十六进制。连接 Unix 域流套接字后不发送请求，直接用 `recvmsg` 接收一个字节 `0x01` 和一个 `SOL_SOCKET/SCM_RIGHTS` 文件描述符。收到后即可关闭套接字，程序用完要释放接口并关闭描述符。多个连接得到同一已打开设备的副本，避免多个程序同时操作。
- 端点校验对端 UID，无网络监听、WebView 接口或程序化授权命令。停止共享、拔出设备、主 Activity 销毁时关闭端点。已交出的描述符无法靠关闭监听来收回。设备授权不按会话隔离，不写入持久配置。无驱动或 Linux 环境预配。

### 自动记忆整理（实验性）

- 设置默认关闭，存于独立 SharedPreferences。引擎就绪后由 `KimiService` 启动 `MemoryConsolidationController`，退出时关闭。开启后的第一次本地扫描只建立现有 session ID 基线。
- 计数只读 `files/home/.kimi-code/sessions/<workspace>/<session>/state.json`（兼容旧 `session-meta/state.json`），按 `updatedAt` 追踪每个会话版本，不做全量后台内容哈希；新空白会话等待 `lastPrompt` 后才入队。归档、子会话、带 `kimbox_role=memory_consolidation` 的整理会话排除。
- 状态原子写入 `filesDir/memory-consolidation/state.json`，不能放 cache 或记忆库。窗口按会话 ID 去重，同一会话只保留最新版本，达到 5 个不同会话就建立持久批次，一次只运行一个整理会话。批次固定来源 ID、版本和路径；整理期间源会话继续更新时，新版本另行排队，下一批提示词单列“整理过但后续又唤起更新的会话”。状态损坏时 fail-closed，不静默重置重放。
- 只有执行整理才调用本机 API：幂等登记并信任 `files/home/memory` 工作区，`POST /sessions` 使用 `agent_config.permission_mode=auto` 和稳定 `kimbox_batch_id`，再用固定 `prompt_id` 走 `PUT /sessions/{id}/prompts/{prompt_id}`。崩溃恢复先按 local `state.json.custom` 认领已经创建的整理会话；无论原状态是否已绑定会话，都要复核记录仍存在且未归档，已有 `lastPrompt` 时恢复“已提交”状态，避免引擎进程内去重表丢失后重复执行；绑定记录缺失或归档时结束该批。metadata 本身不是幂等键。所有控制器实例用进程级共享锁串行整个扫描/网络/落盘回合，旧实例关闭后不得用整份旧快照覆盖新实例状态。
- 创建或提交失败保留批次重试。只有整理 session 回到 idle 且带终态 outcome 才开放下一批；completed 且本批草稿已落盘才把批次版本标为已整理，缺草稿、failed/interrupted 将来源重新排队并延迟重试，不把失败当作永久跳过。整理中某来源版本变化时，skill 只跳过该来源并继续其余来源，新版本留给下一批。
- 已入选来源在启动前被删除、变成符号链接或越出 sessions 根目录时跳过该批并释放后续窗口，绝不反复空转或改读其它会话补齐。
- `memory-organizer` 是受种子升级保护的独立 skill。分批候选与来源写入 `agents/memory-organizer/drafts/`，稳定事实去重合并进 `MEMORY.md` 的独立自动区；写前重读并校验 SHA-256，冲突时保留草稿且不覆盖他人修改。不自动修改 `topics/`、不自动 commit。输入只允许本批 5 个带版本的 state/wire 路径。Auto 与 App 同 UID，提示词约束不等于安全沙箱。
- `memory-recall` 提供单独的只读查阅步骤。种子版本 14 为原厂 `AGENTS.md` 加入口，旧装机仅升级哈希已知的原厂文件。模型留空时，创建整理会话同时省略 `model` 和 `thinking`，防止引擎在默认模型尚未解析时拒绝请求。

### 远控设备名、命令草稿与插件

- `RemoteControlSheet` 在开启本机远控后触发 `RemoteDeviceNamer`，重开面板可重试。主进程只请求已确认的本机引擎端口，禁止代理和重定向。每次重试都复核引擎状态、私有 `device_id`、远控状态和设备列表，只为在线且空名或 `localhost` 的本机提交 `PATCH /api/v1/remote-control/devices/{id}`。无需打开远端网页或依赖其 Cookie。
- 恢复 `/` 草稿时复用编辑器的 Esc 关闭菜单。页面脚本不读写存储，覆盖本机与内置远控，验证命令和拆除条件见兼容补丁目录说明。
- 内置 Node 返回 `process.platform === "android"`。引擎和终端的 `kimi` 命令在启动时用 `--import` 加载 `kimbox-marketplace.mjs`，仅为 KCC 2.11.0 市场的展示、安装两处判定匹配 Linux 条目。不改变全局平台、客户端类别、会员校验或安装包摘要。升级验证可将 `KIMBOX_TEST_BUNDLES` 设为解包的 `dist/main.mjs` 路径，执行 `node --test runtime/tests/marketplace.test.mjs runtime/tests/oauth-guard.test.mjs`。

## 安全

- **引擎认证**：`kimi web` 只绑 `127.0.0.1`，并启用内置 bearer token 认证（首启自动生成 `~/.kimi-code/server.token`，0600）。App 读取 token 后经 URL fragment（`#token=...`）注入 WebView。fragment 不随 HTTP 请求发出，不进网络请求与服务端日志。App 在写入 `files/logs/kimi.log` 前会对已知 token 和启动 banner 做脱敏；原始凭据仍只保存在应用私有目录。分享诊断日志前仍应检查内容。
- **端口固定 17234**（被占用时退随机端口）：WebView 的 localStorage 按 scheme+host+port 隔离，固定端口保证引擎重启后 Web UI 的本地状态不丢。
- **就绪探测带指纹**：不是"端口能连上就放行"，而是要求 `GET /api/v1/healthz` 返回预期健康响应，避免误连占用端口的无关进程。
- **明文流量**：`networkSecurityConfig` 全局禁明文，仅放行 `127.0.0.1`/`localhost`。
- **WebView 收紧**：关闭 `file://`/`content://` 访问；站外链接一律交系统浏览器。
- **默认工作区自动信任与撤销（边界与开关明示）**：
  - 自动范围严格限定为 App 自带的唯一默认目录 `Android/data/com.kimbox/files/workspace`（优先 `getExternalFilesDir`，回退 `filesDir`）：拒绝根路径 `/`、跳过符号链接、只向 `127.0.0.1` 引擎端口发请求、不跟随重定向，不修改全局 `workspace.requireTrust`、不设置 `KIMI_CODE_TRUST_WORKSPACE`，也不需要 root。其他自加目录仍需在网页里手动信任。
  - 信任意味着什么：目录被信任后，KCC 会加载其中的项目级 `.mcp.json`、`.kimi-code/mcp.json`、`.kimi-code/local.toml` 权限规则与项目说明。该目录位于外部应用私有存储（旧存储策略或用户授予存储权限场景下可写面更大），不要在未检查的情况下把来路不明的项目文件放进 `workspace/`。可在「本机终端」用 `ls -la` / `cat` 查看上述配置文件。
  - 开关、撤销与恢复：原生设置「高级设置 → 自动信任默认工作区」提供自动信任开关、「开启并恢复信任」（手动恢复按钮，引擎运行中后台立即补做信任）以及「撤销当前信任」。开关 `setAutoTrustEnabled` 同步 `.commit()` 持久化并返回真实结果（保存失败只提示失败、不伪报成功也不发恢复 Intent）；「关闭自动信任」只停后续自动写入，不改引擎当前信任也不动撤销标记。撤销走独立的持久化意图 `userOptOut` + `pendingRevocation`：UI 确认撤销先在本线程同步离线落盘这两个标记（**不改 `autoTrustEnabled` 开关值**）并复核落盘成功后，才发带 `EXTRA_PENDING_ONLY_REVOKE=true` 的服务 Intent；`KimiService` 在任何后台线程启动前同步检查 pending 仍存在（若已被用户恢复则直接返回、0 线程 0 HTTP），后台 pending-only worker（`revokePendingWorkspace`）调官方 `POST /api/v1/workspaces/{id}/untrust` 并经 `GET` 复核 `trusted=false` 后才清 `pendingRevocation`（保留 `userOptOut=true`）。**引擎未运行/离线时同样保留持久化撤销意图、不关自动开关**，下次引擎就绪 `ensure` 最优先处理 pending 撤销（即使自动开关关闭）。公开 `revokeDefaultWorkspace`/`untrustDefaultWorkspace` 是 fresh direct 入口，每次显式调用先同步落盘新撤销意图，不受旧恢复影响；后台 `revokePendingWorkspace` 只处理仍存在的 pending（无 pending 时 0 HTTP、0 prefs 写入）。上游撤销信任直接删除信任记录文件、本身不写“曾撤销”墓碑，因此 App 在曾确认该路径已信任（`observedRoot` 基线）后，若后续启动通过 HTTP 200 明确读到 `trusted=false`（网络异常/超时绝不误判），同步持久化 `userOptOut=true`，后续启动 0 HTTP 短路、不再擅自改回（尊重 untrust 撤销语义）；若用户在官方 UI 手动重新信任，上游信任立即生效，App 在恢复自动管理（点「开启并恢复信任」或开启开关）前保持暂停写入状态，也不反向撤销。撤销在途若用户点恢复，复核落盘原子保留恢复状态（不回填 `observedRoot`）并取消本轮撤销。
  - 首次轻提示与启动预算：首次自动信任写入并复核成功后只弹一次轻量 Toast 告知已信任及会加载的配置类型（设置项中仍可随时关闭）。自动登记/信任在服务后台线程、WebView 加载 URL 前执行（避免前端先缓存 `trusted=false` 或闪出信任弹窗），总预算上限约 8s（单次 connect ≤1.5s、read ≤3s，退避切片 ≤100ms 检查进程活性与开关/撤销状态）；超时/预算耗尽只记录 `outcome`/`elapsedMs`/`attempts` 并返回 `false`，不影响后续 `engineUiReady` 判定——只要 token 与进程仍健康就照常发布 UI，引擎子进程不会被杀也不被无限阻塞。
- **剩余风险（明示，区分两种威胁模型）**：
  - *同机不同 UID 的普通恶意 App*：平时没有 token 只能拿到静态资源，REST/WS 鉴权返回 401；token 存在应用私有目录，非 root 读不到。**但停机窗口存在本机残余风险**：引擎崩溃/重启后，旧前端 WebView 文档在被卸载前其 WS 自动重连会通过 `Sec-WebSocket-Protocol: kimi-code.bearer.<token>` 子协议发送 bearer；若同机恶意 App 恰在停机窗口（含 500ms 轮询发现退出之前的间隙或抢占在先）监听对应 loopback 端口，理论上可从 Upgrade 请求头截获 token。前提严格为「同机已装恶意 App + 撞上引擎停机/重启窗口」，不是互联网远程漏洞。当前缓解：`pickPort()` 启动前选空闲端口、`waitForServer` 要求子进程 stdout banner 自报端口与探测端口一致且 `healthz` 指纹匹配（探测本身绝不带 token）；检测到引擎 URL 置空（进程退出）时立即让 WebView 加载 `about:blank` 卸载旧前端文档（遮罩盖住、恢复后按 `KimiState.url` 重新加载），终止停机窗口内的旧 WS 自动重连。尚未实现每进程临时 token/`rotate-token` 热轮换（token 仍跨重启复用，列为后续改进）。另外引擎启动存在 `pickPort` 检查与真正 bind 之间的竞争窗口：若端口被抢且引擎退到 `port+1`，banner 端口不符会判定未就绪并重启/计一次崩溃，App 只有在 banner 端口匹配后才把带 `#token=` 的 URL 交给 WebView。
  - *同 UID 的 Agent shell*：如上文「`HOME` 与凭据边界」，不受上述文件权限保护，属于同 UID 执行环境固有风险，需靠审批模式、谨慎授权存储权限与 key 卫生控制。
- **APK 不含任何账号凭据**；导出/分享 APK 即分享全部运行时（均为开源组件）。

> [!CAUTION]
> root 机 / 调试桥（adb）下以上假设全部失效，**不要在已 root 的设备上放重要凭据**。

## 遥测与网络外联

内置引擎（KCC）带有**第一方**使用遥测（发往 Kimi 官方域名，不是第三方广告商），上游默认开启、历史版本 README 未披露，这里完整说明并给出关闭方法。

- **端点（按区域配置选择）**：`mainland-cn` → `https://telemetry-logs.kimi.com/v1/event`；`global` → `https://telemetry-logs.kimi.ai/v1/event`（另有引擎业务域名 `api.kimi.com`/`api.kimi.ai`、远程控制云 `code-rc.kimi.com`/`code-rc.kimi.ai` 等正常联网流量，关闭遥测**不会**阻断这些必需业务流量）。
- **默认开启条件**：KCC 2.11.0 的 `isServerTelemetryDisabled` 逻辑为：`config.get("telemetry") === false` 或环境变量 `KIMI_DISABLE_TELEMETRY`（值为 `1`/`true`/`t`/`yes`/`y`，忽略大小写与首尾空格）时关闭，否则开启。
- **数据类别与身份标识**：每条事件包含持久 `device_id`（按 home 生成）、事件时间戳、`session_id`（如有）、事件名和过滤后的 `properties`（只保留字符串/数字/布尔等原始类型，复杂对象会被丢弃）；`context` 带 `app_name`、`ui_mode`、`client_version`/`core_version`、`platform`、`arch`、`node_version`、`os_version`、`ci`、`locale`（`LANG`）、`terminal`、`model`、`region` 等环境与版本元数据。另有 `system_metrics` 系统资源周期事件（CPU 时间、`load_avg_1m`、`free_mem_bytes`/`total_mem_bytes`、`cpu_count` 等硬件负载数值，非聊天内容）。登录后还会带同账号的 `user_id`/`business_id`，并在 HTTP 请求头携带发给 Kimi 官方的 `Authorization: Bearer <access_token>`（401 时去掉该头重试一次），**token 写在 HTTP 头而非事件 JSON body**。
- **聊天正文口径**：独立审查对 2.11.0 抽样约 **58 个** `track` 属性键经脱敏核对未发现聊天正文；这仅为 **2.11.0 抽样结论**，不代表对未来版本或未抽样事件承诺零内容/零元数据。实测默认启动一次也会产生 `kfc_server_started`、`kfc_system_metrics` 等运维指标事件。
- **发送与失败保留**：默认缓冲满 **50** 条或每 **30 秒**定时 flush，优雅退出也会尝试 flush（服务端遥测关闭超时上限 3 秒）；网络/服务端发送失败的事件落盘到私有遥测存储，**最长保留 7 天**（`6048e5` ms）并在后续重试，成功发送或过期后删除。
- **关闭方法（二选一或叠加，2.11.0 已实测有效）**：
  1. **App 内开关（推荐）**：原生「设置 → 高级设置 → 发送使用遥测」，切换 `files/home/.kimi-code/config.toml` 根级 `telemetry = false`（开启时移除该显式键恢复默认），使用 `ConfigToml` 分段读写，**不覆盖 `default_model`、providers、`api_key`、注释等其他配置**。遥测在引擎启动初始化时读取一次，因此切换后会提示**重启引擎后生效**（弹窗可一键重启，登录态保留）。也可手动在 `config.toml` 根级写 `telemetry = false`。
  2. **环境变量**：给引擎进程环境设 `KIMI_DISABLE_TELEMETRY=1`（本机终端临时验证可用 `KIMI_DISABLE_TELEMETRY=1 kimi ...`；App 内持久生效推荐用上面的 config.toml 开关）。
- **本地运行时验证证据**：用真实 KCC 2.11.0 `main.mjs` 子进程 + `--import` 预加载拦截 `globalThis.fetch`（拦截 `telemetry-logs.*` 请求只记录不外发真实网络包）实测：默认配置进程启动后优雅退出（SIGTERM 排空）捕获到 **2 次** POST `https://telemetry-logs.kimi.com/v1/event`；写入 `telemetry = false` 后同样流程 **0 次**遥测 HTTP 请求，进程均正常退出（exit 0）。

## 升级与数据保留

- **覆盖安装（同签名）**：只动 `usr/`（运行时）；`home/`（登录态、配置、记忆库 `~/memory`）与 `workspace/`（产出物）都保留。初始配置只在缺失时写入，升级永不覆盖已登录状态。
- **运行时升级**：APK 内 `runtime.pkg` 变化时（`RUNTIME_VERSION` +1），下次启动会把旧 `usr/` 移到缓存区并全新解压，不动 `home/`。注意：之前直接 `apt install` 进 `usr/` 的自装软件包会被重置；agent 用 npm 自升级的引擎同理会被打包版本覆盖。
  - **重解压前差量备份与小红点提示**：当存在完整旧 `usr/` 且本次确实要替换（`RUNTIME_VERSION` 变化或自愈强制重装）时，安装器在退役旧 `usr/` 之前自动调用 `RuntimeEnvBackup` 生成**差量备份包**（`filesDir/env-backups/usr-env-backup-*.tar.gz`，不在 `cacheDir` 也不在 `usr/` 内），内容为非预装自装包清单（对比内置基线包清单 `baseline-packages.json`，即 `runtime/build-input-snapshot.json` 的 81 个预装包）、`dpkg-status.orig` 原文和 `usr/etc`、`usr/local` 下配置文件（单文件 2 MiB / 总量 16 MiB 上限），**不打包整棵旧二进制**。
  - **备份安全边界**：最多自动保留最近 3 份归档（未确认前不会因弹窗关闭而删除，只有用户在「环境迁移与备份」里确认删除才删）；备份过程任何异常只记日志**绝不阻断运行时升级或自愈**；若新运行时部署失败并回滚恢复原旧 `usr/`，同步恢复替换前的 `latest.json` 状态，不亮小红点误导用户。
  - **小红点与迁移提示词**：运行时升级重解压成功后（或含自装包的自愈后），「设置」悬浮钮、「高级设置」和「环境迁移与备份」会亮小红点，进入备份页才会清除迁移提醒（与「有新版本」小红点合并展示，读屏文案区分「有新版本」/「有环境迁移备份可恢复」）。点进去可一键**复制迁移提示词**给 Agent：提示词要求 Agent 在 App 普通 UID（非 root）下把归档只解压到 `$HOME/tmp/` 临时目录查看，**严禁覆盖解压回 `$PREFIX` 或 `$HOME/usr`**，列出缺失自装包并与用户确认后按「安装环境」约定装进 `$HOME/usr`，只对照差异恢复自定义配置，绝不碰 `config.toml`、OAuth 凭据和 `server.token`。自愈触发时仍会照常写 `logs/self-heal-packages.txt`（root/调试可读），普通用户直接看小红点备份即可。
- **持久安装环境约定（免疫 `usr/` 重解压）**：需要跨运行时升级长期保留的命令行工具/库，安装到私有 **`$HOME/usr/`**（`$HOME` 即 `/data/data/com.kimbox/files/home`，不是外部 `workspace`），路径清单以标准 JSON 保存到 **`$HOME/path.json`**（`{"version":1,"PATH":["..."],"LD_LIBRARY_PATH":["..."]}`，因运行时必带 `node` 而不预装 `python3`/`jq`）。运行时自带种子 `$HOME/.kimi-code/work-env.sh`（用 `node` 解析合并：当前 shell `PATH` 前置用户目录、`LD_LIBRARY_PATH` 追加在 `$PREFIX/lib` 后补缺不覆盖）与全局种子 `AGENTS.md`「安装环境（持久保留约定）」说明：① 当前 Bash 调用先 `. "$HOME/.kimi-code/work-env.sh"`（Bash 工具是非交互 `bash -c`，不读 `.bashrc`/`.bash_profile`）；② 在 `$HOME/.bash_profile` 追加 source 行后「重启引擎」，Kimi Code 启动 login shell 探测会把路径合并进引擎 `PATH` 末尾（`$PREFIX/bin` 在前，系统 node 不被覆盖）；③ Kimi Code **不合并 `LD_LIBRARY_PATH`**，依赖私有 `.so` 的工具需在 `$HOME/usr/bin/` 放 wrapper 脚本设置 `LD_LIBRARY_PATH` 后 `exec` 真身。外部公共存储（SELinux `media_rw_data_file`）下二进制会被拒绝执行，不可作持久 `PATH`；日常运行与安装均使用 App 普通 UID（非 root）。
- **引擎自升级（高风险，默认不建议）**：环境里有 npm + apt，agent 可以执行 `npm i -g @moonshot-ai/kimi-code` 原地升级自身——**但这是对用户不透明风险的来源**：
  - **兼容白名单**：当前 App 的通知协议、OAuth 护栏与 `upstream-compat/` 页面注入均只在 **KCC 2.11.0** 上验证通过。升级到未验证的新版本后：核心锚点失配 → OAuth 护栏报 `unsupported_engine`（fail-open 无保护运行，顶部红横幅告警）；通知字段改名 → 后台完成通知静默失效；前端 DOM 变动 → 键盘护栏/设备切换/官方设置注入失效。
  - **回退步骤（在 App「本机终端」执行）**：`npm i -g --prefix "$PREFIX" @moonshot-ai/kimi-code@2.11.0`，完成后到「设置 → 高级设置 → 重启引擎」（或点通知「重启引擎」）重启进程，并确认「OAuth 续期护栏」恢复为保护中、`hooks/usr/libexec/kimbox-oauth-guard.mjs` 未被覆盖（`RuntimePatches` 只按钩子集合哈希同步 `libexec/` 下钩子，不动 `lib/node_modules`）。
  - 注意：只覆盖安装同 `RUNTIME_VERSION` 的 APK **不会**重置已被手动 npm 升级的 `usr/`（`usr` 只在 `RUNTIME_VERSION` 变化或触发自愈时才重解压），不要靠「覆盖安装」或「卸载重装」来回退引擎（后者丢登录态）。保留 `home/` 的另一个原因正是让手动维护有回旋空间。
- **签名谱系（重要）**：v0.2.0 起更换了签名证书（旧 keystore 口令丢失作废）。旧证书 SHA-256：`8d145982…341e3`（v0.1.x）；新证书 SHA-256：`541e2a1f…0d51`（v0.2.0+）。**从 v0.1.x 升级必须先卸载再装**——卸载会清掉应用数据：登录态要重新授权；workspace 里的文件先备份（卸载前连电脑拉取 `Android/data/com.kimbox/files/workspace`，或让 Kimi 先复制到 `Download/下载` 目录）。新谱系内（v0.2.0 起）覆盖安装一切保留。

## 发版约定

### 手动构建开发包

- 功能分支的 PR 以 `dev` 为目标。推送和 PR 都不触发 Android 工作流。在 [Actions](https://github.com/yang12535/kimipocket/actions/workflows/manual-apk.yml) 点 Run workflow，分支选 `dev`，或运行 `gh workflow run manual-apk.yml --ref dev`（可带 `-f description="构建说明"`）。测试、校验和签名通过后，[开发版下载页](https://yang12535.github.io/kimipocket/ci/) 提供最新签名 APK 与历史版本记录，不创建 Tag 或 Release。
  - `description` 构建说明选填（最多保留 2000 字）。工作流把它写入签名产物内的 `build-info.json`（用户输入只经环境变量传给 Python，不拼进 shell 脚本，也不进 `SHA256SUMS`）。生成 CI 页面时：`build-info.json` 的 `run_number` / `run_id` / `sha` 必须与该工作流运行一致。
  - 有构建说明的版本：历史行与展开详情直接展示说明原文，对应区间的 PR / commit 说明原文收在「PR / commit 原文」折叠区里；没有构建说明的版本：不代写总结，展开后直接列出 PR 与 commit 说明原文引用。所有外部文本（说明、PR 标题/正文、commit message）渲染进 HTML 前一律转义并按纯文本展示（`pre-wrap`）。
  - 每个版本的更新区间是「上一个成功的 CI 构建 `head_sha` → 本构建 `head_sha`」（`compare` 三点比较，取 merge-base 起算；最老一条记录对比 `master`）。失败/取消的构建不占版本行，其提交会并入下一个成功版本。
  - 最新包固定放在 `/ci/kimipocket.apk` 以兼容旧链接；官网还留存最近若干个签名 APK（默认最多 8 个、总体积预算 780 MiB，防止撑大 Pages 站点）。旧包优先从官网 CDN 回取并复验签名证书与 SHA-256，取不到再从 Actions artifact 下载；超出留存数量的旧版本仍展示版本号、SHA-256（如已知）与更新原文，并附 Actions 运行链接。区间与 PR 元数据缓存在随站点发布的 `/ci/history.json` 中供下次部署复用。
- 手动工作流独立计数，每次新运行加一，重试沿用原编号，失败或取消也会占号。比如 `0.6.0+ci.1`、`0.6.0+ci.2` 的 `versionCode` 均沿用源码的 18，更新检查忽略加号后的构建信息。使用相同包名和证书覆盖安装，无需卸载。旧式 CI 68、69、72 的安装编号高于 18，无法直接覆盖回 18。
- 签名仅在限制为 `dev` 分支的 `dev-release` 环境执行。环境 Secrets 为 `KIMIPOCKET_CI_KEYSTORE_BASE64`、`KIMIPOCKET_CI_STORE_PASSWORD`、`KIMIPOCKET_CI_KEY_ALIAS` 和 `KIMIPOCKET_CI_KEY_PASSWORD`。缺少签名配置时任务失败。签名和官网发布均校验证书，默认使用 0.6.0 证书，轮换时更新仓库变量 `KIMIPOCKET_CI_CERT_SHA256`。
- CI 从 `KIMIPOCKET_RUNTIME_RELEASE` 指定的正式资产标签取运行时，默认 `v0.6.0`。如果分支更新了 home 种子，CI 会从源码重打种子，两个包始终按分支提交的哈希清单验证。

### 正式发版与预发布

- 版本提升：`versionCode` +1、`versionName` 跟上。`runtime.pkg` 内容变了就把 `RUNTIME_VERSION` +1（触发已装机重解压，home 保留），种子 home 内容变了就把 `SEED_VERSION` +1（老装机迁移新种子，用户改过的文件不覆盖）。
- **应用内检查更新通道与 SemVer 规则**：App 拉取 GitHub Releases 列表（`releases?per_page=30`，过滤 `draft`），用符合 SemVer 2.0 的解析器（`AppVersion.kt`）比较版本：正式版只推正式版（不推 prerelease）；`spdev` 预发布版可发现**更新的 spdev**（如 `spdev.4 → spdev.10`）或同线的**正式版晋升**（如 `0.5.5-spdev.4 → 0.5.5`），不跨推无关预发布通道；任何情况下都不把更旧的线上版本显示为升级（例如 `0.5.5-spdev.4` 永远不会被提示升级到 `0.5.1`，避免诱导卸载重装丢数据），若本机版本高于线上最新版会显示「本机 X 比线上 Y 新」。更新流程不提供也不引导卸载重装。
- **Release 简介标签**：简介开头的 `[标签]` 会被 App 的「设置 → 检查更新」解析展示（启动时自动拉取，有新版时齿轮亮红点，用户点开看过即消）。常用标签：`[apk底层更新-只能从更新升级]`（必须装新 APK）、`[固定升级版本-可自行升级]`、`[agents.md更新]`。标签只影响展示分类，不阻断任何流程。
- Release 资产：`kimipocket-X.Y.Z.apk` + `kimipocket.apk`（稳定名副本）+ `runtime-X.Y.Z.pkg` + `kimihome-X.Y.Z.pkg`，简介附 SHA-256。
- **分支 / Tag 命名规范（P2-7，避免分支与 tag 同名或版本后缀错位）**：
  - 长期发布分支：`release/x.y.z`（不带 `-spdev` 编号点版本后缀）或长期线 `release/x.y`；预发布阶段分支名固定不带具体发布号（例如不要新建 `release/0.5.5-spdev.4` 去装后续 `.5`），功能/修复分支统一 `feat/<topic>` / `fix/<topic>`。
  - 发布 tag 统一 `v<versionName>`（如 `v0.5.5-spdev.4`），**长期分支与发布 tag 绝不共用同一字符串后缀**（历史上同时存在分支 `release/0.5.5-spdev` 与 tag `v0.5.5-spdev`，靠 `refs/heads/` 与 `refs/tags/` 前缀才没歧义）。分支/tag 命名仅作约定写入仓库；远端重命名与分支保护需有 GitHub 写权限时另行执行。
- **发布一致性自检脚本**：发布 PR / Release 前执行 `python3 -B scripts/verify-release.py --tag v<versionName> --base-ref v<上一版本> --pr 35 --commit <构建commit> --apk <APK路径> --notes <ReleaseNotes路径> [--online]`（纯 Python 标准库；核对 `build.gradle.kts` 的 `versionName`/`versionCode` 与 tag、PR 标题无其它 spdev 版本串、`versionCode` 相对上一 tag 单调递增、`runtime/runtime.sha256` 与 APK assets 字节一致并调用 `runtime/verify-assets.sh`、Release Notes 首行标签/commit/APK SHA-256/「预发布直接构建自分支 commit…对应 PR…待合入」溯源说明、无误导性「已合并 PR」措辞；`--online` 额外核对远端 `isPrerelease=true`、`isDraft=false`、`targetCommitish` 与正文哈希及 `releases/latest` 仍为稳定版）。脚本自带纯标准库单测：`python3 -B scripts/test_verify_release.py`。

[历史版本与验证记录](docs/history.md)

## 许可证

本仓库的自有原创代码（不含第三方组件及其许可文本本身）采用 [MIT License](LICENSE)（Copyright (c) 2026 yang12535）。第三方组件均保持各自原始许可，详细归属、逐字许可原文与对应源码/书面要约说明见 [`THIRD_PARTY-NOTICES.txt`](THIRD_PARTY-NOTICES.txt)：

- 内置 Kimi Code（KCC）为 Moonshot AI 的 MIT 许可；其打包 JS 产物内嵌的第三方库与 `web-dist` 打包字体遵循各自的 MIT、BSD-3-Clause、Apache-2.0、MPL-2.0、OFL-1.1 等许可。
- Android/JVM 依赖（Apache Commons、OkHttp/Okio、Kotlin 等）采用 Apache-2.0（OkHttp 内置 Public Suffix List 数据采用 MPL-2.0）；终端 `xterm.js` 与 `addon-fit` 采用 MIT。
- 内置 Termux 运行时的 81 个 dpkg 软件包保持各自 GPL/LGPL/MIT/BSD/Apache 等原始许可；`THIRD_PARTY-NOTICES.txt` 完整附上全部 81 包的许可原文、锁定 commit 的 Termux 配方与源码 URL 及 GPL/LGPL 对应源码书面要约。运行时 `usr/share/LICENSES/` 与各 npm 子包目录内自带的许可文件亦原样保留。再分发 APK 或 `runtime.pkg` 时请连同 `LICENSE`、`THIRD_PARTY-NOTICES.txt` 与上述运行时内许可文件一起保留。
