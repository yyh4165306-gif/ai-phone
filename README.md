# AI Phone

个人使用的 Android 省电型无障碍 GUI Agent，优先适配 **三星 Galaxy S23 Ultra（港版系统，免 Root，Knox 0x0）**。

核心理念：一句话语音触发 → 自主跨 App 执行任务 → 支付 / 密码 / 高危动作自动暂停并语音提醒 → 人工确认后断点续传。

## 下载与安装

每次推送到 `main`，GitHub Actions 会自动构建并发布：

- **固定下载地址**：[ai-phone.apk](https://github.com/yyh4165306-gif/ai-phone/releases/download/ci-latest/ai-phone.apk)
- 校验文件：[ai-phone.apk.sha256](https://github.com/yyh4165306-gif/ai-phone/releases/download/ci-latest/ai-phone.apk.sha256)
- 构建历史：[Actions](https://github.com/yyh4165306-gif/ai-phone/actions)

首次安装需要在手机上允许浏览器 / 文件管理器「安装未知应用」。APK 使用固定发布签名，后续版本可以直接覆盖升级，不会丢配置。

## 当前进度

- [x] 阶段一：工程脚手架、设置页、DataStore、OpenAI 兼容客户端、Shizuku 状态、应用内调试日志
- [x] 阶段二：省电无障碍壳、无障碍树剪枝、无障碍截屏、按需 Shizuku 增强、待机事件计数
- [x] 悬浮球 + 抓取面板：按需加载（QS 磁贴 / 设置按钮）、120 秒无操作自动收起、在其他 App 上抓取目标界面、截屏并分享、任务执行时实时显示步骤
- [x] Android 17 诊断与兜底：设置页显示高级保护状态；无障碍树为空且 Shizuku 就绪时，按需用 `uiautomator dump` 兜底
- [x] 视觉兜底：悬浮球抓取时若无障碍树为空，用 `AccessibilityService.takeScreenshot()` 截取 720p JPEG 发给用户配置的视觉模型，元素列表显示在结果面板；无需 Shizuku
- [x] 微信兼容：抓取微信且无障碍树为空时，自动临时启用系统「随选朗读（Select to Speak）」，抓完/任务结束恢复原无障碍列表；平时保持关闭
- [x] 阶段三：执行闭环（每步抓树 → 模型动作 → 本地执行）、四道安全门控、TTS + 短震动人工确认、悬浮胶囊暂停/继续/终止、断点续传、Tasker/调试广播预埋
- [ ] 阶段四：Bixby 语音抢词

耗电设计与验收方法见 [docs/POWER.md](docs/POWER.md)。

## 设置项

- **API 配置**：Base URL、API Key、模型名，附带连通性测试。默认适配 DeepSeek：`https://api.deepseek.com/v1` + `deepseek-flash`。
- **模型策略**：默认关闭思考模式、卡死自动开启思考、视觉截图兜底（树为空时用系统无障碍截屏并发送给支持图片的模型，无需 Shizuku，仅在抓取时发生）。
- **权限状态**：无障碍服务三态（未开启 / 已连接 · 待机 / 运行中）、待机事件计数与重置、Android 17+ 高级保护状态（开启时红色警告并可跳转安全设置）、微信兼容状态（自动随选朗读，可一键用 Shizuku 授权 `WRITE_SECURE_SETTINGS`）、悬浮球按需加载开关与「立即显示悬浮球」按钮、QS 磁贴说明、Shizuku 状态与授权入口（纯可选）、按需 Shizuku 增强开关、Bixby 抢词开关。
- **手动测试 / 执行**：输入目标后点「运行测试」直接启动 Agent；设置页显示 Agent 状态（执行中 / 等待人工确认 / 已完成 / 失败）、步数、最近动作，并提供暂停 / 继续 / 终止按钮。
- **调试**：抓取当前界面（只抓 AI Phone 自己）、截屏测试、应用内实时日志、崩溃日志、一键导出诊断包（自动隐藏 API Key）、Tasker/调试广播 token 与用法说明，无需 adb。

## 无障碍开启方式

1. 设置 → 无障碍 → 已安装的应用 → AI Phone → 开启。
2. Android 13+ 侧载安装后，如果无障碍开关是灰的，先到「应用信息 → 允许受限设置」，再回来开启。
3. 回到 AI Phone 设置页，无障碍状态应显示「已连接 · 待机」；「待机事件」只应在使用 Bixby 时增长。
4. 调试版包名是 `com.yyh.aiphone.debug`，发布版是 `com.yyh.aiphone`，两者需要在系统里分别授权。
5. 如果被三星省电策略关闭，可把 AI Phone 加入「永不休眠的应用」；更多建议见 [docs/POWER.md](docs/POWER.md)。

## Android 17 高级保护与界面树兜底

- Android 17 / One UI 的三星「高级保护（Advanced Protection）」可能把第三方 App 的窗口内容对无障碍隐藏，表现为微信窗口 `childCount=0`、`bounds=Rect(0,0-0,0)`。设置页「权限与状态」会显示「高级保护（Android 17+）：开启 / 关闭 / 不可用」；开启时按提示到系统安全设置关闭后再抓取。
- 无障碍连续抓取两次都为空、目标为微信且已安装系统随选朗读时，App 会临时追加启用 Select to Speak，等待约 1.2 秒后重试（必要时再等 0.6 秒）。拿到树就继续；仍为空则立即恢复原无障碍列表，再进入 Shizuku / 视觉兜底。
- 随选朗读恢复后，若 Shizuku 已就绪，App 会自动改用 Shizuku 执行一次 `uiautomator dump`，解析后按同样的紧凑格式展示；结果面板会标记 `via uiautomator`。
- 若无障碍树与 uiautomator（Shizuku 就绪时）都为空，且「视觉截图兜底」开启，悬浮球抓取会用 `AccessibilityService.takeScreenshot()` 截取 720p JPEG，发送到当前配置的 Base URL，由视觉模型返回文本、类型和 0~999 坐标的元素列表，显示在悬浮结果面板；结果标记 `vision · 模型 · 宽x高`。视觉请求默认关闭思考；若服务端拒绝 `thinking` 字段会自动去掉重试，仍无 `content` 时尝试从 `reasoning_content` 提取元素列表。
- 视觉兜底只在用户点悬浮球「抓取当前界面」且树为空时调用一次，不常驻、不轮询；截图会上传到用户配置的接口，不会保存到磁盘或写入日志。
- 若截图全黑（`FLAG_SECURE` / 高级保护限制），视觉兜底直接提示不可用，不会上传无意义画面。
- Shizuku 纯可选：核心抓取与视觉兜底不依赖它；只有 `uiautomator` 兜底和修复无障碍才需要，不安装不影响使用。
- 若仍为空，请确认目标 App 不在 Secure Folder / 应用分身中（这类空间对主用户的无障碍和 uiautomator 都不可见）。

## 微信 8.0.55+ / 8.0.79 界面树为空

微信 8.0.55+（真机实测 8.0.79）在部分三星机型上会隐藏无障碍 UI 树：SST 关闭时微信窗口 root `childCount=0`、`visible=false`、`bounds=0`，shell `uiautomator` 也只有一个 0x0 根。启用系统「随选朗读（Select to Speak）」后，本 App 的无障碍服务能直接拿到完整窗口树。

现在的兼容方式是**任务级自动临时启用**，不需要用户一直开着 SST：

1. App 只在抓取目标为 `com.tencent.mm` 且无障碍树为空时，读取当前 `enabled_accessibility_services`，追加系统 SST：
   `com.google.android.marvin.talkback/com.google.android.accessibility.selecttospeak.SelectToSpeakService`。
2. 等待约 1.2 秒后重试无障碍抓取；仍为空则再等 0.6 秒重试一次。成功后正常展示节点列表。
3. 本次是手动/悬浮球抓取：拍完立即把原 enabled list 写回，SST 关闭。
4. 本次是真实任务：任务运行期间保持 SST，`endRun()`、无障碍解绑或服务销毁时恢复；任务异常中断也会尽力恢复。
5. 如果用户本来就手动开着 SST，App 只读取、不记录也不关闭，保持用户设置。
6. 如果仍为空，先恢复 SST，再继续原有 Shizuku `uiautomator` / 视觉截图兜底；不会因为 SST 失败而中断。

一次性授权：写系统设置需要 `android.permission.WRITE_SECURE_SETTINGS`（signature/privileged/development 权限，不能运行时申请）。二选一：

```bash
adb shell pm grant com.yyh.aiphone android.permission.WRITE_SECURE_SETTINGS
# 调试版包名是 com.yyh.aiphone.debug
```

或在设置页「权限与状态 → 微信兼容」用已就绪的 Shizuku 点「用 Shizuku 授权」。

- 未授权且没有 Shizuku 时优雅降级：跳过 SST，直接走视觉兜底，不崩溃。
- 设置页显示 `READY / NEED_PERMISSION / NOT_INSTALLED / ENABLED` 四种状态，没有「一直开启 SST」的开关。
- 不使用第三方 App、不常驻、不加通知、不轮询；只修改 `enabled_accessibility_services` 和 `accessibility_enabled`，不删除/清空其他服务。
- 若仍为空，请继续检查三星高级保护、Secure Folder / 应用分身，或使用视觉兜底。

**不建议**改包名 / 伪造无障碍白名单：会破坏应用签名与后续更新，并可能影响 Shizuku 授权，风险高，本 App 不提供此类方案。

## 诊断与截屏测试

1. 打开 App → 设置页底部「调试与诊断」。
2. 「抓取当前界面」会临时读取一次无障碍树，用等宽文本弹窗展示，可复制；读取完立即恢复待机配置。若目标为微信且树为空，会先临时启用 SST 重试（抓完立即恢复）；仍为空且 Shizuku 已就绪时，会自动尝试一次 `uiautomator dump` 兜底，结果面板标记 `via uiautomator`。
3. 「截屏测试」优先走无障碍原生截屏；开启「Shizuku 增强（按需截屏）」且 Shizuku 已就绪时改走 Shizuku `screencap`。成功后自动打开系统分享，黑帧会额外提示。
4. 「修复无障碍」仅在 Shizuku 增强开启且 Shizuku 已就绪时显示，通过 Shizuku 把本 App 追加到 `enabled_accessibility_services`，不会清空其他无障碍服务。
5. 「导出诊断包」会生成一个 zip（设备信息、设置快照、日志、崩溃记录），通过系统分享发送即可。
6. 崩溃会被自动记录，下次启动后可在日志页查看。

## 悬浮球用法

悬浮球默认不显示：无障碍服务连接后不会自动创建悬浮窗口，待机后台只有无障碍服务壳。

1. 保持无障碍服务开启。首次使用可下拉快捷设置 → 编辑 → 添加「AI 悬浮球」磁贴。
2. 打开微信 / 支付宝 / 淘宝等目标 App → 下拉快捷设置点「AI 悬浮球」→ 点气泡 AI；或先在设置页「权限与状态」点「立即显示悬浮球」，再切到目标 App。
3. 点「抓取当前界面」：抓取的是当前目标 App 的无障碍树，不是 AI Phone 自己。结果面板会显示 `app: 包名 · 节点数`，可一键复制全部文本。若树为空且「视觉截图兜底」开启，会自动用无障碍截屏 + 视觉模型识别，结果标记 `vision · 模型 · 宽x高`；图片只会上传到当前 Base URL，且只在这次抓取发生。截图全黑（`FLAG_SECURE` / 高级保护）时会提示视觉兜底不可用。
4. 点「截屏并分享」：截屏前会自动隐藏悬浮球、面板和结果面板，图片里不会出现 AI Phone 悬浮层。
5. 气泡可以拖动，位置会保存并在下次加载时恢复；任务执行时，步骤会实时显示在面板里，并出现「暂停 / 继续 / 终止」按钮。任务中可点「收起」只保留气泡。
6. 加载后 120 秒无操作会自动收起（移除所有悬浮窗口）；点击气泡/面板按钮、抓取、截屏、复制、关闭结果都会重置计时。执行态 `RUNNING` / `WAITING_HUMAN` 不会自动收起。
7. 点面板底部「关闭悬浮球」、再点一次 QS 磁贴，或关闭设置页「悬浮球（按需加载）」开关，窗口都会立即消失；不保留定时器、通知或前台服务。

## 阶段三：执行闭环与人工确认

### 启动方式

- **设置页手动测试**：打开 App →「手动测试」→ 输入目标（例如 `打开微信给温水瓶奏奏发送消息说你好`）→「运行测试」。
- **Tasker / 调试广播**：`com.yyh.aiphone.RUN_GOAL`，extras 为 `goal`（≤1000 字）和 `token`（设置页「调试与诊断」里显示的 32 位随机 token，首次启动生成）。未授权的 token 会被拒绝。
  ```bash
  adb shell am broadcast -a com.yyh.aiphone.RUN_GOAL \
    --es token "<设置页显示的 token>" \
    --es goal "打开微信给温水瓶奏奏发送消息说你好"
  ```
  调试版包名是 `com.yyh.aiphone.debug`，广播 action 名称对调试/发布版相同。Tasker 用 Send Broadcast 发送同样内容即可。

### 执行流程

1. 启动后无障碍进入 RUNNING，悬浮任务面板显示「执行中 N/999」。
2. 每一步：按需抓取当前界面（最多 80 个节点，压缩为 `[id] 文本 (类型, x,y)`）→ 读 DataStore 的 API 配置 → 发送静态 system prompt + 目标 + 最近 10 步摘要 + 当前界面 → 解析单个 JSON 动作 → 本地安全门控 → 执行动作。
3. 动作执行优先使用界面树 id；`tap_xy` 的坐标归一化为 0~999。输入先点击目标，再对焦点/可编辑节点 `ACTION_SET_TEXT`，失败回退剪贴板粘贴；搜索框中文会自动转连续拼音。
4. 最多 999 步 / 30 分钟（人工等待时间不计入，另设 1500 次循环上限）。连续 2 步界面不变时先自动重试上一步（第一次重复手势，第二次改用节点级 `ACTION_CLICK`）；重试后界面变化就跳过模型继续。连续 3 步仍无变化、连续 4 次 wait 仍无进展则尝试视觉兜底，失败后暂停等待人工检查。开启「卡死自动开启思考」时只在卡死时单次请求 `thinking=true`；若思考模式只返回推理文本、没有 JSON，剩余重试自动降级为非思考。
5. `done` 后面板变绿并显示结果，`endRun()` 立即恢复无障碍 IDLE/SST、关闭输入法并释放 TTS；面板保留 120 秒后自动收起。

### 四道安全门控（本地硬编码，不调用模型）

1. 模型返回 `ask_human` → 立即暂停。
2. 下一步动作涉及密码框（点击或输入）→ 暂停并提示「检测到密码框，请人工输入」；仅浏览含密码框的页面不会误停。
3. 目标控件/相邻控件文本或输入内容命中 `确认支付|立即付款|转账|提交订单|同意并授权|删除|卸载|清除数据|格式化` → 暂停。
4. 点击「发送 / Send」且目标没有同时明确收件人与内容 → 暂停。`给温水瓶奏奏发送消息说你好` 会放行，`打开微信发送消息` 会被拦截。

暂停时状态变为 WAITING_HUMAN，悬浮胶囊变橙并 TTS 播报原因 + 短震动。点「继续」后重新抓取当前页面，沿用原目标和已完成步骤继续执行；点「终止」恢复 IDLE。

### 模糊搜索与候选确认

- **自动拼音**：在微信、高德、百度地图、Google Maps 的搜索框中输入中文时，程序自动转成连续小写拼音（如 `温水瓶奏奏` → `wenshuipingzouzou`），兼容语音转文字的同音字错误；聊天/消息输入框保持中文。转换失败自动回退原文，历史记录实际写入值并注明原文。
- **多候选确认**：搜索后出现多个同名联系人或地图多分店时，模型输出 `choose`，或本地在搜索上下文内把直接点击自动转为选择。悬浮面板显示 1/2/3/4 候选按钮，目标行左侧叠加橙色数字角标；用户点数字后重新抓取页面，只按“同名文本 + 最近位置”重定位，找不到或距离异常就转人工，不猜测点击。微信只对完全同名候选转选择；地图只保留以查询词开头的真实分店名，过滤筛选 chip、HTML 和地址。
- 搜索上下文可跨越「输入 → 点搜索 → 点结果」并等待结果加载，不会因为中间的搜索按钮或 wait 丢失。`choose(number)` 已作为后续语音选择入口，本轮先支持手动。

### 视觉兜底

开启设置页「视觉截图兜底」后，以下情况会用截屏 + 视觉模型识别元素并继续执行：

1. 无障碍树为空（SST/uiautomator 都失败）；
2. 动作失败或模型引用的节点不存在；
3. 界面连续 3 步无变化；
4. 连续 4 次 `wait` 仍无进展（防止空转烧步数）。

每次只上传一张 720p JPEG，单任务最多 4 次；截图前隐藏气泡、面板和候选角标，全黑帧（`FLAG_SECURE`/高级保护）不上传；截图不进入对话历史。视觉树无法判断密码框，因此视觉界面上的 `input` 一律暂停要求人工输入；视觉 `tap_xy` 若无法关联到附近的可见元素也会暂停，避免从按钮边缘绕过支付/发送门控，高危词和发送门控继续生效。

### 调试与限制

- 日志只记录动作类型/节点 id/耗时/步数，不记录 API Key，也不把输入文本写进日志。
- 当前台是 AI Phone 自己（设置页）时任务会拒绝启动；每次点击/输入前还会校验前台包名仍与当前界面快照一致，避免窗口切换时把文字输入到 Base URL 等自身配置。
- 执行动作期间悬浮层临时设为不可触摸并等待 150ms 生效，防止状态面板挡住目标 App 的点击。
- `open_app` 先尝试启动入口；Android 后台启动可能被拦截，此时会回桌面点击应用名再校验目标包名，仍失败则返回动作失败并进入重试/人工确认。
- 微信输入框对 `ACTION_SET_TEXT` 的兼容性因版本/输入法而异；失败会自动尝试剪贴板 + `ACTION_PASTE`。若仍无法输入，状态机会在连续失败后暂停等待人工处理。
- 微信空树仍按既有逻辑临时启用随选朗读（SST）并校验包名，任务结束恢复。

## Shizuku（可选）

1. 核心流程（无障碍树抓取、系统无障碍截屏、视觉兜底）不依赖 Shizuku，可以不安装。只有 `uiautomator` 抓取兜底和「修复无障碍」才需要它。
2. 如需使用：安装 [Shizuku](https://shizuku.rikka.app/) 并按官方指引启动（无线调试或 adb 启动一次），然后打开 AI Phone 设置页，点击 Shizuku 状态旁的「授权」。
3. 阶段二起，Shizuku 只在你点击「截屏测试」「修复无障碍」或触发 uiautomator 抓取兜底时按需 bind，用完立即 destroy + unbind，不注册常驻 UserService。Shizuku 自身的常驻通知与本 App 无关。

## 耗电

待机时无障碍服务采用 AutoJs6 兼容模式：不限制 `packageNames` 以保证第三方 App 内容可读，但只订阅窗口切换事件，代码层只处理 Bixby；不遍历树、不截屏、不联网，也没有前台服务/定时任务/轮询。悬浮球默认不创建，只有点 QS 磁贴或设置按钮后才加载，并在 120 秒无操作后自动移除。阶段三只在用户点「运行测试」或收到带 token 的广播后进入 RUNNING：执行期间每步按需抓树并调用一次模型，暂停/结束后立即停止网络和 TTS 并恢复 IDLE；不会增加待机耗电。微信空树时临时开启 SST 并切换一次快捷设置窗口，通常多约 3 秒，只在这轮任务内发生，结束立即恢复。目标与验收方法见 [docs/POWER.md](docs/POWER.md)。

## 本地构建

```bash
# 需要 JDK 17、Android SDK 35
./gradlew assembleRelease
```

发布签名通过环境变量注入（CI 使用 GitHub Secrets）：`SIGNING_KEYSTORE_PATH`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`。本地未配置时回退到 debug 签名。

> `.env`、`.secrets/`、`local.properties` 已在 `.gitignore` 中，永远不要提交。
