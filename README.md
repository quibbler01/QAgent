# Q Agent

一个跑在 Android 手机上的**端侧 AI Agent 客户端**。

模型（智谱 GLM / Anthropic）只负责思考与决策，真正干活的是手机本体：Agent 通过 57 个内置工具读写文件、跑命令、看通知、查日历、抓网页、拍照 OCR，在一个受沙箱约束的工作区里把任务做完。

```
用户提问 → 模型返回 tool_call → App 端侧执行工具 → 结果回灌模型 → 继续下一轮 → 直到任务完成
```

## 它不是什么

不是套壳聊天窗口。核心是那条 **agent 循环**：多轮工具调用、上下文预算收缩、工具权限闸门、按需加载的技能，以及被沙箱限制住的文件系统访问边界。

## 核心机制

### Agent 循环
- `ChatEngine` 每轮带上 system prompt、技能索引、可用工具 schema、上下文预算发起请求
- 模型返回工具调用 → `ToolRegistry` 校验能力/沙箱/禁用名单 → 执行 → 结果以 `tool_result` 回灌
- 长会话靠 `HistoryCompactor` 压缩：保留最近消息，压缩旧的 `tool_result`，丢弃旧图片，按 token 预算裁剪
- 界面上的上下文圆环实时显示窗口占用，>80% 琥珀、>95% 报红

### 工作区沙箱
会话可以绑定一个目录作为工作区。所有带路径的工具都只允许落在该目录内，`..` 或指向外部的路径会被直接拒绝；未绑定工作区的会话无法调用文件类工具。

### 技能系统
遵循 Agent Skills 开放标准（`SKILL.md` = YAML frontmatter + markdown 正文），两级生效：
- 全局：`<filesDir>/skills/<name>/SKILL.md`，跨工作区跨会话
- 工作区：`<workspace>/.agent/skills/<name>/SKILL.md`，跟随工作区

采用渐进披露：每轮只把「技能索引」（名称 + 描述）拼进 system，模型命中后调 `read_skill` 读全文。`find_skill` 支持在线检索技能市场并安装，`uninstall_skill` 卸载——模型可以自己给自己装能力。

### 工具权限
启动时零权限申请。工具真正用到时才通过 `ToolPermissionGate` 阻塞式拉起系统授权框（最长等 180 秒）；App 在后台无法弹窗则超时降级为引导性错误。

## 内置工具（57 个）

| 分组 | 工具 |
| --- | --- |
| 文件（核心，不可禁用） | `read_file` `write_file` `edit_file` `delete_file` `rename` `list_dir` `glob` `grep` `diff` |
| 系统 | `battery_status` `device_info` `network_status` `clipboard_read` `clipboard_write` `app_launch` `set_alarm` `dial_phone` `share` `tts` `remind` |
| 位置 | `get_location` `geocode` `navigate_to` |
| 日历与联系人 | `calendar_query` `calendar_insert` `contacts_query` |
| 媒体与音量 | `set_volume` `dnd` `take_photo` `speech_input` `media_control` |
| 图片与文档 | `image_info` `image_resize` `ocr` `pdf_render` `zip_pack` `zip_unpack` |
| 计算与文本 | `calculate` `random` `uuid` `hash` `base64_encode` `base64_decode` `hmac` `regex_extract` `regex_replace` `now` |
| 联网 | `web_fetch` `web_search` `download_file` `http_request` |
| 技能 | `read_skill` `find_skill` `uninstall_skill` |
| Agent | `agent_schedule` `notify_read` `screen_time` |

文件组 + `now` + 技能组是核心工具，始终启用；其余可在「设置 → 内置工具」逐个关闭，关闭后不再下发给模型。

## 端侧自动化

- **定时任务**：`agent_schedule` 用精确闹钟排一个未来回合，到点自动在会话里跑一次完整的 agent 循环，完成后发通知；`BootReceiver` 负责开机重挂闹钟，设置里有总开关
- **通知读取**：`notify_read` 走通知监听服务，让 Agent 能看见手机刚收到了什么
- **后台保活**：`ChatKeepAliveService` 前台服务 + wakelock 保证回合跑完；支持申请电池优化白名单
- **语音**：sherpa-onnx 端侧离线流式识别（模型约 27MB 放 assets），长按说话；TTS 工具用于朗读
- **视觉**：ML Kit 中文 OCR、条码扫码、CameraX 拍照、PDF 渲染

## 界面

底部四个 tab：

| Tab | 内容 |
| --- | --- |
| **Agent** | 会话列表 + 聊天；绑定工作区、文件浏览、工具调用过程可视化、回收站 |
| **计时** | 倒计时 / 正计时事件，支持用一句自然语言让模型解析成计时项 |
| **用量查询** | 智谱 Coding Plan 多 key 用量监控（5 小时 / 7 天窗口、阈值告警） |
| **设置** | Provider 与模型、内置工具开关、技能管理、主题字号、语音、电池优化 |

消息支持 Markdown、代码高亮、Mermaid 图表与 HTML 全屏查看；`StatsScreen` 提供按日/按月的 token 用量统计。

## 接入模型

- 走 **Anthropic Messages 协议**，流式 SSE 解析
- 两种 provider 类型：`glm`（`https://open.bigmodel.cn/api/anthropic`）与 `anthropic`（`https://api.anthropic.com`），baseUrl、模型列表、默认模型均可自定义
- 多 key 管理：同一 baseUrl 下遇 429 自动轮换下一个 key
- 会话持久化：`sessions.json` + 每会话 `messages/<id>.jsonl` 追加写

### 配置自己的 Key

仓库内**不含任何真实 API Key**。首次安装后有两种方式录入：

1. 打开「设置 → Provider」手动新增 baseUrl / apiKey / 模型列表
2. 本机放一个私有种子文件 `app/src/main/assets/default_providers.txt`（每行 `名称<TAB>apiKey`），首次启动自动导入；该路径已在 `.gitignore` 中排除，不会被提交

## 构建

要求：JDK 17、Android SDK（compileSdk 35 / minSdk 26）、仅 64 位 ABI（arm64-v8a、x86_64）。

```bash
git lfs install          # 语音模型走 Git LFS，clone 后需拉取
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

release 包用 debug keystore 签名，`assembleRelease` 产物可直接安装；仓库内的 `build-release.sh` / `build-release-install.sh` 是自用打包脚本。

### 环境备注

- `settings.gradle.kts` 已配置阿里云 Maven 镜像，规避 dl.google.com 间歇性超时
- 中文项目路径需 `android.overridePathCheck=true`（已配置）
- 已适配 Android 15+ 的 **16KB 页对齐**：`.so` 不压缩且 16KB 对齐，`check_16k.py` 可自查

## 技术栈

Kotlin 2.1 + Jetpack Compose（Material 3）· OkHttp 4 · kotlinx.serialization · Coroutines + StateFlow · DataStore Preferences · ML Kit（OCR / 条码）· CameraX · sherpa-onnx（端侧 ASR）· mikepenz markdown renderer · AGP 8.9.1 / Gradle 8.11.1
