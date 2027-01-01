<h1 align="center">口袋Kimi (kimipocket)</h1>

<p align="center">
  把 Kimi Code 封进单个 Android APK：<b>安装 → 打开 → 用</b>，面向零折腾用户。
</p>

<p align="center">
  <a href="https://github.com/yang12535/kimipocket/releases/latest"><img alt="Latest Release" src="https://img.shields.io/github/v/release/yang12535/kimipocket?style=flat-square&color=blue"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Language-Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white">
</p>

<p align="center">
  <img width="28%" alt="口袋Kimi 会话首页" src="https://github.com/user-attachments/assets/d8c84742-da2d-4567-9dd7-15a8b32407ff" />
  <img width="28%" alt="设置、本机终端与远程控制入口" src="https://github.com/user-attachments/assets/d2bd5292-bd88-413a-9a11-92b49590541f" />
  <img width="28%" alt="远程控制页面" src="https://github.com/user-attachments/assets/5d12c7c8-dde0-41e2-bbfd-6600fa3a9d6a" />
</p>

<img width="3727" height="1852" alt="image" src="https://github.com/user-attachments/assets/1605e382-bee7-45ac-8419-1d08a73e09d7" />


---

## 特性

| 特性 | 说明 |
|:--|:--|
| **单个 APK** | 运行时、初始配置与记忆模块全部内置，安装即用 |
| **本地执行（非零外联）** | Agent 进程与工作目录都在手机上，WebView 通过 `127.0.0.1` 访问内置的 `kimi web` 服务，不需要 Tailscale 或公网服务器。执行位置在本地，不代表零网络外联：模型推理、登录/设备码、远程控制（官方云）与引擎默认遥测均需联网（见「遥测与网络外联」） |
| **不依赖 Termux** | 内置 Termux 系运行时，但对用户不可见 |
| **不含账号凭据** | APK 不含任何账号凭据；未登录时内置设备码页面，在任意设备打开链接并输入设备码即可授权 |
| **记忆模块** | 开箱即用，记忆库 `~/memory` 带来更好的跨会话体验 |
| **内置包管理** | 自带 apt/dpkg（清华镜像源），App 内可 `pkg install <包>` 装软件 |
| **本机终端与相机** | 提供原生本机终端；选择文件时可唤起系统相机拍照 |
| **分享接收与文件中转站** | 从微信、相册或文件管理器分享文字和附件到口袋Kimi，暂存在 App 私有目录，回到本机或内置 RC 对话即可选用上传（[用法与限制](docs/usage.md)） |
| **远程控制** | 内置 RC 入口，可开启本机被控，从其他设备控制手机上的 Kimi。连接的是官方云服务（`code-rc.kimi.com` / `code-rc.kimi.ai`），需同一 Kimi 账号 + 会员资格；内置 RC 页需 Android 9 及以上，Android 8 回退外部浏览器 |
| **任务完成通知** | App 退到后台时，任务完成发系统通知，点通知跳回对应会话；App 前台可见时抑制打扰 |
| **变砖自愈（有严格触发条件）** | 检测到运行时被破坏时自动重建 `usr/`，`home/` 登录态不动；触发条件与代价见「技术」 |

> **下载通道提醒**：上方「直接下载」链接（`releases/latest`）始终指向最新**正式版**；标注 spdev 的预发布功能需到 [Releases](https://github.com/yang12535/kimipocket/releases) 手动选择预发布包，正式版用户不会在应用内更新中被推预发布版。

## 快速开始

1. **下载**：[直接下载最新版 `kimipocket.apk`](https://github.com/yang12535/kimipocket/releases/latest/download/kimipocket.apk)，也可以前往 [Releases](https://github.com/yang12535/kimipocket/releases) 选择其他版本。
2. **安装**：需要 Android 8.0 及以上、arm64（aarch64）机型，允许安装来自此来源的应用后完成安装。首次部署要求存储剩余空间 ≥ 700 MiB。
3. **打开**：首次启动会自动部署内置运行时，界面会显示部署进度。
4. **登录**：未登录时按页面提示，在任意设备打开链接并输入设备码完成授权，手机端会自动轮询完成登录。
5. **使用**：登录后即可直接对话。点屏幕边缘的悬浮按钮打开设置；从相册、文件管理器或微信把内容分享给「口袋Kimi」，回到对话即可从「文件中转站」选用上传（详见 [使用指南](docs/usage.md)）。

> [!TIP]
> - v0.2.0 及之后版本之间可同签名覆盖安装，登录态与 workspace 都会保留（详见「升级与数据保留」）。
> - 国产 ROM 请把 App 加入电池优化 / 自启动白名单（详见「已知坑」）。

---

## 来自作者的 bb

> 「纯手工写/我不知道后面kimi会把这段扔哪里」

- 这个是我没事干的时候为朋友封装的，因为其电脑用的少，基本上时间都是在手机上，然后一天到晚依赖豆包，然后我就想封装个apk给他用，摆脱那个豆包「一天到晚给你发豆包的截图解释和各种东西谁受的了....」（主要是一天到晚听到豆包的那弱智发言就头疼）
- 然后我封装了记忆模块，主要是为了开箱即用，体验比上来就问你一大堆问题好，而且key有更好的跨会话体验。
- app本身就是个套了个浏览器壳的终端环境，如果你想升级，完全可以自己让kimi自己升级自己，apk升级是保底选项/也有可能有bug...怕风险的话还是gh记忆备份一下好了....
- 就bb这么多了，再多我也不知道说啥了....

## 来自作者的 bb2 （还有第二集？）-2026/12/3
- 好吧我承认，我自己用上头了，特别是远程，内置的kimi-rc配合nas的systemd自动启动kimi-rc模式你知道多爽吗》》》
- 哦，还有就是，你床在上铺，然后电脑在下面，想控制kimicode，这个场景你选择啥？是远程控制（类似xx远程，x日葵）还是直接链接rc呢？当然是rc啊！远程控制多麻烦？rc直接就是语音输入，干*的。
- 实际上，在ui全面改版后，我没几天，受不了了。你能想象到那种...就是....你和pc agent聊着正起劲，然后突然要外出事项了，其他各种方法麻烦的很，这时候有个远程多好啊///特别是外出你有那么多精力去控制xx远程吗？没有。这时候，rc老方便了。
- 哦，我实际用了小一月了才发布的0.5.x系列正式版集成rc的版本的kimipockrt，所以基本上没啥大的....bug？应该？哦，最好用的就是那个选文件时，弹出的直接的相机调用了，老爽了///[惊喜的是，rc远程也能直接调用到系统相机{爽吗？}]

---

## 架构

```text
APK
├── assets/runtime.pkg       # gzip tar：从真实跑通的 Termux 环境抽取的最小运行时
│                            #   (node + npm + bash/coreutils/git，保留 bin/kimi 软链接)
│                            #   + apt/dpkg 包管理器（清华源，81 个包）
├── assets/engine.pkg       # KCC 2.12.0 官方 npm 归档
├── assets/kimihome.pkg      # 初始 ~/.kimi-code（config.toml + region + 记忆模块提示词
│                            #   AGENTS.md + kimipocket-update skill，无凭据）
└── Kotlin App (无 androidx)
    ├── KimiService          # 前台服务：解压 runtime → 起 kimi web(127.0.0.1:17234)
    │                        #   + 变砖自愈（检测到运行时被破坏自动重解压，不动登录态）
    ├── EngineInstaller      # KCC 独立校验、升级与中断恢复
    ├── RuntimeInstaller     # .pkg 解压器（符号链接/可执行位保留，路径逃逸防护）
    ├── MainActivity         # WebView 壳 + 首次部署进度 + 文件选择器/系统相机
    ├── TerminalActivity     # 原生本机终端
    ├── RemoteControlActivity # RC 远程控制入口
    ├── ShareReceiveActivity # 接收系统分享，原子写入 files/staging
    ├── StagingProvider      # 中转站文件的只读 content:// 出口
    └── BootReceiver         # 开机自启（尽力而为）
```

## 技术

- **运行时来源**：不是从官方 bootstrap 闭门组装，而是从一台已验证能跑 kimi-code 的 Termux 手机上按 dpkg 依赖闭包抽取（`runtime/extract-phone-runtime.sh`，81 个包，解压后约 255 MB）。
- **Prefix 补丁**：Termux 二进制硬编码 `/data/data/com.termux/...`。本应用包名 `com.kimbox`（与 `com.termux` 同为 10 字符），对全部文件做等长字节替换（`runtime/patch_runtime.py`），无需重新编译任何 Termux 包。
- **termux-exec**：启动引擎时必须 `LD_PRELOAD=$PREFIX/lib/libtermux-exec.so`，否则 `#!/usr/bin/env node` 之类的 shebang 在 Android 上无法执行。
- **包管理器**：内置 apt/dpkg（清华镜像源），App 内可 `pkg install <包>` 装软件。deb 内硬编码的 `com.termux` 路径由 `DPkg::Pre-Install-Pkgs` 钩子在 dpkg 解包前等长重写为 `com.kimbox`——apt 下载时已按签名索引校验 deb 哈希，重写发生在校验之后，不破坏安全模型。首次 `pkg upgrade` 会刷新全部 81 个包，属正常现象。
- **变砖自愈**：agent 有能力改坏自家运行时（比如手工下载 Termux bootstrap 覆盖系统库——真实发生过，见 [issue #1](https://github.com/yang12535/kimipocket/issues/1)）。仅在非 0 退出、连续 2 次以上启动后 120 秒内失败、且日志命中引擎自身链接器/内部模块加载错误时才重建 `usr/`（工作区用户脚本缺包不会触发），`home/` 登录态不动。重建前自动备份自装包清单与配置差量，并在「设置 → 高级设置 → 环境迁移与备份」亮小红点提示恢复。
- **targetSdk 28**：规避 Android 10+ 对应用私有目录 exec 的限制（与 Termux 同策略；纯侧载分发，不受 Play targetSdk 要求约束）。这是刻意的平台取舍，也不引 androidx/Material。
- **登录**：不烘凭据。kimi web 未登录时内置设备码页面（去登录/复制链接/设备码），授权方在任意设备打开链接、输入设备码完成授权，手机端自动轮询完成。
- **OAuth 续期保护**：前台 Web 引擎退出时，先等待正在进行的续期及凭据保存（最多 105 秒）；应用私有日志只记录刷新 HTTP 状态，不记录 token。手动把引擎 npm 自升级到未验证的新版本会导致护栏失效并显示红色告警横幅（fail-open，不阻断使用），回退方法见「升级与数据保留」。
- **任务完成通知**：适配内置 KCC 的会话活动协议与心跳断线退避，据此驱动后台完成通知；只在有活跃任务期间有界持锁，全部空闲即释放，不跟厂商省电策略硬扛。
- **工作目录与 HOME**：工作目录在 `Android/data/com.kimbox/files/workspace`（外部应用私有目录，可用「高级设置 → 导出文件」导出到公共目录）；`HOME` 留在应用私有目录，凭据不外泄。首次启动会把该默认 `workspace/` 登记为引擎的受信任目录（仅此一个目录，可在「高级设置」关闭或撤销，实现细节见 [DEVELOPMENT.md](DEVELOPMENT.md)）。

## 安全

- **引擎认证**：`kimi web` 只绑 `127.0.0.1`，并启用内置 bearer token 认证（首启自动生成 `~/.kimi-code/server.token`，0600）。App 读取 token 后经 URL fragment（`#token=...`）注入 WebView。fragment 不随 HTTP 请求发出，不进网络请求与服务端日志。App 在写入 `files/logs/kimi.log` 前会对已知 token 和启动 banner 做脱敏；原始凭据仍只保存在应用私有目录。分享诊断日志前仍应检查内容。
- **端口固定 17234**（被占用时退随机端口）：WebView 的 localStorage 按 scheme+host+port 隔离，固定端口保证引擎重启后 Web UI 的本地状态不丢。
- **就绪探测带指纹**：不是"端口能连上就放行"，而是要求 `GET /api/v1/healthz` 返回预期健康响应，避免误连占用端口的无关进程。
- **明文流量**：`networkSecurityConfig` 全局禁明文，仅放行 `127.0.0.1`/`localhost`。
- **WebView 收紧**：关闭 `file://`/`content://` 访问；站外链接一律交系统浏览器。
- **凭据边界（同 UID 是关键）**：token 与 OAuth 凭据都在应用私有目录，非 root 的其他 App 读不到；但 Agent 工具执行的 shell 与 App 同 UID，能读凭据和 `config.toml` 里的明文 `api_key`。建议不要在 `config.toml` 放高权限/不限额的第三方明文 key，非必要不开 `yolo` 自动执行，怀疑泄露及时轮换。
- **APK 不含任何账号凭据**；导出/分享 APK 即分享全部运行时（均为开源组件）。

> [!CAUTION]
> root 机 / 调试桥（adb）下以上假设全部失效，**不要在已 root 的设备上放重要凭据**。

## 遥测与网络外联

内置引擎（KCC）带有**第一方**使用遥测（发往 Kimi 官方域名，不是第三方广告商），上游默认开启：

- 事件带持久 `device_id`、事件名、时间戳与过滤后的环境/版本元数据，另有系统资源周期指标；登录后带账号标识。对 2.11.0 的独立抽样审查未发现聊天正文（仅为该版本抽样结论）。
- 发送失败的遥测在本地私有存储最长保留 7 天并重试。
- **关闭方法**：原生「设置 → 高级设置 → 发送使用遥测」（写 `config.toml` 根级 `telemetry = false`，重启引擎后生效），或给引擎进程设 `KIMI_DISABLE_TELEMETRY=1`。

完整端点、数据类别与本地验证证据见 [DEVELOPMENT.md](DEVELOPMENT.md#遥测与网络外联)。

## 构建

### 1. 运行时包（可选——也可以直接下载）

当前开发分支运行 `bash scripts/stage-ci-assets.sh v0.6.0`。需要 gh、curl、GNU tar、gzip、Python 3 和 Node 24。脚本从旧版基础包移除 KCC，另取快照锁定的官方 npm 归档，校验三包后放入 Android 资产目录。

发布对应三包后，可运行 `./fetch-assets.sh [版本号]` 从 Releases 下载 `runtime.pkg`、`engine.pkg` 与 `kimihome.pkg` 放入 `android/app/src/main/assets/`（默认模式会核对 Release 自带哈希与已跟踪的 `runtime/runtime.sha256` 一致，绝不修改可信清单）。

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
#   6) tar --exclude='usr/lib/node_modules/@moonshot-ai/kimi-code' --numeric-owner --owner=0 --group=0 -czf runtime.pkg -C staging-final usr
#   7) 制作 kimihome.pkg（tar czf，内容是一个 .kimi-code/ 目录：
#      config.toml 选默认模型、region 标记；不要放任何 token/凭据）
#   8) 按构建输入快照下载并核对 KCC 的 npm tgz，命名为 engine.pkg
cp runtime.pkg engine.pkg kimihome.pkg ../android/app/src/main/assets/
```

</details>

**只升级引擎**时，把官方 `@moonshot-ai/kimi-code` npm 原始 tgz 存为 `engine.pkg`，保留归档顶层 `package/`。同步两份 `runtime.sha256`，运行 `python3 -B runtime/generate-build-input-snapshot.py`，核对许可、入口、OAuth 和市场钩子及手机页面。无需重新打包基础环境或改 `RUNTIME_VERSION`。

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

`assembleRelease` 会强制校验三个 `.pkg` 资产存在且与 `runtime/runtime.sha256` 哈希一致，缺包或哈希不符直接失败，不会打出缺运行时的壳 APK。`release.keystore` / `signing.properties` 已在 .gitignore 中，不会进库。

> [!WARNING]
> **升级安装要求签名一致**——换签名后旧用户必须卸载重装（数据会丢），正式发布后请固定使用同一 keystore。

## 升级与数据保留

- **覆盖安装（同签名）**：只动 `usr/`（运行时）；`home/`（登录态、配置、记忆库 `~/memory`）与 `workspace/`（产出物）都保留。初始配置只在缺失时写入，升级永不覆盖已登录状态。
- **CI3 升级**保留基础环境 v10 和种子 v14。首次启动校验旧版原装 KCC 文件树，在同一目录暂存、检查并切换到 2.12.0，至少预留 96 MiB。保留 `bin/kimi` 链接、已装工具、配置和会话。自装或改过的引擎按原样保留。
- **运行时升级**：基础运行时版本变化时，下次启动会把旧 `usr/` 退役并全新解压，`home/` 不动。直接装进 `usr/` 的自装 apt 包会被重置——退役前自动生成差量备份，并在「设置 → 高级设置 → 环境迁移与备份」亮小红点，可一键复制迁移提示词交给 Agent 恢复。
- **持久安装环境约定**：需要跨运行时升级长期保留的工具/库，装到私有 `$HOME/usr/`（路径清单存 `$HOME/path.json`，配合种子 `work-env.sh` 合并进 PATH），重解压不受影响。细则见 [DEVELOPMENT.md](DEVELOPMENT.md#升级与数据保留)。
- **引擎自升级（高风险，默认不建议）**：agent 可以 `npm i -g @moonshot-ai/kimi-code` 原地升级自身，当前 App 按 **KCC 2.12.0** 适配。升坏了在「本机终端」执行 `npm i -g --prefix "$PREFIX" @moonshot-ai/kimi-code@2.12.0`，再到「高级设置 → 重启引擎」即可回退；靠覆盖安装或卸载重装是退不回去的（后者还丢登录态）。
- **签名谱系（重要）**：v0.2.0 起更换了签名证书（旧 keystore 口令丢失作废）。旧证书 SHA-256：`8d145982…341e3`（v0.1.x）；新证书 SHA-256：`541e2a1f…0d51`（v0.2.0+）。**从 v0.1.x 升级必须先卸载再装**——卸载会清掉应用数据：登录态要重新授权；workspace 里的文件先备份。新谱系内（v0.2.0 起）覆盖安装一切保留。

## 发版约定

- 版本提升：`versionCode` +1、`versionName` 跟上；基础环境需要重装时把 `RUNTIME_VERSION` +1（触发已装机重解压，home 保留）；种子 home 内容变了把 `SEED_VERSION` +1（老装机迁移新种子，用户改过的文件不覆盖）。
- **应用内检查更新通道**：正式版只推正式版；spdev 预发布版可发现更新的 spdev 或同线正式版晋升；任何情况下都不把更旧的线上版本显示为升级。
- **Release 简介标签**：简介开头的 `[标签]` 会被 App 的「设置 → 检查更新」解析展示（有新版时齿轮亮红点，用户点开看过即消）。标签只影响展示分类，不阻断任何流程。
- Release 资产：`kimipocket-X.Y.Z.apk` + `kimipocket.apk`（稳定名副本）+ `runtime-X.Y.Z.pkg` + `engine-X.Y.Z.pkg` + `kimihome-X.Y.Z.pkg`，简介附 SHA-256。
- 发布前执行 `python3 -B scripts/verify-release.py` 做一致性自检；长期分支 `release/x.y.z` 与发布 tag `v<versionName>` 不共用同一字符串后缀。

历次预发布的分支/PR 关系与验证记录见 [docs/history.md](docs/history.md)。

## 已知坑 / TODO

- 工作目录在 /sdcard（FUSE，noexec、不支持符号链接/chmod）：解释器方式运行（`node xx.js`、`bash xx.sh`）不受影响，直接 `./二进制` 不行；git 基本可用。Android 11+ 自带「文件」App 通常进不去 `Android/data`，可用「高级设置 → 导出文件」把 `~/exports` 导出到公共目录。
- Android 12+ phantom process killer：若引擎频繁被杀，`adb shell settings put global settings_enable_monitor_phantom_procs false`
- 国产 ROM 杀后台：需把 App 加入电池优化/自启动白名单；App 已改为有活跃任务才有界持锁、全空闲即释放，但厂商的息屏清除策略不承诺绕过。
- 远程控制走官方云，需同一账号 + 会员资格并外跳浏览器 OAuth 鉴权；Android 8 的内置 RC 回退外部浏览器，浏览器里没有 App 内的「文件中转站」入口。
- 文件中转站：单个文件上限 2 GB、总容量 4 GB，超过 24 小时的残留自动清理；微信聊天记录需多选后点「邮件发送」再分享进口袋Kimi，打包与预览的详细规则见 [使用指南](docs/usage.md)。
- node-pty 未打包（npm 可选依赖），Web 终端功能暂缺；App 内原生本机终端不受影响。
- root 下手工替换引擎可能留下 App 无法逐条删除的 SELinux 标签；v0.5.1 起会先移动整个旧目录，遇到此问题直接覆盖安装新版，不要清除应用数据。
- 不要手工 `dpkg -i` 装网上下载的 deb：这会绕过路径重写钩子，安装会失败。装包只走 `pkg` / `apt`。
- 引擎在 10 分钟窗口内累计崩溃 5 次后暂停自动重启（防烧电死循环）；切回 App 或点通知里的「重启引擎」即可手动恢复，登录态保留。

## 许可证

本仓库的自有原创代码（不含第三方组件及其许可文本本身）采用 [MIT License](LICENSE)（Copyright (c) 2026 yang12535）。第三方组件均保持各自原始许可，详细归属、逐字许可原文与对应源码/书面要约说明见 [`THIRD_PARTY-NOTICES.txt`](THIRD_PARTY-NOTICES.txt)：

- 内置 Kimi Code（KCC）为 Moonshot AI 的 MIT 许可；其打包 JS 产物内嵌的第三方库与 `web-dist` 打包字体遵循各自的 MIT、BSD-3-Clause、Apache-2.0、MPL-2.0、OFL-1.1 等许可。
- Android/JVM 依赖（Apache Commons、OkHttp/Okio、Kotlin 等）采用 Apache-2.0（OkHttp 内置 Public Suffix List 数据采用 MPL-2.0）；终端 `xterm.js` 与 `addon-fit` 采用 MIT。
- 内置 Termux 运行时的 81 个 dpkg 软件包保持各自 GPL/LGPL/MIT/BSD/Apache 等原始许可；`THIRD_PARTY-NOTICES.txt` 完整附上全部 81 包的许可原文、锁定 commit 的 Termux 配方与源码 URL 及 GPL/LGPL 对应源码书面要约。运行时 `usr/share/LICENSES/` 与各 npm 子包目录内自带的许可文件亦原样保留。再分发 APK 或 `runtime.pkg` 时请连同 `LICENSE`、`THIRD_PARTY-NOTICES.txt` 与上述运行时内许可文件一起保留。

---

<p align="center">
  <sub>官网与安装说明见 <a href="https://yang12535.github.io/kimipocket/">项目主页</a> ｜ <a href="https://yang12535.github.io/kimipocket/ci/">CI 开发版</a> ｜ 问题反馈请到 <a href="https://github.com/yang12535/kimipocket/issues">Issues</a> ｜ 版本与安装包见 <a href="https://github.com/yang12535/kimipocket/releases">Releases</a></sub>
</p>
