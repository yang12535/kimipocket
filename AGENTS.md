# 给 AI 代理的仓库说明

口袋Kimi：把 Kimi Code 封进单个 Android APK（Kotlin 原生壳 + 内置 Termux 系运行时 + WebView）。架构、构建与发版约定见 DEVELOPMENT.md。

## 分支、Tag 与发版约定

- 长期发布分支用 `release/x.y.z`（不带 `-spdev.N` 编号后缀），功能/修复分支用 `feat/<topic>` / `fix/<topic>`；发布 tag 统一为 `v<versionName>`，与长期分支不共用同一字符串。
- 预发布 `versionName` 后缀递增不复用（如 `0.5.5-spdev.4` → `0.5.5-spdev.5`），每次发版 `versionCode` +1；tag 一旦推送绝不覆盖，不自动改远端分支保护或强行改 PR base。
- 种子升号纪律：修改或新增 `runtime/staging-home/` 下需要下发到老装机的种子文件时，必须同步把 `RuntimeInstaller.kt` 的 `SEED_VERSION` +1、把新文件 SHA-256 **追加**进 `KNOWN_SEED_HASHES`（旧哈希绝不删，保证用户未改的旧种子仍会被识别升级）、把新增种子路径加入 `SEED_PATHS`，并重打 `kimihome.pkg`、同步更新 `runtime/runtime.sha256` 与 `android/app/src/main/assets/runtime.sha256`（两份字节一致，跑 `bash runtime/verify-assets.sh` 核对）。用户改过的种子文件（哈希不在已知集合）绝不覆盖。
- 运行时 `usr/` 重解压前保护：改 `RUNTIME_VERSION` 或自愈逻辑时，保留 `RuntimeInstaller` 退役旧 `usr/` 前的 `RuntimeEnvBackup` 差量备份调用（写 `filesDir/env-backups/`，禁止放 `cacheDir`），备份异常绝不阻断升级/自愈，回滚旧 `usr/` 时必须同步恢复替换前的 `latest.json` 小红点状态。
- 发布前运行 `python3 -B scripts/verify-release.py` 与 `python3 -B scripts/test_verify_release.py`；预发布 Release Notes 必须如实写明构建 commit 与「对应 PR 待合入」（未合并不得写已合并），详细规则见 `DEVELOPMENT.md`「发版约定」。

## Review guidelines

- 审查意见一律用**简体中文**书写（标题、正文、建议都用中文；代码、命令、标识符保持原样）。仓库作者读英文吃力。
- 重点看：运行时/种子升级是否会覆盖用户数据或登录态（`RuntimeInstaller` 的版本号与 `KNOWN_SEED_HASHES`）、deb 改写钩子能否把 `pkg install` 搞坏、WebView 只放行本机引擎端口、token 不进日志。
- 原生界面不引 androidx/Material，零件都在 `Ui.kt`；minSdk 26、targetSdk 28 是刻意的（见 build.gradle.kts 注释），不要建议升 targetSdk。
