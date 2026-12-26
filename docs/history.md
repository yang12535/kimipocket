# 历史版本与验证记录

[← 开发指南](../DEVELOPMENT.md)

## 0.5.5 开发分支与 PR 关系

以下为 2026 年 12 月 25 日的记录，分支和 PR 状态以 GitHub 为准。

- **本地 commit 祖先与 stacked 关系核实（P2-7，2026-12-25 已在线核实 GitHub PR）**：从 `github/master`（`09e4cb07`）到当前源码修复基线提交 `C1`（`1bf43e5e76e038e8144bea7076e14537ed1a7665`）是一条**严格线性祖先链**（每个后继的 `git merge-base` 均为前驱，`behind=0`），不是并列分叉。注意本工作副本的 `origin` 指向本地路径 remote，**GitHub 远端名为 `github`**：

  | 引用 | Commit | 相对 `github/master` 领先提交数 | 相对上一行的增量提交 |
  | --- | --- | --- | --- |
  | `github/master` | `09e4cb07` | 0 | — |
  | tag `v0.5.5-spdev`（`e2798462`） | `e2798462` | 5 | +5 |
  | `fix/share-message-body`（`c52b0be6`） | `c52b0be6` | 9 | +4 |
  | tag `v0.5.5-spdev.2` / `release/0.5.5-spdev.2`（`b843681a`） | `b843681a` | 10 | +1 |
  | `fix/wechat-attachment-index`（`0b34ce60`，PR #34 head / PR #35 base） | `0b34ce60` | 11 | +1 |
  | tag `v0.5.5-spdev.3`（`7661632e`） | `7661632e` | 13 | +2（`9a06e29`、`7661632`） |
  | tag `v0.5.5-spdev.4`（`736054b8`） | `736054b8` | 15 | +2（`aa2e906`、`736054b`） |
  | `github/release/0.5.5-spdev.3` 发版前远端位置（`6c7c8b8f`） | `6c7c8b8f` | 16 | +1（`6c7c8b8` MIT 许可） |
  | issue #36 一轮修复 `2830de78` | `2830de78` | 17 | +1 |
  | issue #36 复审返修 `56bf26f7` | `56bf26f7` | 18 | +1 |
  | 当前源码修复基线 `C1`（`1bf43e5e`） | `1bf43e5e76e038e8144bea7076e14537ed1a7665` | 19 | +1（二轮复审修复与清单同步） |

  发布 tag `v0.5.5-spdev.5`（annotated）指向 `C1` 之后的发布构建提交（即 `git rev-parse v0.5.5-spdev.5^{commit}` 解析出的 commit，其 `versionCode=16`、`versionName="0.5.5-spdev.5"`）；推送后远端分支 `github/release/0.5.5-spdev.3` 的 HEAD 与该 tag 指向同一发布构建提交。在 `C1` 之后叠加了：版本号与发布自检脚本（`dd493f8`）、CI 工作流与 Maven Central 镜像源修复（`92c1a1d`、`03171a7`、`0d6afc0`、`7459cd5`）、`UpdateCachePolicyIssue36Test` 去除固定版本名硬编码断言（`6d9dbf9`）、`726a00f`（本文溯源说明），以及 Codex 自动复审三次整改 `b4fae27`（修复 `EngineWakeLockController` 未确认预算耗尽标记在旧批次清空/新鲜确认/引擎进程退出后未复位的问题，补 4 项回归测试使单测基线由 387 变为 391，App 自有测试 280 项 + 兼容层 111 项；`expectedRemovedTests` 不变）。**该预发布直接构建自分支 commit（tag 指向的发布构建提交），对应 PR #35 待合入**，绝不表述为“已合并 PR #35”。

  2026-12-25 在线核实（`gh pr view` / `gh api`）的 stacked PR / Issue 拓扑：

  | 编号 | 类型与状态 | base 分支 | head 分支（head SHA） | 包含关系与说明 |
  | --- | --- | --- | --- | --- |
  | PR #32 | PR，OPEN | `master` | `feat/share-staging-area`（`f25c3fc3`） | 4 个提交；分享中转站功能基础层。`github/master`（`09e4cb07`）尚未包含 PR #32，本发布分支链在 PR #32 之上继续叠加 |
  | Issue #33 | Issue（非 PR），OPEN | — | — | 标题为「[待办] PR #32 分享中转站审查意见」，是追踪 PR #32 审查意见的 Issue（历史上曾被误写为 PR #33） |
  | PR #34 | PR，OPEN | `release/0.5.5-spdev.2` | `fix/wechat-attachment-index`（`0b34ce60`） | 1 个提交；其 head `0b34ce6` 同时是 PR #35 的 base |
  | PR #35 | PR，OPEN（非 Draft） | `fix/wechat-attachment-index` | `release/0.5.5-spdev.3`（发版前远端 `6c7c8b8f`，本轮推送后与 `v0.5.5-spdev.5` tag 指向同一发布构建提交） | 相对 base `0b34ce6` 包含 `v0.5.5-spdev.3` 与 `v0.5.5-spdev.4` 及 issue #36 各轮修复；本版预发布资产直接由 tag 指向的分支提交构建 |

  可见两处结构性事实：① 分支 `release/0.5.5-spdev.3` 的 HEAD 已包含 tag `v0.5.5-spdev.4` 及后续提交（为不使 PR #35 被自动关闭，本轮**保留远端分支名不改名、不改 PR base**，仅在其上继续推进并用独立 tag `v0.5.5-spdev.5` 标记发布）；② 远端默认分支为 `master`（`default_branch="master"`），但本地 `origin/HEAD` 指向本地路径 remote 的 `fix/wechat-attachment-index`；远端 `master` 与 `release/0.5.5-spdev.3` 分支保护 API 均返回 **404 `Branch not protected`**，`rulesets` 为 **`[]`**（P2-5 分支保护未闭环，未在未确认策略前擅自改动）。晋升建议（不在本轮盲按 Merge 改 base）：先由仓库维护者确认 stacked 合并顺序与目标 base，再以最新 `master` 为 base 建干净的 `release/0.5.5` 汇总 PR，正文逐 commit 列出上表来源与被替代的 stacked PR 链接；合并进 `master` 后打正式版 tag，再统一关闭被取代的旧 PR，避免叠层 PR 的 merge commit 顺序把 `master` 变成反向合并。预发布阶段始终构建自明确的分支 commit，并在 Release Notes 注明「对应 PR 待合入」。

<details>
<summary>历史发布快照：v0.5.1 验证记录（非当前版本）</summary>

- 该历史快照版本为 v0.5.1：`versionCode=11`，内置 Kimi Code 2.8.1，运行时版本 9，种子版本 8。
- v0.5.0 遇到 root 手工替换引擎留下的异常 SELinux 标签时，可能卡在“旧环境清理不完整”；v0.5.1 已改为先移动整个旧目录，普通未 root 用户通常不会遇到该问题。
- 20 项 Android 单元测试与 4 项运行时 Node 测试通过；RMX3700 原始故障重放、Redmi Note 12 Turbo 正常覆盖升级均通过，健康接口为 HTTP 200，登录数据保留。
- 完整发布说明、限制和产物校验见 [`releases/0.5.1.md`](../releases/0.5.1.md) 与 [`releases/0.5.1-assets.json`](../releases/0.5.1-assets.json)。

本次验证使用的命令：

```bash
node --test runtime/tests/*.test.mjs
cd android
./gradlew testDebugUnitTest assembleRelease
```

</details>
