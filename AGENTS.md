# 给 AI 代理的仓库说明

口袋Kimi：把 Kimi Code 封进单个 Android APK（Kotlin 原生壳 + 内置 Termux 系运行时 + WebView）。架构、构建与发版约定见 README.md。

## 分支、Tag 与发版约定

- 长期发布分支用 `release/x.y.z`（不带 `-spdev.N` 编号后缀），功能/修复分支用 `feat/<topic>` / `fix/<topic>`；发布 tag 统一为 `v<versionName>`，与长期分支不共用同一字符串。
- 预发布 `versionName` 后缀递增不复用（如 `0.5.5-spdev.4` → `0.5.5-spdev.5`），每次发版 `versionCode` +1；tag 一旦推送绝不覆盖，不自动改远端分支保护或强行改 PR base。
- 发布前运行 `python3 -B scripts/verify-release.py` 与 `python3 -B scripts/test_verify_release.py`；预发布 Release Notes 必须如实写明构建 commit 与「对应 PR 待合入」（未合并不得写已合并），详细规则见 `README.md`「发版约定」。

## Review guidelines

- 审查意见一律用**简体中文**书写（标题、正文、建议都用中文；代码、命令、标识符保持原样）。仓库作者读英文吃力。
- 重点看：运行时/种子升级是否会覆盖用户数据或登录态（`RuntimeInstaller` 的版本号与 `KNOWN_SEED_HASHES`）、deb 改写钩子能否把 `pkg install` 搞坏、WebView 只放行本机引擎端口、token 不进日志。
- 原生界面不引 androidx/Material，零件都在 `Ui.kt`；minSdk 26、targetSdk 28 是刻意的（见 build.gradle.kts 注释），不要建议升 targetSdk。
