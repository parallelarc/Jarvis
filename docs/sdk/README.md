# Meta 眼镜协议与 Jarvis 硬件桥 SDK 标准手册

欢迎查阅 **Jarvis 硬件协议与外设桥 SDK 文档库**。本目录将本项目在 **Meta Ray-Ban Display**（内部机型代号 `greatwhite`，基线固件 `v131.0.0.187.270`）及同代无屏 Meta 智能眼镜上完整逆向、打通并真机验证的底层接口，整理为类似官方硬件 SDK 的标准参考手册。

> **设计目标**：让任何新接手的开发者或 AI Agent 在 **10 分钟内**摸清从蓝牙加密帧、服务总线到 Mac 端 MCP 工具的全栈调用路径，并彻底避开固件底层的隐性陷阱。

---

## 1. 全栈分层架构

```mermaid
flowchart TB
    subgraph Glasses["Meta Ray-Ban Display (greatwhite · v131)"]
        DSP["高通离线唤醒 DSP + 双麦阵列"]
        ISP["12.2MP 硬件 ISP + Robusta 快门"]
        HUD["600x600 光波导镜片 (App 35 提词器)"]
        BandRx["svc52822 无线手势接收器"]
    end

    subgraph Android["Android 瘦硬件外设桥 (com.macedonga.visor.lab)"]
        Transport["core:transport · BLE L2CAP / RFCOMM / Wi-Fi Direct TCP"]
        Session["core:session · AirShield ECDH 加密 & 多子流复用 (Stream 0..63)"]
        Identity["core:identity · svc36 主信任 & svc79 星座信任"]
        Services["core:connection / media / settings / assistant + VirtualBand"]
        Bridge["JarvisBridge · 单一持久 WebSocket 外设桥"]
    end

    subgraph Mac["macOS 中枢 (jarvisd :18768 + Codex 主控)"]
        Hub["jarvisd.py · 状态机 / 多页 HUD 时间轴同步"]
        Speech["speech_engine.py · Zipformer + SenseVoice + IPv4 Edge Neural / MLX Qwen3 TTS"]
        MCP["三大常驻 MCP (jarvis_glasses 27 + jarvis_phone 14 + codex_orchestrator 5)"]
        Master["Codex 主控会话 · Jarvis · 眼镜主控"]
    end

    Glasses <-->|"AirShield (蓝牙常驻 + svc10 5GHz Wi-Fi Direct 并发提速)"| Transport
    Transport --> Session --> Identity --> Services --> Bridge
    Bridge <-->|"WS /ws/bridge (JSON 控制帧 + 二进制 PCM 音频流)"| Hub
    Hub <--> Speech
    Hub <--> MCP <--> Master
```

---

## 2. SDK 文档分册导航

| 章节 | 文档路径 | 核心覆盖内容 |
| --- | --- | --- |
| **01** | [01-transport-and-airshield.md](01-transport-and-airshield.md) | BLE L2CAP / RFCOMM / Wi-Fi Direct 物理传输层、DataX `4 + length` 帧结构、`secp256r1` AirShield 加密握手、子流中继与 `svc10` 无感双链路提速 |
| **02** | [02-service-catalog.md](02-service-catalog.md) | DataX 全服务号（`svc5` ~ `svc53210`）速查表、MessageType / NetEvent 操作码字典与源码类映射 |
| **03** | [03-voice-wake-and-audio.md](03-voice-wake-and-audio.md) | 高通离线唤醒 DSP 门控、录入会话锁解锁、`0ms` 原生浮层消隐、跨 60 秒无感续流收音、A2DP 24kHz 流式 TTS 与全双工反回声打断 |
| **04** | [04-camera-and-media-pipeline.md](04-camera-and-media-pipeline.md) | `ROBUSTA` 12.2MP 零界面快门、`svc18/svc20` Airship 资产协议、`0.45s` 高清原图拉取、为何严禁喂 `240×320` 蓝牙缩略图、短视频抽关键帧 |
| **05** | [05-display-hud-and-virtual-band.md](05-display-hud-and-virtual-band.md) | `600×600` 光波导 HUD 几何排版、多页自动分页与语音同步翻页、Display 内置导航/网页 MCP、子流 1 软件虚拟肌电手环（`svc52822`） |
| **06** | [06-settings-and-mobileconfig.md](06-settings-and-mobileconfig.md) | `svc31` 与 `svc33`（RLDrive）双通道设备设置读写、写入节流防风暴、Wi-Fi BugReport 固件 `MobileConfig` 参数表读写 |
| **07** | [07-jarvisd-bridge-and-mcp-api.md](07-jarvisd-bridge-and-mcp-api.md) | `/ws/bridge` 双向协议帧参考、`/api/v1/*` REST 接口、三大常驻 MCP 服务共 **46 项工具**完整签名手册 |
| **08** | [08-pitfalls-and-troubleshooting.md](08-pitfalls-and-troubleshooting.md) | **Top 15 硬件协议禁区与血泪排障速查表**（任何改动前必看） |

---

## 3. 常见需求快速索引（How-To Cookbook）

- **想在镜片上投送一段中文或长篇多页回复？**
  - Mac / MCP 侧调用 `glasses_hud_show(text)` 或 `state.present_hud_document(text)`；分页与字宽规范详见 [05-display-hud-and-virtual-band.md](05-display-hud-and-virtual-band.md)。
- **想不打断对话、不跳转眼镜菜单静默拍一张高清实拍图？**
  - 调用 `glasses_take_photo(high_res=False)`（自动触发 `ROBUSTA` 12.2MP 快门并经 `svc10` 无感双链路回传 `1920×2560` 高清图，`high_res=True` 回传 `3024×4032` 原图）；详见 [04-camera-and-media-pipeline.md](04-camera-and-media-pipeline.md)。
- **想让眼镜用自然拟真音色说一段话且句间零卡顿？**
  - 调用 `glasses_speak(text, voice_id="xiaoxiao"|"yunxi")` 或走 `_run_codex_and_speak` 合并预合成管道；详见 [03-voice-wake-and-audio.md](03-voice-wake-and-audio.md)。
- **想模拟肌电手环滑动/点击操控眼镜原生界面？**
  - 调用 `glasses_band_gesture(gesture="scroll_down"|"select"|"back"|"wake")`；底层握手详见 [05-display-hud-and-virtual-band.md](05-display-hud-and-virtual-band.md)。
- **想读写眼镜底层设置（如勿扰、亮度、唤醒开关）或固件隐藏开关（MobileConfig）？**
  - 日常设置走 `GlassesSettings`（`svc31/svc33`），固件实验开关走 `GlassesConfig`（`config_read / config_set`）；详见 [06-settings-and-mobileconfig.md](06-settings-and-mobileconfig.md)。
