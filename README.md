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
- [x] 悬浮球 + 抓取面板：按需加载（QS 磁贴 / 设置按钮）、120 秒无操作自动收起、在其他 App 上抓取目标界面、截屏并分享、展示执行流程（流程接入待阶段三）
- [x] Android 17 诊断与兜底：设置页显示高级保护状态；无障碍树为空且 Shizuku 就绪时，按需用 `uiautomator dump` 兜底
- [x] 视觉兜底：悬浮球抓取时若无障碍树为空，用 `AccessibilityService.takeScreenshot()` 截取 720p JPEG 发给用户配置的视觉模型，元素列表显示在结果面板；无需 Shizuku
- [x] 微信兼容：抓取微信且无障碍树为空时，自动临时启用系统「随选朗读（Select to Speak）」，抓完/任务结束恢复原无障碍列表；平时保持关闭
- [ ] 阶段三：执行闭环、安全门控、悬浮胶囊、TTS、断点续传
- [ ] 阶段四：Bixby 语音抢词

耗电设计与验收方法见 [docs/POWER.md](docs/POWER.md)。

## 设置项

- **API 配置**：Base URL、API Key、模型名，附带连通性测试。默认适配 DeepSeek：`https://api.deepseek.com/v1` + `deepseek-flash`。
- **模型策略**：默认关闭思考模式、卡死自动开启思考、视觉截图兜底（树为空时用系统无障碍截屏并发送给支持图片的模型，无需 Shizuku，仅在抓取时发生）。
- **权限状态**：无障碍服务三态（未开启 / 已连接 · 待机 / 运行中）、待机事件计数与重置、Android 17+ 高级保护状态（开启时红色警告并可跳转安全设置）、微信兼容状态（自动随选朗读，可一键用 Shizuku 授权 `WRITE_SECURE_SETTINGS`）、悬浮球按需加载开关与「立即显示悬浮球」按钮、QS 磁贴说明、Shizuku 状态与授权入口（纯可选）、按需 Shizuku 增强开关、Bixby 抢词开关。
- **调试**：抓取当前界面（只抓 AI Phone 自己）、截屏测试、应用内实时日志、崩溃日志、一键导出诊断包（自动隐藏 API Key），无需 adb。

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
5. 气泡可以拖动，位置会保存并在下次加载时恢复；面板还会显示最近执行流程，阶段三接入 Agent 后步骤会实时显示在这里。
6. 加载后 120 秒无操作会自动收起（移除所有悬浮窗口）；点击气泡/面板按钮、抓取、截屏、复制、关闭结果都会重置计时。执行态 `RUNNING` / `WAITING_HUMAN` 不会自动收起。
7. 点面板底部「关闭悬浮球」、再点一次 QS 磁贴，或关闭设置页「悬浮球（按需加载）」开关，窗口都会立即消失；不保留定时器、通知或前台服务。

## Shizuku（可选）

1. 核心流程（无障碍树抓取、系统无障碍截屏、视觉兜底）不依赖 Shizuku，可以不安装。只有 `uiautomator` 抓取兜底和「修复无障碍」才需要它。
2. 如需使用：安装 [Shizuku](https://shizuku.rikka.app/) 并按官方指引启动（无线调试或 adb 启动一次），然后打开 AI Phone 设置页，点击 Shizuku 状态旁的「授权」。
3. 阶段二起，Shizuku 只在你点击「截屏测试」「修复无障碍」或触发 uiautomator 抓取兜底时按需 bind，用完立即 destroy + unbind，不注册常驻 UserService。Shizuku 自身的常驻通知与本 App 无关。

## 耗电

阶段二待机时无障碍服务采用 AutoJs6 兼容模式：不限制 `packageNames` 以保证第三方 App 内容可读，但只订阅窗口切换事件，代码层只处理 Bixby；不遍历树、不截屏、不联网，也没有前台服务/定时任务/轮询。悬浮球默认不创建，只有点 QS 磁贴或设置按钮后才加载，并在 120 秒无操作后自动移除。微信空树时临时开启 SST 并切换一次快捷设置窗口，通常多约 3 秒，只在这次抓取内发生，结束立即恢复。目标与验收方法见 [docs/POWER.md](docs/POWER.md)。

## 本地构建

```bash
# 需要 JDK 17、Android SDK 35
./gradlew assembleRelease
```

发布签名通过环境变量注入（CI 使用 GitHub Secrets）：`SIGNING_KEYSTORE_PATH`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`。本地未配置时回退到 debug 签名。

> `.env`、`.secrets/`、`local.properties` 已在 `.gitignore` 中，永远不要提交。
