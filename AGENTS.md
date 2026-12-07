# Agent.md — Android 省电型无障碍 GUI Agent（复刻豆包 AI 手机体验）

## 1. 项目定位与核心目标
本项目是一个运行在 **Android（目标设备：三星 Galaxy S23 Ultra，免 Root，保 Knox 0x0）** 上的轻量级跨 App 自主操作助手。
核心体验：**一句话语音触发（Bixby 唤醒劫持 / 快捷入口） → 自主跨 App 执行任务 → 遇到支付/密码/高危节点自动暂停并语音提醒人工确认 → 确认后断点续传继续执行**。

### 核心硬性约束
1. **无端侧大模型**：不集成任何本地 LLM/NDK 推理库，所有决策直接通过网络调用 **OpenAI 兼容 API**（默认适配 `DeepSeek-V4.1-Flash`）。
2. **极致省电（零待机耗电）**：App 最小化或从后台划掉后，**严禁**维持前台常驻麦克风监听、WebSocket 长连接或全局无障碍事件轮询。待机时仅保留极简无障碍监听壳。
3. **Shizuku 保活与提权**：利用 **Shizuku**（免 Root ADB 权限）防止无障碍服务因 App 被杀而关闭，并在执行期提供免弹窗截屏（`screencap`）与底层事件注入能力。
4. **极致性价比 Token 控制**：针对 DeepSeek 缓存计费机制优化上下文，默认关闭思考模式，仅在卡死时按需开启。

---

## 2. 技术栈
- **语言与框架**：Kotlin + Jetpack Compose（Material 3）+ Coroutines / Flow
- **网络与序列化**：OkHttp3 + Kotlinx Serialization（兼容标准 OpenAI `/v1/chat/completions` 协议，支持图文多模态与 `thinking` 开关参数）
- **系统交互**：Android `AccessibilityService` + `Shizuku API`（`dev.rikka.shizuku:api` & `provider`）+ Android 原生 `TextToSpeech`
- **本地存储**：Jetpack DataStore（Preferences）存储 API 配置与开关，Room / JSON 文件存储高频轨迹缓存（可选二期）

---

## 3. 架构设计：双进程隔离 + 动态省电机制

### 3.1 极简待机与动态过滤（核心省电逻辑）
为了避免待机时系统频繁向无障碍服务发送 IPC 事件导致耗电，必须采用**动态 `AccessibilityServiceInfo` 切换机制**：
- **IDLE（待机态）**：
  - 将 `serviceInfo.packageNames` 死锁为仅监听触发入口（如 `arrayOf("com.samsung.android.bixby.agent")`）。
  - `eventTypes` 仅监听 `TYPE_WINDOW_STATE_CHANGED | TYPE_WINDOW_CONTENT_CHANGED`。
  - 此时用户日常刷微信、看视频、息屏待机，本服务 **0 次被系统唤醒，CPU 占用 0%**。
- **RUNNING（任务执行态）**：
  - 当捕获到 Bixby 完整语音指令（文本稳定 600ms 无变化，或触发退出词）后，立即发送 `GLOBAL_ACTION_BACK` 关闭 Bixby 浮层。
  - 动态将 `serviceInfo.packageNames = null`（放开全局窗口读取，以便抓取目标 App 的无障碍树），并拉起独立执行进程 `:agent` 开始闭环。
- **FINISHED（任务结束态）**：
  - 立即将 `serviceInfo.packageNames` 重置回待机白名单（仅 Bixby）。
  - 销毁悬浮胶囊，调用 `Process.killProcess()` 彻底释放 `:agent` 执行进程内存。

### 3.2 Shizuku 保活与底层能力
- **无障碍服务防掉线/自愈**：
  - 通过 Shizuku 获取 `WRITE_SECURE_SETTINGS` 权限（或通过 Shizuku UserService 执行 `settings put secure enabled_accessibility_services`），当检测到服务被系统或划卡关闭时自动拉起恢复。
  - 在设置页提供 Shizuku 授权状态检测与一键授予 `WRITE_SECURE_SETTINGS` 按钮。
- **免弹窗截屏与注入兜底**：
  - 优先读取无障碍树（0 额外权限、极快）。
  - 当遇到微信自定义组件、小程序、WebView 导致无障碍树为空时，通过 Shizuku 执行 `screencap -p` 获取屏幕帧（无需每次弹 `MediaProjection` 录屏授权框），压缩至 540p~720p JPEG 后发给视觉模型。

---

## 4. 设置界面（Settings UI）需求
App 打开后默认进入极简的 Jetpack Compose 设置主页，包含以下配置项（持久化到 DataStore）：
1. **API 配置区**：
   - `Base URL`（输入框，默认 `https://api.deepseek.com/v1`，支持任意 OpenAI 兼容中转站）
   - `API Key`（密码掩码输入框）
   - `Model Name`（输入框，默认 `deepseek-flash`）
   - **连接测试按钮**：发送极简请求验证端点、Key 和模型连通性。
2. **模型策略区**：
   - `默认关闭思考模式`（Switch，默认开启，大幅降低延迟与输出 Token 费用）
   - `卡死自动开启思考破局`（Switch，默认开启，连续 2 步页面无变化时单次开启）
   - `视觉截图兜底`（Switch，默认开启，仅无障碍树无效时触发）
3. **系统权限与状态面板**：
   - 无障碍服务状态（未开启 / 待机中 / 运行中）+ 一键跳转开启
   - Shizuku 状态（未运行 / 未授权 / 已就绪）+ 一键授权按钮
   - Bixby 语音抢词开关（Switch）
   - 手动测试输入框（用于不通过 Bixby 直接输入一句话测试 Agent 执行链路）

---

## 5. 执行引擎与 Token 极致压缩协议

### 5.1 感知层：无障碍树极致剪枝
将 `AccessibilityNodeInfo` 压缩为极简纯文本列表（过滤不可见、无文本、无交互的冗余容器），单页控制在 200~400 Tokens：

    [1] 搜索框 (Edit, 500,120)
    [2] 瑞幸咖啡 (Click, 320,450)
    [3] 去结算 (Click, 850,920)

*(坐标统一归一化为 `0~999` 整数，方便模型直接输出坐标或节点 ID)*

### 5.2 上下文与缓存命中优化（榨干 DeepSeek Prefix Caching）
- **固定前缀不变**：`System Prompt` 与工具/动作输出格式定义放在 `messages[0]`，**严禁包含时间戳或动态变量**，确保字节级完全一致以命中 `0.04元/百万` 的缓存价。
- **严禁历史截图滚雪球**：`messages` 中只保留：
  1. `System Prompt`（静态缓存）
  2. 用户原始目标（`goal`）
  3. 历史动作摘要（每步压成一行纯文本，如 `Step1: tap [2] 瑞幸咖啡`）
  4. **仅当前这一步**的精简无障碍树（或兜底压缩截图）
- **极简 JSON 输出**（`max_tokens <= 128`）：

    {"action": "tap", "id": 2}
    {"action": "input", "id": 1, "text": "生椰拿铁"}
    {"action": "swipe", "from": [500, 800], "to": [500, 200]}
    {"action": "ask_human", "reason": "已选好商品，请核对金额并完成支付"}
    {"action": "done", "summary": "已为您打开订单确认页"}

---

## 6. 人工确认安全门控（HITL）与悬浮胶囊状态机

### 6.1 悬浮状态胶囊
使用 `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY`（直接复用无障碍权限，无需额外申请悬浮窗权限），仅在 `RUNNING` 和 `WAITING_HUMAN` 状态显示：
- **RUNNING（蓝/绿色）**：显示当前正在执行的步骤简述 + `[暂停]` / `[终止]` 按钮。
- **WAITING_HUMAN（橙色）**：显示暂停原因 + `[我已确认，继续]` / `[终止]` 按钮。

### 6.2 四道硬性安全拦截（触发即挂起）
在执行任何点击/输入前，必须经过本地硬编码安全门控，命中任意一条立即挂起状态机，调用本地 **TTS 语音播报提醒**并短震动：
1. **模型主动请求**：模型返回 `action == "ask_human"`。
2. **密码框检测**：当前无障碍树包含 `node.isPassword == true`。
3. **高危动词拦截**：目标控件文本或相邻节点正则命中 `确认支付|立即付款|转账|提交订单|同意并授权|删除|卸载`。
4. **防截屏黑屏检测（`FLAG_SECURE`）**：截屏返回全黑帧（像素方差为 0）或处于预设敏感包名/收银台 Activity。

用户手动完成确认后，点击悬浮胶囊的 **`[我已确认，继续]`**，状态机携带着原目标和历史记忆重新抓取当前页面，继续执行后续步骤直至 `done`。

---

## 7. 建议项目目录结构

    app/src/main/java/com/yourname/guiagent/
    ├── ui/
    │   ├── SettingsScreen.kt          # Compose 设置主页（API/Key/权限状态/手动测试）
    │   └── FloatingCapsuleManager.kt  # TYPE_ACCESSIBILITY_OVERLAY 悬浮胶囊
    ├── service/
    │   ├── TriggerAccessibilityService.kt # 极简无障碍壳（动态 packageNames 切换 + Bixby 抢词）
    │   └── ShizukuHelper.kt           # Shizuku 权限管理、无障碍保活、screencap & input 封装
    ├── agent/
    │   ├── AgentStateMachine.kt       # 状态机（IDLE / RUNNING / WAITING_HUMAN / DONE）
    │   ├── UiTreePruner.kt            # 无障碍树剪枝与坐标归一化
    │   ├── SafetyGate.kt              # 四道硬编码安全门控 + TTS 提醒
    │   └── OpenAiClient.kt            # OpenAI 兼容客户端（适配 DeepSeek 缓存与 thinking 开关）
    └── data/
        └── SettingsRepository.kt      # DataStore 持久化配置

---

## 8. 分阶段开发指令（给 AI 编程助手）
请严格按以下阶段推进，每完成一个阶段等待我确认后再进入下一阶段：
1. **阶段一（脚手架与设置页）**：搭建 Gradle 依赖（Compose, OkHttp, Serialization, DataStore, Shizuku），完成 `SettingsScreen`、`SettingsRepository` 和 `OpenAiClient`（含连通性测试）。
2. **阶段二（省电无障碍壳与 Shizuku）**：实现 `TriggerAccessibilityService` 的动态 `packageNames` 省电切换、`ShizukuHelper`（保活 + `screencap`）以及 `UiTreePruner`。
3. **阶段三（执行闭环与 HITL 胶囊）**：实现 `AgentStateMachine`、`SafetyGate`、`FloatingCapsuleManager` 和 TTS 语音播报，先通过设置页的“手动测试输入框”跑通完整跨 App 执行与人工确认断点续传。
4. **阶段四（Bixby 语音抢词接入）**：完善 `TriggerAccessibilityService` 对 `com.samsung.android.bixby.agent` 的文本防抖抓取与自动退出逻辑。