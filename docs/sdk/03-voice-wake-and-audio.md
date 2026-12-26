# 03 · 唤醒、收音与语音播报

> **本文维护规则（Agent）**　语音流程变化时，分别核对唤醒、收音、提交、播报和插话的触发与结束条件。分开记录日常路径和兼容路径，时延与听感结论注明验证条件。（[项目总纲](../../AGENTS.md)）

按[场景 01–05](../SPEC.md#语音与阅读)验证眼镜交互，按[场景 13](../SPEC.md#设备与连接)检查断开与恢复。下文记录现有代码和[基线设备](README.md)约束。静音阈值及计时器用于定位实现，不能代替场景验收。信令与兼容条件见[桥接手册](07-jarvisd-bridge-and-mcp-api.md)。

## 1. 唤醒与录入

[JarvisBridge.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 在 `ensureGlassesWakeArmed` 中检查设备和录入状态。设备设置读写必须遵守[去重与保护条件](06-settings-and-mobileconfig.md)。

| 设置键 | 接管要求 |
| --- | --- |
| `wakeword_enabled` | 保持 `true`。基线固件的原生与自定义唤醒共用此开关。禁止为屏蔽原生助手而关闭它。 |
| `custom_wake_word_enabled`、`hatch_enabled` | 有已录入的自定义短语时确保启用。 |
| `wakeword_sound_enabled` | 屏蔽原生提示音时设为 `false`，保留唤醒能力。 |

[WakeWordModel](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/WakeWord.kt) 负责录入界面。检查 `validPhrase` 对去除首尾空白后长度的要求。当前需录入 3 份样本，单份不足 `MIN_BYTES` 时重录。这些限制来自手机实现。

录入协议由 [CustomWakeWord.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/CustomWakeWord.kt) 管理。`EV_SESSION_BEGIN (390)` 开启会话，`EV_CAPTURE_CONTROL (394)` 采集样本，`EV_BATCH_ENROLLMENT (386)` 提交短语和样本，`EV_RESULT (368)` 返回结果。结束或取消均需关闭会话（`EV_SESSION_END (391)`）。启动或连接恢复时用 `closeStaleWakeEnrollmentSessions()` 清理残留录入会话，避免它继续占用麦克风。

## 2. 从触发到可以说话

1. [Assistant.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Assistant.kt) 在 `svc15` 处理 `MT_START_INTERACTION (1023)` 等触发。接管时检查硬件交互与语音流头是否属于同一轮，防止重复触发或与旧版内置回复路径争用。
2. 检测唤醒后进入准备状态。立即请求 `dismissNativeWakeOverlayNow` 收起原生浮层，关闭事件之间不要人为插入延时。发送关闭请求与浮层实际消失是两个观察点。
3. `interceptedWakes` 记录已接管的交互。`Assistant.kt` 对相应的 `MT_STREAM_AUDIO` 有忽略分支。`JarvisBridge.handleHardwareWakeDismissedReady` 再启动录音，眼镜路径使用 `streamContinuous`。有权限时 `startWakePreRoll` 尝试用手机麦补录启动期间的声音。
4. **收到当前轮次的首帧真实非零 PCM 后**，`notifyMicLive` 才能通知 `mic.started`、播放就绪提示并按设置显示「正在听」。手机在本地更新计时，Mac 不代推收音提示。`wake.detected`、开麦请求或上一轮的迟到回执均不算就绪。

**连说仍待实测。** 能录入短语、能收到唤醒事件、能连续获得唤醒前后的语音，是三件不同的事。手机补录开始于触发之后，不能证明眼镜侧保留了第一音节。把手机锁屏放入口袋，分别验证连说与停顿后提问，核对实际输入来源、首字和整句，不以就绪提示代替录音核对。

眼镜单次采集存在约一分钟的设备边界。忽略 `6106` 头部后尚未收到音频时的空 `6101`。已有音频后再接到结束标记才结束本次采集。`streamContinuous` 在需要时重新发起采集，`mic.rollover` 只记录续流。验证时检查边界两侧的词是否齐全，还要单独验证应用的整轮时长上限。现有结束路径依次调用 `capture(false, request)` 和 `end(session)`，未显式等待设备流结束。若下一次唤醒失败，检查停止采集后是否等到结束事件或有界的静默期再关闭会话。

## 3. 眼镜唤醒后的语音路径

```mermaid
sequenceDiagram
    participant U as 佩戴者
    participant P as Android (JarvisBridge)
    participant M as Mac (jarvisd)
    participant C as Codex 主控
    participant E as 在线合成服务

    U->>P: 通过眼镜唤醒，手机发起收音
    P->>M: wake.detected
    Note over P: 首帧真实 PCM 到达后才上屏「● 正在听」
    P->>M: mic.started
    U->>P: 说话
    Note over P: 端侧 VAD 断句 + AAC-LC 整段编码
    P->>M: mic.audio（单个语音文件，Base64）
    M->>C: turn/start（text + localAudio）
    C-->>M: 回答增量
    M-->>P: tts.start(mode=phone) → tts.clause ×N → tts.end
    P->>E: 逐句合成（至多 2 句并发）
    E-->>P: MP3
    Note over P: 解码为 24 kHz PCM，尝试路由至眼镜，按播放进度翻页
    P->>M: tts.done（手机完成播放流程）
```

### 输入和提交

- [PhoneVoiceCapture.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhoneVoiceCapture.kt) 中的 `PhoneAudioTurnRecorder` 依据声音强度、尾部静音和录音时长判停。当前累计约 240 毫秒人声后，尾部静音达 1.35 秒会触发提交。整轮超过 10 秒后，静音阈值增至 1.85 秒。手动提交不走静音判停。两种方式都受 120 秒整轮上限约束。调试时核对 `PAUSE_SUBMIT_MS`、`PAUSE_SUBMIT_LONG_MS` 和 `MAX_DURATION_MS`，覆盖短问、长句、无声和用户改口。
- 默认无人声等待上限为 7.5 秒。采集器只知道语音是否暂时停下。当前路径尚不能证明 Codex 能要求继续收听、将多段语音合并后再作答或选择不回答。校验时要区分本地切段和语义上的发言结束。
- 手机优先把整段语音编码为 AAC-LC（M4A），编码不可用时用 WAV。只提交一个 `mic.audio` 文件，桥接连接不可用时通过 `POST /api/v1/chat/audio` 补交。沿用原 `turnId`，处理拒绝、取消和超时时只结束对应轮次。
- [Mac 服务](../../server/jarvis/jarvisd.py) 将录音作为 `localAudio` 交给 [Codex 主对话](../../server/jarvis/codex_hub.py)。该路径没有转写文本可供关键词匹配。历史可能只显示「语音指令」。[场景 06](../SPEC.md#媒体与留存)要求另行留存原声与转写，不能因转写未完成阻塞语音提交。

### 合成、播放与翻页

- `tts.start(mode = "phone")` 开始播报，`tts.clause` 携带文本与原文偏移，`tts.end` 表示服务端已发完。[PhoneNeuralTts.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhoneNeuralTts.kt) 中的 `PhoneClauseSpeaker` 按顺序播放，最多同时预合成两句。
- **Edge 连接生命周期**　手机和 Mac 使用 Edge 时均不得预开闲置 WebSocket，或复用已经收到 `turn.end` 的连接。每句建立新连接并连续发送 `speech.config` 和 `ssml`。复用底层连接池与复用已结束的语音会话是两件事。
- 手机在线合成失败时可尝试系统离线中文语音。仅离线模式缺少语音包时应报告失败，不得改走在线服务。此处只合成已有文字。Codex 不可用时没有本地作答的产品需求。
- 手机将音频解码为 24 kHz PCM，优先路由至眼镜 A2DP。根据播放头和文本偏移估计[镜片页码](05-display-hud-and-virtual-band.md)。`tts.done` 是手机播放流程的收尾回执，不能证明眼镜已播完最后一个字。排查尾音时检查 `drainAndFinish` 中的预期帧数、实际播放头和等待超时。

[现有测试](../../app/src/test/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridgeTest.kt)中 `clauseSpeakerSkipsFailedClauseAndStillFinishes` 覆盖了跳过失败句后仍然结束的行为。验收还须核对普通句是否漏读、[手动翻页](05-display-hud-and-virtual-band.md#手动阅读)是否立即停止播报、眼镜断开后是否发生手机外放或重连续播。优先选择 A2DP 无法单独保证输出设备。

### 播报中插话与播完追问

| 时点 | 实现与核对条件 |
| --- | --- |
| 播报中 | 开启插话且有权限时，`startBargeInMonitor` 使用手机麦的声音强度检测插话，触发后 `promoteLocalBarge` 可携带缓存帧沿用手机麦。能量检测不能识别说话人。核对口袋收音、旁人声音、播报回声和插话首字。 |
| 播报后 | `jarvisd` 根据免手持状态、播报状态和 `_ANSWER_ASKS_QUESTION_RE` 判断是否等待回答。对应 `tts.done` 到达后，服务空闲时尝试开启眼镜麦，设定 6.5 秒无声超时。普通回答后不保证免唤醒续听。 |

插话要核对旧播报何时停下、新输入是否完整传回和 Codex 收到的上下文。佩戴者对旁人说的话也应完整交付，由 Codex 决定是否回应。普通追问和 Codex 等待答复要分别验证，固定的追问超时尚不能证明后者有更长的思考时间。

## 4. 旧桥兼容路径

未声明相应能力时，Mac 才处理该方向的实时语音。不能用旧路径的结果证明手机路径也有实时字幕、关键词识别或回声过滤。

- **输入**　[speech_engine.py](../../server/jarvis/speech_engine.py) 提供 Zipformer 流式识别和 SenseVoice 分段识别。`is_genuine_barge_in` 利用候选文本与正在播报的内容判断插话，该方法依赖转写。
- **输出**　[neural_voice.py](../../server/jarvis/neural_voice.py) 的 Edge 路径使用常驻 IPv4 `TCPConnector`（`AF_INET`、`trust_env=False`），遵循上面的连接生命周期。`jarvisd` 优先处理首句，合并预取后续分句。预取可减少等待，无法保证没有句间停顿。
- **本机合成**　依赖和模型就绪时可使用 [Qwen3-TTS](../../server/jarvis/qwen_voice.py)。手机的系统离线语音由 Android 独立提供。
