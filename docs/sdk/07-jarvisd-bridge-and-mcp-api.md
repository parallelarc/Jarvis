# 07 · Mac `jarvisd` 桥接协议与 MCP 工具手册

> **本文维护规则（Agent）**　接口或工具变化时，交叉核对调用端、接收端、注册表和契约测试，更新字段、权限、错误与兼容行为。明确区分注册配置和执行时的实际校验。（[项目总纲](../../AGENTS.md)）

[Android 桥接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 与 [Mac 服务](../../server/jarvis/jarvisd.py) 通过 WebSocket 交换状态和事件，另有 HTTP 请求接口。配置和启动见[服务手册](../../server/jarvis/README.md)。

本文是现有接口清单。按[架构分工](../ARCHITECTURE.md)判断哪些行为需要改变。手机文字输入、手动附图、个人偏好注入、手表原型和项目调度等已有路径，不能据此列为当前产品入口。

---

## 1. 鉴权与网络接入点

`GET /api/v1/health` 可以匿名访问。其他对外接口和 `/ws/bridge` 优先使用 `Authorization: Bearer <token>`。查询参数仅为兼容保留，不要把令牌拼到网址或日志里。局域网、USB 和 Tailscale 使用相同的令牌校验。内部工具接口同时检查本机来源和令牌。

[场景 14](../SPEC.md#设备与连接)中的多个连接地址指向同一台电脑、同一个主对话。

| 路径 | 默认地址或范围 |
| --- | --- |
| 局域网 Wi-Fi | `http://<Mac-LAN-IP>:18768` |
| USB 回环（`adb reverse tcp:18768 tcp:18768`） | `http://127.0.0.1:18768` |
| 移动网络下的 Tailscale 地址 | `http://<Mac-Tailscale-IP>:18768` |
| 本机工具请求 | `/internal/glasses/*` 和 `/internal/phone/*` |

`device.state` 分别声明输入与合成能力。两项同时上报时，手机与 Mac 之间不得传实时音频帧。第 3 节按方向说明兼容行为。

---

## 2. REST API 接口清单（`/api/v1/*`）

| 方法与路径 | 用途与行为说明 |
| --- | --- |
| `GET /api/v1/health` | 存活探测，返回 `{"ok": true, "service": "jarvisd", "version": "<git-derived>", "phase": ...}` |
| `GET /api/v1/status` | 全局快照包含当前阶段（`idle\|starting\|recording\|thinking\|speaking`）、转写或占位文字、多页 HUD 页码状态（`hud.pageIndex / pageCount`）、音色配置、手机与眼镜硬件遥测（含端侧能力 `device.ttsEngine / audioInput`）及绑定的 Codex 主控会话 |
| `POST /api/v1/talk/toggle` | 空闲时请求收音，准备或收音中请求停止并提交，思考或播报中请求打断并重开。支持 `source`，默认 `glasses`。另有[手表原型](../../prototypes/watchOS/JarvisWatchApp.swift)使用此接口 |
| `POST /api/v1/talk/start\|stop\|cancel\|interrupt` | 语音会话控制接口。对上报 `audioInput = "codex_direct"` 的手机，`start` 把 `handsFree / autoEndpoint / noSpeechTimeoutSec` 交给手机端断句，`stop` / `cancel` 只下发 `mic.stop` / `mic.cancel`，由手机完成编码上传或丢弃 |
| `POST /api/v1/chat/send` | 现有手机文字入口可触发主对话（支持 `speak`、`pushHud`、`snapPhoto`、`profileNote` 和附图） |
| `POST /api/v1/chat/audio` | 桥接不可用时补交整段语音，字段与 `mic.audio` 相同（不含 `type`）。按有效 `turnId` 在进程内有限去重，重复上传返回 `duplicate: true`，无效音频返回 `400` 与 `EMPTY_AUDIO` / `UNSUPPORTED_AUDIO` / `AUDIO_TOO_LARGE` |
| `POST /api/v1/chat/hud` | 提交 `text` 作为镜片文稿。手机负责自绘时服务端仅登记文稿。 |
| `POST /api/v1/chat/speak` | 提交 `text` 请求重播。接受任务不代表已播完。 |
| `POST /api/v1/hud/page` | 镜片多页 HUD 翻页控制（`{"action": "next"\|"prev"\|"first"\|"last"\|"goto"\|"close", "page": 0}`）。手机负责分页时，Mac 发送游标，由手机显示本地页。见[手动阅读](05-display-hud-and-virtual-band.md#手动阅读) |
| `GET /api/v1/history` | 读取 `Jarvis · 眼镜主控` 会话历史轮次、工具调用与实拍附图列表。清理内部上下文备注后，纯语音轮次可显示为「语音指令」并带 `hasAudio: true` |
| `GET /api/v1/photos/{name}` | 受统一请求鉴权（Bearer Token 或兼容查询参数）与路径防穿越保护的实拍缓存图读取接口（供手机对话气泡缩略图与全屏高清预览加载） |
| `GET \| POST /api/v1/voice` | 查询或热切换播报音色（`xiaoxiao` / `xiaoyi` / `yunxi` / `yunjian`）与合成模式（手机 `auto` 尝试在线及系统离线合成，`local` 只使用手机系统离线语音。Mac 的 MLX 属于兼容路径），支持 `preview: true` 试听 |
| `GET \| POST /api/v1/master-thread` | 查询或重新绑定 Mac 主对话标识。用于维护，不能推导出需要多会话选择器 |

---

## 3. `/ws/bridge` 持久双向多路复用协议

WebSocket 使用 UTF-8 JSON，二进制音频帧仅供兼容路径使用。

### 3.1 二进制帧（Binary Frames）

`phone_owns_voice_input()` 依据 `audioInput = "codex_direct"` 关闭实时麦克风上行。`phone_owns_tts()` 依据 `ttsEngine = "phone_edge"` 关闭音频下行。以下二进制格式只适用于缺少对应能力的兼容方向。

- Android 上行麦克风实时采样流为 `16 kHz, 16-bit, Mono PCM LE`，每帧约 40 毫秒、1280 字节。
- Mac 下行合成音频为 `24 kHz, 16-bit, Mono PCM LE`。`ttsCodec = "adpcm"` 时为 `JADP` 压缩帧。

### 3.2 JSON 信令

| Android → Mac | 用途 |
| --- | --- |
| `device.state` | 连接、电量、充电盒、音量、镜腿开合 `hinge`、佩戴状态 `mount`、虚拟手环、自定义唤醒词、固件和 `ttsEngine`、`audioInput` 等能力。连接和佩戴要分别判断。 |
| `wake.detected`、`mic.started`、`mic.rollover`、`mic.stopped`、`mic.error` | 唤醒和麦克风生命周期。见[唤醒手册](03-voice-wake-and-audio.md)。 |
| `mic.local_start`、`mic.audio`、`mic.cancelled` | 手机启动一轮收音、提交文件或放弃。 |
| `hud.local_page`、`tts.done` | 手机同步页码，或报告播放流程结束。均不能证明眼镜已播完。 |
| `barge.start`、`barge.pcm`、`barge.abort` | 旧桥的插话候选语音流。 |
| `camera.preview_pushed`、`camera.hd_upgraded`、`camera.context_queued` | 现有预览推送、高清更新和异步入队。参看[自动推送与附图](04-camera-and-media-pipeline.md#现有自动推送与附图)。 |
| `chat.send`、`chat.speak`、`chat.hud`、`hud.page`、`button.toggle`、`button.cancel`、`voice.set` | 现有手机界面事件。 |
| `camera.result`、`rpc.result` | 设备调用的异步响应，需匹配请求。 |

| Mac → Android | 用途 |
| --- | --- |
| `bridge.welcome`、`state.sync` | 状态同步。 |
| `mic.start`、`mic.stop`、`mic.cancel`、`earcon.play` | 收音与提示音控制。`mic.start` 可携带 `handsFree`、`autoEndpoint`、`noSpeechTimeoutSec` 和 `promptHud`。 |
| `tts.start`、`tts.clause`、`tts.end`、`tts.interrupt` | 播报控制。手机合成使用文本分句。旧桥打断时可用 `promoteBargeTurnId` 沿用插话录音。 |
| `hud.show`、`hud.close` | 控制提词器。分页文稿另带 `pageIndex`、`pageCount`、`turnId`，翻页指令另带 `pageAction`。 |
| `chat.turn_started`、`chat.activity`、`chat.delta`、`turn.summary` | 手机对话流。`chat.turn_started.pushHud` 指示是否把回答显示到镜片。 |
| `camera.*`、`glasses.control`、`band.control`、`phone.control` | 带 `requestId` 的设备请求。 |

### 3.3 手机负责收音和合成的轮次

手机上报 `audioInput = "codex_direct"` 与 `ttsEngine = "phone_edge"` 后，手机负责采集、分段和整段编码，接收文本并合成后向眼镜播放。`jarvisd` 在这条路径上不转写、不合成，隧道双向都没有实时音频帧。

**上行整段语音**（WebSocket 消息或 `POST /api/v1/chat/audio` 请求体）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `type` | `"mic.audio"` | 走 HTTP 时不带此字段 |
| `turnId` | string | 沿用该轮开始时的有效标识。重传的去重范围见下文 |
| `format` | `"m4a"` \| `"wav"` | AAC-LC `24kbps` 容器，或编码器不可用时的 16kHz PCM16 WAV 兜底 |
| `durationMs` | int | 录音时长，用于生成「语音指令 (x.xs)」气泡 |
| `handsFree` | bool | 标记免手持交互。服务端在播报后根据回答是否以问句结尾等条件判断是否重新收音 |
| `speak` / `pushHud` | bool | 是否播报、是否把回答投到镜片文稿 |
| `profileNote` | string | 现有提示词可附加偏好备注。留存对话不要求维护个人记忆 |
| `audioBase64` | string | 整段语音文件的 Base64 |

**下行文本分句**

| 消息 | 字段 | 说明 |
| --- | --- | --- |
| `tts.start` | `turnId`、`mode = "phone"`、`voiceId`、`ttsMode`、`pushHud` | 开启一轮手机端播报。`voiceId` / `ttsMode` 为 Mac 端当前音色配置 |
| `tts.clause` | `turnId`、`index`、`text`、`charStart`、`charEnd` | 回答原文的分句。`charStart / charEnd` 是在最终回答中的字符偏移，与手机自绘文稿的分页偏移同一坐标系 |
| `tts.end` | `turnId`、`mode = "phone"` | 再无新分句。手机收尾后回 `tts.done`，服务端另有超时处理 |

**轮次状态**　`mic.local_start` 携带 `turnId`、`source`、`handsFree`、`autoEndpoint` 和可选的 `barge`。`barge` 表示复用已开始的收音。`mic.cancelled` 带取消或无声原因。失联后的超时复位见 `_direct_turn_watchdog`。

### 3.4 重传与留存

**断线补交**　手机 `pendingVoiceUpload` 跟踪待确认的上行文件，`retryUnacknowledgedVoiceUpload` 可改用 HTTP。`postVoiceUtteranceOverHttp` 按候选地址进行有限重试。需要检查迟到回执与原轮次的关联。耗尽后可能报告失败，不能据此承诺长期断网后的自动提交。

**重传边界**　`submit_audio_utterance` 使用 `_VOICE_TURN_ID_RE` 校验标识，无效或缺失时生成新标识。`voice_uploads_seen` 只在当前服务进程中记录最近 64 个标识。超出记录范围或重启后，重复提交可能再次触发回答。

**录音缓存**　服务端将语音文件暂存于 `~/Library/Application Support/Jarvis/audio_cache` 对应的应用支持目录，禁止落入仓库。由 `resolve_audio_cache_dir` 和 `_save_voice_utterance` 控制目录与保留数量，默认只保留最近 30 个文件。文件以 `localAudio` 输入主对话，清理录音不等于清理问答历史。[场景 06](../SPEC.md#媒体与留存)需要完整留存。缓存上限、历史占位和 `hasAudio` 不能作为已存档、可回听或转写已完成的证据。

**图片缓存**　`PHOTO_CACHE_DIR` 位于系统临时目录的 `jarvis-photos` 下。`GET /api/v1/photos/{name}` 只能读取仍可用的缓存，手机能显示历史缩略图不代表原始媒体已完整留存。

---

## 4. 现有 MCP 注册清单

[注册脚本](../../server/jarvis/register_mcp.py)为清单中的所有工具设置 `approval_mode = "approve"`，并更新本机 Codex 的全局审批与沙箱配置。注册配置、Codex 询问、Android 系统权限和实际执行结果是不同层次。注册表并未实现[场景 10](../SPEC.md#操作与确认)的完整确认过程。

### 4.1 [`jarvis_glasses`](../../server/jarvis/mcp_glasses.py)（眼镜感知与控制）

| 类别 | 工具名 | 功能说明 |
| --- | --- | --- |
| **状态与 HUD** | `glasses_status` | 查看眼镜/充电盒电量、佩戴与镜腿状态、虚拟手环、固件及当前语音状态 |
| | `glasses_hud_show` | 在镜片 28sp 提词器投送文本（长文自动按 30 列×6 行分页并展示页码 `1/N`） |
| | `glasses_hud_page` | 控制镜片多页文档翻页（`next` / `prev` / `first` / `last` / `goto` / `close`） |
| | `glasses_hud_close` | 关闭镜片提词器 HUD |
| | `glasses_speak` | 请求以当前或指定音色播报文本，不代表产品提供主动通知 |
| **第一视角相机** | `glasses_take_photo` | 请求抓拍。小字可请求 `high_res=True`。分辨率依实际回执，取图可能失败 |
| | `glasses_capture_video_clip` | 返回[短视频抽帧](04-camera-and-media-pipeline.md)，不包含完整原视频 |
| | `glasses_get_latest_photo` | 查询最近同步照片或手机相册最新图，可能为截屏 |
| | `glasses_get_hd_photo` | 按 `capture_id`（或 `latest`）请求高清照片，核对返回图像的实际尺寸 |
| | `glasses_list_captures` | 列出眼镜最近媒体句柄与高清同步状态 |
| | `glasses_start_video` / `glasses_stop_video` | 启动或停止普通录像 / 延时摄影 |
| **眼镜硬件控制** | `glasses_get_volume` / `glasses_set_volume` | 读取或设置眼镜媒体与提示音量（0~100%） |
| | `glasses_get_brightness` / `glasses_set_brightness` | 读取或设置光波导屏幕亮度百分比及自动亮度模式 |
| | `glasses_set_dnd` | 开启或关闭眼镜勿扰模式 |
| **范围外的原生功能** | `glasses_timer_list` / `glasses_timer_set` / `glasses_timer_cancel` | 查询、创建或取消眼镜原生倒计时器（`svc53210`） |
| | `glasses_captions_start` / `glasses_captions_stop` / `glasses_captions_read` | 启动/停止/读取眼镜原生实时字幕或面对面翻译流（`svc72`） |
| **导航与网页** | `glasses_navigate` / `glasses_stop_navigation` / `glasses_open_url` | 在镜片上启动实景路线导航、停止导航或打开网页 |
| **虚拟肌电手环** | `glasses_band_status` / `glasses_band_gesture` | 查看虚拟手环状态，发送[手环手势](05-display-hud-and-virtual-band.md) |
| | `glasses_band_open_camera` / `glasses_band_take_photo` | 通过虚拟手环通道唤起取景或触发异步抓拍 |

### 4.2 [`jarvis_phone`](../../server/jarvis/mcp_phone.py)（随身 Android 手机感知与动作）

| 类别 | 工具与用途 |
| --- | --- |
| 状态、位置与日程 | `phone_status` 查询手机状态，`phone_location` 查询位置，`phone_weather` 查询天气与显示卡片，`phone_calendar` 读取系统日历。 |
| 媒体 | `phone_now_playing` 查询当前播放，`phone_media_control` 控制播放，`phone_media_play` 请求搜索播放。 |
| 通知 | `phone_notifications_list` 读取可见消息，`phone_notification_reply` 请求快捷回复。 |
| 通讯 | `phone_recent_calls` 查询通话，`phone_place_call` 请求电话或 WhatsApp 通话，`phone_send_sms` 请求发送短信。 |
| 出行与寻机 | `phone_directions` 启动地图导航，`phone_find_ring` 请求手机响铃。 |

### 4.3 [`codex_orchestrator`](../../server/jarvis/mcp_orchestrator.py)（已有调度接口）

`codex_list_sessions` 列出会话，`codex_inspect_session` 读取状态与进展，`codex_send_to_session` 派发或追加指令（`turn/steer`），`codex_create_session` 创建会话并派发任务，`codex_interrupt_session` 请求中断。

保留这些名称便于识别已有调用。按[场景 11](../SPEC.md#操作与确认)，任务安排与授权留给 Codex，Jarvis 只对接用户的主对话。无需提供任务管理、进度轮询或完成播报。

## 5. 交互缺口与验证

### 语音上下文

[会话适配](../../server/jarvis/codex_hub.py)使用 `VOICE_DIRECT_NOTE` 与 `localAudio` 提交语音。现有提示包含针对「取消」的固定回复建议。`jarvisd` 另有 `classify_fast_hardware_command`，用于文字或旧识别路径。两者均不能代替 Codex 根据完整语音和眼镜状态作出判断。

按[场景 01–05](../SPEC.md#语音与阅读)核对 Codex 是否能获得佩戴状态、轮次关联、播报进度、插话与待答问题，能否请求继续听、暂不作答或按需调用设备。桥接层已有这些事件的一部分，不代表模型能看到全部上下文。按[场景 07、08](../SPEC.md#媒体与留存)另验指定历史媒体与新拍媒体能否按请求交付。

### Codex 询问与执行

| 现有入口 | 代码行为与局限 |
| --- | --- |
| `CodexDaemonConnection._handle_server_request` | `item/tool/requestUserInput` 会默认选择首个选项或回答 `yes`，`mcpServer/elicitation/request` 返回接受。命令、文件和权限请求也可能被自动批准。这些代答不代表佩戴者已同意，违反场景 10。 |
| [电话与短信](../../app/src/main/kotlin/com/parallelarc/jarvis/phone/PhoneLine.kt) | [镜片确认卡](../../app/src/main/kotlin/com/parallelarc/jarvis/phone/DisplayConfirm.kt)受[本地开关](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/Pins.kt)控制，默认关闭。该分支无法证明 Codex 已取得确认。 |
| `notifications_reply` | 目标留空时可能选取上次播报的会话或首个可回复会话，再调用[通知回复](../../app/src/main/kotlin/com/parallelarc/jarvis/notify/MirrorListener.kt)。该路径没有统一的 Codex 语音确认。 |

验证时用模拟回执分别覆盖读取、按需拍摄、发送前改口、拒绝、无答复及结果未知。核对 Codex 的原问题、传回的用户原声、最终目标和操作回执。当前接口对语音答复与结构化审批的支持需要单独验证。不得由 Jarvis 把「确认」匹配成批准，或自行增设手机审批流程。
