# 03 · 唤醒、收音与语音播报

> **本文维护规则（Agent）**　语音流程变化时，分别核对唤醒、收音、提交、播报和插话的触发与结束条件。分开记录日常路径和兼容路径，时延与听感结论注明验证条件。（[项目总纲](../../AGENTS.md)）

按[场景 01–05](../SPEC.md#语音与阅读)验证眼镜交互，按[场景 13](../SPEC.md#设备与连接)检查断开与恢复。下文记录现有代码和[基线设备](README.md)约束。静音阈值及计时器用于定位实现，不能代替场景验收。信令与兼容条件见[桥接手册](07-jarvisd-bridge-and-mcp-api.md)。

本册的收音、打断和翻页流程适用于眼镜。小爱音箱复用设备原生语音识别和播报，按[音箱入口](07-jarvisd-bridge-and-mcp-api.md#小爱音箱入口)单独验收。手机上的小爱语音引擎只用于眼镜回答合成。

## 1. 唤醒与录入

[眼镜全屏应用](05-display-hud-and-virtual-band.md#手动打开全屏应用)处于前台并保持心跳时可直接唤醒。镜片自然熄屏后，唤醒词先触发[原页恢复](05-display-hud-and-virtual-band.md#镜片休眠恢复)，听到就绪音再提问。手机在唤醒检测、启动麦克风、首帧确认和自动追问前分别核对。退出后不响应唤醒，已交给 Codex 的任务继续执行。

[JarvisBridge.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 在 `ensureGlassesWakeArmed` 中检查设备和录入状态。设备设置读写必须遵守[去重与保护条件](06-settings-and-mobileconfig.md)。

| 设置键 | 接管要求 |
| --- | --- |
| `wakeword_enabled` | 保持 `true`。基线固件的原生与自定义唤醒共用此开关。禁止为屏蔽原生助手而关闭它。 |
| `custom_wake_word_enabled` | 保留已录入的自定义短语，有短语时确保启用。 |
| `hatch_enabled`（Muse） | [设备设置策略](06-settings-and-mobileconfig.md#13-受保护的设置)保持关闭。自定义短语录入、接管和重连均不再要求开启 Muse。 |
| `wakeword_sound_enabled` | 由 `watchWakeChime` 同步。佩戴且允许唤醒时设为 `true`，退出、心跳过期或摘下后请求关闭。录入页面不修改此项。 |

[WakeWordModel](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/WakeWord.kt) 负责录入界面。检查 `validPhrase` 对去除首尾空白后长度的要求。当前需录入 3 份样本，单份不足 `MIN_BYTES` 时重录。这些限制来自手机实现。

麦克风权限请求被取消或拒绝时不启动会话。返回录入首页前先确认是否放弃样本，等待确认时即使第三份样本到齐也不提交。已提交的录入可以离页等待眼镜处理。

取消正在采集的样本时先发停止采集并限时等待流结束，再关闭会话。眼镜返回录入编号时必须与本次提交一致。缺少编号时按短语核对，无法仅靠短语区分同名的两次录入。

录入协议由 [CustomWakeWord.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/CustomWakeWord.kt) 管理。`EV_SESSION_BEGIN (390)` 开启会话，`EV_CAPTURE_CONTROL (394)` 采集样本，`EV_BATCH_ENROLLMENT (386)` 提交短语和样本，`EV_RESULT (368)` 返回结果。结束或取消均需关闭会话（`EV_SESSION_END (391)`）。启动或连接恢复时用 `closeStaleWakeEnrollmentSessions()` 清理残留录入会话，避免它继续占用麦克风。

### 本人声纹

在手机「我的 → 唤醒词 → 录入本人声纹」独自读出三句提示语建立候选模板。再读第四句，稍作停顿，检验完整提问。前三句用于建模，第四句只测试。试读未能自动通过时不写入新模板，原设置不变。每次最长 5 秒。与硬件唤醒短语分开录入，不把声纹样本交给固件做唤醒词训练。每段需至少 1.5 秒检测到的语音，三次特征两两相似度至少 0.55，归一化均值作为模板。录入原音不落盘。模板按眼镜配对分开，用 Android Keystore 中的密钥加密后写入不备份目录。已录入的配对在升级后仍验证声纹。

选择「仅检测人声」或确认「删除声纹 → 删除并继续」后，手机将这副眼镜的加密模板原子替换为仅检测人声的选择标记。此时只要求 Silero 检出人声，不加载声纹模板，不执行说话人识别。旁人、电视中的人声也可能提交指令。重新录入成功后恢复验证。未选择、配置丢失或损坏都不会自动开启仅检测人声。收音期间切换配对或修改验证设置会放弃本轮录音。

[手机构建](../../app/build.gradle.kts)自动下载并校验 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.12.14)、[Silero VAD](https://github.com/snakers4/silero-vad) 与 [3D-Speaker CAM++](https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models)，缓存在本地 `.gradle/jarvis-owner-v1`。录入和匹配无需联网。

[本地验证](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/OwnerVoice.kt)在收音结束后执行。Silero 按 512 个采样点检测语音，阈值 0.60，仅检测人声和录入建模时，最短人声和静音分别为 150 和 380 毫秒。声纹验证及试读时分别为 64 和 260 毫秒，以识别短暂插话。没有有效语音、需要声纹却无有效模板或模型失败均不提交。

启用声纹后，以整轮人声计时，累计不足 400 毫秒不提交。每段按 2.5 秒窗口、2 秒步长检测，末窗覆盖结尾。重叠区时长只计一次。超过或等于 2 秒的连续语音另检查首尾各 720 毫秒，以免长句掩盖换人。检测到明显不同的声音时拒绝整轮。整轮加权平均相似度达到 0.68 且各窗口与相邻声音均通过一致性检查时自动提交。详细判定见 `OwnerPolicy.verify`。阈值是本地样本上的经验值。

整轮至少 1.2 秒、具有强匹配窗口但局部存疑时，镜片可提示单击确认发送。此时已关闭麦克风，删除临时编码文件，仅在手机内存中保留该轮语音。只有当前已绘制页面的一次有效点击可以提交。返回、离开、断线、换轮或等待 8 秒没有确认就丢弃。换配对或更改声纹设置后不得提交旧录音。手机日志 `JarvisVoice` 记录本地判定类别、收音时长、段数、人声总长、最短段长和前四段相对收音起点的偏移与段长（毫秒），不记录分数、特征或录音。安静的追问超时直接恢复原回答。通过后传送原整段音频，可能含环境声。分数不是身份概率，短答、相似音色、重叠人声与录音回放可能导致误判，不能替代高风险操作确认。

[助手流](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/CustomWakeWord.kt)提供 16 kHz 单声道 PCM。尚未确认有独立阵列通道、唤醒前佩戴者标志或助手收音方向控制。对话聚焦属于助听服务，视频音频降噪作用于视频。基线测试分别记录固件唤醒、开麦、是否提交和是否误答，不在日志保存原始样本、特征或设备标识。

### 眼镜系统语音提示

开启 Muse 后，Display 会通过 `svc15` 发送 `TtsRequest`（NetEvent 15），包括[录屏](04-camera-and-media-pipeline.md#display-recording-双视频导入与镜片叠加)的开始和结束提示。`9001` 仅确认收到信封。[Assistant.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Assistant.kt) 只记录事件类型，不记录可能含有私人通知的请求正文。实测眼镜收不到有效语音时，等待约 20 秒才切到本地语音。连续录制还可能等待前一次的结束提示。应用日志可核对请求和录屏准备之间的间隔，眼镜端用 `remote_attempt_duration` 进一步确认。

独立系统提示与助手问答的播放条件不同。对 `voicenotif_` 请求照搬问答的 `388 → 5002 → 5003 → 6000 → 389` 流程，在基线眼镜上能看到 `TtsStartInfo` 和流头，但 `system_level_tts=false`，眼镜在没有对应问答会话时丢弃音频。单独补流编号也不能证明播放成功。检查眼镜的 `TTS_PATH`、首音频时延与录屏状态，勿把手机端发送完成视作播放完成。

在基线 Display 上，仅关闭 Muse，保持硬件唤醒和自定义短语开关开启。佩戴者实测从点选到出现 Start recording 约 1 至 3 秒，仍有本地语音，同一轮手机未收到远程语音请求。“Hey Jarvis”仍可唤醒，唤醒后回读 Muse 保持关闭。此结果仅覆盖该副眼镜和已录入的短语。其他固件和无屏设备需分别核对短语唤醒、重新录入和重启后的行为。若某版本依赖 Muse，需单独评估唤醒兼容性。

本机切换英语音色、单独关闭 `hn_sysux.enable_tts_and_earcon` 均未消除等待。将 `wearables_hatch.enable_wearable_tts_forwarding` 设为关闭，回读一致并重启眼镜后，仍收到录屏请求。不要据键名将其当成录屏专用静音开关。

## 2. 从触发到可以说话

1. [Assistant.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Assistant.kt) 在 `svc15` 处理 `MT_START_INTERACTION (1023)` 等触发。按交互标识去重。基线眼镜上一次唤醒还可能在 160 至 667 毫秒内触发两次回调。手机继续关闭每个原生浮层，只允许 800 毫秒窗口内第一次回调启动收音和唤醒提示。接管时停用旧版内置回复路径，避免两个回复器争用同一轮。
2. 前台检测唤醒后进入准备状态。休眠时先等待屏幕和原页恢复，再进入准备状态。两种路径均在检测时立即请求 `dismissNativeWakeOverlayNow` 收起原生浮层，关闭事件之间不要人为插入延时。发送关闭请求与浮层实际消失是两个观察点。
3. `interceptWakeOnce` 记录已接管的交互。`Assistant.kt` 对相应的 `MT_STREAM_AUDIO` 有忽略分支。`JarvisBridge.handleHardwareWakeDismissedReady` 启动 `streamContinuous`，仅从眼镜收音。
4. **收到当前轮次的首帧真实非零 PCM 后**，`notifyMicLive` 才能通知 `mic.started`、播放就绪提示并按设置显示「正在听」。手机在本地更新计时，Mac 不代推收音提示。`wake.detected`、开麦请求或上一轮的迟到回执均不算就绪。

**原生唤醒音。** 眼镜检测到唤醒词时可直接发声，早于手机开麦、声纹验证和页面恢复。原生提示不代表已经收音。手机等待页面隐藏与熄屏状态对齐后再关闭提示，重连时重新核对。该开关属于眼镜，断联或进程异常可能使上次的设置保留至重连。设置回读、固件实际发声和手机收到语音是三个独立的验证点。退出后手机仍拒绝启动语音交互。

**镜片页面短音。** 手机对真实唤醒的首个 `start` 画面附加一次性标记，只发给声明支持 Web Audio 的当前页面。过期、重连和重绘不补发。页面独立尝试合成 360 毫秒上滑音，保留前段响度并渐弱收尾，播放无需网络，不延迟开麦。浏览器无法启动、页面隐藏或离线时放弃。参见[页面验收](../../app/src/webProbe/README.md#本机验证)。

**收音与思考提示。** [VoiceEarcon](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/VoiceEarcon.kt) 在手机生成提示音。唤醒后收音就绪为 160 毫秒上扬双音，自动追问为 90 毫秒上扬双音。首问与追问检测到人声时轻响一次，单音长 72 毫秒。进入思考为 300 毫秒下行双音，送达情况另看主机回执。开口提示只表示检测到人声，旁人的声音也可能触发。提交前仍需检测到人声，启用声纹时还要通过整段声纹验证。

[开口检测](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/VoiceOnset.kt) 在独立协程按 512 个采样点运行 Silero，最短语音设为 64 毫秒，过滤静音和高过零率噪声。首次触发后释放检测器。队列积压时只丢弃提示用的旧帧，原始收音、断句和声纹验证保持独立。开麦时并行启动与回答同规格的 24 kHz 流式播放器，先送 320 毫秒静音。确认实际路由为目标眼镜且本轮已收到真实收音帧后才送出就绪音。等待开口期间保持同一条流，开口单音排在就绪音之后，不额外添加前导静音。其他提示保留 60 毫秒前导静音。最后一个提示后补 250 毫秒静音，避免过早关闭。提示独立于镜片提示和 Meta 原生唤醒音设置。思考音最多等待 300 毫秒让麦克风关闭，编码和上传不等待提示音。新轮次、停止呈现或摘下眼镜会中止过期提示。

**连说与听感仍待实测。** 手机锁屏放入口袋，分别验证连说、停顿后提问和只唤醒不说话。核对实际输入来源、首字和整句，确认提示音不会触发空提交。关闭镜片提示后再试。对照 `JarvisEarcon` 的路由、启动耗时、缓冲欠载次数、播放帧数与耳边实际声音，特别留意[收音期间媒体音被压低的可能](08-pitfalls-and-troubleshooting.md#语音)。

眼镜单次采集存在约一分钟的设备边界。忽略 `6106` 头部后尚未收到音频时的空 `6101`。已有音频后再接到结束标记才结束本次采集。`streamContinuous` 在需要时重新发起采集，`mic.rollover` 只记录续流。验证时检查边界两侧的词是否齐全，还要单独验证应用的整轮时长上限。主动停录时，先发停止采集请求，等待结束标记或有界的静默期，再关闭会话。两条关闭命令紧跟着发可能使下次唤醒失效。

## 3. 眼镜唤醒后的语音路径

```mermaid
sequenceDiagram
    participant U as 佩戴者
    participant P as Android (JarvisBridge)
    participant M as Mac (jarvisd)
    participant C as Codex 主控

    U->>P: 通过眼镜唤醒，手机发起收音
    P->>M: wake.detected
    Note over P: 首帧真实 PCM 到达后才上屏「● 正在听」
    P->>M: mic.started
    U->>P: 说话
    Note over P: 判停后本地检测人声，按配对设置核对声纹，通过后才提交
    P->>M: mic.audio（单个语音文件，Base64）
    M->>C: turn/start（text + localAudio）
    C-->>M: 回答增量
    M-->>P: tts.start(mode=phone) → tts.clause ×N → tts.end
    P->>P: 手机按所选音色逐句合成 24 kHz PCM
    Note over P: 尝试路由至眼镜，按播放进度翻页
    P->>M: tts.done（手机完成播放流程）
```

### 输入和提交

- [PhoneVoiceCapture.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhoneVoiceCapture.kt) 中的 `PhoneAudioTurnRecorder` 依据声音强度、尾部静音和录音时长判停。当前累计约 240 毫秒音量达标后，尾部静音达 1.35 秒会触发本地验证。整轮超过 10 秒后，静音阈值增至 1.85 秒。手动提交不走静音判停。两种方式都受 120 秒整轮上限约束。调试时核对 `PAUSE_SUBMIT_MS`、`PAUSE_SUBMIT_LONG_MS` 和 `MAX_DURATION_MS`，覆盖短问、长句、无声和用户改口。
- 默认无人声等待上限为 7.5 秒。采集器只判断语音是否暂时停下。下一段是否需要继续听由 Codex 结合语音上下文决定，分段效果与多段理解分开验证。
- 手机优先把整段语音编码为 AAC-LC（M4A），编码不可用时用 WAV。只提交一个 `mic.audio` 文件，桥接连接不可用时通过 `POST /api/v1/chat/audio` 补交。沿用原 `turnId`，处理拒绝、取消和超时时只结束对应轮次。
- [Jarvis Connector](../../server/jarvis/jarvisd.py) 将录音作为 `localAudio` 交给 [Codex 主对话](../../server/jarvis/codex_hub.py)。[留档与异步转写](07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)独立进行，历史先显示占位文字，成功后按录音名更新。

**采集时间与页面。** `durationMs` 是整段录音时长。`PhoneAudioTurnRecorder` 按超过静音阈值的首尾帧估算人声起止时间，以第一帧的手机时钟和样本偏移换算。插话计入起始缓冲。人声判断受噪声与采集延迟影响。页面与播报状态在唤醒、开启追问或插话切换时记录，早于收音提示。特别验证等待追问期间发生翻页、打断或延迟补交的情况。字段与验证见[语音上下文](07-jarvisd-bridge-and-mcp-api.md#语音上下文)。

### 手机离线音色构建

要在 arm64 手机上使用 NeuTTS，首次构建前准备含子模块的 [NeuTTS 源码](https://github.com/neuphonic/neutts) 和 [Mini 1 模型](https://huggingface.co/neuphonic/neutts-mini-1)，遵守随附许可。将两个目录分别设为 `NEUTTS_SRC` 和 `NEUTTS_MODELS`。模型目录保留 `neutts-backbone-q8_0.gguf`、`neutts-decoder-q8_0.gguf`、`LICENSE`、`THIRD_PARTY_NOTICES.md` 和 `licenses/`。配置 `ANDROID_HOME`、`ANDROID_NDK`（r28 以上），确保 JDK、CMake 和 Python 3 可用。

```sh
NEUTTS_TELEMETRY_DEFAULT=0 NEUTTS_TELEMETRY_URL="" "$NEUTTS_SRC/runtime/scripts/build_android.sh"
bash app/prepare-neutts.sh "$NEUTTS_SRC" "$NEUTTS_MODELS"
```

[准备脚本](../../app/prepare-neutts.sh)校验两个权重的 SHA-256，把原生库、模型、Mei 音色和许可放到本地 `.gradle/neutts`。改动 JNI、更换运行库或从多音色包升级时重新运行准备脚本。权重与生成物不入库。未准备模型的开发构建需要手机已安装小爱语音引擎和离线中文音色。

按[手机构建说明](../../README.md#android-构建与部署)验证。重点核对 [NeuTTS 的音色迁移、分句和失败恢复](../../app/src/test/kotlin/com/parallelarc/jarvis/jarvis/NeuTtsTest.kt)及[小爱的引擎与音频完整性](../../app/src/test/kotlin/com/parallelarc/jarvis/jarvis/XiaoAiTtsTest.kt)。真机先用固定文本静默检查分句首尾。在线服务连通性测试无法验证实际选择的音色或眼镜听感。

### 合成、播放与翻页

- `tts.start(mode = "phone")` 开始播报，`tts.clause` 携带文本与原文偏移，`tts.end` 表示服务端已发完。[PhoneNeuralTts.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhoneNeuralTts.kt) 中的 `PhoneClauseSpeaker` 按顺序播放，允许下一句合成与当前句播放重叠。
- 每次回答固定使用手机端确定的音色，不再暴露音色切换或试听按钮。合成失败时停止本轮播报，保留原文，不切换引擎或播放替代语音。
- [NeuTts.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/NeuTts.kt) 校验本地资源，预热 Mini 1 和固定音色 Mei。内置模型的安装包将旧的小爱、Wei、Hao 偏好统一迁移到 Mei。仅在送入本地模型前处理时刻和常见英文名称，例如将 `3:45` 读作“三点四十五分”，将 `Wi-Fi`、`App` 读作“无线网络”、“应用”。按改写后的长度优先在标点处分段，镜片偏移和历史沿用原文。[JNI](../../app/src/main/cpp/neutts_jni.c) 通过回调传回 24 kHz 单声道 PCM16，取消后在回调处停止。模型在手机上运行，关闭遥测。
- [XiaoAiTts.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/XiaoAiTts.kt) 仅用于未内置 NeuTTS 权重的构建，显式连接小爱语音引擎（`com.xiaomi.mibrain.speech`）。为防止 Android 自动改用其他引擎，启动合成前要求可用服务只有小爱。固定请求引擎声明为可离线使用、已安装的中文音色 `zh`。
- **离线限制**　小爱语音引擎在单独断网时能完成固定中文样句的合成。允许联网时，即使指定相同音色并请求内嵌合成，策略仍由系统引擎决定，实测其进程有网络流量。不可承诺纯离线，验证方法见[排障手册](08-pitfalls-and-troubleshooting.md#语音)。
- 小爱每句使用独立标识，等待 `synthesizeToFile` 完成，再校验内存中的 WAV 并转成 24 kHz 单声道 PCM16。播放器只接收这一份音频。文件完整性和实际发音需分别验证。
- 送入小爱前，对独立的连续中文数数短句去掉数字间的顿号或逗号，镜片和历史保留原文。
- `bindGlasses` 要求眼镜可用、匹配 A2DP 设备且首选设备设置成功，监听路由变化并在丢失目标时暂停和清空缓冲。按播放头实际进度和分句内的原文偏移估计[镜片页码](05-display-hud-and-virtual-band.md)，不再固定提前翻页。停顿、语速变化和省略朗读的 Markdown 会影响分句内估算。流式播放由应用预缓冲，短句无需等到硬件缓冲区写满。
- 日常与兼容路径都由 `awaitStreamingTrackDrain` 在播放中读取进度。正常播完后为蓝牙传输留出余量，再调用 `stop()` 并释放播放器。提前停止会重置播放头，随后清空缓冲可能丢弃尚未播放的音频。等待上限按剩余时长加启动余量计算。用户插话、翻页或眼镜断开时仍立即停止。
- 分段测量提问等待时，用相同问题分别记录普通回答和工具询问的 `lastPlayback.timing`。手机以约 20 毫秒间隔取样至播放头首次前进。说完到上传取末尾静音加本机收尾的估算值。用同轮手机端的文字到达、网页首次绘制回执和播放头进度区分上游等待、排版与播放延迟。上传确认包含网络往返和服务端接收处理，播放头前进后还有蓝牙与眼镜侧延迟。不要把两端时间戳相减或把叠加的区间重复求和。
- [`tts.done` 回执](07-jarvisd-bridge-and-mcp-api.md)报告手机观测到的播放进度。日常路径发生合成失败、写入失败或播放超时时，手机提示播报异常，跳过本轮自动续听。

[现有测试](../../app/src/test/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridgeTest.kt)中 `clauseSpeakerSkipsFailedClauseAndStillFinishes` 覆盖了跳过失败句后仍然结束的行为。验收还须核对普通句是否漏读、[手动翻页](05-display-hud-and-virtual-band.md#手动阅读)是否立即停止播报、眼镜断开后是否发生手机外放或重连续播。优先选择 A2DP 无法单独保证输出设备。

### 播报中插话与播完追问

Jarvis App 锁定关闭「全双工免唤醒词开口插话」（`fullDuplexBargeIn = false`）、锁定开启「连续多轮免唤醒追问」（`continuousFollowUp = true`），不再暴露给用户修改；旧版本升级时自动归一化。播报停声通过全屏页点按或返回触发。

| 时点 | 实现与核对条件 |
| --- | --- |
| 播报中 | 底层保留 `startBargeInMonitor` 与 `promoteLocalBarge`（当前默认禁用，避免边收音边播放导致的回声、旁人误触发与尾音截断）。 |
| 播报后 | `scheduleContinuousFollowUp` 自动检查能否重开麦。普通追问无声等待 8 秒，Codex 通过 `glasses_listen_again` 请求的续听等待 16 秒。具体数值为实现参数。 |

插话按完整语音提交，附带插话标记和可用的上一轮播放位置。核对旧播报何时停止、新输入是否完整，以及 Codex 选择沉默时能否继续收听。[等待具体问题的回答](07-jarvisd-bridge-and-mcp-api.md#codex-询问与执行)沿用较长的追问窗口，并用指定的录音标识传回原声。续听与回话都不能替代授权。Codex 可[结束本次交谈](07-jarvisd-bridge-and-mcp-api.md#结束本次眼镜交谈)，只取消这一次的播报和后续开麦。

若用户在电脑任务执行中追加要求，还要检查[主对话何时收到输入](07-jarvisd-bridge-and-mcp-api.md#长任务期间的输入)。麦克风录到声音、旧播报被打断和 Codex 已收到补充要求是三个独立结果。

## 4. 旧桥兼容路径

未声明相应能力时，Mac 才处理该方向的实时语音。不能用旧路径的结果证明手机路径也有实时字幕、关键词识别或回声过滤。

- **输入**　[speech_engine.py](../../server/jarvis/speech_engine.py) 提供 Zipformer 流式识别和 SenseVoice 分段识别。`is_genuine_barge_in` 利用候选文本与正在播报的内容判断插话，该方法依赖转写。
- **输出**　[neural_voice.py](../../server/jarvis/neural_voice.py) 的 Edge 路径使用常驻 IPv4 `TCPConnector`（`AF_INET`、`trust_env=False`），每句单独连接，连续发送 `speech.config` 和 `ssml`。不预开空闲连接，不复用已收到 `turn.end` 的连接。`jarvisd` 优先处理首句，合并预取后续分句。预取可减少等待，无法保证没有句间停顿。
- **本机合成**　依赖和模型就绪时可使用 [Qwen3-TTS](../../server/jarvis/qwen_voice.py)。
