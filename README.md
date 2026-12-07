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
- [ ] 阶段二：省电无障碍壳、Shizuku 保活 / 截屏、无障碍树剪枝
- [ ] 阶段三：执行闭环、安全门控、悬浮胶囊、TTS、断点续传
- [ ] 阶段四：Bixby 语音抢词

## 设置项

- **API 配置**：Base URL、API Key、模型名，附带连通性测试。默认适配 DeepSeek：`https://api.deepseek.com/v1` + `deepseek-flash`。
- **模型策略**：默认关闭思考模式、卡死自动开启思考、视觉截图兜底。
- **权限状态**：无障碍服务状态、Shizuku 状态与授权入口、Bixby 抢词开关。
- **调试**：应用内实时日志、崩溃日志、一键导出诊断包（自动隐藏 API Key），无需 adb。

## 无 adb 远程调试

1. 打开 App → 设置页底部「调试与诊断」。
2. 「查看日志」可实时查看运行日志。
3. 「导出诊断包」会生成一个 zip（设备信息、设置快照、日志、崩溃记录），通过系统分享发送即可。
4. 崩溃会被自动记录，下次启动后可在日志页查看。

## Shizuku

1. 安装 [Shizuku](https://shizuku.rikka.app/) 并按官方指引启动（无线调试或 adb 启动一次）。
2. 打开 AI Phone 设置页，点击 Shizuku 状态旁的「授权」。
3. 阶段一仅展示状态与授权；阶段二接入无障碍保活、`screencap` 截屏与事件注入。

## 本地构建

```bash
# 需要 JDK 17、Android SDK 35
./gradlew assembleRelease
```

发布签名通过环境变量注入（CI 使用 GitHub Secrets）：`SIGNING_KEYSTORE_PATH`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`。本地未配置时回退到 debug 签名。

> `.env`、`.secrets/`、`local.properties` 已在 `.gitignore` 中，永远不要提交。
