# Jarvis 工程规范与 Agent 行为准则（单一事实源）

> **重要声明**：本文件（`AGENTS.md`）是本仓库唯一的 Agent 与工程规范主文件（全中文编写，便于人类审阅）；根目录下的 `CLAUDE.md` 是指向 `AGENTS.md` 的相对路径软链接（`CLAUDE.md -> AGENTS.md`）。**任何规范更新只允许修改 `AGENTS.md`，严禁破坏软链接或拆分出第二份副本。**

---

## 1. 项目定位与核心架构边界

**Jarvis** 是面向 **Meta Ray-Ban Display**（代号 `greatwhite`，基线固件 `v131.0.0.187.270`）深度定制的全能中文语音与第一视角视觉主控系统：

1. **Android 端是“零 AI 逻辑”的纯硬件外设桥**（`app/.../jarvis/JarvisBridge.kt`）：
   - 手机端只负责与眼镜维持底层 AirShield 加密蓝牙（BLE L2CAP / RFCOMM）与按需 5GHz Wi-Fi Direct 连接，驱动**离线唤醒拦截、跨 60 秒连续麦克风收音、蓝牙 A2DP 24kHz 流式播报、28sp 提词器多页 HUD 渲染、12.2MP 原生快门与无感导图、软件虚拟肌电手环（子流 1）及手机伴侣能力**；
   - 手机端**不存储主对话推理逻辑**，通过唯一一条持久多路复用 WebSocket（`/ws/bridge`）连接 Mac 端 `jarvisd`。
   - **手机自持语音轮次与端侧神经 TTS**（`PhoneVoiceCapture.kt` / `PhoneNeuralTts.kt`）：端侧能量 VAD 断句并整段编码为 AAC-LC 后以单个 `mic.audio` 上传，`jarvisd` 跳过 ASR、把语音原样交给 Codex 主控并只回传纯文本 `tts.clause`；手机直连 Edge ReadAloud 合成、经 A2DP 播放并按播放头位置 0ms 同步翻页。手机 ↔ Mac 隧道（5G / Tailscale DERP）**双向都不传实时 PCM**，只传信令、文本与整段压缩语音。
   - 原版实时持续视频流对话（`Live AI`）作为高功耗实验能力，**完整保留但默认折叠收纳于「我的 → Jarvis 语音助手 → 实验室归档」与「高级设置」中**，不得干扰日常 `Hi Jarvis` 唤醒主链路。
2. **Mac 端 `jarvisd`（`server/jarvis/jarvisd.py`，默认端口 `18768`）是统一状态与语音中枢**：
   - 承载实时流式 + 分段离线 ASR（`Sherpa-ONNX Zipformer + SenseVoice`）、零间隔预合成双引擎 TTS（常驻 IPv4 `Edge Neural ReadAloud` + 本机 Apple Silicon `8-bit MLX Qwen3-TTS` 自动离线兜底）、多页 HUD 排版与音频时间轴同步翻页（服务于未上报 `audioInput = "codex_direct"` / `ttsEngine = "phone_edge"` 的旧版桥；手机直通轮次在 Mac 端不转写、不合成）；
   - 通过本机共享 Unix Socket（`~/.codex/app-server-control/app-server-control.sock`）直连持久 Codex 主控会话 **`Jarvis · 眼镜主控`**，并通过三大常驻 MCP 服务（`jarvis_glasses` 27 项 + `jarvis_phone` 14 项 + `codex_orchestrator` 5 项 = **46 项免审批工具**）接管眼镜、手机与全电脑 Codex 会话调度。

---

## 2. 模块地图与必读 SDK 标准文档

**Agent 在修改任何眼镜底层协议、唤醒、收音、拍照、提词器 HUD、虚拟手环、设置或桥接代码前，必须先阅读 `docs/sdk/` 下对应的标准文档：**

| 模块 / 路径 | 职责说明 | 修改前必读 SDK 文档 |
| --- | --- | --- |
| `core/protocol`、`core/transport`、`core/session` | DataX 帧封装、ECDH/ECDSA 握手、L2CAP/RFCOMM/TCP 管道、AirShield 多子流与 `svc10` 双链路切换 | [docs/sdk/01-transport-and-airshield.md](docs/sdk/01-transport-and-airshield.md) |
| 全量 `svc*` 服务总线 | `svc5` ~ `svc53210` 所有服务号、MessageType、Thrift/Protobuf 字段字典 | [docs/sdk/02-service-catalog.md](docs/sdk/02-service-catalog.md) |
| `core/assistant`、`server/jarvis/*voice*.py` | 离线唤醒 DSP 门控、0ms 原生浮层消隐、60s 自动续流收音、零间隔流式 TTS 与全双工打断 | [docs/sdk/03-voice-wake-and-audio.md](docs/sdk/03-voice-wake-and-audio.md) |
| `app/.../jarvis/PhoneVoiceCapture.kt`、`PhoneNeuralTts.kt`、`server/jarvis/codex_hub.py` | 手机自持语音轮次（端侧 VAD + AAC 编码）、`localAudio` 直通 Codex、端侧神经 TTS 与镜片 0ms 翻页 | [docs/sdk/03-voice-wake-and-audio.md](docs/sdk/03-voice-wake-and-audio.md) · [docs/sdk/07-jarvisd-bridge-and-mcp-api.md](docs/sdk/07-jarvisd-bridge-and-mcp-api.md) |
| `core/media`、`core/connection/Shutter.kt` | `ROBUSTA` 12.2MP 快门、`svc20` Airship 传图、`svc10` 0.45s 无感 Wi-Fi 同步、异步短视频抽帧 | [docs/sdk/04-camera-and-media-pipeline.md](docs/sdk/04-camera-and-media-pipeline.md) |
| `core/connection/Teleprompter.kt`、`app/.../band` | `600×600` 光波导多页 HUD 排版、语音同步翻页、Display 系统工具、`svc52822` 虚拟手环 | [docs/sdk/05-display-hud-and-virtual-band.md](docs/sdk/05-display-hud-and-virtual-band.md) |
| `core/settings`、`core/media/GlassesConfig.kt` | `svc31` / `svc33` RLDrive 设置读写节流、Wi-Fi BugReport MobileConfig 参数读写 | [docs/sdk/06-settings-and-mobileconfig.md](docs/sdk/06-settings-and-mobileconfig.md) |
| `app/.../jarvis`、`server/jarvis` | `/ws/bridge` 桥接协议、REST API、三大常驻 MCP 服务（46 项工具） | [docs/sdk/07-jarvisd-bridge-and-mcp-api.md](docs/sdk/07-jarvisd-bridge-and-mcp-api.md) |
| 全局排障与协议禁区 | Top 15 历史血泪踩坑根因与标准解法速查 | [docs/sdk/08-pitfalls-and-troubleshooting.md](docs/sdk/08-pitfalls-and-troubleshooting.md) |

---

## 3. 硬件与协议十一大红线（Agent 严禁违反）

1. **严禁修改 Android `applicationId`（必须保持 `com.macedonga.visor.lab`）**：眼镜配对私钥与虚拟手环身份绑定在 Android Keystore 与该应用沙箱下，改包名会导致无法覆盖升级并丢失眼镜配对。
2. **严禁将眼镜 `wakeword_enabled` 设为 `false`**：在 `v131` 固件上，`wakeword_enabled` 是高通唤醒 DSP 芯片的总电源门控；设为 `false` 会导致自定义唤醒词（`Hi Jarvis` / `Hey Jarvis`）彻底失灵。屏蔽原生 Meta 必须采用组合方案：`wakeword_enabled = "true"` + `wakeword_sound_enabled = "false"` + 停用旧版内置回复器 + `MT_START_INTERACTION (1023)` 内 0ms 瞬时发送 `dismissNativeWakeOverlayNow` + 启动时 `closeStaleWakeEnrollmentSessions()` 清理残留 `EV_SESSION_BEGIN (390)` 录入锁。
3. **严禁在麦克风尚未收到真实首帧 PCM 前上屏显示「请直接说话 / 正在听」**：必须等 `CustomWakeWord.streamContinuous` 或手机麦产生真实非零音频帧（`notifyMicLive` -> `mic.started`）后才渲染「正在听」，杜绝唤醒后前 2~3 秒漏字死麦窗。手机自持轮次同样如此：「● 正在听 mm:ss」只能由首帧之后的本地秒级刷新器渲染，`jarvisd` 不得代推任何收音提示。
4. **严禁将 `svc18 / svc20` 的 `capture.preview` 蓝牙缩略图直接喂给视觉大模型**：`greatwhite`（`v131`）上照片和视频的 `capture.preview` 均只有 `240×320`（约 20KB，极度模糊）。AI 识图必须确保边长 `>= 480px`（标准路径：`ROBUSTA` 12.2MP 原生快门 + `svc10` Wi-Fi Direct 拉取 `1920×2560` 或 `3024×4032` 高清图）。
5. **严禁在导图时调用 `connection.pause()` 断开蓝牙主会话**：暂停主会话会导致眼镜立即弹出 `"Open the Meta AI to reconnect"` 横幅。Wi-Fi Direct 导图必须走 `MediaImport.overWifi` 中的 `connection.addWifi(wifiTarget)` → `awaitOnCurrentSession` → `connection.dropWifi()`（`svc10 SwitchTransportLink` 无缝多链路切换）。
6. **严禁遗漏 `svc20` Airship 的 `type 7` 收尾帧**：在 Airship 文件传输中，无论接收完成还是拒绝接收，都必须发送 `type 7`（drop）结束该资产传输，否则眼镜端发送队列会永久卡死。
7. **严禁在 `glassesSettings.state.collect` 中无去重/无签名门控地调用 `writeQuietly`**：`v131` 固件上 `svc31` 会先返回 `0xc001`，等待约 `3.5s`（`SETTLE_MILLIS`）后回退写入 `svc33` RLDrive 生效；若在状态收集器中无节流触发写入，会引发 20Hz 死循环报文风暴。
8. **严禁在 `VirtualBand`（子流 1）上使用 `GlassesSession.supervise()` 无限自动重连**：子流 1 建立前必须先通过 `svc150`（`DeviceLease`）应答 `NotifyLease.OK`，并由 `SmartBandTrustExchange` 自适应响应 `svc36` 或 `svc79`；子流关闭时必须干净拆链，不得高频重连冲击外层蓝牙 RFCOMM。
9. **严禁在 `NeuralVoice` 中预开闲置 WebSocket 或复用已消费完 `turn.end` 的连接**：Edge ReadAloud 服务端会在 `speech.config` 后约 2.5 秒无 `ssml` 时主动断连，且复用旧连接易触发 `3.8s` 句间卡死。必须保持常驻 IPv4（`AF_INET`、`trust_env=False`）`TCPConnector` 连接池，每次合成时将 `speech.config` 与 `ssml` 原子连发，配合 `jarvisd` 首句秒出 + 后续多句合并预取（Coalescing Prefetch）。手机端 `PhoneNeuralTts` 遵循同一约束：每句新建连接、`speech.config` 与 `ssml` 原子连发、收完 `turn.end` 即弃用，并用至多 2 句并发预取消除句间空档。
10. **严禁在自动化构建或后台巡检时未经用户请求向眼镜扬声器外放 TTS 测试语音**：验证语音合成管线应在内存回调或单元测试中校验字节流，避免突然打扰佩戴中的用户。
11. **严禁让实时 PCM 音频穿过手机 ↔ Mac 隧道（任一方向）**：该链路经 5G / Tailscale DERP 中继，往返延迟约 `350ms`，麦克风帧与 TTS 音频帧都必须留在手机本地——上行只允许端侧断句后的单个 `mic.audio` 压缩文件（`m4a` / `wav`，WebSocket 不可用时改走 `POST /api/v1/chat/audio`），下行只允许纯文本 `tts.clause`。`jarvisd` 仅对未上报 `audioInput = "codex_direct"` / `ttsEngine = "phone_edge"` 的旧版桥保留原始二进制帧链路；上传的语音只能缓存在 `~/Library/Application Support/Jarvis/audio_cache`（仅保留最新 30 个文件），严禁落入仓库。

---

## 4. UI 与客户端体验规范

1. **视觉设计令牌**：全局统一使用 `core/design` 中的 **极夜黑（`#04060A` / `#0D121A`）+ 贾维斯电光青（`Jarvis.colors.accent` `#29D8FF`）** 设计系统，禁止在业务页面硬编码散乱的黑白灰或旧版暖橙色。
2. **三栏底部导航职责单一化（严禁跨 Tab 重复堆砌入口）**：
   - **Tab 1「主界面」**：3D 眼镜舞台、实时电量/连接胶囊、一键语音主按钮、多页镜片 HUD 翻页条与虚拟手环遥控面板；
   - **Tab 2「对话」**：与 Mac 主控共享的完整语音+文字历史对话流、实拍附图高清预览、手动文字直接触发与单条气泡播报/投屏；
   - **Tab 3「我的」**：个人称呼与助手偏好记忆、音色试听切换、Jarvis 主控网络配置、离线唤醒词录入与眼镜全部硬件设置。
3. **镜片 HUD 排版铁律**：Display 光波导为 `600×600 px @ 160 dpi`，`28sp` 中文每行严格控制在 **30 半角视觉列（约 15 个汉字）** 以内并处理避头标点；单页最多 7 行，超长文本必须通过 `paginate_for_hud` 自动分页并开启语音播放时间轴同步翻页（绝不可粗暴截断为 3 行）。

---

## 5. 开发工具链、真机安装与服务管理规范

在本机执行编译、签名、安装与服务重启时，统一使用以下确定性路径与命令：

```sh
# 1. Android 编译与单元测试（固定使用缓存的 JDK 21）
export JAVA_HOME="$HOME/Library/Caches/jarvis-build/jdk21/Contents/Home"
./gradlew :core:assistant:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug

# 2. 使用本机实验室签名打包 Release 并无缝覆盖安装到真机（动态读取 PKCS12 别名，严禁打印密码！）
export JARVIS_KEYSTORE="$HOME/.android/jarvis-lab/lab.p12"
export JARVIS_KEYSTORE_PASSWORD="$(tr -d '\r\n' < "$HOME/.android/jarvis-lab/lab.pass")"
export JARVIS_KEY_ALIAS="$("$JAVA_HOME/bin/keytool" -list -keystore "$JARVIS_KEYSTORE" -storepass "$JARVIS_KEYSTORE_PASSWORD" -storetype PKCS12 | awk -F, '/PrivateKeyEntry/ {print $1; exit}')"
./gradlew :app:assembleRelease
"$HOME/Library/Android/sdk/platform-tools/adb" install -r app/build/outputs/apk/release/app-release.apk

# 3. Mac 端 jarvisd 单元测试与常驻守护进程重启（修改 server/jarvis/*.py 后必须重启生效！）
(cd server/jarvis && "$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -m unittest -v test_jarvis.py)
server/jarvis/jarvis.sh restart
```

---

## 6. Git Commit 规范与本地钩子门禁（强制执行）

本仓库启用了 `.githooks/pre-commit` 与 `.githooks/commit-msg` 本地强制钩子（通过 `git config core.hooksPath .githooks` 激活），所有人类与 Agent 提交均须严格遵守：

1. **首行标准格式（中英文描述皆可）**：
   - 必须符合 **`<type>(<scope>)[!]: <subject>`**，冒号后有且仅有 1 个空格，**整行总长度 `<= 72` 字符**，标题末尾不加句号（`.` 或 `。`）；若有正文，第 2 行必须为空行。
   - **允许的 `<type>`**：`feat`、`fix`、`refactor`、`perf`、`docs`、`test`、`build`、`ci`、`style`、`chore`、`revert`。
2. **强制细粒度模块 `<scope>` 白名单（严禁省略或笼统写 `jarvis` / `visor` / `app` / `core`）**：
   - `protocol`（DataX/AirShield/传输/信任） · `wake`（唤醒 DSP/自定义唤醒词） · `audio`（收音/ASR/流式 TTS/打断） · `camera`（快门/Airship/`svc10` 导图/视频抽帧） · `hud`（`svc28` 提词器排版翻页/镜片视图/字幕） · `band`（子流 1 `VirtualBand` 与手势） · `settings`（`svc31/33` RLDrive 与 MobileConfig） · `phone`（手机通知/定位/日程/媒体/通讯/手表） · `bridge`（Android `JarvisBridge` 与 `/ws/bridge`） · `hub`（Mac `jarvisd`、`codex_hub` 与运维脚本） · `mcp`（三大常驻 MCP 服务） · `ui`（Compose 界面、设计系统与 3D 舞台） · `docs`（规范与 SDK 文档） · `build`（Gradle/钩子/CI） · `test`（跨模块测试）。
3. **原子化提交与洁净署名**：
   - 每个 Commit 只承载**单一明确意图**，严禁把多个无关功能或顺手重构揉进同一提交；
   - **严禁附带任何 AI 署名或生成工具尾巴**（如 `Co-authored-by:`、`Generated with ...`、机器人邮箱或 `🤖` 标记，钩子将直接拒绝）。
4. **破坏性变更双向标记（Breaking Change）**：
   - 涉及通信协议不兼容、持久化配置字段迁移或外部接口破坏性变更时，首行**必须**带 `!`（`<type>(<scope>)!: <描述>`），且正文/页脚**必须**包含 `BREAKING CHANGE: <影响与迁移说明>`（两者双向强制校验）。

---

## 7. 版本规范、文档去版本化与安全卫生红线

- **唯一时间戳版本格式与全自动派生**：
  - Git Tag 唯一标准格式为 **`vYY.MMDD.HHMM`**（固定 `UTC+8` / `Asia/Shanghai` 时区；若同一分钟内连续打多个 Tag 则追加序号 **`vYY.MMDD.HHMM.N`**，一键打标命令：`git tag "v$(TZ=Asia/Shanghai date +%y.%m%d.%H%M)"`）。
  - Android `versionName` / `versionCode`（按 `floor(epochSeconds / 60) * 10 + N` 无溢出映射）与 `jarvisd` 运行时版本号均通过 `git describe --tags --always` 全自动派生；未经人类机主明确授权，Agent **严禁擅自创建、修改或推送版本 Tag**。
- **文档与代码注释彻底去版本化**：全仓 Markdown 文档与源码注释严禁写入当前项目版本号或版本代数，保持长期泛化性与稳定性，确保每次打 Tag 无需修改任何文件。
- **零机密泄露**：严禁在日志、终端回显、代码、单测或 Git 提交中暴露 `secrets/jarvis.token`、`~/.android/jarvis-lab/lab.p12`、`lab.pass`、API Key、用户真实蓝牙 MAC 地址、眼镜序列号、录音音频（`*.wav` / `*.pcm` / `*.m4a`）或实拍照片。
- **构建产物隔离**：`*.apk`、`__pycache__/`、`build/`、模型权重与临时缓存一律不得入库。
- **软链接一致性门禁**：`pre-commit` 自动校验 `test -L CLAUDE.md` 为真且指向同目录 `AGENTS.md`，并执行 `git diff --cached --check` 拦截尾随空白或冲突标记。
