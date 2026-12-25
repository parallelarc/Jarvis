# 08 · Top 15 硬件协议禁区与血泪排障速查表

本文档浓缩了 Jarvis 在 Meta Ray-Ban Display（`greatwhite` `v131`）真机研发过程中攻克的全部高危底层坑。**任何人类开发者或 Agent 在修改相关代码前，请先对照本表自检。**

---

## 1. 唤醒、收音与语音播报类

| # | 故障症状 | 真实根因 | 标准解法（源码锚点） |
| --- | --- | --- | --- |
| **01** | **喊自定义唤醒词（`Hi Jarvis`）完全没反应** | 1. 误将 `wakeword_enabled` 设为 `false`（它是高通唤醒 DSP 总电源，关掉会连自定义唤醒词一起断电）；或<br>2. 之前进过唤醒词录入页留下了未关闭的 `EV_SESSION_BEGIN (390)` 会话锁；或<br>3. 镜腿处于折叠状态（`hinge == CLOSED`）。 | 保持 `wakeword_enabled = "true"` + `custom_wake_word_enabled = "true"` + `hatch_enabled = "true"`，仅用 `wakeword_sound_enabled = "false"` 静音原生叮咚音；连接时自动执行 `closeStaleWakeEnrollmentSessions()` 补发 `391`（`JarvisBridge.kt`）。 |
| **02** | **唤醒后先弹原生 Meta 浮层，或看到“请直接说话”时前 2~3 秒说的话没录进去** | 原生 `svc15` 弹窗默认挂起 5 秒才超时；且早期在 `wake.detected` 阶段麦克风尚未打开就提前向镜片推送了“请直接说话”。 | 在 `MT_START_INTERACTION (1023)` 内 0ms 无延迟连发 `dismissNativeWakeOverlayNow`（50~80ms 秒关原生弹窗）；严格等到 `notifyMicLive` 收到首帧真实非零 PCM 后才渲染 `● 正在听 00:00`（`Assistant.kt`、`JarvisBridge.kt`）。 |
| **03** | **录音刚启动就立刻结束，或说到 60 秒整被切断** | 眼镜 `EV_CAPTURE_CONTROL (394)` 在 `6106` 头之后会立刻跟一个空的 `6101` 帧，且单次采样硬上限为 60 秒。 | 忽略紧跟 `6106` 的首个空 `6101`；捕获到 60 秒边界的第二个 `6101` 时自动无缝续开下一轮 `394` 并通知 `jarvisd` 执行分段 `SenseVoice` 定稿（`CustomWakeWord.streamContinuous`）。 |
| **04** | **屏幕上早就显示完回答，但语音播报两句之间停顿 3~5 秒甚至中途变声** | 1. 预开的闲置 Edge ReadAloud WebSocket 超过 ~2.5 秒无 `ssml` 被微软服务端半关闭，或复用了已消费的旧连接触发 `3.8s` 超时降级到离线模型；<br>2. 本机残留失效代理/IPv6 超时；<br>3. 按换行符拆成七八个碎句逐个串行请求。 | `NeuralVoice` 采用常驻纯 IPv4（`AF_INET`）+ `trust_env=False` 直连优先连接池，每次将 `speech.config` 与 `ssml` 原子连发且单次即关；格式必须为 `audio-24khz-48kbitrate-mono-mp3`；`jarvisd` 首句秒出、后续多句自动合并为 ~165 字段落并行预取（`neural_voice.py`、`jarvisd.py`）。 |
| **05** | **开启全双工打断后，眼镜自己外放的声音把自己打断了** | 开放式镜腿扬声器声音漏入鼻梁麦克风形成声学自回声。 | `is_genuine_barge_in` 对实时转写与 `active_tts_text` 做字符集重合度过滤（重合度 `>= 65%` 视为自回声忽略），仅放行打断关键词或全新语义输入（`speech_engine.py`）。 |

---

## 2. 相机、高清传图与蓝牙/Wi-Fi 链路类

| # | 故障症状 | 真实根因 | 标准解法（源码锚点） |
| --- | --- | --- | --- |
| **06** | **传图片时镜片弹出 `"Open the Meta AI to reconnect"`** | 导图时调用了 `connection.pause()` 挂起蓝牙主会话去建独立 Wi-Fi 会话，Display 一旦检测到主会话断开即弹重连警告。 | `MediaImport.overWifi` 必须使用 `connection.addWifi(wifiTarget)` → `awaitOnCurrentSession` → `connection.dropWifi()`（`svc10 SwitchTransportLink` 会话内热切链路，0.45s 传完 3MB 原图且主会话不断连）。 |
| **07** | **传给 Codex 看的照片非常模糊（看不清字）** | 误用了 `svc18/svc20` 的 `capture.preview`。在 `greatwhite` `v131` 上，无论拍照还是 1 秒短视频，蓝牙 `capture.preview` 一律只有 `240×320`！ | 所有 `forAiContext` 识图必须触发 `ROBUSTA` 12.2MP 快门并经 `svc10` Wi-Fi Direct 导入 `capture.still`（编码为 `1920×2560` 或 `3024×4032`）；`jarvisd` 用 `image_min_side` 拦截一切 `< 480px` 缩略图自动升级高清。 |
| **08** | **说“帮我拍张照”被送进大模型识别，耗时十来秒** | 礼貌前缀（如“Jarvis，能帮我拍张照吗？”）未被快路正则剥离干净，落入了慢速 LLM 轮次。 | `_FAST_PREFIX_RE` / `_FAST_SUFFIX_RE` 循环剥离唤醒词与客套词，命中 `_PURE_PHOTO_CMDS` 直接走零 LLM `fast:photo`（~1s 语音反馈 + 后台异步导原图）。 |
| **09** | **传过一次文件后，眼镜再也不发任何照片或报告了** | `svc20` Airship 接收或拒收资产后漏发了 `messageType = 7`（Drop）终结帧。 | `AirshipReceiver.kt` 中任何资产处理分支（无论成功或放弃）最终都必须发送 `type 7` Drop 释放眼镜发送队列。 |
| **10** | **`EndLinkSetup` 或 `JoinAccessPoint` 被固件直接拒绝（如返回 `status 2`）** | 随机生成的 16 字节数组未设置 RFC 4122 v4 版本与变体位。 | 所有协议层 UUID 必须满足 `(b[6] & 0xf0) == 0x40` 且 `(b[8] & 0xc0) == 0x80`（使用 `UUID.randomUUID().toBytes()`）。 |

---

## 3. 镜片 HUD、虚拟手环、设置与服务端事件循环类

| # | 故障症状 | 真实根因 | 标准解法（源码锚点） |
| --- | --- | --- | --- |
| **11** | **回答超过三行时镜片后面的内容全部丢失、无法翻页** | 早期 `summarize_for_hud` 硬截断到了 3 行（47 字）。 | 使用 `paginate_for_hud` 按 30 半角列 × 6 行自动拆分为多页文档，配合蓝牙音频时间轴自动同步翻页 + 语音「下一页/上一页」与手机翻页条控页（`speech_engine.py`、`jarvisd.py`）。 |
| **12** | **虚拟手环界面频繁闪烁 `Substream closed`，甚至拖断眼镜蓝牙连接** | 在 AirShield 子流 1 上错误启用了 `GlassesSession.supervise()` 无限重连循环，或未等 `svc150` 租约应答就强开子流，或写死了单一信任服务号。 | 先在 `svc150` 回复 `NotifyLease.OK` 再开子流 1；用 `SmartBandTrustExchange` 同时兼容 `svc36` 与 `svc79`；子流断开时干净 `tearDownSession()` 绝不死循环重连（`VirtualBand.kt`）。 |
| **13** | **日志疯狂刷屏 `svc31 0xc001`，蓝牙信道被塞满** | `v131` 上写设置会先更新 `pending`、3.5 秒后走 `svc33` RLDrive 落盘；在 `glassesSettings.state.collect` 中无去重调 `writeQuietly` 导致状态自激震荡。 | 监听流必须 `distinctUntilChanged()` 投影关键字段，并用 `(deviceUuid, configFlag)` 签名门控保证单次连接只校准一次（`JarvisBridge.kt`）。 |
| **14** | **`jarvisd` 状态接口或单测偶发每次卡顿 1.5 秒** | 每次调用 `snapshot()` 都同步起子进程跑 `Tailscale ip -4`，未装或未登录 Tailscale 时每次阻塞事件循环超时。 | `detect_mac_endpoints()` 使用 30 秒 `_ENDPOINT_CACHE` 内存缓存 + `0.35s` 快速超时，15 项全量单测稳定在 ~3 秒内跑完（`jarvisd.py`）。 |
| **15** | **改了 `server/jarvis/*.py` 代码后实际对话没生效** | `com.parallelarc.jarvisd` 由 `launchd` 常驻托管，修改磁盘源码不会自动热重载内存进程。 | 每次修改 `server/jarvis/*.py` 后必须执行 `server/jarvis/jarvis.sh restart` 并检查新 PID 与 `/api/v1/health`。 |
