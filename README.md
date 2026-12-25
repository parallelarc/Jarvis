<p align="center">
  <img src="docs/logo/jarvis-arc.svg" width="96" height="96" alt="Jarvis Arc-HUD Logo" />
</p>

<h1 align="center">Jarvis · 贾维斯 (v0.1.0)</h1>

<p align="center">
  <strong>Meta Ray-Ban Display 第一视角全能中文语音与视觉主控系统</strong><br/>
  免掏手机离线唤醒 · 零间隔流式神经语音 · 光波导多页语音同步 HUD · 0.45 秒无感 12MP 高清视觉 · 全电脑 Codex 会话编排
</p>

---

## 系统总览

**Jarvis**（当前基线 `v0.1.0`）将 **Meta Ray-Ban Display 智能眼镜**（`greatwhite`）、**Android 极夜黑 + 电光青硬件外设桥** 与 **macOS 常驻中枢 `jarvisd`** 深度融为一体，使佩戴者随时随地用自然中文直连 Mac 上的 **「Jarvis · 眼镜主控」Codex 会话**，并由主控会话统一调度电脑上的所有项目会话、随身手机与眼镜硬件。

```text
 [Meta Ray-Ban Display (v131)]
    ▲  AirShield 加密蓝牙常驻 + svc10 5GHz Wi-Fi Direct 会话内并发提速（零断连、零重连弹窗）
    │  • 离线唤醒芯片监听「Hi Jarvis」+ 0ms 秒关原生浮层 + 跨 60s 无限自动续流收音
    │  • svc28 原生提词器 28sp 中文多页自动排版 HUD（按真实蓝牙音频时间轴自动翻页）
    │  • ROBUSTA 12.2MP 零界面快门 + 0.45s 高清原图直传 + 子流 1 软件虚拟肌电手环 (svc52822)
    ▼
 [Android · Jarvis 客户端 (v0.1.0 · com.macedonga.visor.lab · 极夜黑 + 电光青三栏界面)]
    │  • Tab 1 主界面：3D 眼镜舞台、一键语音控制、镜片多页翻页条、虚拟手环遥控与异步拍图/录像喂 AI
    │  • Tab 2 对话流：语音+文字统一对话历史、实拍高清图预览、手动文字直接触发、单条气泡播报/投屏
    │  • Tab 3 我的：个人称呼与偏好记忆、男女高拟真音色热切换、Mac 网络配置与眼镜全量硬件设置
    ▲  唯一 1 条持久双向多路复用 WebSocket (/ws/bridge · 局域网 / USB / Tailscale 5G 动态切换)
    ▼
 [macOS · jarvisd 单端口常驻中枢 (:18768)]  ◄── HTTP REST ──► [Apple Watch 双指互点 / 快捷指令]
    ├── 统一语音管线：Zipformer 实时字幕 + SenseVoice 分段离线定稿
    ├── 零间隔双引擎 TTS：IPv4 直连流式神经语音（首句秒出+多句合并预取）+ 8-bit MLX Qwen3-TTS 离线兜底
    └── 三大常驻免审批 MCP 服务（共 46 项工具）直连本机共享 Codex 守护进程：
        ├── jarvis_glasses (27 项)：拍照/短视频关键帧/多页 HUD/语音播报/音量亮度勿扰/计时器/实景导航/虚拟手环
        ├── jarvis_phone   (14 项)：手机 GPS 定位/天气/日历/音乐控制/通知读取与免掏手机快捷回复/电话短信/寻机响铃
        └── codex_orchestrator (5 项)：列出、检查、新建、中止或热注入 (steer) 本机任意项目 Codex 会话
```

---

## 核心文档与 SDK 标准手册导航

> **开发者与 AI Agent 必读**：修改任何代码前，请先阅读 [AGENTS.md](AGENTS.md)（`CLAUDE.md` 为指向它的软链接）及 `docs/sdk/` 下的硬件协议标准文档。

| 文档入口 | 内容说明 |
| --- | --- |
| **[AGENTS.md](AGENTS.md)**（软链 `CLAUDE.md`） | **工程规范与 Agent 行为准则（单一事实源）**：架构边界、十大硬件协议红线、UI 规范与构建验证门禁 |
| **[docs/sdk/README.md](docs/sdk/README.md)** | **Meta 眼镜协议与 Jarvis 硬件桥 SDK 总览**：分层拓扑图与常见开发场景速查（How-To Cookbook） |
| [01 · 传输层与 AirShield 双链路](docs/sdk/01-transport-and-airshield.md) | BLE L2CAP / RFCOMM / Wi-Fi Direct、DataX `4+len` 分帧、`secp256r1` 握手、`svc10` 无感热切 Wi-Fi |
| [02 · DataX 全服务号字典](docs/sdk/02-service-catalog.md) | `svc4` ~ `svc53210` 全量服务号、MessageType、NetEvent 与源码类映射字典 |
| [03 · 离线唤醒、收音与流式 TTS](docs/sdk/03-voice-wake-and-audio.md) | 高通唤醒 DSP 总门控、0ms 原生浮层消隐、60s 自动续流、零句间间隔 TTS 与反回声全双工打断 |
| [04 · 相机快门与高清视觉管线](docs/sdk/04-camera-and-media-pipeline.md) | `ROBUSTA` 12.2MP 零界面快门、`svc20` Airship `type 7` 铁律、为何严禁喂 `240×320` 蓝牙缩略图 |
| [05 · 光波导多页 HUD 与虚拟手环](docs/sdk/05-display-hud-and-virtual-band.md) | `600×600` 视窗 30 列×7 行分页排版、语音时间轴同步翻页、Display 系统工具、子流 1 虚拟手环协议 |
| [06 · 设备设置与固件 MobileConfig](docs/sdk/06-settings-and-mobileconfig.md) | `svc31/svc33` RLDrive 落盘与防死循环节流、Wi-Fi BugReport 固件参数表读写 |
| [07 · `jarvisd` 桥接与 46 项 MCP 手册](docs/sdk/07-jarvisd-bridge-and-mcp-api.md) | `/ws/bridge` 双向帧 Schema、`/api/v1/*` REST API 与三大 MCP 服务全量工具参考 |
| [08 · Top 15 协议禁区与排障速查](docs/sdk/08-pitfalls-and-troubleshooting.md) | 真机血泪踩坑症状、根因与标准解法速查表 |
| [server/jarvis/README.md](server/jarvis/README.md) | Mac 端 `jarvisd` 服务运维命令、环境依赖与接口速查 |
| [ROADMAP.md](ROADMAP.md) · [SECURITY.md](SECURITY.md) | 架构演进里程碑、下一阶段路线图与本机敏感数据隔离规范 |

---

## 快速开始

### 1. 启动 Mac 常驻中枢与三大 MCP 服务

```sh
server/jarvis/jarvis.sh start
server/jarvis/jarvis.sh status
```

`jarvis.sh start` 会自动完成：
1. 生成或加载本机 `secrets/jarvis.token`（权限 `0600`，严禁入库）；
2. 将 `jarvis_glasses`、`jarvis_phone`、`codex_orchestrator` 共 **46 项工具**以免审批模式热注册进本机 Codex 守护进程，并确保 **「Jarvis · 眼镜主控」** 会话在线；
3. 通过 `launchd` 启动 `com.parallelarc.jarvisd`（监听 `18768` 端口），并在连接 USB 手机时自动建立 `adb reverse tcp:18768 tcp:18768`。

### 2. 编译并无缝覆盖安装 Android 客户端

应用包名固定保持 `com.macedonga.visor.lab`，确保直接原地覆盖升级、**零损保留眼镜与虚拟手环配对密钥**：

```sh
export JAVA_HOME="$HOME/Library/Caches/jarvis-build/jdk21/Contents/Home"
./gradlew :app:assembleRelease
```

安装后进入底部 **「我的 → Jarvis 语音助手」**：
- 填入 `jarvis.sh status` 打印的 **Mac 服务地址**（家庭局域网 `http://192.168.x.x:18768`、USB `http://127.0.0.1:18768` 或 Tailscale 5G `http://100.x.y.z:18768`）与 **Bearer Token**；
- 在 **「我的离线唤醒词」** 录制 3 遍 `Hi Jarvis`（或 `Hey Jarvis`），即可锁屏揣兜直接张口对话：
  - **长回答自动同步翻页**：镜片按播报进度自动从 `1/N` 翻到 `N/N`，也可随时直接说 **「下一页 / 上一页 / 回到第一页 / 关屏」** 或在手机端一键翻页；
  - **极速硬件口令**：说「帮我拍张照」「调大音量」「眼镜还有多少电」「开启勿扰」「暂停音乐」均走零大模型毫秒级硬件快路；
  - **实验室归档**：高功耗持续视频流对话（`Live AI`）完整保留在「我的 → Jarvis 语音助手 → 实验室归档」折叠区中，按需展开即用。

### 3. Apple Watch 双指互点遥控（可选）

在 iPhone「快捷指令」新建同步至 Apple Watch 的指令，添加 **「获取 URL 内容」**（`POST http://<Mac-IP>:18768/api/v1/talk/toggle?token=<token>`），绑定至操作按钮或表盘复杂功能即可腕上一键开麦/发送/打断（原生 watchOS 源码见 [JarvisWatchApp.swift](prototypes/watchOS/JarvisWatchApp.swift)）。

---

## 致谢与许可证

底层眼镜 AirShield / DataX Android 协议栈衍生自开源项目 `Visor`，全仓库代码遵循 [GNU AGPL-3.0 许可证](LICENSE)。
