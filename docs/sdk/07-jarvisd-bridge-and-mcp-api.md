# 07 · Mac `jarvisd` 桥接协议与 MCP 工具手册

> **本文维护规则（Agent）**　接口或工具变化时，交叉核对调用端、接收端、注册表和契约测试，更新字段、权限、错误与兼容行为。明确区分注册配置和执行时的实际校验。（[项目总纲](../../AGENTS.md)）

[Android 桥接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 与 [Mac 服务](../../server/jarvis/jarvisd.py) 通过 WebSocket 交换状态和事件，另有 HTTP 请求接口。配置和启动见[服务手册](../../server/jarvis/README.md)。

日常语音来自眼镜，手机对话页负责查阅历史。旧客户端的文字、附图、气泡重播、投屏和主对话重绑接口已移除。旧设备控制调用的存在不代表开放独立的手机对话入口。分工见[系统架构](../ARCHITECTURE.md)。

---

## 1. 鉴权与网络接入点

`GET /api/v1/health` 可以匿名访问。其他对外接口和 `/ws/bridge` 优先使用 `Authorization: Bearer <token>`。查询参数仅为兼容保留，不要把令牌拼到网址或日志里。无 `Origin` 的原生请求还可以通过对端地址校验。服务从运行中的 Tailscale 获取地址清单，短时缓存成功结果。仅凭网段或本机存在隧道接口不能放行。无法核实时需要有效令牌。内部工具接口同时检查本机来源和令牌。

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
| `POST /api/v1/chat/audio` | 补交一段眼镜语音，字段与 `mic.audio` 相同（不含 `type`）。重复文件返回 `duplicate: true`。无效标识、不支持的音频、超限或同标识内容冲突时返回错误。 |
| `GET /api/v1/recordings/{name}` | 按历史记录中的 `audioName` 回听原始录音。不可用时返回 404。 |
| `POST /api/v1/hud/page` | 镜片多页 HUD 翻页控制（`{"action": "next"\|"prev"\|"first"\|"last"\|"goto"\|"close", "page": 0}`）。手机负责分页时，Mac 发送游标，由手机显示本地页。见[手动阅读](05-display-hud-and-virtual-band.md#手动阅读) |
| `GET /api/v1/history` | 读取主对话历史和关联图片。可回听的轮次带 `audioName`，能还原原标识时带 `bridgeTurnId`。成功转写后更新问题文字。 |
| `GET /api/v1/photos/{name}` | 读取按需传回的历史图片或已有的兼容缓存。 |
| `GET \| POST /api/v1/voice` | 查询或设置 Mac 兼容路径的音色与合成模式。手机使用固定的小爱音色，忽略这些设置。支持 `preview: true` 试听 |
| `GET /api/v1/master-thread` | 查询主对话，不支持在手机端重新绑定。 |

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
| `device.state` | 连接、电量、充电盒、音量、镜腿开合 `hinge`、佩戴状态 `mount`、虚拟手环、自定义唤醒词、固件和 `ttsEngine`、`ttsBackend`、`audioInput`、`voiceQuestions`、`conversationEnd`、`fullDuplexBargeIn`、`continuousFollowUp` 等能力。连接和佩戴要分别判断。 |
| `wake.detected`、`mic.started`、`mic.rollover`、`mic.stopped`、`mic.error` | 唤醒和麦克风生命周期。见[唤醒手册](03-voice-wake-and-audio.md)。 |
| `mic.local_start`、`mic.audio`、`mic.cancelled` | 手机启动一轮收音、提交文件或放弃。 |
| `hud.local_page`、`tts.done`、`presentation.stop` | 同步页码，报告播放流程结束，或按 `turnId` 停止本轮呈现。停止呈现不取消主对话任务。 |
| `barge.start`、`barge.pcm`、`barge.abort` | 旧桥的插话候选语音流。 |
| `hud.page`、`button.toggle`、`button.start`、`button.stop`、`button.cancel`、`voice.set` | 翻页、兼容收音控制和音色设置。 |
| 旧版自动推图事件 | 服务端忽略，不保存、不附到对话。见[按需取图](04-camera-and-media-pipeline.md#按需取图)。 |
| `camera.result`、`rpc.result` | 设备调用的异步响应，需匹配请求。 |

| Mac → Android | 用途 |
| --- | --- |
| `bridge.welcome`、`state.sync` | 状态同步。 |
| `mic.accepted`、`mic.rejected` | 按 `turnId` 确认文件接收或报告拒绝。拒绝带 `error`，存储失败保留待发文件。 |
| `history.updated` | 提示刷新历史，可能来自转写完成或停止播放后的回答留档。 |
| `mic.start`、`mic.stop`、`mic.cancel`、`earcon.play` | 收音与提示音控制。`mic.start` 可携带 `handsFree`、`autoEndpoint`、`noSpeechTimeoutSec` 和 `promptHud`。 |
| `tts.start`、`tts.clause`、`tts.end`、`tts.interrupt` | 播报控制。手机合成使用文本分句。旧桥打断时可用 `promoteBargeTurnId` 沿用插话录音。 |
| `hud.show`、`hud.close` | 控制提词器。分页文稿另带 `pageIndex`、`pageCount`、`turnId`，翻页指令另带 `pageAction`。 |
| `chat.turn_started`、`chat.activity`、`chat.delta`、`turn.summary` | 同步对话过程。`pushHud` 控制镜片输出，`listenAfter` 表示 Codex 请求续听。仅等待具体问题的原声时带 `replyTurnId`。 |
| `conversation.end` | 按 `turnId` 结束眼镜交谈，手机用 `rpc.result` 回传 `requestId` 和 `turnId`。 |
| `camera.*`、`glasses.control`、`band.control`、`phone.control` | 带 `requestId` 的设备请求。 |

### 3.3 手机负责收音和合成的轮次

手机上报 `audioInput = "codex_direct"` 与 `ttsEngine = "phone_edge"` 后，手机处理眼镜录音、分段、整段编码和回答合成。`phone_edge` 是旧协议保留的手机合成标识。手机同时发送 `ttsBackend = "xiaomi"`，状态快照分别保留协议标识与手机上报的实际后端。确认实际引擎需核对[手机合成路径](03-voice-wake-and-audio.md#合成播放与翻页)。Mac 将原声交给 Codex，另行尝试留档转写。双向都没有实时音频帧。

**上行整段语音**（WebSocket 消息或 `POST /api/v1/chat/audio` 请求体）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `type` | `"mic.audio"` | 走 HTTP 时不带此字段 |
| `turnId` | string | 沿用该轮开始时的有效标识。重传的去重范围见下文 |
| `format` | `"m4a"` \| `"wav"` | AAC-LC `24kbps` 容器，或编码器不可用时的 16kHz PCM16 WAV 兜底 |
| `durationMs` | int | 录音时长，用于生成「语音指令 (x.xs)」气泡 |
| `handsFree` | bool | 免手持交互。手机续听受 `continuousFollowUp` 和本地状态约束。 |
| `speak` / `pushHud` | bool | 是否播报、是否把回答投到镜片文稿 |
| `barge` / `followUp` | bool | 插话或免唤醒追问，作为眼镜交互上下文传给主对话。 |
| `playedChar` | int | 可选，插话时上轮大致播报位置。 |
| `deferred` | bool | 旧轮次延迟补交，仅传递输入和留档，不切换当前收音、播放或文稿。 |
| `audioBase64` | string | 整段语音文件的 Base64 |

**下行文本分句**

| 消息 | 字段 | 说明 |
| --- | --- | --- |
| `tts.start` | `turnId`、`mode = "phone"`、`voiceId`、`ttsMode`、`pushHud` | 开启一轮手机端播报。`voiceId` / `ttsMode` 为 Mac 端当前音色配置，手机不据此切换音色或引擎 |
| `tts.clause` | `turnId`、`index`、`text`、`charStart`、`charEnd` | 回答原文的分句。`charStart / charEnd` 是在最终回答中的字符偏移，与手机自绘文稿的分页偏移同一坐标系 |
| `tts.end` | `turnId`、`mode = "phone"` | 再无新分句。手机继续播放已排队的音频，服务端另有超时处理 |

手机收尾后回传 `tts.done`，包括 `turnId`、`playedMs` 和 `complete`。`playedMs` 按停止前观测到的播放帧数折算。`complete` 表示有音频、播放头到达末帧且未检测到合成或写入失败。`lastPlayback` 保存当前连接上最近匹配的手机回执。普通播报兼容缺少 `complete` 的回执，问题回话要求明确的 `true`。眼镜端听感仍需实测。

**轮次状态**　`mic.local_start` 携带 `turnId`、`source`、`handsFree`、`autoEndpoint` 和可选的 `barge`、`followUp`。`barge` 表示复用已开始的收音，`followUp` 表示播报后的追问。`mic.cancelled` 带取消或无声原因。失联后的超时复位见 `_direct_turn_watchdog`。

### 3.4 重传与留存

**断线补交**　[手机待发队列](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/VoiceOutbox.kt)在发送前保存已编码的文件请求。WebSocket 不可用时尝试 HTTP，重连后按原标识重发。HTTP 补交时若眼镜桥接与手机合成能力未就绪，关闭本轮播报与投屏。Mac 确认接收后删除对应待发项。已摘下、停止或被新一轮取代的输入按 `deferred` 补交。

**重传边界**　`turnId` 允许 1 至 40 个字母、数字、下划线或连字符。省略时生成新标识，不能据此去重。[VoiceArchive](../../server/jarvis/voice_archive.py)按标识保存原件，同标识同内容的重传直接确认，内容或格式不符返回 `TURN_ID_CONFLICT`。去重依赖原文件，服务重启后仍可用。接收回执只证明文件已保存。写入后若服务在提交 Codex 前退出，仍可能缺少回答。不可据此自动重试有副作用的操作。

**录音与派生文本**　应用支持目录下的 `audio_cache` 保存原声，默认在 `~/Library/Application Support/Jarvis` 下。原件按轮次命名，不按数量淘汰。同名 `.transcript.txt` 和 `.answer.txt` 分别保存成功的转写与回答。历史按 `localAudio` 文件关联，转写失败不影响原声提交或回听。手机的历史快照和按需下载的录音仅供本地查阅。

**图片**　同一应用支持目录下的 `photos` 保存按请求返回的 JPEG 和视频抽帧。读取历史时兼容旧临时缓存，按同轮眼镜工具返回的 `savedPath` 或 `savedPaths` 关联图片。照片列表、缩略图和抽帧都不能证明 Codex 已取得原始照片或完整视频。

---

## 4. 现有 MCP 注册清单

[注册脚本](../../server/jarvis/register_mcp.py)读取[设备工具包](../../server/jarvis/device_mcp/)中每个工具的声明。[注册器](../../server/jarvis/device_mcp/registry.py)为标明 `read` 和 `direct` 的工具设置 `approval_mode = "approve"`，包括读取、按需拍摄、续听和部分设备控制。其他工具使用 `prompt`，包括拨号、短信和通知回复。注册配置、Codex 询问、Android 系统权限和执行结果分别验证，见[场景 10](../SPEC.md#操作与确认)。

[眼镜入口](../../server/jarvis/mcp_glasses.py)和[手机入口](../../server/jarvis/mcp_phone.py)保留原来的启动路径，共用[本机请求客户端](../../server/jarvis/device_mcp/client.py)。增加眼镜能力时，在对应模块声明工具，新模块需加入[眼镜包](../../server/jarvis/device_mcp/glasses/__init__.py)的导入清单。注册配置随工具定义生成，注册脚本根据入口和工具包内容更新加载标识。用[契约测试](../../server/jarvis/test_jarvis.py)对照实际工具、确认模式和设备回执，重启后另核对 Codex 后台列出的工具。

### 4.1 [`jarvis_glasses`](../../server/jarvis/device_mcp/glasses/)（眼镜感知与控制）

| 类别 | 工具名 | 功能说明 |
| --- | --- | --- |
| **状态与 HUD** | `glasses_status` | 查看眼镜/充电盒电量、佩戴与镜腿状态、虚拟手环、固件及当前语音状态，含插话与追问开关、待答状态和手机播放回执 |
| | `glasses_ask` | 传入当前语音的 `voice_turn` 和一个 `question`，等候眼镜原声。[提问与回话](#codex-询问与执行) |
| | `glasses_end_conversation` | 用最新的 `voice_turn` [结束本次眼镜交谈](#结束本次眼镜交谈)。保留唤醒和连续追问偏好。 |
| | `glasses_listen_again` | 在当前语音轮次请求延长续听。回执只表示已安排，开麦仍受佩戴、连接和连续追问设置影响。 |
| | `glasses_hud_show` | 在镜片提词器投送文字，长文分页。 |
| | `glasses_hud_page` | 控制镜片多页文档翻页（`next` / `prev` / `first` / `last` / `goto` / `close`） |
| | `glasses_hud_close` | 关闭镜片提词器 HUD |
| | `glasses_speak` | 按佩戴者要求朗读文本。手机使用小爱语音引擎，忽略兼容参数 `voice_id`。 |
| **第一视角相机** | `glasses_take_photo` | 请求抓拍。小字可请求 `high_res=True`。分辨率依实际回执，取图可能失败 |
| | `glasses_capture_video_clip` | 返回[短视频抽帧](04-camera-and-media-pipeline.md)，不包含完整原视频 |
| | `glasses_get_latest_photo` | 按眼镜资产和本地导入索引查询最近的照片。 |
| | `glasses_get_hd_photo` | 按 `capture_id`（或 `latest`）请求高清照片，核对返回图像的实际尺寸 |
| | `glasses_list_captures` | 用 `limit` 和 `offset` 分页列出眼镜媒体句柄与同步状态。 |
| | `glasses_start_video` / `glasses_stop_video` | 启动或停止普通录像 / 延时摄影 |
| **眼镜硬件控制** | `glasses_get_volume` / `glasses_set_volume` | 读取或设置眼镜媒体与提示音量（0~100%） |
| | `glasses_get_brightness` / `glasses_set_brightness` | 读取或设置光波导屏幕亮度百分比及自动亮度模式 |
| | `glasses_set_dnd` | 开启或关闭眼镜勿扰模式 |
| **导航与网页** | `glasses_navigate` / `glasses_stop_navigation` / `glasses_open_url` | 在镜片上启动实景路线导航、停止导航或打开网页 |
| **虚拟肌电手环** | `glasses_band_status` / `glasses_band_gesture` | 查看虚拟手环状态，发送[手环手势](05-display-hud-and-virtual-band.md) |
| | `glasses_band_open_camera` / `glasses_band_take_photo` | 通过虚拟手环通道唤起取景或触发异步抓拍 |

### 4.2 [`jarvis_phone`](../../server/jarvis/device_mcp/phone.py)（随身 Android 手机感知与动作）

| 类别 | 工具与用途 |
| --- | --- |
| 状态、位置与日程 | `phone_status` 查询手机状态，`phone_location` 查询位置，`phone_weather` 查询天气与显示卡片，`phone_calendar` 读取系统日历。 |
| 媒体 | `phone_now_playing` 查询当前播放，`phone_media_control` 控制播放，`phone_media_play` 请求搜索播放。 |
| 通知 | `phone_notifications_list` 读取可见消息，`phone_notification_reply` 请求快捷回复。 |
| 通讯 | `phone_recent_calls` 查询通话，`phone_place_call` 请求电话或 WhatsApp 通话，`phone_send_sms` 请求发送短信。 |
| 出行与寻机 | `phone_directions` 启动地图导航，`phone_find_ring` 请求手机响铃。 |

## 5. 交互缺口与验证

### 语音上下文

[会话适配](../../server/jarvis/codex_hub.py)使用 `VOICE_DIRECT_NOTE` 与 `localAudio` 提交语音。随输入说明眼镜交互、普通追问、插话和可用的播报位置。Codex 可以调用续听工具。桥接层不按关键词本地作答或附图。

按[场景 01–05](../SPEC.md#语音与阅读)核对 Codex 是否能获得佩戴状态、轮次关联、播报进度、插话与待答问题，能否请求继续听、暂不作答或按需调用设备。桥接层已有这些事件的一部分，不代表模型能看到全部上下文。按[场景 07、08](../SPEC.md#媒体与留存)另验指定历史媒体与新拍媒体能否按请求交付。

### 结束本次眼镜交谈

当手机上报 `conversationEnd = true` 时，当前眼镜原声附带 `voice_turn`，即使关闭连续追问也可结束。Codex 根据语境决定是否调用 `glasses_end_conversation`。Jarvis 不匹配告别词。用户刚回答过询问时，使用最新回复的标识。

`POST /internal/glasses/end` 仅接受与处理或播报中的眼镜语音匹配的 `voiceTurn`。Mac 停止后续呈现，手机核对轮次后停播、取消本轮后续开麦、请求关闭提词器并回到待机。成功回执表示手机已处理指令。`VOICE_TURN_UNAVAILABLE` 表示轮次或设备条件不符，`END_UNCONFIRMED` 表示没有匹配的完成回执。过期请求不能影响下一轮。

这项操作不修改追问偏好、不删除历史、不重建主对话，也不打断电脑任务。与[手动阅读](05-display-hud-and-virtual-band.md#手动阅读)分别验收。核对结束后没有二次开麦和迟到播报，再唤醒时仍能正常追问。

### Codex 询问与执行

**等待用户回答。** 手机上报 `voiceQuestions = true`，手机负责转交眼镜原声和小爱播报，且开启连续追问时，Mac 在眼镜输入中提供 `voice_turn`。Codex 可调用 `glasses_ask`，由 [Mac 桥接](../../server/jarvis/jarvisd.py) 在当前回答中呈现问题，避免重复朗读。默认模式能否发出原生结构化询问取决于 Codex 配置，Jarvis 不改全局开关。

1. `POST /internal/glasses/ask` 要求 `voiceTurn` 与当前语音匹配，同一时间只等待一个问题。普通 `glasses_listen_again` 只延长续听，不等待回话结果。
2. `turn.summary` 给出 `replyTurnId`（`qa_` 加 32 个小写十六进制字符）。只有匹配的 `tts.done` 报告完整播放，才接收携带该标识的 `mic.local_start` 和 `mic.audio`。沿用手机本地追问机制，问题播报期间不额外开麦。
3. [询问适配](../../server/jarvis/voice_questions.py)通过 [Codex App Server](https://developers.openai.com/codex/app-server/) 的 `turn/steer` 指定原主对话和 `expectedTurnId`，附上问题、标识和完整 `localAudio`。同一 Codex 轮次可包含多段眼镜原声，手机历史按录音分开显示。核对实际模型输入是否包含音频，模型不支持音频时仅有路径和历史记录不能证明模型听到内容。
4. `audioSubmitted` 表示原轮次已接收输入。沉默、播放失败、设备断开、手动停止或请求被撤销时不代答。失效的回话可以留档，但不作为下一条命令重试。发送、拨号等操作的权限与执行回执仍须单独核对。

| 现有入口 | 代码行为与局限 |
| --- | --- |
| `item/tool/requestUserInput` | 只处理当前语音轮次中单个、非保密的阻塞问题。原声送达后，文字答案映射留空，不代选选项。其他问题返回错误。 |
| `mcpServer/elicitation/request`、命令或文件审批、权限请求 | 仍返回拒绝或空权限。语音询问不能替代结构化授权。 |
| [电话与短信](../../app/src/main/kotlin/com/parallelarc/jarvis/phone/PhoneLine.kt) | [镜片确认卡](../../app/src/main/kotlin/com/parallelarc/jarvis/phone/DisplayConfirm.kt)受[本地开关](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/Pins.kt)控制，默认关闭。该分支无法证明 Codex 已取得确认。 |
| `notifications_reply` | [通知回复](../../app/src/main/kotlin/com/parallelarc/jarvis/notify/MirrorListener.kt)只接受明确且唯一匹配的可回复会话标识，缺失、过期或歧义时失败。匹配目标不等于获得批准。 |

验证时用模拟回执分别覆盖读取、按需拍摄、发送前改口、拒绝、无答复及结果未知。核对 Codex 的原问题、传回的用户原声、最终目标和操作回执。当前接口对语音答复与结构化审批的支持需要单独验证。不得由 Jarvis 把「确认」匹配成批准，或自行增设手机审批流程。
