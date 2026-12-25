# 问题 5：新装默认工作目录缺失与 `workspace-trust` 信任门槛

本文属于 `upstream-compat/` 临时上游兼容补丁，修复上游 KCC 在移动端/Web 端的默认工作区与目录信任门槛叠加导致的“新机不能开箱即用”。总览与统一拆除清单见 `upstream-compat/README.md`。

## 现象与根因（基于内置 KCC 2.11.0 代码与真引擎实测）

用户反馈：新安装的设备在某次上游版本更新后默认工作目录无法设置/失效；上游要求先“信任”一个工作项目目录才允许使用，导致之前配置的默认工作目录不能开箱即用。

对 KimiPocket 内置的 `@moonshot-ai/kimi-code@2.11.0`（`dist/main.mjs`、`web-dist/assets/index-C4y9pPmb.js`）核查与隔离环境真引擎启动验证，确认是**两个上游变化叠加**：

### 1. `kimi web` 不再把进程 cwd 预登记成可选工作区

- KimiPocket `KimiService` 用 `pb.directory(workspaceDir())` 启动 `kimi web`，其中 `workspaceDir()` 为 `Android/data/com.kimbox/files/workspace`（外部存储不可用时回退 `filesDir/workspace`）。
- 但在 2.11.0 的 `ProjectService`（`packages/agent-core-v2/src/app/project/projectService.ts`）里，已登记工作区来自 catalog（managed + 已落目录项的 implicit）。**在独立临时 `HOME` 中真启动 `kimi web` 实测：即使进程 `cwd` 已是 `workspace`，首次 `GET /api/v1/workspaces` 返回 `{"items": []}`（空列表）**。
- 前端工作区 store（`web-dist` 的 `t4t` / `jEe` 合并逻辑）：
  - `kind === "implicit"` 且 `sessionCount === 0` 的目录会被**过滤掉**；`kind === "managed"` 的工作区即使 0 会话也保留。
  - `localStorage["kimi-active-workspace"]`（代码内 `mn.activeWorkspace`）未设置时，`activeWorkspaceId` 回退到 `firstAvailableWorkspaceId`（可见列表第一个）。列表为空时 `activeWorkspaceId === null`。
- 此时新会话草稿页的项目 chip 直接显示为**「添加项目」**而不是默认工作目录（默认工作目录已不在选中态）；发送时 `Lh()` 分支在 `ensureChatReady` 登录/模型检查通过之后会弹 `workspace.requiredTitle` / `workspace.requiredMessage`（「请先选择工作空间」「发送消息前，需要先选择一个文件夹作为工作区。」；未登录隔离环境因先撞 `请先登录` 登录弹窗而先显示登录框）。无论登录与否，用户都不再开箱落在默认工作目录，必须手动添加文件夹——这就是“之前配置的默认工作目录失效、无法开箱即用”的直接原因。

### 2. 目录信任门槛默认开启，未信任目录被全面限制

- `packages/agent-core-v2/src/project/projectTrust/configSection.ts`：`WORKSPACE_TRUST_SECTION = "workspace"`，`DEFAULT_PROJECT_TRUST_CONFIG = { requireTrust: true }`，配置项为 `workspace.requireTrust`（对应 `config.toml` 的 `[workspace] requireTrust`）。
- `projectTrustStore.ts`：`ProjectTrustEntry.isTrusted()` = `!trustGateEnabled() || envTrusted || this.trusted`；`envTrusted` 来自环境变量 `KIMI_CODE_TRUST_WORKSPACE`（`trustEnv.ts`，`parseBooleanEnv === true`），`this.trusted` 为落盘持久化信任。
- 未信任时官方前端弹出 `workspace.trust` 弹窗（标题「信任此项目」，按钮「信任此项目」/「拒绝」），说明文案明确：**「信任前，你无法向此项目发送消息，其中的 Agent 说明与 MCP 配置等项目级配置也不会加载。」** 前端 `trustGateOpen` / `gateSubmitForTrust` 拦截发送。
- 服务端同样按 `trust.get()` / `isTrusted()` 门控：
  - 项目权限规则不加载（`ProjectPermissionRulesService.loadFromDisk`：`if (!this.trusted) return`）；
  - 项目级 MCP 配置不加载，写未信任项目的 MCP 抛 `MCP_PROJECT_UNTRUSTED`（HTTP 业务码 `40946 PROJECT_UNTRUSTED`）；
  - 项目指令层 `loadLayers(this.trust.isTrusted())` 跳过项目层。
- 信任持久化（`trustRecord.ts` + `workdir-slug.ts` + `paths.ts`）：
  - 存于 `IAtomicDocumentStore`（`JsonAtomicDocumentStore` 底层 `FileStorageService` 根目录为 `$KIMI_CODE_HOME`），`scope = "workspace-trust"`，文件名 `pathFor(scope, key)` = `<KIMI_CODE_HOME>/workspace-trust/<key>`（**无 `.json` 扩展名**）。
  - `<key>` = `trustKey(root)` = `encodeWorkDirKey(canonicalProjectRoot(root))` = `wd_<slug>_<sha256(normalizedRoot) 前 12 位 hex>`。
  - 文件内容 JSON：`{"root": "<目录路径>", "trustedAt": <epochMs>}`。权限由 `FileStorageService` 设为目录 `0700`（448）、文件 `0600`（384）。
  - **信任记录按规范化目录 `root` 生效，不绑定某个具体 `wm_`/`wd_` id**：同一 `root` 的 implicit 与 managed 工作区共享该信任状态。
- 真引擎实测（隔离临时 `HOME`，KCC 2.11.0，loopback 随机端口，未联网登录）：
  - 新登记工作区 `GET /api/v1/workspaces/{id}/trust` 初始返回 `{"trusted": false}`；
  - `POST /api/v1/workspaces` body `{"root": "<已存在目录>", "name": "默认工作目录", "idempotency_key": "kimipocket-default-workspace-v1-<sha256(normalizedRoot)前16位hex>"}` 返回 HTTP 200、`code: 0`，`data` 为 `id = "wm_<uuid>"`、`kind = "managed"`、`client_kind = "cli/web"`、`visibility = ["desktop", "cli"]`（因此 KimiPocket 手机网页 `GET /workspaces` 能看到它）；
  - `POST /api/v1/workspaces/{id}/trust` body `{}` 返回 `data.trusted = true`，并生成 `$HOME/.kimi-code/workspace-trust/wd_workspace_<12hex>` 文件；
  - 相同 `idempotency_key` 重复 `POST /workspaces` 返回**同一个** `id`（`ProjectService.create` 内部 `idempotencyKeys` 映射去重，且命中 key 后**直接返回旧项、不校验本次 `root` 也不报 409**；`idempotency_key` 上游 zod 校验为 `min(1).max(200)`；若不带 `idempotency_key`，每次调用都会新建一个不同 `wm_` id，不能盲调）；
  - SIGTERM 停止后用同一 `HOME` 重启 `kimi web`：`GET /workspaces/{id}/trust` 仍为 `true`，`GET /workspaces` 仍有该工作区。

## 补丁方案与边界

- **运行身份与 `root` 字段名澄清（普通 App 用户即可，不需要 root）**：本补丁在 `KimiService` 内随 App 进程以 Android 普通应用 Linux UID（`u0_a<appid>`）运行，引擎子进程也是同一普通 App UID 的 `ProcessBuilder` 子进程（无 `su`、无任何 root 提权）。下文出现的 `"root"` 是上游 REST schema 的固定 JSON 字段名（`workspaceCreateSchema.root`，类型为字符串），含义是**工作区目录绝对路径**（如 `/storage/emulated/0/Android/data/com.kimbox/files/workspace`），**不是 Linux root 超级用户，也不是文件系统根目录 `/`**；补丁内部 Kotlin 代码统一命名为 `dirPath`。`startsWith('/')` 仅检查 POSIX 绝对路径格式；核心逻辑额外**硬拒绝文件系统根目录 `/` 本身**（规范化后长度 ≤1 直接抛 `IllegalArgumentException`，且发生在任何网关/HTTP 调用之前），有专门单测覆盖。信任记录权限 `0700`/`0600` 是上游 `FileStorageService` 给 App 私有 `.kimi-code/workspace-trust/` 下的信任记录目录与文件设置的「仅属主（即该 App UID）可读写」权限位，普通用户即可读写；它**不是**对 `workspace/` 目录执行的 `chmod`，外部 App 专属 `Android/data/<包名>/files/workspace` 的访问隔离由 Android 存储沙箱/FUSE 按 App UID 提供。

- **挂点时机**：只在 `KimiService.startKimiLoop()` 中 `waitForServer` + `readServerToken` 成功、`token != null` 之后、`KimiState.url` / `KimiState.running` 发布之前插入一段紧凑全限定名挂点（无新增 import，不改动下方原发布块与循环尾清理代码；整拆/只拆问题 5 按 README 将该段整段替换回 `if (token != null)` + `currentToken = token` 两行后，`KimiService.kt` 与 `HEAD` 逐字节一致）：

  ```kotlin
  if (token != null) {
      currentToken = token
      com.kimbox.upstreamcompat.UpstreamCompat.ensureDefaultWorkspaceTrusted(applicationContext, port, token) { !stopped && process === p && p.isAlive }
  }
  val engineUiReady = com.kimbox.upstreamcompat.WorkspaceTrustCore.shouldPublishEngineUi(token != null, stopped, process === p, p.isAlive)
  if (engineUiReady) {
      // 下方原有发布 url/running/completionMonitor 代码保持 HEAD 原样缩进不动
  ```

  对应 HEAD 的 `if (token != null) {` + `currentToken = token` + `if (engineUiReady) {` 合并判断：引擎在兼容层期间自行崩溃（`stopped=false`、`p.isAlive=false`）或用户点了重启（`stopped=true`）时，`engineUiReady=false`，**不进入发布分支、不 `break`、不提前清 `process`**，而是直接落入下方原有的 `else` → `p.waitFor()` 回收子进程 → `logPumpThread.join` → `process=null`/关 `completionMonitor`/清 `KimiState.url` 与 `running` → `if (stopped) break`（交 `run()` 的 `honorRestart()` 在旧进程完全退出后重启）或 `recordCrash`/自愈/退避后下一轮重启的统一尾部逻辑，绝不跳过清理或让两个引擎重叠运行。

  - 此处已满足 `bannerPort == port` 与 `/api/v1/healthz` 指纹双验证（见 `KimiService.waitForServer`），token 只发给本进程验证过的 loopback 端口；
  - 在后台引擎线程执行，**早于 WebView 首次 `loadUrl`**，因此网页加载时工作区已登记且已信任，不会闪出「信任此项目」弹窗，也不存在前端已缓存 `trustByWorkspaceId=false` 的竞态；
  - **引擎中途退出防 token 外发竞态**：兼容层每次发 HTTP 请求前、退避每个 ≤100ms 小片里、返回 `true` 前都检查 `isEngineAlive`（即 lambda `!stopped && process === p && p.isAlive`），一旦引擎退出/被替换/服务停止立即中止（含响应体读取循环内的每块检查），后续不再发送任何携带 `Authorization: Bearer` 的请求；兼容层返回后由 `engineUiReady` 再查一次存活/归属/服务停止状态，不满足则**不发布已死引擎的 URL/`running=true`**，直接落入统一退出清理/重启尾部。
- **调用顺序（全部走上游官方 REST API，不直接手写上游内部存储文件）**：
  1. `workspace/` 目录 `mkdirs()`（`POST /workspaces` 要求目录已存在，否则报 `FS_PATH_NOT_FOUND`）；
  2. `GET /api/v1/workspaces`：按规范化目录路径（`dirPath`，去末尾多余斜杠后作字符串比较；实际传入始终是 App 私有 `workspace/` 绝对路径）查找是否已有工作区（兼容老装机已存在的 implicit `wd_...` 项），有则**直接复用其 `id`**，不重复创建 `wm_`；
  3. 找不到才 `POST /api/v1/workspaces`（body 里上游固定字段名 `"root"` 填该目录绝对路径，带按规范化目录路径派生的 `idempotency_key = "kimipocket-default-workspace-v1-<sha256(normalizedDirPath)前16位hex>"`（共 48 字符，符合上游 `max(200)`）、`name = "默认工作目录"`；`additional_dirs` 不传，避免触发 `WORKSPACE_DUPLICATE_DIR` 40006）。**为什么按目录路径派生 key 而不是全局固定一个 key**：上游 `create` 按 key 命中后直接返回旧工作区且不校验传入目录路径；若外部存储可用时登记了外部 `workspace`，某次外部不可用回退 `filesDir/workspace`，全局固定 key 会永远命中旧外部项并因目录路径不一致而无法信任到回退目录。按目录路径派生后两个路径各有稳定幂等键，同路径幂等、不同路径互不顶包；
  4. `GET .../trust` 已为 `true` 则不再写；否则 `POST .../trust`（body `{}`），随后再 `GET .../trust` 复核确实为 `true`。
  - **有界时间与异常兜底**：整体最多尝试 3 次（退避 400ms、800ms，拆成 ≤100ms 小片并逐片检查引擎存活与剩余预算）；全流程共享 **8 秒单调时钟预算**（`System.nanoTime()`，含响应体分块读取循环每块前与成功返回前的截止检查），单次 HTTP `connectTimeout = min(1500ms, 剩余预算)`、`readTimeout = min(3000ms, 剩余预算)`（最低 100ms），响应上限 2 MiB。注意该预算是**协作式检查预算**而非抢占阻塞 socket 的墙钟硬中断：若某次阻塞 `read` 恰在检查点后开始，最坏还会等完当次 `readTimeout`（已按剩余预算封顶为 ≤3000ms）才返回；公开入口（含 `getExternalFilesDir` 与路径解析）整体包在 `try/catch` 内，任何异常只记类名 `Log.w` 并返回 `false` 放行引擎启动（绝不抛进 `KimiService.run()` 的 30 秒 bootstrap 崩溃重试，也不把引擎启动无限拖住）。每次运行（含被开关/撤销提前短路）都会记录结构化结果码 `outcome`、耗时 `elapsedMs`、实际尝试轮数 `attempts` 并 `Log.i` 输出（不含 token、URL、响应原文），同时写入 SharedPreferences 的 `lastOutcome`/`lastDurationMs`/`lastAttempts` 供设置页读取。**预算耗尽、HTTP 超时或信任未确认只让兼容层返回 `false`**，绝不调用 `Process.destroy()`、不杀引擎、不改 `shouldPublishEngineUi` 的判定条件，引擎照常进入 UI 就绪发布流程。
- **安全边界（刻意保留上游安全设计）**：
  - **只信任 App 自带的 `workspace/` 这一个目录**；列表里其他用户自建或外部目录一律不动、绝不代为信任（有单测断言）。
  - **不修改 `workspace.requireTrust`、不设置 `KIMI_CODE_TRUST_WORKSPACE`**（后者或全局关信任会让任意目录的 `AGENTS.md`/MCP 配置免确认加载，风险面大得多）。
  - `HttpURLConnection` 固定连 `http://127.0.0.1:<port>`、`instanceFollowRedirects = false`（302 跳转不会把 `Authorization: Bearer` 带给其他地址）；token 只放在请求头、绝不放 URL，异常与日志均不输出 token 或响应原文；`workspace_id` 路径段在决策核心与 HTTP 出口双重过 `^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,199}$` 白名单（首字符必须为字母/数字/`_`/`-`，因此 `.`、`..` 与点开头的段一律拒绝）防路径注入；默认 `workspace` 目录本身是符号链接（`Files.isSymbolicLink`）时直接跳过自动信任。
  - **触发频率与持久化撤销记忆（P2-3，绝不静默改回用户撤销）**：
    - 先澄清上游事实（已对 KCC 2.11.0 `dist/main.mjs` 全文核查）：KCC 2.11.0 **没有字面 `/untrust` 斜杠命令**（0 命中），正式撤销信任入口是 `POST /api/v1/workspaces/{workspace_id}/untrust`（内部调 `trust.untrust()` → `deleteProjectTrust` **直接删除持久化信任记录文件**）或桌面端撤销信任操作，也可手动删除 `$KIMI_CODE_HOME/workspace-trust/wd_workspace_<hash>` 文件。**上游信任存储本身不写“曾信任后被撤销”的墓碑标记**，因此单看某一次上游 `trusted` 状态无法区分“从未信任”和“曾信任后被撤销”。
    - 本兼容层在 App 自己的 `SharedPreferences`（文件名 `kimipocket_upstream_compat`，key 前缀 `workspace_trust.`，全部用同步 `.commit()` 落盘）维护策略状态，用状态转移可靠区分两种情形：
      - `auto_enabled`（布尔，默认 `true`）：App 自动信任总开关。为 `false` 时直接返回 `false`，**0 次 HTTP 请求、不 POST trust**，也不强行改引擎当前信任状态；用户手动把它设回 `true`（`setAutoTrustEnabled(context, true)`）即显式恢复路径（内部统一走 `WorkspaceTrustCore.reEnableState`）：同时清掉 `user_opt_out`、清掉排队撤销标记 `workspace_trust.pending_revocation`（取消用户后来不想执行的停机撤销）并把撤销基线 `observed_root` 置空（否则手动恢复后服务端仍 `trusted=false` 会被旧基线立刻误判为“再次撤销”而永远无法恢复；`ever_auto_trusted` 保留为 `true`，不会重复弹“首次自动信任”提示）。
      - `observed_root`（字符串，默认空）：**只有在某规范化默认目录路径被官方 `GET .../trust` 确认为 `trusted=true` 之后**（无论是本次兼容层自动写入并复核成功，还是首次观察到已被信任——后者同时覆盖用户先前手动信任与“服务端已落盘、App 尚未 commit 即崩溃”的极小窗口）才同步写入。首次写入自动信任成功时同时置 `ever_auto_trusted=true` 与 `pending_first_trust_notice=true`。
      - `user_opt_out`（布尔，默认 `false`）：当 `observed_root` 已等于本次默认目录路径、而官方 `GET .../trust` 以 HTTP 200 明确返回 `trusted=false` 时，说明此前确认过的信任被外部/用户撤销——**先同步持久化 `user_opt_out=true`，然后返回 `false`，绝不调用 `POST .../trust`**。后续每次引擎启动（含崩溃自愈重启）遇到 `user_opt_out=true` 都在入口直接短路返回 `false`（0 次 HTTP），直到用户显式恢复。网络异常、HTTP 5xx、业务码错误、预算耗尽、引擎进程退出**一律不写 `user_opt_out`**（避免把临时故障误判成撤销）。若在 `list`/`getTrust` 与 `POST trust` 之间用户并发关闭了开关或执行了撤销，紧邻 `POST trust` 前会重读持久化状态同时复核 `autoTrustEnabled=false`、`userOptOut=true` 或 `pendingRevocation=true` 并中止写入（RW 复审回归修复）；任何一次 `store.load()` 读取抛异常都 fail-closed 中止写信任（绝不回退为默认 `autoTrustEnabled=true` 的新状态），`SharedPrefsPolicyStore.update` 在 `commit()` 返回 false 时抛异常而不伪报成功。
        - **AOSP `commit=false` 内存污染防护（poison 机制）**：AOSP `SharedPreferencesImpl` 的 `commit()` 先改进程内 `mMap` 再写磁盘，磁盘写失败返回 `false` 时内存不回滚。因此 `SharedPrefsPolicyStore` 在任一实例发生 `commit=false` 后（按 `SharedPreferences` 实例身份、`storeLock` 保护）把该实例标记为 poison 并保存**最后一次已知一致的提交前状态**作为恢复基线（`update` 与 `save` 都在调用 `commit()` **之前**捕获该基线，`save` 失败按接口约定返回 `false` 而 `update` 抛 `IOException`）；poison 期间 `load()` 直接抛 `IOException`，使 `isAutoTrustEnabled=false`、`ensureDefaultWorkspaceTrusted` 在任何 `listWorkspaces` HTTP 之前就 fail-closed 短路返回 `false`（0 次 HTTP/trust POST）。新进程（全新 `SharedPreferences` 实例）从磁盘读到的仍是旧 `userOptOut=true`，同样 fail-closed。用户重试开关时只允许基于该一致基线做**全量 12 键状态** `commit()`：只有真正 `commit() == true` 才清除 poison（同时覆盖被污染的 mMap 与磁盘，并对可空 key 执行 `remove`），再次失败则继续保持 poison 并重报失败，绝不吞异常或伪报成功。poison 期间 `getTrustUiState` 返回 `lastOutcome="store_unavailable"`，`MainActivity` 弹窗明确显示「本地偏好读取失败/状态不可用（写信任已 fail-closed 拦截…）」而非误报「已关闭」。
      - 待撤销期间用 `observed_root` 和已知的 `observed_ws_id` 固定目标。外部存储暂不可用、工作区缺失或 ID 不符时保留待办，不创建替代目录。每次提交增加 `revoke_revision`，旧版默认为 0。写入前和确认时复核版本，取消后重新提交的同路径请求也不会被旧响应清除。信任响应只接受 JSON 布尔值，空值和字符串均保留待办。
      - `pending_revocation`（布尔，默认 `false`）与 `last_detail`：显式“撤销当前信任”独立于“关闭自动信任开关”——撤销无论引擎在线还是停机都会先同步落盘 `userOptOut=true` + `pendingRevocation=true`（不改变 `autoTrustEnabled` 字段值）。若停机时提交，下次引擎就绪调用 `ensureDefaultWorkspaceTrusted` 时**最优先**处理该待撤销任务（即使 `autoTrustEnabled=false` 或 `userOptOut=true`），调 `POST .../untrust` 后必须经 `GET .../trust` 复核确实为 `false` 才清 `pendingRevocation`（保留 `userOptOut=true` 防止同轮或下次自动重信任）；在线撤销失败/超时/引擎退出时保留 `pendingRevocation=true` 并记录失败 `lastOutcome`/`lastDetail`，后续启动或设置页“重试撤销信任”可重试，绝不回落到自动信任分支。
      - **撤销与恢复竞态收敛（Round 4 fresh direct / pending-only 契约分离，root 裁定）**：同一三参 `revokeDefaultWorkspace(ctx, port, token)` 无法同时表达“延迟 UI worker 旧意图不得复活”与“每次显式直接调用必须 fresh revoke”（信息论冲突），因此按**入口身份**分离而非用墓碑猜测：
        - **公开 fresh direct 入口**：`WorkspaceTrustCompat.revokeDefaultWorkspace`（三参/四参）与 `untrustDefaultWorkspace` 的每次显式在线调用都代表一次**全新撤销意图**，在 `ioLock` 外无条件同步执行 `revokeIntentState`（`userOptOut=true, pendingRevocation=true, lastRevokeCancelled=false`），绝不因历史 `reEnableState` 或旧持久化标记而吞掉本次调用；随后进入 `ioLock` 以 `persistIntent=false` 执行官方 `POST .../untrust` + `GET` 复核。
        - **专用 pending-only 入口**：`WorkspaceTrustCompat.revokePendingWorkspace` / `UpstreamCompat.revokePendingWorkspace(context, port: Int?, token: String?, isEngineAlive = { true }): Boolean` 只处理**调用时仍存在**的 `pendingRevocation=true`，绝不创建或重建撤销意图。若 `pendingRevocation=false`，立即返回 `false`（**0 HTTP，连 `listWorkspaces` 都不发；0 prefs 写入**）；引擎离线/目录为符号链接时也 0 HTTP、0 写入并保留 pending 等下次引擎就绪由 `ensure` 优先处理；在线进入 `ioLock` 后以 `persistIntent=false` 执行撤销与复核。
        - **服务与 UI 接线**：`KimiService` 新增 `EXTRA_PENDING_ONLY_REVOKE = "com.kimbox.extra.PENDING_ONLY_REVOKE"`。`MainActivity` 确认「撤销信任」先在本线程同步离线落盘并复核 `userOptOut && pendingRevocation`，随后发 `ACTION_UNTRUST_WORKSPACE` 且带 `EXTRA_PENDING_ONLY_REVOKE=true`（若用户在 Intent 到达服务前已点恢复，服务读到 `pending=false` 直接返回、不启动后台线程）。外部直接发 `ACTION_UNTRUST_WORKSPACE`（不带 extra）则按 fresh service 请求处理：在 `onStartCommand` 调用线程同步调 `revokeDefaultWorkspace(app, null, null)` 落盘新意图（0 参 `revokeDefaultWorkspaceTrust()` 保留为兼容/反射入口并委托给 `pendingOnly=false` 重载）。两条路径都在**任何后台 Thread 启动前同步确定 pending 状态**，后台 worker 一律调用 `revokePendingWorkspace`。
        - **并发窗口保护**：进入 `ioLock` 后一律 `persistIntent=false` 不重放意图；在线撤销在循环开头（list 前）、list 后紧邻 POST untrust 前、POST untrust/复核 GET 后落盘前均复核当前 `userOptOut` 与 `pendingRevocation`。复核落盘时若发现用户已在 `storeLock` 前恢复（`userOptOut=false` 或 `pendingRevocation=false`），原样保留 `cur`（不回填 `observedRoot` 基线）并返回 `DISABLED`（`detail=revocation_cancelled_after_untrust`），随后的 `ensure` 按最新恢复意图正常补做信任。`last_revoke_cancelled` 键仅作为旧版磁盘键兼容/诊断字段由 `reEnableState`/`revokeIntentState` 照常写入并在 `save/load` 保留，**任何撤销、pending-only 或 ensure 决策都绝不读取它**。
      - 不臆测“撤销手势来源”的诚实边界：上游删记录不留因，因此“REST `/untrust`、桌面 UI 撤销、手动删除信任记录文件”三种外部撤销在 `GET .../trust=false` 上是同一观测结果，兼容层统一将其视为撤销并持久化 `user_opt_out`，不再自动改回。若用户撤销后又在两次启动之间自行改回 `trusted=true`，App 看到的是已信任状态，直接复用且无需改动。官方修复并拆除补丁后，已写入的上游信任记录是合法上游数据，保留无害；App 自身的 `kimipocket_upstream_compat` prefs 文件可随补丁删除（若整拆时希望一并清掉该 SharedPreferences，可在拆除说明中原生清理）。

### P2-3 原生集成契约（供 `MainActivity` / `KimiService` 调用）

以下 API 均在 `com.kimbox.upstreamcompat.WorkspaceTrustCompat`（全部 `@JvmStatic`），并在 `UpstreamCompat` 门面上有同名透传：

- `ensureDefaultWorkspaceTrusted(context, port, token, isEngineAlive = { true }): Boolean`：原签名不变；返回 `trusted` 布尔。开关关闭或 `userOptOut` 时立即返回 `false`、0 次网络请求。`KimiService` 启动流程在 `token != null` 后、发布 `KimiState.url` 前的后台引擎线程调用，并用 `WorkspaceTrustCore.shouldPublishEngineUi(...)` 保证引擎退出/被替换/服务停止时不发布死引擎 URL。
- `isAutoTrustEnabled(context): Boolean` / `setAutoTrustEnabled(context, enabled: Boolean): Boolean` / `isUserOptOut(context): Boolean`：开关与撤销标记读写。`setAutoTrustEnabled` 只做本地同步 `commit()`（无网络，主线程安全）并返回**持久化是否真实成功**（Kotlin 语句位置调用完全兼容原 `Unit` 签名）：`true` 走 `reEnableState`（清 `userOptOut` 与 `pendingRevocation`、重置 `observedRoot` 基线）；`false` 只关开关、不清 `userOptOut` 也不动 `pendingRevocation` 或服务端既有信任。`commit=false` 或读异常时返回 `false`（绝不吞掉后伪报成功）；`isAutoTrustEnabled` 读取异常或 poison 时 fail-closed 返回 `false`。`MainActivity` 设置弹窗的「关闭自动信任」「开启并恢复信任」只在返回 `true` 时显示成功 Toast（且仅 `true` 分支发送 `ACTION_TRUST_WORKSPACE`），失败显示「本地偏好保存失败…请重试（若持续失败请重启 App）」；设置弹窗内确认「撤销信任」时先在本线程同步调 `revokeDefaultWorkspace(context, null, null)` 做纯本地落盘并复核 `userOptOut && pendingRevocation`，落盘失败直接报「本地撤销意图保存失败，未提交撤销」且不发服务 Intent；落盘成功后再发 `ACTION_UNTRUST_WORKSPACE` 并附 `EXTRA_PENDING_ONLY_REVOKE=true`（不吞 `startService` 异常，服务未启动成功时明确提示“撤销意图已持久化，但撤销服务未启动；将在下次引擎就绪时优先撤销，也可稍后重试”）。
- `revokeDefaultWorkspace(context, port: Int?, token: String?, isEngineAlive = { true }): Boolean`：**fresh direct** 撤销入口（`untrustDefaultWorkspace` 委托给它，仅用于用户显式直接 API 或服务 fresh 请求，不用于 UI 延迟后台 worker）。**每次调用都先同步落盘新意图 `userOptOut=true`、`pendingRevocation=true`**（不进 `ioLock`、不等在途网络 ensure，不受旧 `lastRevokeCancelled` 或 re-enable 限制），停机（`port=null`/`token=null`/引擎不存活）立即返回 `false` 并留待下次引擎就绪处理；在线时在 `ioLock` 内执行撤销 + `GET` 复核 `trusted==false` 后返回 `true`，失败保留 `pendingRevocation` 返回 `false`。在线执行时只按规范目录（及已知目标 ID）在 `listWorkspaces` 中 `singleOrNull` 匹配原目录，找不到或同路径 ID 不符则保留 pending 重试，**不创建新工作区、不撤销其他目录**。
- `revokePendingWorkspace(context, port: Int?, token: String?, isEngineAlive = { true }): Boolean`：**pending-only worker** 入口（`UpstreamCompat.revokePendingWorkspace` 同名门面透传，供 `KimiService` 后台线程调用）：只处理仍存在的 `pendingRevocation=true`；`pendingRevocation=false` 时 0 HTTP、0 prefs 写入并返回 `false`；离线保留 pending 返回 `false`；在线在 `ioLock` 内 `persistIntent=false` 撤销并复核，期间用户手动恢复则立即取消且不覆盖恢复状态。
- UI 状态：`isPendingRevocation(context): Boolean` 与 `getTrustUiState(context): TrustUiState`（字段 `autoTrustEnabled`、`userOptOut`、`pendingRevocation`、`revokeStatus`（枚举 `NONE` / `WAITING_ENGINE` / `FAILED_RETRYABLE` / `CONFIRMED_REVOKED`）、`lastOutcome`、`lastDetail`、`lastDurationMs`），供设置页一次读取快照区分等待引擎、可重试失败与已确认撤销。
- `consumeFirstTrustNotice(context): Boolean`：线程安全地消费一次 `pending_first_trust_notice`（返回一次 `true` 并同步清 `false`），供 UI 轮询或 `onResume` 显示一次性轻提示。提示文案已明确披露：**信任后项目级 `.mcp.json`（项目根目录）、`.kimi-code/mcp.json`、`.kimi-code/local.toml` 中的权限规则以及项目说明（`AGENTS.md` 等）可能被加载**（对应上游 `resolveMcpJsonPaths` 与 `ProjectPermissionRulesService.loadFromDisk`：权限规则文件为 `<projectRoot>/.kimi-code/local.toml`；项目权限规则在未信任时 `loadFromDisk` 直接跳过）。
- `getLastOutcome(context): String`（`never_run` / `trusted_existing` / `trusted_wrote` / `opted_out` / `disabled` / `engine_inactive` / `budget_exhausted` / `failed` / `revoked`）与 `getLastDurationMs(context): Long`：供设置页副标题/诊断读取。

## 已实测验证（KCC 2.11.0 真引擎 + 编译后的真实 Kotlin 代码 + 手机 UA Chromium）

（以下真引擎 live、重启持久化与 A/B UI 对照均已在顾问安全加固后的最终代码上重新执行通过。）

### 纯 JVM 与 HTTP 层测试

- 补丁自带 `WorkspaceTrustCompatTest`（**52 项纯 JUnit4**，不依赖 Robolectric/`org.json`/`android.util.Log` 运行时，可在无 `-I integration.gradle` 下直接跑；实际运行挂入 test sourceSet，当前默认无 `-I` 的 `testDebugUnitTest` 实测 **52 项**，上一轮 376 冻结基线时曾为 49 项）：
  - 原有 14 项登记/安全边界测试全部保留：首次登记+信任、复用已有 implicit `wd_` 工作区不重复建 `wm_`、已信任跳过写、重复启动幂等、**不触碰/不信任无关目录**、list 失败不盲建、写信任失败返回未确认供上层重试、路径规范化与非法相对路径拒绝、**文件系统根目录 `/`（含 `//`、`///`）硬拒绝且 0 次网关调用**、创建响应目录路径不一致时不信任错误 id、**按目录路径派生幂等键在外部↔内部目录路径切换时互不顶包**、**list 中 `.`/`..`/点开头/斜杠注入/空/超长 id 在任何 getTrust 前拒绝**、**create 响应 `.`/`..` 不触发 trust**、**`shouldPublishEngineUi` 真值表与真实 OS `Process` 存活/退出/进程归属替换组合**。
  - P2-3 新增 15 项策略状态机与预算/超时降级测试（用注入式假单调时钟与假睡眠器，零真实等待）：
    1. 首次自动信任写入 `observedRoot`/`everAutoTrusted`/`pendingFirstTrustNotice`，模拟消费后重启只读信任不重复提示、不重复 POST trust；
    2. **外部撤销后持久化 `userOptOut=true`，后续 3 次重启 0 新增网关调用、绝不静默重信任**，同时 `shouldPublishEngineUi` 保持 true（不阻塞引擎 UI 就绪）；
    3. **手动恢复完整闭环**（首次自动信任→外部撤销→`userOptOut=true`→共享 `reEnableState` 重置基线并清撤销→立即重新 POST trust 成功且不重复首次提示），直接覆盖“旧基线把恢复误判为再次撤销”的回归；
    4. 偏好关闭时 0 次网关调用、不写 `userOptOut`；
    5. 运行中途（list 完成后）用户关闭开关 → POST trust 前二次检查命中并中止写信任；
    6. 运行中途并发撤销（`getTrust` 返回后落盘 `userOptOut`）→ POST trust 前命中并放弃写信任；
    7. 写信任持续失败 → 有界 3 次尝试返回 `FAILED`，**不误标 `userOptOut`**，下次启动恢复后能正常自动信任；
    8. 瞬时 HTTP 500 `POST trust` 两次后第 3 次成功 → 退避重试成功且不产生虚假撤销；
    9. 首次观察到已被手动信任（收养基线）→ 不写 trust 不弹首次提示、记录 `observedRoot`，之后外部撤销同样能识别并持久化 opt-out；
    10. 外部存储↔内部回退切换规范化根路径变化 → 不同 `observedRoot` 不误判撤销；
    11. 策略模式下依然只信任默认 `workspace/`、绝不触碰无关目录；
    12. **预算耗尽不杀也不阻塞真实 OS 引擎进程**：对 `ProcessBuilder("sleep","30")` 真实存活子进程做 `isEngineAlive` 谓词，慢失败网关在 800ms 假时钟预算内精确停在预算边界返回 `BUDGET_EXHAUSTED`，子进程仍 `isAlive==true`、不写 `userOptOut`；
    13. 预算在退避中途耗尽 → 不再发起下一轮新尝试（第 2 次失败后退避撞预算即停，`attempts=2`、`durationMs=500`）；
    14. 退避期间引擎死亡 → ≤100ms 分片内中止，返回 `ENGINE_INACTIVE` 且不再发新请求；
    15. `isEngineAlive` 谓词抛异常（fail-closed）、`"/"`/`"//"`/空/相对路径非法输入、`budgetMs=0` → 全部在 `gatewayFactory` 实例化之前直接返回失败，0 次 HTTP。
  - 二次复审增加目录回退、工作区 ID 变化、同目录再次提交 3 项。
  - RW 复审轮次新增的 20 项持久化真实性、在途竞态与撤销入口契约测试（与上面 14 + 15 及二次复审新增 3 项合计 **52 项**：14 + 15 + 3 + 20 = 52）：
    1. **开关与存储 fail-closed**（4 项）：`getTrust` 在途关开关阻止随后的 `POST trust`（服务端已信任时不写 trust 但如实返回服务端 trusted）；list/`getTrust` 前后偏好读取抛异常均 fail-closed 0 trust POST；`PolicyStore.save` 失败不伪报撤销 pending；关闭开关不与显式撤销意图混同（不清 `userOptOut`/`pendingRevocation`）。
    2. **离线/在线撤销与恢复取消**（8 项）：显式撤销独立于开关且先落盘；停机离线撤销在下次引擎就绪 `ensure` 中最优先执行（即使 `autoTrustEnabled=false`）；在线撤销失败保留 `pendingRevocation` 可重试且不自动改回信任；撤销预算耗尽保留 pending 且不影响引擎进程存活与 UI 就绪判定；`POST untrust` 前恢复取消撤销；`reEnableState` 清掉排队离线撤销且不重复首次提示；list/复核期间并发关开关+离线撤销均不写 trust；并发关开关与撤销意图下撤销意图持久不丢。
    3. **复核与落盘窗口收敛**（4 项）：`reEnable` 与 fresh revoke 维护 `lastRevokeCancelled` 字段写入（仅兼容写入，撤销/ensure 决策不读取它）；复核 `GET` 期间恢复不覆盖恢复后的 `userOptOut`/`observedRoot` 基线；`persistIntent=false` 绝不重放已取消或已完成的撤销意图；`POST untrust` 与复核 `GET` 之间用户恢复则停止剩余重试。
    4. **Round 4 fresh direct vs pending-only 分离**（4 项）：fresh direct（`persistIntent=true`）在撤销后恢复再直接调用仍能正常落新意图并执行 untrust；pending-only（`persistIntent=false`）在无 `pendingRevocation` 时不创建意图、0 网关调用；pending-only 在 list 期间被恢复取消则 0 `POST untrust`；pending-only 在复核 `GET` 期间被恢复取消则保留最新恢复意图并返回取消结果。
- 同目录仓内 Robolectric 测试（位于 `upstream-compat/tests/com/kimbox/`，已挂入 test sourceSet 随默认无 `-I` 的 `testDebugUnitTest` 运行，单拆问题 5 或整拆时由 profile `deleteFile`）：
  - `WorkspaceTrustIssue36Test`（**13 项**，真实 loopback HTTP 契约）：端到端请求序列与头断言、尾斜杠归一复用、500 与业务错误恰好 3 次有界重试、302 不带 Bearer 跳转、`../` id 拒绝、root 不符不信任、特殊字符 token 只进 header、非法输入 0 请求跳过、**引擎中途死亡后 1.2s 内 0 追加带 token 请求**、`.`/`..` id 零 `/trust` 请求、**慢响应服务器在整体预算内快速中止**、**谓词抛异常与符号链接目录 fail-closed 零 HTTP 请求**、**每 60ms 滴 1KB 慢速分块响应体在 700ms 总预算内切断且不重试新连接**。
  - `WorkspaceTrustSettingsIssue36Test`（**22 项**，含无效响应复核、真实 SharedPreferences/设置弹窗与 MockWebServer）：开关/手动恢复清 opt-out、首次提示只弹一次、离线撤销落 `userOptOut+pendingRevocation` 且不混同开关、pending 跨重载与 `RevokeUiStatus` 映射、`ioLock` 排队 worker 被取消不复活、**`commit=false` poison 拦截 trust POST 且仅真实全量 commit 后恢复**（含预提交基线捕获）、开关/撤销本地落盘失败的错误 Toast 与不误发 Action、UI 撤销先落盘后派发、延迟 worker 在 `getExternalFilesDir` 调度点被取消后 `ensure` 恢复、fresh direct 3 个反例（撤销后恢复再直接撤销、仅开开关后直接撤销、模拟进程重启后忽略遗留 `last_revoke_cancelled=true` 仍执行 fresh 撤销）、pending-only 无 pending 0 HTTP 0 写、pending-only 等锁中被恢复取消 0 untrust、新旧 pending-only worker 交错收敛单次 untrust、服务 Action `EXTRA_PENDING_ONLY_REVOKE` 区分 fresh 与 UI pending-only。
  - `OfflineRevocationNativeIssue36Test`（**2 项**，原生 `KimiService`/`MainActivity` 接线）：服务离线撤销同步落盘 `userOptOut`+`pendingRevocation`；UI pending 时按钮显示「重试撤销信任」且点 positive「开启并恢复信任」清 `userOptOut`/`pendingRevocation` 并发 `ACTION_TRUST_WORKSPACE`。

### 真引擎闭环与重启持久化（隔离临时 HOME，独立 loopback 随机端口）

1. 全新 KCC 2.11.0 启动，`GET /api/v1/workspaces` 实测为空 `items: []`（负面对照成立）。
2. 对真实运行中的 KCC 跑**编译后的** `WorkspaceTrustCompat`（经 `UpstreamCompat` 同一实现）→ 返回 `true`，磁盘生成默认 `workspace/` 目录，KCC `GET /workspaces` 恰好有 1 个该目录路径的工作区（`kind="managed"`、`visibility=["desktop","cli"]`），`GET .../trust` 为 `true`。
3. 信任落盘在 `<HOME>/.kimi-code/workspace-trust/wd_workspace_<sha256(规范化目录路径)[:12]>`（无扩展名），JSON 内上游字段 `root`（即目录路径）与 `trustedAt` 正确。
4. 以该 `workspace_id` 调官方 `POST /api/v1/sessions` 创建会话成功（`code=0`），`session.cwd` 等于该默认目录。
5. 再跑一次兼容逻辑：`wm_` id 不变、同目录路径的工作区仍为 1 个（不重复建）。
6. SIGTERM 停掉 KCC 后用同一 `HOME` 重启：`workspace` 仍在且 `trust` 仍为 `true`。

### 真引擎 A/B UI 对照（手机 UA Chromium，同机两条全新隔离 HOME，均操作到「新建会话」）

- **A 组（上游原版、不调用兼容补丁）**：
  - 跳过首次引导点「新建会话」：项目 chip 为「添加项目」（无默认工作目录），不是「默认工作目录」。
  - 模拟用户在目录选择器确认添加（发与前端 `addWorkspace` 完全相同的 `POST /workspaces`）后刷新进入新会话：前端自己请求的 `/trust` 响应为 `false`，页面弹出底部「信任此项目」面板（文案含「信任前，你无法向此项目发送消息…」、按钮 `A. 信任此项目` / `B. 拒绝`），输入框被遮挡无法正常输入。
- **B 组（先对同一真实 KCC 跑编译后的 `WorkspaceTrustCompat`）**：
  - 同样跳过引导点「新建会话」：顶部副标题和底部 chip 直接是**「默认工作目录」「本地」**，前端自己请求的 `/trust` 响应为 `true`，**不出现**「信任此项目」面板，也不出现「请先选择工作空间」弹窗。
  - `.ProseMirror` 可正常聚焦输入，实测键入草稿成功且文本留在输入框内（页面仅余测试环境未登录账号的正常「登录」提示，与目录信任无关）。

## 拆除（只拆问题 5）

见 `upstream-compat/README.md`《只拆问题 5（默认工作区自动登记并信任）》。整目录拆除见同文件《整目录一次拆净》第 5 步。
