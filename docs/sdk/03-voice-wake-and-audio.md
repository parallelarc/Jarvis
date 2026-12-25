# 03 · 离线语音唤醒、跨 60 秒连续收音与零间隔流式 TTS 规范

本文档详解 Jarvis 免掏手机语音交互链路的完整硬件协议、时序控制与音频工程规范。

对应源码：`core/assistant/Assistant.kt`、`core/assistant/CustomWakeWord.kt`、`app/.../jarvis/JarvisBridge.kt`、`server/jarvis/speech_engine.py`、`server/jarvis/neural_voice.py`、`server/jarvis/qwen_voice.py`。

---

## 1. 眼镜离线唤醒芯片（Qualcomm DSP）门控规范

### 1.1 四个核心 RLDrive 设置键的真实硬件语义

在 `greatwhite`（`v131`）固件上，离线唤醒由低功耗高通音频 DSP 硬件处理（仅当镜腿展开 `hinge == OPEN` 时供电监听）：

| 设置键（`svc33` RLDrive） | 真实硬件作用 | Jarvis 标准值 | 说明 |
| --- | --- | --- | --- |
| **`wakeword_enabled`** | **整个离线唤醒 DSP HAL 的总电源门控** | **`"true"`（必开！）** | **高危禁区**：设为 `"false"` 会把自定义唤醒词芯片一并断电，导致 `"Hi Jarvis"` 完全失效！ |
| **`custom_wake_word_enabled`** | 自定义唤醒词声学模型开关 | **`"true"`** | 录入 3 遍唤醒词成功后开启 |
| **`hatch_enabled`** | 自定义离线短语匹配引擎（Muse/Hatch）开关 | **`"true"`** | 与 `custom_wake_word_enabled` 联动开启 |
| **`wakeword_sound_enabled`** | 原生 Meta `"Hey Meta"` 唤醒叮咚提示音 | **`"false"`** | 静音原生 Meta 提示音，改由 Jarvis 自身在麦克风真正就绪时播放清脆提示音 |

### 1.2 自定义唤醒词端侧训练协议（`CustomWakeWord.kt`）

自定义唤醒词（如 `"Hi Jarvis"` / `"Hey Jarvis"`，至少 4 个字母）**100% 在眼镜本地芯片训练建模，无需连接 Meta 云端**：
1. `EV_SESSION_BEGIN (390)`：传入 `{1: sessionId, 2: phrase}`。**注意：会话打开期间，眼镜会暂停一切日常语音唤醒监听！**
2. 连续 3 次调用 `EV_CAPTURE_CONTROL (394)` `{1: true, 2: requestId}` 采集 16kHz 单声道样本（切掉首尾静音后需 `>= 8000` 字节）。
3. `EV_ENROLL (386)`：将短语文本与 3 段录音一次性发给眼镜本地训练，眼镜返回 `EV_ENROLL_RESULT (368)`。
4. `EV_SESSION_END (391)`：**必须关闭录入会话**。若用户在录入中途杀掉 App 导致残留 `open_sessions`，`JarvisBridge.closeStaleWakeEnrollmentSessions()` 会在每次连接就绪时自动补发 `391` 解锁唤醒。

---

## 2. 0ms 原生 Meta 浮层消隐与“零死麦窗”时序

当佩戴者喊出 `"Hi Jarvis"`（或长按右镜腿）时，眼镜固件会先拉起原生 SystemUI 助手浮层并在 `svc15` 发送 `MT_START_INTERACTION (1023)`。若不立即接管关闭，原生浮层会悬停 5 秒并阻塞提词器与连续收音。

```mermaid
sequenceDiagram
    participant G as Meta 眼镜 (svc15 / svc28)
    participant A as Android (Assistant + JarvisBridge)
    participant M as Mac (jarvisd)

    G->>A: 1. MT_START_INTERACTION (1023)
    A->>M: 2. WS wake.detected (phase = starting，绝不提前显示“请说话”！)
    A->>G: 3. 0ms 瞬时连发 dismissNativeWakeOverlayNow (ev71+ev52("")+ev342+静音VARM+ev60(false)+ev392)
    Note over G,A: ~50-80ms 原生浮层彻底关闭，同时手机麦可选开启预卷缓冲
    A->>G: 4. EV_CAPTURE_CONTROL (394) 开启连续宽带麦克风流 (950ms 快速重试机制)
    G->>A: 5. 6106 Header -> 忽略首帧空 6101 -> 首帧真实非零 16kHz PCM 到达！
    A->>G: 6. notifyMicLive: 0ms 本地立即渲染 svc28 HUD「● 正在听 00:00 请直接说话…」
    A->>M: 7. WS mic.started + 连续二进制 16kHz PCM16 音频帧
```

**两条硬性体验铁律**：
1. `dismissNativeWakeOverlayNow` 内部严禁穿插 `delay(20)`，所有关闭事件必须 0ms 紧贴发出；
2. **看到「请直接说话」= 麦克风 100% 已经在录**：严禁在 `wake.detected` 阶段提前把「请直接说话」推上镜片，必须在首帧真实非零 PCM 抵达 `notifyMicLive` 时才渲染「● 正在听 00:00」。

---

## 3. 跨 60 秒固件上限的无限长语音续流（`streamContinuous`）

眼镜 `svc15` 的 `EV_CAPTURE_CONTROL (394)` 采样流有两个固件怪癖：
1. **首帧假结束符**：在发出 `6106`（`MT_ENROLLMENT_HEADER`）后，固件会紧跟着发一个**空的 `6101`（`MT_STREAMER_END`）**——必须忽略该起始空帧，不能当作录音结束！
2. **单次 60 秒硬上限**：每录满约 60 秒，固件会发第二个 `6101` 强制掐断当前 take。
   - **标准续流机制**：`CustomWakeWord.streamContinuous` 捕获到 60 秒边界的 `6101` 后，立即在后台无缝发起下一轮 `EV_CAPTURE_CONTROL(start=true)`，同时向 `jarvisd` 发送 `mic.rollover`；
   - `jarvisd` 收到 `mic.rollover`（或在满 28 秒且检测到 0.45 秒自然停顿静音时）自动将前半段音频交由离线 `SenseVoice` 高精度定稿落盘并清空滚动内存缓冲，从而支持**数分钟长段口述零丢字、内存恒定**。

---

## 4. 零句间间隔流式 TTS 与全双工反回声打断

### 4.1 为什么会出现 3~5 秒的句间停顿（以及标准架构如何彻底消除）

1. **网络层（`neural_voice.py`）**：
   - Edge ReadAloud（`speech.platform.bing.com`）要求使用 `audio-24khz-48kbitrate-mono-mp3`（含 `sentenceBoundaryEnabled: true`）；
   - **严禁预开闲置 WebSocket 等待 LLM 思考**（服务端 ~2.5 秒无 `ssml` 即主动半关闭连接），**严禁复用已收完 `turn.end` 的旧 WebSocket**（会导致下一句卡死在 `3.8s` 超时），且必须使用 **`family=socket.AF_INET`（纯 IPv4）+ `trust_env=False` 直连优先 + 失效代理 300s 熔断**；
   - 正确做法：复用常驻 `aiohttp.TCPConnector` Keep-Alive TLS 连接池，每次合成将 `Path:speech.config` 与 `Path:ssml` 原子连发，每累积 `960B` MP3（约 160ms）增量解码输出 24kHz PCM16，并裁掉句尾超过 `45ms` 的多余静音。
2. **调度层（`jarvisd.py` 合并预取管道 Coalescing Prefetch）**：
   - **首句（Batch 0）**：满 ~10~38 字且遇到句末标点时 **0ms 等待立即合成**，保证首字出声延迟极低；
   - **后续句（Batch 1..N）**：当屏幕上已生成多行文本时，后台预取协程自动排空队列，将多句**合并为 ~165 字的完整自然段落**在首句播放期间提前合成完毕，使句间等待间隔降为 **0.00 秒**。
3. **离线兜底（`qwen_voice.py`）**：断网时自动无缝降级到本机 Apple Silicon `Qwen3-TTS-12Hz-1.7B-CustomVoice-8bit`（`streaming_interval = 0.34s`，仅保留 50ms 尾帧裁剪缓冲）。

### 4.2 蓝牙 A2DP 播放与反回声全双工插话（Barge-in）

- Android `startLocalSpeaker` 显式优先路由至 `AudioDeviceInfo.TYPE_BLUETOOTH_A2DP`（24kHz 16-bit 单声道，`48,000B` = 1.0 秒缓冲区 + `120ms` 预缓冲防蓝牙欠载爆音），并在硬件真实播完最后一帧时回发 `tts.done`。
- 开启全双工插话（`fullDuplexBargeIn`）时，`speech_engine.is_genuine_barge_in` 会对比实时识别文本与当前正在播报的 `active_tts_text`：若字符重合度 `>= 65%` 判定为开放式扬声器声学自回声予以丢弃；一旦命中打断关键词（“等等 / 停一下 / 不对 / Jarvis”）或非回声真实语句，立即下发 `tts.interrupt(promoteBargeTurnId)` 并保留开头 ~0.56 秒预卷语音无缝转入新一轮对话。
