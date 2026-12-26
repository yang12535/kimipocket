# 口袋 Kimi

把 Kimi Code 装进 Android 手机。你可以直接在手机上写代码、跑脚本、处理文件，也可以出门后接着电脑或 NAS 上的会话。

**[下载正式版 APK](https://github.com/yang12535/kimipocket/releases/latest/download/kimipocket.apk)** · [所有版本](https://github.com/yang12535/kimipocket/releases) · [反馈问题](https://github.com/yang12535/kimipocket/issues)

**Android 8.0+ · arm64 · 首次启动至少需要 700 MiB 可用空间**

<p align="center">
  <img width="28%" alt="口袋 Kimi 会话首页" src="https://github.com/user-attachments/assets/d8c84742-da2d-4567-9dd7-15a8b32407ff" />
  <img width="28%" alt="设置、本机终端与远程控制入口" src="https://github.com/user-attachments/assets/d2bd5292-bd88-413a-9a11-92b49590541f" />
  <img width="28%" alt="远程控制页面" src="https://github.com/user-attachments/assets/5d12c7c8-dde0-41e2-bbfd-6600fa3a9d6a" />
</p>

## 第一次用

1. 下载 `kimipocket.apk` 并安装。运行环境已经打包在里面，无需另装 Termux。
2. 打开 App，等首次部署完成。按页面提示在浏览器里输入设备码，登录后回到手机。
3. 新建会话，试试让 Kimi「帮我做一个记账网页，保存到 `~/exports`」。点屏幕边缘的悬浮按钮，打开「高级设置 → 导出文件」就能把网页存到手机。

> 本页介绍 0.6.0 分支。上面的下载链接始终指向最新正式版，功能和菜单位置可能不同。

## 平时怎么用

### 分享文件和微信聊天记录

从相册或文件管理器分享给「口袋 Kimi」，回到对话，从「文件中转站」选择要上传的内容。微信聊天记录也可以多选后点「邮件发送」，在分享面板选口袋 Kimi，先预览正文和图片，再决定发哪些。

### 出门了，电脑上的任务还没跑完

在电脑或 NAS 上开启 Kimi Code 远程控制，手机点「远程控制」，用同一账号选中那台设备，就能接着对话。任务仍在原设备上跑。远控走 Kimi 官方云服务，需要会员，Android 8 会跳转到浏览器。

### 在手机上跑脚本

本机会话直接在手机上执行命令。内置终端和包管理器，可以用 `pkg install` 装工具。记忆库放在 `~/memory`，方便跨会话保留项目背景。

## 常用设置

点屏幕边缘的悬浮按钮打开设置，长按可以切换亮暗主题。

| 想做什么 | 点哪里 |
| --- | --- |
| 换模型、添加供应商 | 官方完整设置 |
| 手动运行命令 | 本机终端 |
| 离开 App 后接收任务提醒 | 任务完成通知 |
| 页面一直转圈 | 先点「刷新页面」。如需重启引擎，请到「高级设置」，这会中断当前任务 |
| 查看新版本 | 检查更新 |

## 升级与隐私

- **升级请直接覆盖安装。** 从 v0.2.0 起，同签名升级会保留登录态和工作目录。运行时更新可能重置自装工具，请提前[备份](DEVELOPMENT.md#升级与数据保留)。
- 登录和模型推理需要联网。Kimi 默认发送[使用统计](DEVELOPMENT.md#遥测与网络外联)，可在「高级设置 → 发送使用遥测」关闭，重启引擎后生效。
- 本机命令能访问应用内的文件和凭据。处理陌生项目时，请先检查命令再授权。

## 来自作者的 bb

> 好吧我承认，我自己用上头了，特别是远程，内置的kimi-rc配合nas的systemd自动启动kimi-rc模式你知道多爽吗》》》

[继续看作者唠嗑](docs/author.md) · [使用与排障](docs/usage.md) · [开发与构建](DEVELOPMENT.md) · [MIT 许可](LICENSE) · [第三方许可](THIRD_PARTY-NOTICES.txt)
