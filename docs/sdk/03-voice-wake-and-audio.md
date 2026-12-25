# 03 · 离线语音唤醒、跨 60 秒连续收音与零间隔流式 TTS 规范

本文档详解 Jarvis 免掏手机语音交互链路的完整硬件协议、时序控制与音频工程规范。

对应源码：`core/assistant/Assistant.kt`、`core/assistant/CustomWakeWord.kt`、`app/.../jarvis/JarvisBridge.kt`、`app/.../jarvis/PhoneVoiceCapture.kt`、`app/.../jarvis/PhoneNeuralTts.kt`、`server/jarvis/jarvisd.py`、`server/jarvis/codex_hub.py`、`server/jarvis/speech_engine.py`、`server/jarvis/neural_voice.py`、`server/jarvis/qwen_voice.py`。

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

> 上报 `audioInput = "codex_direct"` 的手机在第 7 步只发送 `mic.started`（以及续流时的 `mic.rollover` 簿记），连续 PCM 全部留在手机本地编码，隧道里不出现任何音频帧，详见第 5 节。

---

## 3. 跨 60 秒固件上限的无限长语音续流（`streamContinuous`）

眼镜 `svc15` 的 `EV_CAPTURE_CONTROL (394)` 采样流有两个固件怪癖：
1. **首帧假结束符**：在发出 `6106`（`MT_ENROLLMENT_HEADER`）后，固件会紧跟着发一个**空的 `6101`（`MT_STREAMER_END`）**——必须忽略该起始空帧，不能当作录音结束！
2. **单次 60 秒硬上限**：每录满约 60 秒，固件会发第二个 `6101` 强制掐断当前 take。
   - **标准续流机制**：`CustomWakeWord.streamContinuous` 捕获到 60 秒边界的 `6101` 后，立即在后台无缝发起下一轮 `EV_CAPTURE_CONTROL(start=true)`，同时向 `jarvisd` 发送 `mic.rollover`；
   - `jarvisd` 收到 `mic.rollover`（或在满 28 秒且检测到 0.45 秒自然停顿静音时）自动将前半段音频交由离线 `SenseVoice` 高精度定稿落盘并清空滚动内存缓冲，从而支持**数分钟长段口述零丢字、内存恒定**。

> 手机自持轮次下 `mic.rollover` 仅作簿记：`PhoneVoiceCapture` 在端侧把整段音频连续编码为单个文件（上限 `120s`），`jarvisd` 不再分段转写落盘。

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

---

## 5. 手机自持语音轮次与端侧神经 TTS（隧道零 PCM）

手机经常经 5G / Tailscale DERP 中继连接 Mac，往返延迟约 `350ms`。因此只要手机上报了 `audioInput = "codex_direct"` 与 `ttsEngine = "phone_edge"`，**麦克风 PCM 与 TTS 音频帧都必须留在手机本地**，隧道里只跑信令、文本和整段压缩语音。未上报这两项能力的旧版桥继续走第 2~4 节的二进制帧链路，`jarvisd` 的服务端 ASR / TTS 原样保留。

```mermaid
sequenceDiagram
    participant U as 佩戴者
    participant P as Android (JarvisBridge)
    participant M as Mac (jarvisd)
    participant C as Codex 主控
    participant E as Edge ReadAloud

    U->>P: 点击 / 唤醒（0ms 本地开麦）
    P->>M: mic.local_start
    Note over P: 首帧真实 PCM 到达后才上屏「● 正在听」
    P->>M: mic.started
    U->>P: 说话
    Note over P: 端侧 VAD 断句 + AAC-LC 整段编码
    P->>M: mic.audio（单个 m4a，Base64）
    M->>C: turn/start（text + localAudio）
    C-->>M: 回答增量
    M-->>P: tts.start(mode=phone) → tts.clause ×N → tts.end
    P->>E: 逐句合成（至多 2 句并发）
    E-->>P: MP3 → 24kHz PCM → A2DP 播放 + 镜片 0ms 翻页
    P->>M: tts.done（硬件播完最后一帧）
```

### 5.1 上行：端侧断句 + 整段编码（`PhoneVoiceCapture.kt`）

| 环节 | 规范 |
| --- | --- |
| 开麦 | `requestToggle` / `requestStartVoice` / `requestStopVoice` 在手机本地 `0ms` 启停麦克风，并只以 `mic.local_start` / `mic.cancelled` 向 `jarvisd` 同步轮次簿记 |
| 「正在听」 | 仍然只在 `notifyMicLive`（首帧真实非零 PCM）之后上屏，由本地秒级刷新器绘制「● 正在听 mm:ss」；`jarvisd` 不代推任何收音提示 |
| 断句 | `PhoneAudioTurnRecorder` 能量 VAD：`VOICE_ACTIVE_RMS = 0.012`、`PAUSE_RMS = 0.0065`；累计 `240ms` 人声后开轮，尾部静音 `1.35s`（整轮超过 `10s` 后为 `1.85s`）自动提交；未开轮时超过 `noSpeechTimeoutSec`（默认 `7.5s`）判为 `no_speech`；任何轮次到 `120s` 硬上限强制提交；按住说话（`autoEndpoint = false`）只受硬上限约束 |
| 编码 | `MediaCodec` AAC-LC `24kbps` + `MediaMuxer` 实时写入应用私有缓存 `.m4a`；编码器不可用或中途失败时改交 `encodePcm16LeToWavBytes` 生成的完整 WAV，绝不丢话 |
| 上传 | 整段编码完成后只发一帧 `mic.audio`；WebSocket 不通时改走 `POST /api/v1/chat/audio`，重试由 `jarvisd` 按 `turnId` 去重，保证只回答一次 |

### 5.2 下行：纯文本分句 + 端侧合成（`PhoneNeuralTts.kt`）

1. **信令**：`jarvisd` 依次下发 `tts.start(mode = "phone")` → 若干 `tts.clause` → `tts.end(mode = "phone")`；手机播完最后一帧后回 `tts.done`，`jarvisd` 收到后才离开 `speaking`（免唤醒追问也在此刻打开）。`tts.start` 不带 `mode = "phone"` 时手机仍按旧的二进制帧链路播放。
2. **分句**：`tts.clause.text` 是回答原文的连续切片，`charStart / charEnd` 是其在最终回答中的字符偏移。首句 ≤ `26` 字（硬上限 `34`），其后 ≤ `82` 字（硬上限 `88`），且永不在 Markdown 链接、加粗、行内代码或反引号围栏中间断开；手机端 `StreamingSpeechCleaner` 跨分句维护代码围栏状态，围栏内的代码只播报「代码已写入会话」。
3. **合成**：`PhoneClauseSpeaker` 按序播放并允许至多 `2` 句并发预合成；每句新建 Edge ReadAloud WebSocket（`Proxy.NO_PROXY` 直连优先、系统代理兜底），`speech.config` 与 `ssml` 原子连发，收完 `turn.end` 即弃用，与第 9 条红线完全一致；完全断网时自动落到 Android 系统 `TextToSpeech` 离线音色。`EdgeReadAloudDrm.generateSecMsGecV2` 按 5 分钟时间桶生成 `Sec-MS-GEC` 令牌。
4. **播放**：解码为 `24kHz` PCM16，经 `OpenEarPcm24kMaster` 响度母带后写入 `AudioTrack`（优先路由眼镜 A2DP）；`5,760B`（`120ms`）预缓冲保证起播不欠载，运行中欠载则暂停并以 `17,280B`（`360ms`）重新蓄水。气泡重播与音色试听全部在手机本地完成。
5. **镜片翻页**：手机用 `paginateLocalHudWithOffsets` 对回答原文分页并记录每页起始偏移，播放中由 `AudioTrack.playbackHeadPosition`（叠加蓝牙与朗读提前量 `31,200B`）映射到当前字符位置并 `0ms` 翻页。`jarvisd` 不重绘这份文稿，只用 `hud.local_page` 镜像页码；REST / MCP / 语音翻页通过 `hud.show(pageAction, pageIndex, turnId)` 移动游标，手机在自己的分页上跟随。

### 5.3 Mac 端：不转写、不合成（`jarvisd.py` / `codex_hub.py`）

- `mic.audio`（与 `POST /api/v1/chat/audio`）落到 `~/Library/Application Support/Jarvis/audio_cache`（属主只读写的 `0600` 文件，仅保留最新 `30` 个，永不进入仓库），随后作为 `{"type": "localAudio", "path": ...}` 输入直接交给 `Jarvis · 眼镜主控`；提示词只有 `[系统语音直通：…]` 说明与可选的视觉 / 个人偏好备注，Mac 端不做任何 ASR。
- 没有转写文本，因此不走关键词快路径与拍照正则；已入队的异步画面，或 `45s` 内实体快门拍下的 `>= 480px` 原图，会随语音一并附上（蓝牙缩略图永不入模）。
- 手机自持的轮次没有 PCM 可供判断超时，`jarvisd` 以 `135s` 看门狗兜底复位失联的轮次；等待 `tts.done` 的时长按文本长度估算，手机离线时不会卡住状态机。
- 历史记录里纯语音轮次显示为「语音指令」（`hasAudio = true`），不暴露内部系统备注。
