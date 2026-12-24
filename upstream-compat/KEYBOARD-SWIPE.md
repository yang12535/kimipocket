# Issue #36 问题 1：安卓输入法左右滑光标焦点逃逸补丁

## 拆除清单（官方修复后）

本问题所有补丁文件均独立收敛，不依赖其他补丁：

1. 删除 `upstream-compat/assets/upstream-compat/composer-arrow-guard.js`（若目录为空一并删目录）。
2. 删除 `upstream-compat/android/com/kimbox/upstreamcompat/KeyboardSwipeCompat.kt`。
3. 删除 `upstream-compat/tests/keyboard_swipe_verify.cjs` 与本文档 `upstream-compat/KEYBOARD-SWIPE.md`。
4. 当前采用 **`UpstreamCompat.onPageFinished` 统一转发**（主线已按方案 2 接线）：删除 `UpstreamCompat.kt` 的 `onPageFinished` 里的 `KeyboardSwipeCompat.onPageFinished(webView, url)` 一行即可。`MainActivity.kt` 和 `RemoteControlActivity.kt` 里的 `UpstreamCompat.onPageFinished(view, url)` 同时供问题 3 的 `Ctrl+,` 守卫使用——只有连同问题 3 一起拆（或整目录拆除）时才删这两处，整目录步骤见 `upstream-compat/README.md`。

`android/app/build.gradle.kts` 已经把 `upstream-compat/android` 与 `upstream-compat/assets` 挂入 sourceSet，无需为本补丁修改 Gradle 或 `AndroidManifest.xml`。

## 接入方式与统一转发调用关系

**假定与适用范围**：`KeyboardSwipeCompat.onPageFinished(webView, url)` 假定只在展示 KCC 页面的 WebView 上调用。本项目的两个 KCC WebView 都适用：

- `MainActivity.web`（本机 loopback 引擎页 `http://127.0.0.1:<当前引擎端口>/...`；设备切换由 `DeviceSwitchCompat` 拉起 `RemoteControlActivity` 加载官方远控页，不在 `MainActivity.web` 内加载官方远控页）
- `RemoteControlActivity.web`（独立 WebView profile 加载的官方 `https://code-rc.kimi.com` / `https://code-rc.kimi.ai` 远控页）

它**不检查 `url` 域名**是刻意设计：`evaluateJavascript` 只在主 frame 执行，而脚本内部只在 `e.target.closest('.ProseMirror[contenteditable="true"]')` 命中时才处理 `ArrowLeft/ArrowRight`，在非 KCC 页面上天然惰性无副作用。

两种接线方式二选一即可（**本项目主线已选方案 2，不要在 Activity 里再直接调 `KeyboardSwipeCompat` 造成重复注入**）：

1. **直接调用**：在 `MainActivity.kt` 和 `RemoteControlActivity.kt` 各自的 `WebViewClient.onPageFinished` 里调用 `KeyboardSwipeCompat.onPageFinished(view, url)`。
2. **由 `UpstreamCompat.onPageFinished` 统一转发**：在 `UpstreamCompat.kt` 增加：

   ```kotlin
   @JvmStatic
   fun onPageFinished(view: WebView, url: String?) {
       KeyboardSwipeCompat.onPageFinished(view, url)
   }
   ```

   然后 `MainActivity` 与 `RemoteControlActivity` 的 `onPageFinished` 统一调用 `UpstreamCompat.onPageFinished(view, url)`。调用链为：
   `MainActivity/RemoteControlActivity.WebViewClient.onPageFinished` → `UpstreamCompat.onPageFinished` → `KeyboardSwipeCompat.onPageFinished` → `KeyboardSwipeCompat.install` → `webView.evaluateJavascript(cachedJs)`。

不要对同一次 `onPageFinished` 同时走上面两条路径（会因 JS 幂等标志 `window.__kimboxImeArrowGuardV1` 而安全无副作用，但多做一次无用的 IPC）。`KeyboardSwipeCompat.install(webView)` 与 `onPageFinished(webView, url)` 等价，供需要手动立即注入的场景使用。

**生命周期**：

- SPA 内 `history.pushState` / hash 路由切换：`window` 与 `document` 不重建，挂在 `window` 上的监听器持续有效，无需在 `doUpdateVisitedHistory` 重注入。
- 页面 reload / 跨源跳转：`window` 重建，原监听器销毁，由下一次 `onPageFinished` 重新注入；JS 字符串缓存在 `KeyboardSwipeCompat.cachedScript` 内存中，重复注入不重复读 assets，且幂等。

## 根因链与证据边界

- **已证实（KCC 2.11.0 源码 + 本地真实 2.11.0 引擎 Chromium 复现）**（源码包 `@moonshot-ai/kimi-code` 2.11.0 对应 tag；本地调研时曾解压到仓库外临时目录核对行号，该临时目录不属于补丁内容）：
  - 输入框是 ProseMirror `.ProseMirror[contenteditable="true"]`（`role="combobox"`），创建在 `packages/app-composer/src/runtime/createEditor.ts`（`handleKeyDown: (_view, event) => options.handleKeyDown(event)` 第 544 行；`blur` 回调 555-559 行；`compositionstart/end` 转发 666-669 行）。
  - `packages/app-components/src/composer/Composer.vue`：
    - `handleKeydown` 第 2132 行起：第 2133 行 `isComposingKeyEvent(e)`（`isComposingText || e.isComposing || e.keyCode === 229`，2110-2111 行）直接 `return false`；`isComposingText` 在 `compositionend` 后由 `setTimeout(..., 0)` 清零（2102-2107 行）。
    - Slash 菜单（2178-2200 行）与 mention 菜单（2222-2244 行）只消费 `ArrowUp/ArrowDown/Enter/Tab`；`Escape` 在菜单/弹层打开时消费（2144-2164 等），`createEditor.ts:546-550` 也对 Escape 调用 `preventDefault()`（实测空间导航开启时 Escape 不 blur）。
    - `ArrowRight` 仅在 `Tab` 或 `ArrowRight` 且无 Shift/Alt/Meta/Ctrl 且 `acceptPromptPrediction` 成功时 `preventDefault` 并返回 `true`（2248-2258 行）；普通 `ArrowLeft` 和越界/普通 `ArrowRight` 最终返回 `false`，交给浏览器原生行为。
  - `packages/app-composer/src/runtime/plugins.ts:146-155`：`keymap` 只绑定 `Mod-z/y`、`Cmd-ArrowLeft/Right`（跳文本块首尾）和 `baseKeymap`（含 `Mod-ArrowLeft` 等；无裸 `ArrowLeft/ArrowRight`），裸水平方向键不消费。
  - `beforeinput`/`input`：KCC 不在 `beforeinput` 拦截水平方向移动；光标移动走 DOM Selection，文字上屏走 ProseMirror 的 DOM 变更/`beforeinput insertText` 读取当前 selection。
  - 焦点顺序（`Composer.vue` 工具栏 DOM 顺序）：`.ProseMirror` → 左侧添加/附件按钮（`IconButton` `+`，3745-3749 行附近）→ `.perm-pill`（`role="button" tabindex="0"`，3752-3758 行）→ 右侧 `.toolbar-right`（3831 行起）：`.ctx-group` 上下文环（`<button class="ctx-group ctx-trigger">`，3833-3849 行；或 `span.ctx-group tabindex="0"`，3851-3858 行）→ `.model-pill` 模型按钮（3863/3878 行）→ `.send` 发送按钮（`<button class="send">`，3961-3966 行）。
  - 移动端 slash / mention BottomSheet 搜索框是普通 `<input role="combobox">`（4069-4084、4104-4119 行），不走 ProseMirror；本补丁只匹配 `.ProseMirror`，不影响这两个搜索框（其菜单上下选择由菜单项方向键/输入框原生处理）。
  - 文本末尾继续 `ArrowRight` 时 Blink 编辑器不消费按键（实测 `keydown.defaultPrevented === false`），进入 `KeyboardEventManager::DefaultNavigationKeyEventHandler` → `SpatialNavigationController::HandleArrowKeyboardEvent`。
  - 空间导航开启时，实测末尾第 1 个 `ArrowRight` 就触发 `.ProseMirror` `focusout`，焦点跳到 `<button class="send">`（本机几何；真机也可能落到 `tabindex="0"` 的 `.ctx-group` 上下文按钮）。焦点离开 `contenteditable` 后 Android 软键盘收起，后续连发方向键全部打在按钮上，形成“像 Tab 一样切到上下文、要反复点很多下才恢复”。
  - 真机上下文中 `.ctx-group` 按钮带 `@click.stop="toggleCtxCard"`（3844 行）：残余队列中若夹杂 Enter/Space 或空间导航确认键落在该按钮上会直接打开上下文卡片；若落在 `.send` 且 `canSend` 为 true（3965 行）理论上有误触发送风险（方向键本身不触发 click，但焦点逃逸+后续触摸/按键混排会）。
- **已证实（Chromium Android WebView 源码）**：
  - `AwContents.java` 注册 `ImeEventObserver.onBeforeSendKeyEvent`（源码约 `:1251`/`:1354` 注册段，顾问复审核对），注释明确为 “Listen for dpad events from IMEs (e.g. Samsung Cursor Control)”；只要 IME `sendKeyEvent` 发出 `ACTION_DOWN` 的 `KEYCODE_DPAD_LEFT/RIGHT/UP/DOWN/CENTER`（Android keyCode 21/22/19/20/23），就调用 `mSettings.setSpatialNavigationEnabled(true)`。触摸屏设备该值初始为 `false`；触摸按下会将其关回 `false`（`AwContents.java:4900` 附近，纠正早期“刷新/生命周期内永久置位”的不精确表述），但**每次键盘按键连发又会重新打开并贯穿该次连发**——长滑尾部的几十个残余按键正是处在这段空间导航开启窗口内。
  - `WebView.dispatchKeyEvent`（`AwContents.java` 同名判断段，约 `:4879`）也有同样逻辑，因此只重写 Activity/WebView 的 `dispatchKeyEvent` 拦不到 IME 的 `InputConnection.sendKeyEvent` 路径。
  - `ThreadedInputConnection` 的 `sendKeyEvent` 投递直接 `mHandler.post { ... }` 并向输入法立即 `return true`：一是**无背压**（长滑产生的几十上百个事件在主线程队列积压，对应“拖动过长缓存了很多偏移量”，执行时相邻键仅隔 1–3ms）；二是**IME 收不到 DOM `preventDefault` 的布尔返回值**（拦截 DOM 事件只影响 Blink 默认动作，不会把“已处理/未处理”回传给输入法）。
  - 在 Blink 中，未被 `preventDefault()` 的 `ArrowLeft/Right` 一旦编辑器未处理（`DefaultHandled()==false`），就会触发空间导航；一旦被 `preventDefault()`，`DefaultKeyboardEventHandler` 直接 return，不再进入空间导航。
  - Android `KEYCODE_DPAD_LEFT/RIGHT`（21/22）经 Chromium 事件工厂映射为 DOM `key='ArrowLeft'/'ArrowRight'`、`keyCode=37/39`。
- **真机实测（RMX3700，Android 15，默认输入法 `com.tencent.wetype` 微信输入法）与用户机制澄清**：
  - 用户明确机制：问题 1 的左右滑动是**输入法“识别外接键盘的模拟键盘候选”适配通道**（手机模拟电脑手感类型）发出的方向键，而非普通触屏文字选择。真机验证与此一致：
    - **模拟键盘候选窗开启时**（浮动候选窗显示 `ni'hao`、`1 你好 2 …` 候选条，软键盘面板收起但 IME 输入连接保持）：候选拼音由微信输入法自己的候选窗维护，**不写入 ProseMirror DOM、不触发 DOM `compositionstart`**。此时连发 10 个 `DPAD_RIGHT`（keyCode 22）+ 3 个 `DPAD_LEFT`（keyCode 21），真机截图确认候选条展开多行候选网格且绿色高亮在候选间移动，同时通过临时诊断构建抓到的 **WebView DOM `keydown` 为 0 条**——说明这些翻候选按键在 IME 内部就被消费，根本不进网页。
    - **候选窗未开（光标移动态）**：临时诊断构建连发 40 个 `DPAD_RIGHT` 到达 WebView DOM，实测 40 个 DOM 事件均为 `key='ArrowRight'`、`keyCode=39`、`isComposing=false`、`target` 为 `.ProseMirror`；最终干净正式包（无诊断日志）非组合态下 5 个 `DPAD_LEFT` 从 `案 bcdefghij你好|` 精确左移 5 字落在 `案 bcdefg|hij你好`（`g` 与 `h` 之间），40 个 `DPAD_RIGHT` 连发稳定停在末尾且发送按钮不获焦。
  - 环境记录（不作为根因前提）：该机 `dumpsys input` 存在 `uinput_nav`（`IsExternal: true`，`KeyboardType=1`——Android 常量中 `1` 是 `KEYBOARD_TYPE_NON_ALPHABETIC` 非字母导航键设备，`2` 才是字母键盘；该机 `/dev/uinput` fd 由 ColorOS 指纹 HAL 进程持有）及 `ukee` 外设节点。不能仅凭 `uinput_nav` 断定外接蓝牙键盘；护栏是否生效取决于未消费方向键是否进入 WebView，与具体外设品牌无关。
  - **未抓 Binder 调用栈的边界**：未 hook 微信输入法进程内部 `InputConnection.sendKeyEvent` 的 Java/Binder 调用栈，上述结论来自 DOM 事件、IME `dumpsys` 状态、候选窗渲染与焦点轨迹的直接证据。

### 为什么去掉了初版的「组合态放行」和「30ms 宽限期」（重要复盘）

初版护栏对 `state.composing || e.isComposing || keyCode==229` 直接放行，并在 `compositionend` 后保留 30ms 宽限期（当时设想避免干扰候选翻页与上屏后首键）。在真机联调与真实 KCC 2.11.0 + Chromium `--enable-spatial-navigation` + CDP 可信组合接口（`Input.imeSetComposition` / `Input.insertText` / `Input.dispatchKeyEvent`）下被证伪：

- **证伪 1（`compositionend` 后 30ms 宽限期漏掉整批积压键）**：模拟 IME 上屏 `Input.insertText('你好')` 后立即连发 20 个 `ArrowRight`（模拟积压队列 1–3ms 间隔）。无护栏与初版护栏**全部**在第 1 个键（距 `compositionend` 仅 **0.8ms**，因宽限期未 `preventDefault`）就把焦点从 `.ProseMirror` 移到了 **`BUTTON.send`（发送按钮）**，后续 19 键全部打在 `BUTTON.send` 上（`fo:1`）。而 `compositionend` 一旦触发，候选选择已经结束，选字用的是数字/空格而非裸左右方向键——这 30ms 宽限期对选字没有任何保护价值，却恰好把积压队列最密集的前几十毫秒暴露给空间导航。
- **证伪 2（组合态边界放行本身也会触发空间导航）**：在 `Input.imeSetComposition` 激活的真 DOM 组合态下，于文本末尾连发 30 个 `ArrowRight` 或 20 个 `ArrowLeft`。初版护栏下：
  - 右移：第 1 键 `isComposing=true` 被放行，触发 `compositionend` 并逃逸；第 2 键（1.9ms 后，`isComposing=false`）落在 30ms 宽限内再放行 → 焦点落到 `BUTTON.send`（仅去掉宽限期但仍保留 `isComposing` 放行也不能完全解决 A/C 中的组合态边界逃逸）。
  - 左移：20 个左键中有 **19 个 `isComposing=true`**，但第 1 个未拦截的左键在边界处直接把焦点推到了左侧 **`composer-attach`（`+` 附件按钮）**。
- **组合中光标不在边界时的对照**：光标在组合串内部（offset=2）时按左键，原生行为不会立即 `focusout`（`ce:0`）；一旦 `preventDefault` 并交给 `Selection.modify`，组合同样保持不中断，随后 `Input.insertText` 正常提交。
- **统一拦截候选版的完整矩阵（最终采用）**：对上述 A/B/C/D/E 全部场景，最终护栏 100% 保持 `document.activeElement` 为 `.ProseMirror`、`focusout=0`、所有测试方向键 `defaultPrevented=true`：
  - 场景 A（组合中 30 右）：组合未被提前结束（`compositionend=0`），文本仍为 `abcdefghijnihao`。
  - 场景 B（上屏立即 20 右）：文本精确为 `abcdefghij你好`。
  - 场景 C（组合中 20 左）：焦点不跑向 `+` 附件按钮。
  - 场景 D（组合串内光标初始 `selectionStart=2`，左移 3 次后 `insertText('CD')` 再 20 右）：方向键阶段 `compositionend=0`、`focusout=0`、焦点在编辑器；`insertText` 一次性提交（`compositionend` 共 1 次）后文本精确为 **`abcdefghijCD`**，再 20 连右文本不变且焦点不逃逸。
  - 场景 E（预编辑选区 `imeSetComposition(selectionStart=0, selectionEnd=3)` 高亮后 3 右再 `insertText('你好')`）：方向键阶段 `compositionend=0`、`focusout=0`、组合不被打断；提交后文本精确为 **`abcdefghij你好`**（不含裸拼音 `nihao`）。无护栏下的焦点逃逸由上节 `ctrlCommit` 负面对照（`insertText` 与并发连发竞态下 `activeIsEditor=false`）证明。
  - A/B/C/D/E 五个场景均已固化在 `keyboard_swipe_verify.cjs` part 1 自动断言中（不只靠人工截图）：A 额外断言连发后显式 `insertText('你好')` 精确得到 `abcdefghij你好` 且全程仅 1 次 `compositionend`、0 次 `focusout`。
- **为什么不会误伤已测模式下的输入法候选**：在**本机（RMX3700）微信输入法「模拟键盘候选」模式**下，候选窗开启时的方向键由 IME 自身 `onKeyDown` 消费（真机诊断构建实测 0 条 DOM `keydown`）；`sendKeyEvent` 异步投递立即返回 `true`，IME 本来就不读 DOM `preventDefault` 结果；数字选字、Space、Enter、Tab、`-`/`+`/`[`/`]` 和上下方向键全部不在护栏处理范围内。因此在该已测设备与模式下，“凡进入编辑器 DOM 冒泡且未被 KCC 消费的水平左右键，都是留给编辑器移动光标的键”这一边界与输入法契约一致。
- **不能外推到所有输入法的边界（诚实声明）**：若其他输入法把候选拼音串放进 WebView DOM 组合，并**依赖浏览器对未消费左右方向键的默认动作**在拼音串内移动候选光标（而不是自己在 IME 内消费或用 `setComposingText` 更新选区），这些到达 DOM 的水平左右键会被护栏转为编辑器 `Selection.modify`，可能改变其组合选区或提交时机。这类输入法未逐一实测。另外精确到事件字段：`key='Unidentified'` 且 `keyCode/which=229` 的 process-key 标记放行；若 `key='ArrowLeft'/'ArrowRight'`，即使 `keyCode=229` 也按方向键处理（`arrowDirection` 先匹配 `key`）；若 KCC 先消费并设了 `defaultPrevented=true`，护栏一律不碰。

## 为什么用“无频率阈值”的确定性边界护栏，而不是“突发连发检测”

JS 方案不按事件间隔阈值区分“单次方向键”和“IME 滑动连发”，因为对输入框内**所有未被 KCC 消费的普通/Shift 水平方向键**统一用 `Selection.modify` 执行原生等价行为，同时 `preventDefault()`：

- 正常单次 `ArrowLeft/Right`：光标移动完全等价于原生。
- 长按连发 / 硬件键盘自动重复：同样平滑移动并在首尾钳制，不会越界。
- `Shift+ArrowLeft/Right`：用 `selection.modify('extend', ...)` 保留扩选。
- 连发 200 次：光标最多停在 0 或末尾，焦点永不离开 `.ProseMirror`，残余事件不会激活上下文/发送按钮，键盘不关闭。
- 因此不存在“阈值设高了漏拦、设低了误伤长按”的两难，也无需延迟到 `requestAnimationFrame`（避免下一次 `commitText`/`insertText` 读到旧光标）。

## 精确边界（不误伤清单）

`composer-arrow-guard.js` 全部条件同时满足才拦截：

1. 监听在 `window` **冒泡阶段**（`capture=false`）且 `!e.defaultPrevented`：KCC / ProseMirror 已消费的事件（空输入接受 prompt prediction 的 `ArrowRight`、菜单快捷键等）一律不碰。
2. 只处理 `key === 'ArrowLeft'/'ArrowRight'`（兼容 `key === 'Unidentified'` 且 `keyCode === 37/39`），其余按键一律忽略；`key='Unidentified'` 且 `keyCode/which === 229` 是 IME process-key 标记，自然匹配不到方向键而放行。不拦 `Tab`、不拦 `Enter`、不拦上下方向键、不拦数字/空格选字。
3. `e.altKey || e.ctrlKey || e.metaKey` 直接跳过：保留硬件键盘按词移动/系统快捷键。`Shift` 不跳过，走 `extend` 扩选。
4. **组合态不做特殊放行、无 30ms 宽限期、无组合状态机（防卡死）**：`isComposing=true`、刚触发 `compositionstart` 或刚触发 `compositionend` 的未消费水平左右键同样先 `preventDefault` 再 `Selection.modify`。理由与矩阵证据见上节「为什么去掉了初版的组合态放行和 30ms 宽限期」。护栏不注册 `compositionstart`/`compositionend`/`focusout` 监听，只维护一个只增的 `intercepted` 计数，因此即使 IME 异常漏发 `compositionend` 或编辑器节点在组合中被销毁，也**不存在状态卡住导致护栏永久失效/静音的问题**。
5. 目标限定与「先 `preventDefault` 后移动」的真实顺序：只要求 `e.target.closest('.ProseMirror[contenteditable="true"]')` 命中编辑器，不影响普通 `<input>`、搜索框、按钮、菜单。命中后**先 `e.preventDefault()` 再调 `moveInComposer`**——这样即使 DOM Selection 瞬态不在该编辑器内，Blink 也不会把这次未消费按键转给空间导航（保证焦点不逃逸、键盘不收）。`moveInComposer` 内部检查 `sel.rangeCount > 0`、`anchorNode`/`focusNode` 的父元素都在该编辑器内才真正执行 `Selection.modify`；若这一瞬态检查失败，本次移动返回 `false`（该次光标位移被 `preventDefault` 拦下未移动），但焦点与软键盘状态都不受影响。已实测 `preventDefault()` 不会阻止随后同步执行的 `Selection.modify` 生效。
6. 跨原子节点（如链接/提及 pill `contenteditable=false`）由浏览器 `Selection.modify(..., 'character')` 整颗跳过（已实测不会卡进 pill 内）。
7. 方向语义边界：`Selection.modify(alter, 'backward'/'forward', 'character')` 使用的是 CSSOM Selection 的逻辑方向 `backward`/`forward`，LTR（从左到右）中文、英文、emoji、空段落与原子 pill 文档已做原生逐步等价实测；混合 RTL（双向文本从右往左视觉方向）下逻辑方向与屏幕视觉方向的对应关系**未专项实测**，若后续要支持阿拉伯语/希伯来语 RTL 视觉方向键等价需单独补 RTL 用例验证。

## 复杂 ProseMirror 文档等价性实测（原生 vs 护栏）

测试脚本已并入 `tests/keyboard_swipe_verify.cjs` 的 `runEquivalenceAndLifecycle()`，文档通过**真实 KCC 粘贴事务**（`parseClipboardText` / `pastedTextNode`）生成，无手动改 `innerHTML` 导致的 PM 状态失真：

- **P0**：`甲中😀👨‍👩‍👧Ae\u0301 `（含中文、单 emoji、ZWJ 家庭 emoji、组合音标）+ `link` atom（`link-pill`，`contenteditable=false`）+ `" 中"` + `mention` atom（`mention-file`，`contenteditable=false`）+ KCC 尾部 caret-anchor / ProseMirror-separator 部件
- **P1**：`"二段"` + `pasted_text` atom（单行 >2000 字粘贴生成，`contenteditable=false`）+ `"👨‍👩‍👧B"`
- **P2**：真正的空段落（`<p>` 内只有 `<br class="ProseMirror-trailingBreak">`，`textContent.length === 0`）
- **P3**：`"末段e\u0301终🎉"`

对照组为**不开空间导航、不注入护栏**的原生 Chrome；实验组为 **`--enable-spatial-navigation` + 注入护栏**。两边用相同 CDP `Input.dispatchKeyEvent` 序列并记录每一步 DOM Selection 的 `(anchorNode路径, anchorOffset, focusNode路径, focusOffset, type, collapsed, activeElement)`：

- **右行到底再左行回开头**：右行 47 个位置（含末尾 20 次越界停留）**0 差异**；左行 46 个位置（含开头 20 次越界停留）**0 差异**。左行终点与原生同为 P0 文本节点 `offset=0`。
- **跨段落边界**：`P0 → P1`、`P1 → 空段落 P2`、`空段落 P2 → P3` 都**各 1 步完成**（回程同样各 1 步穿出），不会在 `<p>` 之间多停一步、少停一步或卡住不动；尾部 `<br>` / ProseMirror-separator / caret-anchor 不产生额外停顿。
- **grapheme 粒度（不是 UTF-16 code unit）**：`Selection.modify('character')` 在 Blink 中按 UAX #29 字素簇边界（`TextBreakIterator` character break）前进，与原生 `ArrowLeft/Right` 完全一致：
  - `😀` 跳 `offset 2→4`（1 步跨过 2 个 UTF-16 code unit 代理对）；`🎉` 跳 `5→7`。
  - `👨‍👩‍👧`（2 个 ZWJ 连接 3 个 emoji，共 8 个 UTF-16 code unit）跳 `offset 4→12`，**1 步整体跨过**，不拆成单个人形。
  - `e\u0301`（基字符+组合音符）跳 `offset 13→15`，1 步整体跨过。
  - 全程 0 次代理对拆分、0 次 ZWJ 序列拆分、0 次组合音符拆分（native 与 guard 均为 0）。
- **原子 inline 节点**：3 类 pill（`link` / `mention` / `pasted_text`）在正向和反向都与原生逐步一致：原子前 caret → 原子 `NodeSelection`（ProseMirror 同步后 `Selection.type === 'Range'`，两边 DOM anchor/focus 点逐一相同）→ 原子后 caret；再跨尾部 caret-anchor 直落下一 `<p>` 段首，无卡死。
- **`Shift+ArrowRight` ×40**：连续扩选跨过文本、emoji 与原子节点，40 步 **0 差异**。
- **漏发 `compositionend` 且目标脱离 DOM 也不静音实测**（`keyboard_swipe_verify.cjs` part 1 断言）：对编辑器内子节点派发 `compositionstart` 后，不发 `compositionend`/`focusout` 直接移除该子节点 → 无论 `compositionstart` 期间还是节点脱离后，编辑器内 `ArrowLeft` 都立即被 `preventDefault` 拦截（`intercepted` 按次 +1），且 `document.activeElement` 保持该编辑器。
- **可信 CDP 组合态与积压连发回归**（`keyboard_swipe_verify.cjs` part 1 断言，`Input.imeSetComposition` + 流水线并发 `Input.dispatchKeyEvent`）：无护栏对照在 `insertText` 上屏后立即 20 连右下逃逸（`activeIsEditor === false`）；注入最终护栏后，A 组合态 30 连右（`compositionend=0`、`focusout=0`、文本保持 `abcdefghijnihao`，随后 `insertText('你好')` 精确得 `abcdefghij你好`、全程仅 1 次 `compositionend`）、B 上屏后紧接 20 连右（文本精确为 `abcdefghij你好`）、C 组合态末尾 20 连左（文本保持 `abcdefghijabcdefgh`、`compositionend=0`、`focusout=0`）、D 组合串内 `selectionStart=2` 左移 3 次后 `insertText('CD')` 再 20 右（精确得 `abcdefghijCD`、后续文本不变、全程 `focusout=0`）、E 预编辑选区 `[0,3)` 3 右后 `insertText('你好')`（精确得 `abcdefghij你好`）五组全部留在 `.ProseMirror`。
- **SPA `history.pushState` 存活验证**：护栏组执行 `history.pushState` 改变 URL（`#/kb-spa-verify`）后，`window.__kimboxImeArrowGuardV1` 引用不变（`sameRef=true`）；再连发 180 次 CDP `ArrowRight`，焦点仍在编辑器内且停在同一个文档末尾位置（`sameEndPosition=true`）。
- 结论：原生 `Selection.modify` 模拟与 Chrome 原生方向键在 KCC 2.11.0 的复杂 ProseMirror 文档上**逐步等价**，`composer-arrow-guard.js` 无需为此做任何特殊分支或偏移补偿。

## 可选增强（默认不启用，未做真机验证）

若后续真机确认仍有“松手后光标继续短距离走完积压队列”的体感问题，可再叠加 `WebView.onCreateInputConnection` 的 `InputConnectionWrapper`（仅拦 `KEYCODE_DPAD_LEFT/RIGHT` 的 `sendKeyEvent`，`ACTION_DOWN` 用 `AtomicInteger` 累加净位移、`ACTION_UP` 一并消费，`Handler(Looper.getMainLooper())` 合并 flush，净位移钳制 `[-256, 256]`，再调 `window.__kimboxImeMove(dx, false)`）。注意：

- `onCreateInputConnection` 返回的 IC 回调**可能在输入法非 UI 线程调用**，必须用 `AtomicInteger`/`AtomicBoolean` + 主线程 `Handler.post`，不能直接 `evaluateJavascript` 或读 UI 状态。
- 这样可在 IC 入口直接阻断 `ImeAdapterImpl` 开启空间导航，并消除 Handler 队列积压；但改变了 IME `sendKeyEvent` 的返回语义，需在真机微信输入法下实测候选翻页与硬件键盘后再开启。
- 本补丁默认仅启用已实测的 JS 护栏。

## 上游状态（核查于 2026-12-24 17:01 UTC+8 / 09:01 UTC）

- 最新稳定版仍为 `2.11.0`（2026-12-23 发布），另有 canary `2.12.0-canary.20261224025742-024c2ec`。
- `MoonshotAI/kimi-code` `main`（`22f1646`，composer 路径已扁平化至 `apps/desktop/src/renderer/features/composer/Composer.vue`）中 `handleKeyDown`、`createEditor.ts`、`plugins.ts` 对 `ArrowLeft/ArrowRight` 的处理与 2.11.0 一致，**无对应修复**。
- GitHub 检索 `ArrowLeft`、`ArrowRight`、`微信输入法`、`WeChat IME`、`光标`、`光标移动`、`移动光标`、`DPAD`、`spatial navigation`、`键盘 焦点`、`key repeat` 等关键词的 issue/PR 均未发现本问题修复。PR #6959 修的是移动端切换远程设备假切换，与本键盘问题无关。

## 真机实测结果与剩余手测边界（RMX3700，Android 15，微信输入法 `com.tencent.wetype`）

以下已在测试机安装交付正式包（保留用户数据 `pm install -r`，核对已安装 `base.apk` 的 SHA-256 与交付 APK 逐字节一致、`versionCode=14`、非 debuggable）实测通过：

- **工作目录与信任（问题 5）**：新建会话底部工作目录 chip 直接选中 `workspace` + `本地`，无「信任此项目」或「请先选择工作空间」弹窗；logcat 记录 `default workspace ready`。
- **非候选光标移动态**：非组合态单发左键精确移动 1 字；40 个 `22` 单进程连发后光标停在文本末尾 `泥嚎|`（随后再单发 1 个 `21` 落回 `泥|嚎` 反证前态在末尾），跨光标闪烁周期连拍 4 帧确认 3 帧亮竖线均在 `泥|嚎`（另 1 帧为正常熄相位，不是焦点丢失）、发送按钮未获焦、无弹窗。
- **模拟键盘候选窗（外接键盘式按键下发）**：空草稿 `input text nihao` 弹出浮动候选 `ni'hao`（`1 你好` 绿色高亮、编辑器仍为占位符）→ 发 10×`22` + 3×`21` → 候选展开 3 行多列网格、绿色高亮从 `1 你好` 移到 **`2 泥嚎`**，而编辑器文本始终未被拼音污染（IME 内部消费方向键）→ 按空格 `62` → 高亮候选 **`泥嚎`** 干净上屏为 `泥嚎|`（2 个中文字，零裸拼音字母）。
- **候选上屏紧接冲击**：第二次 `nihao` → 空格 `62` 上屏 `你好` 成 `泥嚎你好` 后，**同一 shell 零 sleep 紧接**单进程 40 个 `22` 连发 → 跨闪烁周期 4 帧截图中 3 帧亮光标均停在文本末尾 `泥嚎你好|`（第 3 帧为熄相位），光标未跳到按钮、文本无裸拼音；全程 `dumpsys input_method` 的 `mServedInputConnection` 保持同一个实例（`WV.gq2@13c721`，`mDeactivateRequested=false`）、`mInputShown=true`，`mCurrentFocus` 始终 `com.kimbox/.MainActivity`。
- **官方完整设置（问题 3）**：会话列表悬浮 `⚙` 打开原生设置面板，可见并点击「官方完整设置」行，在 WebView 内打开官方完整 `SettingsDialog`（通用、账户、智能体与会话、模型供应商等标签可见），按一次系统返回键只关闭设置弹层并回到 `MainActivity` 会话列表（未改任何设置项）；返回后按时间戳过滤的 logcat **无 `back: closed web overlay` 通用兜底日志**，证明设置返回桥在 600ms 超时前自行消费关闭、未触发超时后的二次返回逻辑。
- **非 root 运行边界**：App 与其引擎子进程实测运行于普通 App UID（`u0_a22`，SELinux `untrusted_app_27` 域）；降权探针在 `CapEff=0`、无 root 能力位下可读 `server.token`、读写私有 `workspace`、调用 `127.0.0.1` 的 `/workspaces` 与 `/trust` 均成功。发行功能不依赖 root。

仍需用户上手或未覆盖的边界：

1. **真手指物理滑动手感**：`input keyevent` 注入的是已生成的键事件序列，不等同于微信输入法面板上手指物理左右滑动的速度曲线与松手后文本内残余惯性位移体感。残余位移即使存在也被钳制在文本内、不逃出焦点；若实测体感仍需消除，再按上文「可选增强」评估 `InputConnectionWrapper`。
2. **其他输入法与硬件键盘**：其他把候选拼音串放进 DOM 并依赖未消费左右键默认行为的输入法未逐一实测；未配实体蓝牙/USB 键盘测硬件扫描码与长按自动重复（`Shift` 扩选、`Ctrl/Alt/Meta` 跳过、`Unidentified+229` 放行、`Tab` 放行已在 `keyboard_swipe_verify.cjs` 断言，`Meta` 由 KCC 消费时 `guardHit=false`）；混合 RTL 视觉方向未测。
3. **空输入 prompt prediction 与菜单交互**：脚本已验证 KCC 先消费（`defaultPrevented=true`）时不拦；真机 `/`、`@` 菜单及空输入预测面板的完整点击/滑动流程未逐项操作。
4. **远控链路**：`RemoteControlActivity` 已确认在 `onPageFinished` 调 `UpstreamCompat.onPageFinished`（对 `code-rc.kimi.com` / `code-rc.kimi.ai` 远控页同样注入键盘护栏与 `Ctrl+,` 守卫，无域名门槛、只认 `.ProseMirror`），问题 2 的 `MainActivity` 设备切换拦截（本地假 `/devices/<id>` 与官方 `code-rc` 链接两类）也已接线和通过 `DeviceRouteTest`（7 项）、`DeviceSwitchIssue36Test`（10 项，含不同预检策略/参数不合并、同策略连点仍合并、不同 `mView`/`mId` 视图去重隔离）及拆除矩阵；但**真机 `RemoteControlActivity` 独立 profile 的云端登录态、连接另一台真实远端设备后的端到端键盘与隧道体验未实测**（避免占用用户正在使用的真实远程会话）。`RemoteControlActivity` 顶栏 `‹` 直接 `finish()`、系统返回键走其自身 `onBackPressed`（先关网页弹层再 `goBack`/`finish`），不接 `MainActivity` 的问题 3 设置返回桥。API 26/27 外部浏览器回退未真机测；预检 TTL 10s 在结果回主线程时拦截拉起，已在阻塞 HTTP 读中的后台线程最坏仍受单次 `readTimeout`（≤20s）约束而晚结束（不会在超时后拉起页面），引擎在 TTL 内原端口重启且 token 未变时旧回调无法仅凭端口区分实例。
5. **未抓 Binder 栈**：未 hook 微信输入法进程内部 `sendKeyEvent` 的 Java/Binder 调用栈，结论来自 DOM 事件、IME `dumpsys`、候选窗渲染与焦点轨迹证据。
