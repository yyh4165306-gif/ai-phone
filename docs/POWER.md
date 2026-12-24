# 待机与耗电设计（阶段二 / 阶段三）

目标设备：三星 Galaxy S23 Ultra（港版系统，Android 15/16/17，免 Root，Knox 0x0）。
硬性目标：正常待机一天，AI Phone 自身耗电 **< 1%**。

本文描述阶段二/三已经落地的能力。阶段三执行引擎、人工确认胶囊与 TTS 不会改变待机基线：所有重活只在显式触发后按需启动，结束即释放。Bixby 文本抓取仍属于阶段四。

## 1. 结论先行

- 待机时唯一的常驻组件是一个无障碍服务连接；默认不创建任何 WindowManager 悬浮窗口，没有前台服务、常驻通知、AlarmManager、JobScheduler、轮询、WebSocket 或 WakeLock。
- 悬浮球按需加载：只有用户点击快捷设置磁贴「AI 悬浮球」或设置页「立即显示悬浮球」时才创建窗口；加载后 120 秒无操作自动移除全部悬浮窗口。
- 待机时无障碍服务不限制 `packageNames`（AutoJs6 兼容），但只订阅 `TYPE_WINDOW_STATE_CHANGED`；代码层只处理 Bixby 事件。用户刷微信、看视频、息屏时，不做树遍历或截屏。
- 收到待机事件时只做两件事：计数、按包名变化写一条 DEBUG 日志。**绝不遍历无障碍树、绝不截屏、绝不联网**。
- 截屏只在用户点击按钮（「截屏测试 / 截屏并分享」，或抓取时树为空触发视觉兜底）时发生；视觉兜底每次抓取最多一次网络请求。Shizuku 只在按钮触发时短暂 bind，用完立即 `destroy()` + `unbindUserService()`。
- 微信兼容只在「目标为微信且无障碍树为空」时临时启用系统随选朗读（SST），拿到树后手动抓取立即恢复、真实任务在 `endRun()` 恢复；SST 平时保持关闭，不常驻、不轮询、不发通知。
- 无障碍树只在显式抓取（调试按钮或后续 Agent 步骤）时读取，且读取后立即恢复 IDLE。

## 2. IDLE（待机态）配置

`TriggerAccessibilityService.onServiceConnected()` 和 `endRun()` 都会应用以下配置：

| 项目 | 值 |
| --- | --- |
| `packageNames` | `null`（AutoJs6 兼容模式：允许读取所有包的内容） |
| `eventTypes` | 仅 `TYPE_WINDOW_STATE_CHANGED`（不订阅内容变化） |
| `flags` | `flagReportViewIds \| flagIncludeNotImportantViews \| flagRetrieveInteractiveWindows \| flagRequestEnhancedWebAccessibility` |
| `notificationTimeout` | `100` ms |
| `canRetrieveWindowContent` | `true`（XML 静态声明，待机不主动读取） |
| `canRequestEnhancedWebAccessibility` | `true`（WebView / 小程序内容兜底） |
| `canPerformGestures` | `true`（后续阶段使用） |
| `canTakeScreenshot` | `true`（按需截屏，待机不调用） |

> 为什么不用 `packageNames` 白名单：Android 17 / One UI 实测中，把 `packageNames` 设为 Bixby 两个包时，`service.windows` 能选中微信窗口，但 `rootInActiveWindow`/窗口根的子节点为空。AutoJs6 的做法是不设 `packageNames`，配合完整读取 flags，才能稳定拿到第三方 App 的内容。我们保留 AutoJs 方式，但用“只订阅窗口状态事件”来省电。

为什么待机开销仍然很低：

1. `eventTypes` 只有 `TYPE_WINDOW_STATE_CHANGED`，系统不会为滚动、视频、输入法、页面内容变化向本服务投递事件；只有前台 App 切换时才投递少量事件。
2. 待机事件处理函数第一行就按包名过滤：只有 Bixby 包才计数/记录，其他 App 的窗口切换立即返回；没有节点遍历、没有截图、没有网络、没有日志文件写入。
3. 没有定时器、没有轮询、没有前台服务，因此屏幕熄灭后 CPU 不会被本 App 拉醒。
4. `StateFlow` 计数更新只在有 UI 收集者（设置页前台）时产生重组；后台时无人收集，不产生额外工作。
5. 如果后续实测窗口切换事件仍带来可感知耗电，可把 IDLE 的 `eventTypes` 改成 `0`，并把 Bixby 抓词拆成独立的极简 watcher 服务；当前版本优先保证第三方 App 内容读取可靠。

## 3. RUNNING（执行态）配置

只有在任务开始（`beginRun()`）或用户点击「抓取当前界面」时临时切换：

| 项目 | 值 |
| --- | --- |
| `packageNames` | `null`（读取所有窗口） |
| `flags` | `FLAG_RETRIEVE_INTERACTIVE_WINDOWS \| FLAG_REPORT_VIEW_IDS \| FLAG_INCLUDE_NOT_IMPORTANT_VIEWS \| FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY` |
| `eventTypes` | `TYPE_WINDOW_STATE_CHANGED \| TYPE_WINDOW_CONTENT_CHANGED \| TYPE_WINDOWS_CHANGED`（仅执行/抓取时） |
| `notificationTimeout` | `100` ms |

> 0.3.11 曾尝试去掉 `isAccessibilityTool` 并把抓取时的 `eventTypes` 放宽到 `typeAllMask`，但实测并未解决微信空树，0.3.13 已撤销：XML 恢复 `isAccessibilityTool="true"`，抓取时只订阅窗口状态 / 内容 / 窗口变化三类事件，`notificationTimeout` 恢复为 100ms。`packageNames=null` 与完整 flags 保留。

- `onAccessibilityEvent` 在 RUNNING 下只刷新 `lastEventAtMillis`，不读树。树由 Agent 每一步按需调用 `captureSnapshot()`。
- 任务结束必须调用 `endRun()`，把 `packageNames` 和 flags 恢复为 IDLE。幂等，可重复调用。
- 调试页「抓取当前界面」在 IDLE 下会临时 `beginRun()`，读取一次树后立刻 `endRun()`，不会把 App 留在 RUNNING。
- 截屏使用 `AccessibilityService.takeScreenshot()`，与 `packageNames` 无关；不需要 Shizuku，也不会弹 MediaProjection 授权框。

## 4. 截屏与 Shizuku 的耗电边界

### 无障碍截屏（默认）

- API 31+ 原生 `takeScreenshot(DEFAULT_DISPLAY, mainExecutor, callback)`，5 秒超时。
- `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` 时 350ms 后重试一次。
- 位图复制/缩放/JPEG 压缩/黑帧采样全部在 `Dispatchers.Default`，不阻塞主线程。
- 仅用户点「截屏测试 / 截屏并分享」，或悬浮球抓取时树为空触发视觉兜底时发生，不常驻、不轮询。

### 视觉兜底（树为空时）

- 仅当用户在悬浮球点「抓取当前界面」、无障碍树与 uiautomator 兜底（Shizuku 就绪时）都为空、且设置里「视觉截图兜底」开启时触发。
- 复用同一个 `AccessibilityService.takeScreenshot()`，截取 720p JPEG（quality 80）并先做黑帧检测；全黑（`FLAG_SECURE` / 高级保护）直接失败，不发送网络请求。
- 图片只在内存中 Base64 编码，POST 到用户配置的 Base URL，由视觉模型返回元素列表；不落盘、不写日志、不记录 base64。
- 每次抓取最多一次视觉请求（默认 `max_tokens=2048`、`temperature=0`、非流式），不会在待机或后台轮询；调用期间 `OverlayStatusBus` 保持 `RUNNING`，避免悬浮层 120 秒自动收起。
- 视觉请求默认发送 `{"thinking":{"type":"disabled"}}`，并附加 system message 要求只输出最终元素列表。否则 `deepseek-flash` 会把 `max_tokens` 全部用于 `reasoning_content`，`content` 为空。服务端若对 `thinking` 返回 HTTP 400，会自动去掉该字段重试一次；`content` 仍为空但 `reasoning_content` 含至少 3 行 `[n] ... (Type, x,y)` 时，会提取这些行作为结果。
- 不依赖 Shizuku；只有 uiautomator 兜底/修复无障碍才需要它。

### Shizuku 增强截屏（可选）

- 开启开关只改变策略，不会建立连接。
- 用户点击「截屏测试」且 Shizuku READY 时：主线程 `bindUserService` → 8 秒超时等待 → IO 线程 `screencap -p` → `destroy()` → `unbindUserService(..., true)`。
- UserService 使用 `daemon(false)`，解绑即结束；没有注册常驻 UserService，也没有前台服务/通知。
- Shizuku 自身的常驻通知、无线调试功耗由 Shizuku 控制，不属于本 App。若在意，可在不使用时关闭无线调试或停止 Shizuku；AI Phone 不会因此崩溃。

## 5. 触发方式耗电对比（现状与后续安排）

| 触发方式 | 待机耗电 | 延迟 | 阶段安排 |
| --- | --- | --- | --- |
| 默认助手 / 侧键（VoiceInteractionService） | 0，无常驻监听 | 低 | 后续阶段；系统级入口，最省电 |
| Bixby 无障碍抢词 | 接近 0（仅 Bixby 窗口事件；系统仍会投递其他 App 的窗口切换，但代码立即返回） | 取决于 Bixby 浮层 | 阶段四；代码层按包名过滤 |
| 快捷设置磁贴（QS Tile） | 0，仅快捷设置面板打开时由系统绑定，点按才加载悬浮球 | 低 | 已落地 |
| 系统分享目标 | 0，用户分享才启动 | 低 | 后续阶段 |
| Tasker / 广播 | 0，manifest 静态 receiver，无轮询 | 低 | 已预埋（需 token） |
| 常驻唤醒词麦克风 | 高，禁止 | 低 | 不实现 |

当前已落地「无障碍壳 + 按需截屏 + 按需悬浮球 + 手动/广播触发的执行闭环」。Bixby 文本稳定 600ms 抓取、自动退出浮层、语音入口都在阶段四，不会提前引入常驻监听。

## 6. 三星系统设置建议

1. **开启无障碍**：设置 → 无障碍 → 已安装的应用 → AI Phone → 开启。Android 13+ 侧载应用如果开关灰掉，先到「应用信息 → 允许受限设置」。
2. **避免被系统休眠**：设置 → 电池 → 后台使用限制 →「永不休眠的应用」加入 AI Phone；关闭「将未使用的应用置于睡眠」对 AI Phone 的影响。
3. **不要开启「未使用应用自动移除权限」**：否则无障碍授权可能被系统回收。
4. **Shizuku（可选）**：核心流程不依赖 Shizuku，可不安装；系统无障碍截屏与视觉兜底都不需要它。只有 uiautomator 抓取兜底、修复无障碍或 Shizuku 增强截屏需要时，才保持 Shizuku 运行（无线调试或 adb 启动一次）。Shizuku 的通知是其自身行为；不需要时可关闭增强开关，App 会回退到无障碍截屏。
5. **电池优化**：无需给 AI Phone 加白名单外的高频后台权限；无障碍服务本身由系统托管。不要给 App 开「不受限制」以外的常驻后台权限。
6. **AOD / 网络 / 信号**：这些是系统基线耗电，不计入本 App；对比测试时保持相同条件。

## 7. < 1% / 天验收方法

1. 充满电，正常使用手机，确认设置页无障碍状态为「已连接 · 待机」，待机事件计数归零。
2. 息屏待机 24 小时，期间不使用 Bixby、不手动测试、不截屏。
3. 设置 → 电池 → 电池用量 → 查看 AI Phone 占比，应 **< 1%**；非会议期间不应出现 AI Phone 前台服务通知。
4. 24 小时后打开 AI Phone：
   - 无障碍状态仍应为「已连接 · 待机」；
   - 「待机事件」应为 **0**（没有使用 Bixby 的情况下）；
   - 「运行模式」不应停留在 RUNNING；
   - 无新增截屏文件（`cache/diagnostics/screens` 为空或只有手动测试产生的文件）。
5. 如待机事件持续增长：先确认是否误触 Bixby；若没有，记录 `lastEventPackage`，后续版本可据此收窄 `BIXBY_PACKAGES`。
6. 可多次测量取平均。不同系统版本、信号强度、AOD 设置会造成基线差异；验收关注 AI Phone 自身占比，而不是整机总耗电。

## 8. 悬浮球（按需加载，用完卸载）

悬浮球用于在目标 App（微信 / 支付宝 / 淘宝等）上层直接触发抓取和截屏，不依赖先回到 AI Phone 设置页。

### 8.1 待机时不创建任何悬浮窗口

- 无障碍服务连接后只创建 `FloatingCapsuleManager` 对象并跟随设置开关更新权限，**不会自动显示悬浮球**。
- 未加载时没有气泡、面板、结果窗口，也没有 autoHide 定时器；待机后台只有无障碍服务壳。
- 快捷设置磁贴 `OverlayTileService` 只在快捷设置面板打开时由系统绑定，关闭面板即解绑；它不启动前台服务、不发通知、不轮询。

### 8.2 按需加载

- 下拉快捷设置点「AI 悬浮球」，或在设置页「权限与状态」点「立即显示悬浮球」。
- `activate()` 创建 48dp 气泡并启动 120 秒 autoHide 计时；返回失败（无障碍未连接或设置里关闭）时不创建任何窗口。
- 设置页开关只表示“允许按需加载”：关闭会立即移除窗口，重新打开也不会自动显示。

### 8.3 自动收起规则

- 加载后 120 秒无操作自动收起，`hide()` 移除结果面板、状态面板和气泡，并取消计时。
- 点击气泡、点击面板任意按钮、抓取、截屏、复制、关闭结果面板都会重置 120 秒计时；结果面板打开期间也算活跃。
- `OverlayStatusBus` 处于 `RUNNING` / `WAITING_HUMAN` 时不自动收起，并取消已有计时；回到 `IDLE` / `DONE` / `ERROR` 后重新安排 120 秒。阶段三的执行胶囊依赖这一行为。
- 面板底部「关闭悬浮球」和磁贴再次点按都会立即 `hide()`；`destroy()` 也会取消 autoHideJob。

### 8.4 抓取与截屏

- 窗口类型是 `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY`，由无障碍服务直接添加；不需要 `SYSTEM_ALERT_WINDOW`，也没有通知、前台服务或常驻 Shizuku UserService。
- 加载后的气泡/面板是静态 View：没有轮询、WakeLock 或网络请求，不读取无障碍树。
- 只有用户点击「抓取当前界面」时才临时 `beginRun()`（放开全局窗口读取），读一次树后立即 `endRun()` 恢复 IDLE；只有点击「截屏并分享」时才调用一次无障碍截屏。
- 抓取时优先从 `service.windows` 中挑选目标 App 的 `TYPE_APPLICATION` 窗口（排除本 App 包名），并优先 active 窗口，因此悬浮面板/结果面板不会导致抓到 AI Phone 自己。
- 截屏前把气泡、面板、结果面板临时设为 `View.GONE` 并等待 120ms，完成后恢复；截屏图片里不会出现悬浮层。
- 位置保存在 `SharedPreferences("overlay_prefs")`，下次加载时恢复。
- 悬浮球加载期间不改变 IDLE 的 `packageNames` / `eventTypes` / `flags`，也不改变待机事件计数逻辑。

## 9. Android 17 高级保护与 uiautomator 兜底

- 三星 Android 17 的「高级保护（Advanced Protection）」可能让第三方 App 的窗口对无障碍隐藏，实测微信会出现 `rootInActiveWindow` / 窗口根 `childCount=0`、`visible=false`、`bounds=Rect(0,0-0,0)`。设置页通过反射读取系统状态，显示「高级保护（Android 17+）：开启 / 关闭 / 不可用」；开启时给出红色警告与「去安全设置」入口。
- 抓取仍优先走无障碍：连续两次为空且目标为微信时，先临时启用 SST 重试（见第 10 节）；SST 仍失败并已恢复后，若 Shizuku READY，才调用一次 `uiautomator dump /data/local/tmp/aiphone_ui.xml`（stderr 合并），输出包含 `dumped` 后 `cat` 读取，再删除临时文件；解析结果标记 `via uiautomator`。
- 若无障碍树与 uiautomator 都为空，「视觉截图兜底」开启时（默认开启）再执行一次系统无障碍截屏 + 视觉模型识别，结果面板标记 `vision · 模型 · 宽x高`。该调用需要用户配置支持图片输入的 Base URL / Key / Model，图片会上传到该 Base URL；不依赖 Shizuku。
- 视觉兜底截图若全黑（`FLAG_SECURE` / 高级保护限制），直接提示不可用，不上传、不重试；每次抓取失败后仍只显示错误，不会循环调用。
- 该兜底属于显式抓取动作：只在用户点击「抓取当前界面」时发生（后续 Agent 每步抓取同样适用）。uiautomator 兜底复用短生命周期 UserService，结束立即 `destroy()` + `unbindUserService()`；视觉兜底只在本轮抓取内发起一次请求。两者都不常驻、不新增通知、不改变 IDLE 配置或待机计数。
- 兜底不保证一定成功：Android 17 仍可能受高级保护、Secure Folder / 应用分身限制。抓取失败面板会提示依次关闭高级保护、开启 Shizuku 增强、确认微信不在隔离空间。
- 不改变现有 AutoJs6 兼容无障碍配置和按需悬浮球行为。

## 10. 微信 8.0.55+ 界面树问题与自动随选朗读

- 微信 8.0.55+（真机实测 8.0.79）在部分三星机型上会隐藏无障碍 UI 树：SST 关闭时微信窗口 root `childCount=0`、`visible=false`、`bounds=0`，shell `uiautomator` 也只有一个 0x0 根；启用系统「随选朗读（Select to Speak）」后，本 App 的无障碍服务可直接拿到完整窗口树。
- **任务级兼容，不是常驻开关**：只有抓取目标为 `com.tencent.mm` 且无障碍树为空时，`SelectToSpeakController` 才读取当前 `enabled_accessibility_services`，追加
  `com.google.android.marvin.talkback/com.google.android.accessibility.selecttospeak.SelectToSpeakService`，并保持 `accessibility_enabled=1`。
- **时序**：
  1. 追加 SST 后，调用 `GLOBAL_ACTION_QUICK_SETTINGS` 打开快捷设置、再 `GLOBAL_ACTION_BACK` 关闭，制造一次系统窗口焦点切换（从后台 startActivity 拉起微信会被 Android 限制，不能用作刷新）。
  2. 等待 1500ms 后重试无障碍剪枝；仍为空则再等 600ms 重试一次，并校验抓到的包名必须是 `com.tencent.mm`（避免误抓 launcher/recents）。
  3. 成功：记录启用前的 enabled list，并记录日志 `SST 兼容抓取成功`。
  4. 手动/悬浮球抓取：`captureSnapshot` 的 `finally` 中立即恢复原列表并清空记录，拍完即回到普通状态。
  5. 真实任务（`wasRunning == true`）：运行期间保持 SST；`endRun()` 恢复。`onUnbind` / `onDestroy` 也会尽力恢复，避免系统停留在 SST 开启状态。
  6. 用户本来手动开着 SST：只读取，不记录、不恢复、不关闭。
  7. 仍为空或抓到非微信窗口：先恢复 SST，再进入原有 Shizuku `uiautomator dump` / 视觉兜底。
- **权限**：写系统设置需要一次性 `WRITE_SECURE_SETTINGS`（signature/privileged/development，不能运行时申请）。可用
  `adb shell pm grant com.yyh.aiphone android.permission.WRITE_SECURE_SETTINGS`，或在设置页用已就绪的 Shizuku 执行
  `pm grant <包名> android.permission.WRITE_SECURE_SETTINGS`。未授权且 Shizuku 未就绪时跳过 SST，继续视觉兜底，不崩溃。
- **耗电边界**：SST 只在上述抓取窗口内开启，QS 窗口切换 + 两次重试上限约 2.5~3 秒；失败立即恢复。没有常驻监听、通知、轮询或第三方 App；不删除/清空其他无障碍服务。SST 自身在短暂开启期间由系统托管，任务结束即关闭。
- 设置页「权限与状态」显示 `READY`（自动）/ `NEED_PERMISSION`（需一次性授权）/ `NOT_INSTALLED`（视觉兜底）/ `ENABLED`（用户手动开启），不提供“一直开启”开关。
- **不建议**：改包名 / 伪造无障碍白名单。会破坏应用签名与后续更新，并可能影响 Shizuku 授权，风险高，本 App 不提供此类方案。

## 11. 阶段三执行闭环与人工确认（耗电边界）

- **只有显式触发才启动**：设置页「运行测试」或带正确 token 的 `com.yyh.aiphone.RUN_GOAL` 广播。广播是 manifest 静态 receiver，没有常驻监听、轮询或通知。
- **执行期**：`beginRun()` 进入 RUNNING，按需抓取无障碍树（每步最多 80 个节点）并调用一次模型。网络请求只在 RUNNING 的每一步发生；无 WebSocket、无后台重试队列。
- **人工确认**：命中安全门控或模型返回 `ask_human` 时，状态机挂起在 `CompletableDeferred`，不再抓树、不再联网；仅悬浮胶囊和 TTS 提示存在。TTS 懒加载，播报后 5 秒内 shutdown，不常驻。
- **暂停/终止**：用户点暂停后，当前动作完成即进入 WAITING_HUMAN；继续会重新抓取当前页面并沿用原目标/历史；终止会取消协程并立即 `endRun()`。
- **结束清理**：done / stop / error 都在 `finally` 中调用 `endRun()` 恢复 IDLE 与 SST，释放 TTS，悬浮面板进入 DONE/IDLE/ERROR 后按 120 秒规则收起。没有前台服务、通知或 WakeLock。
- **安全门控**：四道规则全部在本地执行，不产生额外 Token 或网络请求。日志只记录动作类型、节点 id、步数和耗时，不记录 API Key/输入文本。
- **拼音与候选**：中文转拼音完全在本地用系统 ICU 完成，不增加网络请求；候选等待挂起在 `CompletableDeferred`，只显示悬浮按钮/数字角标，不抓树、不联网、不轮询。数字角标仅在 WAITING_CHOICE 期间创建，选择后立即移除。
- **视觉兜底**：只在空树、动作失败、连续 3 步无变化、连续 4 次 wait 无进展时触发；每次一张 720p JPEG、单任务最多 4 次，截图前隐藏全部悬浮窗，全黑帧不上传，图片不进入对话历史。视觉请求只发生在 RUNNING，不增加待机耗电。
- **广播 token**：首次启动生成 32 位随机字符串并存入 DataStore；错误 token 直接拒绝，不启动服务。
- **微信兼容**：任务期若微信树为空，沿用 SST 临时启用逻辑并校验 `com.tencent.mm`；任务结束或异常退出均恢复原 enabled list。
- **已知限制**：单次任务最多 999 步 / 30 分钟（人工等待不计入）。界面连续 2 步不变会先重试上一步（含节点级点击），连续 3 步不变或连续 4 次 wait 无进展则视觉兜底，仍失败则暂停等待人工；动作连续失败 2 次也会暂停。当前台是 AI Phone 设置页时任务拒绝启动；每个点击/输入前校验前台包名仍与快照一致，悬浮层在执行期间临时不可触摸，避免误操作自身配置或点穿面板。后台 `startActivity` 可能被 Android 拦截，`open_app` 有桌面点击兜底但依赖启动器可见应用名；微信输入框对 `ACTION_SET_TEXT` 的兼容性因版本/输入法而异，失败后会回退剪贴板粘贴，仍失败则暂停等待人工处理。

## 12. 阶段四 Bixby 与端侧 ASR（耗电边界）

- **Bixby 事件**：IDLE 仍只订阅窗口状态事件，只有 `com.samsung.android.bixby.agent` / `bixby.service` 事件进入触发器；其他 App 的事件在代码层立即返回，不做树遍历。
- **触发前置门控**：开关、IDLE、Agent 空闲、屏幕亮且未锁屏、非通话、非本应用前台、模型就绪、麦克风已授权、冷却/会话锁存全部通过才拦截；不满足时完全不 BACK、不播报、不开麦。
- **麦克风**：只在 `AsrCaptureActivity` 可见时打开，结束/取消/切后台立即释放；没有常驻麦克风、前台服务、通知或录音文件。录音不落盘。
- **TTS“请说”**：由可见 Activity 播放，等待播报完成后再开麦；不常驻 TTS 引擎，Activity 销毁时 shutdown。
- **模型下载**：只在设置页用户点击时联网，固定 URL + 62MB 大小 + SHA-256 校验；模型放 `noBackupFilesDir`，不自动更新、不后台下载、不备份。下载中断/取消不保留半成品。
- **端侧推理**：sherpa-onnx 只在一次语音输入期间加载/推理，结束后 release；不常驻 native 进程或服务。
- **神经 TTS（可选）**：Matcha 中文女声约 123MB，仅用户点击下载；模型就绪后按设置播报执行步骤，OfflineTts 引擎在进程内懒加载并保持到进程结束（空闲无 CPU），不创建前台服务、通知或常驻音频线程；安全提示仍用系统 TTS 兜底。
- **悬浮窗**：任务态只保留状态、最近 3 步和任务控制，工具入口隐藏；背景/气泡半透明，候选角标保持不透明；不新增窗口或常驻动画。

## 13. 会议助手（唯一的显式前台服务例外）

- **只在用户主动点「开始记录」后启动**：`MeetingForegroundService` 使用 `microphone` 类型（录音）或 `dataSync` 类型（整理）前台服务和低优先级无声通知；必须从可见 Activity 启动，通知权限被拒绝时拒绝录音。
- **录音期间**：16kHz 单声道 PCM16 写私有 WAV，约 1.92MB/分钟；同时在后台协程用所选端侧模型实时转写并显示段落（普通话流式，离线模型静音/12 秒切段）；暂停立即释放 AudioRecord 并暂停实时转写，但保留服务和通知；结束/取消立即释放麦克风。
- **会后处理**：结束录音后服务切换为无声 `dataSync` 前台服务保活，避免锁屏/切后台时说话人分离被系统杀掉；整理完成后立即 `stopForeground(REMOVE)` + `stopSelf()`。实时转写完整时跳过重复 ASR，只做说话人对齐；失败或落后时自动回退完整转写；进程重启时自动恢复停在录制/整理阶段的会议。处理失败保留音频和转写。
- **模型**：旗舰档 Fun-ASR-Nano 全国方言模型约 265MB；中端档普通话复用现有 62MB 模型、四川口音约 78MB、粤语约 117MB；说话人分离约 30MB。均只在用户点击下载时联网，固定 SHA-256，存 `noBackupFilesDir`。旗舰与说话人分离模型走 HuggingFace 镜像，仍逐字节校验 SHA-256。
- **存储**：音频/转写/纪要均在应用私有目录，可删除音频或整场会议；诊断包只统计大小，不包含正文/音频。
- **互斥**：会议活动时 Bixby、语音输入和 Agent 启动被拒绝；Agent 活动时不能开始会议。非会议期间不存在会议前台服务或通知。
- **限制**：整段 WAV 在会后读入内存做说话人分离，建议单场约 1 小时内；长会议可能占用较高内存。

## 14. 明确不做的事

- 除用户主动开始的会议录音外，不新增前台服务、常驻通知、AlarmManager、JobScheduler、轮询、WebSocket、常驻 WakeLock。
- 不在待机态创建悬浮窗口、遍历无障碍树或截屏。
- 不注册常驻 Shizuku UserService。
- 阶段二不实现 Bixby 文本抓取、执行闭环、人工确认胶囊、TTS、默认助手或分享入口；阶段三已实现手动/广播触发，阶段四才接 Bixby。
