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

---

## 特性

| 特性 | 说明 |
|:--|:--|
| **单个 APK** | 运行时、初始配置与记忆模块全部内置，安装即用 |
| **纯本地运行** | Agent 完全在手机本地运行，不需要 Tailscale 或公网服务器；WebView 通过 `127.0.0.1` 访问内置的 `kimi web` 服务 |
| **不依赖 Termux** | 内置 Termux 系运行时，但对用户不可见 |
| **不含账号凭据** | APK 不含任何账号凭据；未登录时内置设备码页面，在任意设备打开链接并输入设备码即可授权 |
| **记忆模块** | 开箱即用，记忆库 `~/memory` 带来更好的跨会话体验 |
| **内置包管理** | 自带 apt/dpkg（清华镜像源），App 内可 `pkg install <包>` 装软件 |
| **本机终端与相机** | 提供原生本机终端；选择文件时可唤起系统相机拍照 |
| **分享接收与文件中转站** | 从微信、相册或文件管理器分享文字和附件到口袋Kimi，暂存在 App 私有目录，回到本机或内置 RC 对话即可选用上传 |
| **远程控制** | 内置 RC 入口，可开启本机被控，从其他设备控制手机上的 Kimi |
| **任务完成通知** | App 可见时减少打扰，后台任务完成时按系统通知渠道提醒 |
| **变砖自愈** | 检测到运行时被破坏时自动重新部署，登录态不受影响 |

## 快速开始

1. **下载**：[直接下载最新版 `kimipocket.apk`](https://github.com/yang12535/kimipocket/releases/latest/download/kimipocket.apk)，也可以前往 [Releases](https://github.com/yang12535/kimipocket/releases) 选择其他版本。
2. **安装**：需要 Android 8.0 及以上，允许安装来自此来源的应用后完成安装。
3. **打开**：首次启动会自动部署内置运行时，界面会显示部署进度。
4. **登录**：未登录时按页面提示，在任意设备打开链接并输入设备码完成授权，手机端会自动轮询完成登录。
5. **使用**：登录后即可直接使用。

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
                             #   本地假设备切换拦截到内置 RC 页、手机内叠层打开官方完整设置、
                             #   默认工作区自动登记并信任）。官方修复后按 upstream-compat/README.md 拆除
```

## 技术

- **上游兼容补丁隔离**：替上游官方问题临时补的兼容代码全部独立放在 `upstream-compat/`，原生代码里只留极少挂点，拆除条件与原样恢复步骤见 [`upstream-compat/README.md`](upstream-compat/README.md)。当前包含：输入法左右滑光标防焦点逃逸护栏（`MainActivity` 与 `RemoteControlActivity` 均生效）；本机手机页 `/devices/<id>` 切换拦截并转到内置 `RemoteControlActivity`（含离线 Toast 与立即重试）；原生设置「模型」分组新增「官方完整设置」入口，在手机页内叠层打开官方完整设置弹层；引擎就绪后、WebView 加载前自动登记 App 默认 `workspace/` 工作区并写入官方目录信任（只信任该目录，不关闭全局目录信任门槛）。

- **运行时来源**：不是从官方 bootstrap 闭门组装，而是从一台已验证能跑 kimi-code 的 Termux 手机上按 dpkg 依赖闭包抽取（`runtime/extract-phone-runtime.sh`，60 个包，233MB）。
- **Prefix 补丁**：Termux 二进制硬编码 `/data/data/com.termux/...`。本应用包名 `com.kimbox`（与 `com.termux` 同为 10 字符），对全部文件做等长字节替换（`runtime/patch_runtime.py`），无需重新编译任何 Termux 包。
- **termux-exec**：启动引擎时必须 `LD_PRELOAD=$PREFIX/lib/libtermux-exec.so`，否则 `#!/usr/bin/env node` 之类的 shebang 在 Android 上无法执行。
- **包管理器**：内置 apt/dpkg（清华镜像源），App 内可 `pkg install <包>` 装软件。deb 内的路径硬编码 `com.termux`，由 `DPkg::Pre-Install-Pkgs` 钩子（`usr/libexec/kimbox-deb-rewrite`）在 dpkg 解包前等长重写为 `com.kimbox`——apt 下载时已按签名索引校验 deb 哈希，重写发生在校验之后，不破坏安全模型。首次 `pkg upgrade` 会刷新全部 81 个包（打包时点与源有几天版本差），属正常现象。
- **变砖自愈**：agent 有能力改坏自家运行时（比如手工下载 Termux bootstrap 覆盖系统库——真实发生过，见 [issue #1](https://github.com/yang12535/kimipocket/issues/1)）。引擎崩溃时 KimiService 读日志尾巴，命中链接器/模块加载错误特征（`CANNOT LINK EXECUTABLE` 等）则把旧 `usr/` 移到缓存区并重新部署，`home/` 登录态不动；每次服务运行只自愈一次，防死循环。已经过破坏性测试（删掉 libcrypto.so.3 后约 10 秒自动恢复）。
- **targetSdk 28**：规避 Android 10+ 对应用私有目录 exec 的限制（与 Termux 同策略；纯侧载分发，不受 Play targetSdk 要求约束）。
- **登录**：不烘凭据。kimi web 未登录时内置设备码页面（去登录/复制链接/设备码），授权方在任意设备打开链接、输入设备码完成授权，手机端自动轮询完成。
- **OAuth 续期保护**：前台 Web 引擎退出时，先等待正在进行的续期及凭据保存（最多 105 秒）；关闭模型目录启动/定时后台刷新，保留对话与账号信息读取时的按需续期。应用私有日志只记录刷新 HTTP 状态、受限错误码及退出等待结果，不记录 token。系统强杀、断电或服务端撤销凭据仍可能要求重新登录。
- **工作目录**：`Android/data/com.kimbox/files/workspace`（外部应用私有目录，文件管理器/MTP 可见）；`HOME` 留在应用私有目录，凭据不外泄。

## 安全

- **引擎认证**：`kimi web` 只绑 `127.0.0.1`，并启用内置 bearer token 认证（首启自动生成 `~/.kimi-code/server.token`，0600）。App 读取 token 后经 URL fragment（`#token=...`）注入 WebView。fragment 不随 HTTP 请求发出，不进网络请求与服务端日志。App 在写入 `files/logs/kimi.log` 前会对已知 token 和启动 banner 做脱敏；原始凭据仍只保存在应用私有目录。分享诊断日志前仍应检查内容。
- **端口固定 17234**（被占用时退随机端口）：WebView 的 localStorage 按 scheme+host+port 隔离，固定端口保证引擎重启后 Web UI 的本地状态不丢。
- **就绪探测带指纹**：不是"端口能连上就放行"，而是要求 `GET /api/v1/healthz` 返回预期健康响应，避免误连占用端口的无关进程。
- **明文流量**：`networkSecurityConfig` 全局禁明文，仅放行 `127.0.0.1`/`localhost`。
- **WebView 收紧**：关闭 `file://`/`content://` 访问；站外链接一律交系统浏览器。
- **剩余风险（明示）**：同机其他 App 若扫到端口并发起连接，没有 token 只能拿到静态资源，REST/WS 全部 401；token 本身存在应用私有目录，非 root 读不到。
- **APK 不含任何账号凭据**；导出/分享 APK 即分享全部运行时（均为开源组件）。

> [!CAUTION]
> root 机 / 调试桥（adb）下以上假设全部失效，**不要在已 root 的设备上放重要凭据**。

## 构建

### 1. 运行时包（可选——也可以直接下载）

不想从头做运行时，可从 Releases 下载 `runtime-X.Y.Z.pkg` 和 `kimihome-X.Y.Z.pkg`，分别重命名为 `runtime.pkg`、`kimihome.pkg` 后放到 `android/app/src/main/assets/`，即可跳到第 2 步。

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

**只升级引擎**（v0.3.0 起的做法，不用重新从手机抽运行时）：解开上一版 `runtime.pkg`，只替换 `usr/lib/node_modules/@moonshot-ai/kimi-code/`（PC 上 `npm i -g --prefix <临时目录> --omit=optional @moonshot-ai/kimi-code@<版本>` 装出来的整个目录，删掉 `node_modules/@mariozechner` 和 `native/darwin`、`native/win32`），钩子有改动就把 `hooks/usr/libexec/*` 一并覆盖进去，跑一遍 `pre-tar-check.sh`，再按上面第 6 步打包。打包后核对：除引擎目录外的文件列表和权限应与旧包逐一相同。kimi-code 是纯 JS，不含 `com.termux` 路径，不需要过 `patch_runtime.py`。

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

`release.keystore` / `signing.properties` 已在 .gitignore 中，不会进库。

> [!WARNING]
> **升级安装要求签名一致**——换签名后旧用户必须卸载重装（数据会丢），正式发布后请固定使用同一 keystore。

## 升级与数据保留

- **覆盖安装（同签名）**：只动 `usr/`（运行时）；`home/`（登录态、配置、记忆库 `~/memory`）与 `workspace/`（产出物）都保留。初始配置只在缺失时写入，升级永不覆盖已登录状态。
- **运行时升级**：APK 内 `runtime.pkg` 变化时（`RUNTIME_VERSION` +1），下次启动会把旧 `usr/` 移到缓存区并全新解压，不动 `home/`。注意：之前用 apt/pkg 装的软件包会丢，需要重装；agent 用 npm 自升级的引擎同理会被打包版本覆盖。
- **引擎自升级**：环境里有完整 npm + apt，理论上 agent 可以执行 `npm i -g @moonshot-ai/kimi-code` 原地升级自身，`pkg install` 补系统依赖——这也是保留 `home/` 的另一个原因。
- **签名谱系（重要）**：v0.2.0 起更换了签名证书（旧 keystore 口令丢失作废）。旧证书 SHA-256：`8d145982…341e3`（v0.1.x）；新证书 SHA-256：`541e2a1f…0d51`（v0.2.0+）。**从 v0.1.x 升级必须先卸载再装**——卸载会清掉应用数据：登录态要重新授权；workspace 里的文件先备份（卸载前连电脑拉取 `Android/data/com.kimbox/files/workspace`，或让 Kimi 先复制到 `Download/下载` 目录）。新谱系内（v0.2.0 起）覆盖安装一切保留。

## 发版约定

- 版本提升：`versionCode` +1、`versionName` 跟上；`runtime.pkg` 内容变了就把 `RUNTIME_VERSION` +1（触发已装机重解压，home 保留）；种子 home 内容变了把 `SEED_VERSION` +1（老装机迁移新种子，用户改过的文件不覆盖）。
- **Release 简介标签**：简介开头的 `[标签]` 会被 App 的「设置 → 检查更新」解析展示（启动时自动拉取，有新版时齿轮亮红点，用户点开看过即消）。常用标签：`[apk底层更新-只能从更新升级]`（必须装新 APK）、`[固定升级版本-可自行升级]`、`[agents.md更新]`。标签只影响展示分类，不阻断任何流程。
- Release 资产：`kimipocket-X.Y.Z.apk` + `kimipocket.apk`（稳定名副本）+ `runtime-X.Y.Z.pkg` + `kimihome-X.Y.Z.pkg`，简介附 SHA-256。

## 已知坑 / TODO

- 工作目录在 /sdcard（FUSE，noexec、不支持符号链接/chmod）：解释器方式运行（`node xx.js`、`bash xx.sh`）不受影响，直接 `./二进制` 不行；git 基本可用
- Android 12+ phantom process killer：若引擎频繁被杀，`adb shell settings put global settings_enable_monitor_phantom_procs false`
- 国产 ROM 杀后台：需把 App 加入电池优化白名单/自启动白名单
- Android 8 的内置 RC 仍用外部浏览器打开，浏览器里没有 App 内的「文件中转站」入口；本机对话和 Android 9+ 的内置 RC 不受影响
- 文件中转站位于 `files/staging`：单个文件上限 2 GB、总容量上限 4 GB，并在 userdata 分区至少保留 512 MB 给运行时与登录态；分享导入期间先隐藏暂存，取消不会公开半截文件
- 微信中多选聊天记录，点「邮件发送」，再从系统分享面板选择口袋Kimi。中转站将同一次分享的正文和附件合为一条浅绿色记录，普通文件显示为灰色。点右侧查看日期、发言人、时间和消息，未识别的内容按原文显示。点「查看文件」可跳到正文和附件列表。
- 详情页可直接预览随聊天导入的图片，点缩略图放大，再点一次返回。文件名能唯一匹配的图片显示在对应消息下。只有一个「[图片]」标记且全组只有一张可预览图片时，显示「本组唯一图片」提示。其余未匹配的图片集中展示，可左右滑动查看。预览不改变原图或 ZIP 内的消息关联。
- 只有完整导入且一个成员未减少的多文件微信组（导入时记录完整批大小、现存成员数与批大小相等），在勾选整组、详情多选选齐或单选详情点「整组上传 ZIP」时才打包为一个 ZIP；导入不完整、无批大小记录的旧批次或删过成员的残缺组、单文件组一律不整组打包。只挑部分文件时按原格式上传，散件交付前必须符合输入框 `accept` 要求；仅接受 ZIP 的输入框不会收到非 ZIP 散件。
- ZIP 内的 `README.md` 列出附件，`messages.jsonl` 按导出顺序记录日期、发言人、时间和消息，`original.txt` 保留原始正文，`attachments/` 保存附件。临时 ZIP 存在应用私有缓存，下次打开文件选择器时清理超过 24 小时的副本。
- 对只剩发言人头、正文未导出的空条目：当发言人头后至少有两个空白行、且下一非空行可识别为新的发言人头时，前一条空正文保留 `sender`/`time`，`text` 写占位 `[未导出正文]` 并附 `body_missing: true`，避免吞掉下一位发言人和误挂其附件；孤立头行后无新发言人头（直接遇日期分隔或文件结束）时按普通文本行（`type: "text"`）保留。若分享正文与附件本身未包含合并转发卡片的内层图文（例如部分客户端「邮件发送」只发出卡片占位、内层图文不在 `original.txt` 与附件中），归档无法补回。
- 每条消息的 `attachments` 数组列出按原始文件名唯一匹配的包内路径，只有一个匹配时保留旧字段 `attachment`。附件按首次引用编号，未匹配的文件排在最后。对只写「请在附件中查看」的应用消息，完整批次的附件数和已知文件位置都能核对时，另用 `attachment_candidate` 提示可能的文件。候选路径不能证明发送人。旧批次未保存分享顺序，只按文件名匹配。
- 原始正文保存为 UTF-8 的 `分享正文.txt`，重名自动编号。旧版没有分组信息的文件仍单独显示。每次最多保存 200 个文件，正文占一个名额。只有来源应用实际分享的内容才能保存。
- **文本入站与 TXT 打包**：Android 原生分享 `text/plain` 等纯文本进入中转站时保存为 UTF-8 `.txt`，没有 `EXTRA_SUBJECT` 时组标题取正文首个非空行短摘要；非微信文本在详情预览按纯文本原样展示，不会把正文里类似「名字 时间」的行拆成发言人。上传对话附件时，单段文本在中转站列表直接点选即可作为 `.txt` 上传；只有完整导入且成员未减少的多段纯文本组（组内全部为 `.txt`、现存成员数等于导入批大小）在输入框支持 TXT 且多选选齐整组时，或单选详情点「整组打包为 TXT 上传」时，才合并为一个 UTF-8 TXT（多段之间空一行）经 `StagingProvider` 的 `texts/` 出口以 `text/plain` 交付；无批大小旧组、导入不完整或删过成员的组只走符合 `accept` 的散件。含图片等非文本附件的组不打包 TXT，避免静默丢附件。合并 TXT 放在私有缓存 `cache/text-packages/`，超过 24 小时在选择器打开时清理。打包要求源文件为有效 UTF-8（严格解码，遇到非 UTF-8 文件会明确提示并保留原文件，建议改为单独上传散件），读取过程实时限制累计大小（单包 ≤2 MiB）；组标题短摘要只存于应用私有 `SharedPreferences`（仅当删去正文时才把该批次剩余成员的索引摘要改写为通用标题；原本无正文的文件组删普通附件保留原主题）。跨页勾选只认首次勾选时的文件身份快照，重绘逐项核对，同名替换或删过组成员不会把新文件或未看全的子集带进整组打包，刷新选择器前会先关闭旧面板。
- node-pty 未打包（npm 可选依赖），Web 终端功能暂缺；App 内原生本机终端不受影响
- root 下手工替换引擎可能留下 App 无法逐条删除的 SELinux 标签；v0.5.1 起会先移动整个旧目录，遇到此问题直接覆盖安装新版，不要清除应用数据
- 不要手工 `dpkg -i` 装网上下载的 deb：这会绕过 `DPkg::Pre-Install-Pkgs` 路径重写钩子，deb 里硬编码的 `com.termux` 路径没被改写，安装会失败。装包只走 `pkg` / `apt`
- 引擎在 10 分钟窗口内累计崩溃 5 次后停止自动重启（防烧电死循环——能启动但反复被杀的场景也算在内），重新打开 App 即可再试；若是运行时损坏（链接器/模块错误），会触发自愈自动重解压，见上文「变砖自愈」

<details>
<summary>v0.5.x 发布与验证记录</summary>

- 当前版本为 v0.5.1：`versionCode=11`，内置 Kimi Code 2.8.1，运行时版本 9，种子版本 8。
- v0.5.0 遇到 root 手工替换引擎留下的异常 SELinux 标签时，可能卡在“旧环境清理不完整”；v0.5.1 已改为先移动整个旧目录，普通未 root 用户通常不会遇到该问题。
- 20 项 Android 单元测试与 4 项运行时 Node 测试通过；RMX3700 原始故障重放、Redmi Note 12 Turbo 正常覆盖升级均通过，健康接口为 HTTP 200，登录数据保留。
- 完整发布说明、限制和产物校验见 [`releases/0.5.1.md`](releases/0.5.1.md) 与 [`releases/0.5.1-assets.json`](releases/0.5.1-assets.json)。

本次验证使用的命令：

```bash
node --test runtime/tests/*.test.mjs
cd android
./gradlew testDebugUnitTest assembleRelease
```

</details>

## 许可证

本仓库的自有原创代码（不含第三方组件及其许可文本本身）采用 [MIT License](LICENSE)（Copyright (c) 2026 yang12535）。第三方组件均保持各自原始许可，详细归属、逐字许可原文与对应源码/书面要约说明见 [`THIRD_PARTY-NOTICES.txt`](THIRD_PARTY-NOTICES.txt)：

- 内置 Kimi Code（KCC）为 Moonshot AI 的 MIT 许可；其打包 JS 产物内嵌的第三方库与 `web-dist` 打包字体遵循各自的 MIT、BSD-3-Clause、Apache-2.0、MPL-2.0、OFL-1.1 等许可。
- Android/JVM 依赖（Apache Commons、OkHttp/Okio、Kotlin 等）采用 Apache-2.0（OkHttp 内置 Public Suffix List 数据采用 MPL-2.0）；终端 `xterm.js` 与 `addon-fit` 采用 MIT。
- 内置 Termux 运行时的 81 个 dpkg 软件包保持各自 GPL/LGPL/MIT/BSD/Apache 等原始许可；`THIRD_PARTY-NOTICES.txt` 完整附上全部 81 包的许可原文、锁定 commit 的 Termux 配方与源码 URL 及 GPL/LGPL 对应源码书面要约。运行时 `usr/share/LICENSES/` 与各 npm 子包目录内自带的许可文件亦原样保留。再分发 APK 或 `runtime.pkg` 时请连同 `LICENSE`、`THIRD_PARTY-NOTICES.txt` 与上述运行时内许可文件一起保留。

---

<p align="center">
  <sub>问题反馈请到 <a href="https://github.com/yang12535/kimipocket/issues">Issues</a> ｜ 版本与安装包见 <a href="https://github.com/yang12535/kimipocket/releases">Releases</a></sub>
</p>
