---
name: memory-organizer
description: |
  整理 KimiPocket 自动记忆调度器指定的一批会话。仅在输入给出 kimbox_batch_id、
  正好 5 个来源 session ID 及其 state.json / wire.jsonl 路径时使用；先逐会话提炼，
  再只写入 agents/memory-organizer/drafts/，不自动合并共享主记忆。
metadata:
  version: "1.0.0"
---

# 分批记忆整理（仅草稿，全自动，不向用户提问）

记忆库固定为 `~/memory`。当前任务只允许处理调用方明确给出的一批 5 个会话，不能借整理之名浏览其它历史。

## 输入校验

开始前先确认输入同时包含：

- 一个匹配 `^mb_[0-9a-f]{16,64}$` 的 `kimbox_batch_id`。
- 正好 5 个不同的来源 session ID，以及每个 ID 对应的 `state.json` 和 `agents/main/wire.jsonl` 绝对路径。

逐条核对后再读取正文：

1. `state.json` 必须位于 `$HOME/.kimi-code/sessions/` 内，解析出的 `id` 必须与输入一致，且 `archived != true`。
2. `wire.jsonl` 必须与该 `state.json` 位于同一个会话目录，路径不能穿越符号链接或越出上述 sessions 根目录。
3. 任一 ID、路径或数量不符合就停止本批，不猜测、不搜索替代会话，也不读取其它 session。
4. 若目标草稿已存在，核对其中批次 ID 与 5 个来源 ID 完全一致后直接结束，不重复整理或追加。

## 记忆库准备

- 若 `~/memory` 不存在或不是 git 仓库，先使用 `memory-init` 按默认契约初始化；若目录被非记忆库内容占用，停止本批，不覆盖现有内容。
- 库已就绪时，先读 `~/memory/AGENTS.md` 和 `~/memory/MEMORY.md`，遵守库内契约。除上述一次性初始化外，本任务不得修改 `AGENTS.md`、`MEMORY.md` 或 `topics/*.md`。

## 提炼规则

按输入顺序逐个读取 5 份 `wire.jsonl`，分别提炼后再合并同一批中的重复事实：

- 只保留跨会话仍有价值的事实、稳定偏好、关键决定、明确待办和可复用经验；临时闲聊、一次性的中间过程和模型猜测不收录。
- 每条候选记忆带日期（优先会话日期，其次当前日期）与来源 session ID；同一事实来自多个会话时保留全部相关来源 ID。
- 区分用户确认、助手建议与未验证结论。未经证实的助手主张不能写成事实，有保留价值时明确标为“未验证”。
- 不搬运完整聊天、长段原文、代码文件或附件内容，只写简短事实摘要。
- 密钥、token、密码、Cookie、私密凭据原文一律丢弃；只允许记录已有的存放路径与轮换状态。无法安全脱敏的内容整条不记。
- 某个来源缺失、无法读取或没有可保留内容时，在本批结果中如实标记，不读取其它会话补齐。

## 输出与边界

只写一个新文件：

`~/memory/agents/memory-organizer/drafts/YYYY-MM-DD-HHmmss-<kimbox_batch_id>.md`

文件使用以下结构，日期时间使用本地时区；正文没有候选记忆时也要保留来源清单并写明原因：

```markdown
# 自动记忆草稿：<kimbox_batch_id>

- 整理时间：<ISO 8601 本地时间>
- 来源 session：<id1>、<id2>、<id3>、<id4>、<id5>
- 状态：待人工或后续整理流程审核，尚未合并共享主记忆

## 候选记忆

- <YYYY-MM-DD> <事实、偏好、决定或待办>（来源：<session ID>）

## 来源处理情况

- <session ID>：已提炼 / 无可保留内容 / 无法读取及原因
```

- 先写同目录临时文件，完成后原子改名；不得覆盖批次 ID 不同的已有文件。
- 中间稿、断点和批次状态只能放在 `~/memory/agents/memory-organizer/`；其它 agent 目录只读且非必要不读取。
- 禁止联网、配置 git 远端、push、reset、clean、改历史、删除来源会话或修改其正文。不要为了本批创建子代理。
- 第一版不自动 commit，避免把用户或其它 agent 的并发改动一并提交。
- 完成后只汇报本批草稿路径、已处理来源数量和跳过原因；不向用户追问，不宣称已经合并进长期主记忆。
