# 07 · Mac `jarvisd` 桥接协议与 46 项常驻 MCP 工具标准手册

本文档定义 Android `JarvisBridge` 与 Mac `jarvisd`（默认监听 `0.0.0.0:18768`）之间的 REST / WebSocket 通信协议，以及热注册到本机 Codex 守护进程的三大常驻 MCP 服务全量接口。

对应源码：`server/jarvis/jarvisd.py`、`server/jarvis/mcp_glasses.py`、`server/jarvis/mcp_phone.py`、`server/jarvis/mcp_orchestrator.py`、`server/jarvis/register_mcp.py`。

---

## 1. 鉴权与网络接入点

除 `GET /api/v1/health` 外，所有 HTTP 接口与 `/ws/bridge` 均需校验 `secrets/jarvis.token`（`Authorization: Bearer <token>` 请求头或 `?token=<token>` 查询参数）：

- **局域网 Wi-Fi**：`http://<Mac-LAN-IP>:18768`
- **USB 零延迟回环**（`adb reverse tcp:18768 tcp:18768`）：`http://127.0.0.1:18768`
- **户外 5G 漫游**（Tailscale 组网）：`http://<Mac-Tailscale-100.x.y.z>:18768`
- **本机内部 MCP 专用路由**（`127.0.0.1` 限定 + Bearer 校验）：`/internal/glasses/*` 与 `/internal/phone/*`

手机经 5G / Tailscale DERP 中继接入时往返延迟约 `350ms`。因此手机在 `device.state` 中上报 `audioInput = "codex_direct"` 与 `ttsEngine = "phone_edge"` 之后，隧道里**不再出现任何二进制音频帧**，只传 JSON 信令、回答文本分句与整段压缩语音（见 3.3）；未上报这两项能力的旧版桥继续使用原有的二进制帧链路。

---

## 2. REST API 接口清单（`/api/v1/*`）

| 方法与路径 | 用途与行为说明 |
| --- | --- |
| `GET /api/v1/health` | 存活探测，返回 `{"ok": true, "service": "jarvisd", "version": "<git-derived>", "phase": ...}` |
| `GET /api/v1/status` | 全局快照：当前阶段（`idle\|starting\|recording\|thinking\|speaking`）、实时转写、多页 HUD 页码状态（`hud.pageIndex / pageCount`）、音色配置、手机与眼镜硬件遥测（含端侧能力 `device.ttsEngine / audioInput`）及绑定的 Codex 主控会话 |
| `POST /api/v1/talk/toggle` | **Apple Watch 双指互点 / 快捷指令一键主接口**：空闲时开启眼镜麦并等待首帧真实音频确认后返回；收音中停止并提交；思考或播报中立即打断并重开收音 |
| `POST /api/v1/talk/start\|stop\|cancel\|interrupt` | 显式幂等语音会话控制接口。对上报 `audioInput = "codex_direct"` 的手机，`start` 把 `handsFree / autoEndpoint / noSpeechTimeoutSec` 交给手机端断句，`stop` / `cancel` 只下发 `mic.stop` / `mic.cancel`，由手机完成编码上传或丢弃 |
| `POST /api/v1/chat/send` | 手机「对话」Tab 手动文字直接触发主控会话（支持 `speak`、`pushHud`、`snapPhoto`、`profileNote`） |
| `POST /api/v1/chat/audio` | 手机自持语音轮次的整段压缩语音上传（`/ws/bridge` 不可用时的兜底通道），字段与 `mic.audio` 相同（不含 `type`）；按 `turnId` 去重，重复上传返回 `duplicate: true`，无效音频返回 `400` 与 `EMPTY_AUDIO` / `UNSUPPORTED_AUDIO` / `AUDIO_TOO_LARGE` |
| `POST /api/v1/hud/page` | 镜片多页 HUD 翻页控制（`{"action": "next"\|"prev"\|"first"\|"last"\|"goto"\|"close", "page": 0}`）；手机自绘的文稿只移动页码游标，不重绘页面 |
| `GET /api/v1/history` | 读取 `Jarvis · 眼镜主控` 会话历史轮次、工具调用与实拍附图列表（自动剥离系统注入的上下文括号备注；纯语音轮次显示为「语音指令」并带 `hasAudio: true`） |
| `GET /api/v1/photos/{name}` | 受 Bearer 鉴权与路径防穿越保护的实拍缓存图读取接口（供手机对话气泡缩略图与全屏高清预览加载） |
| `GET \| POST /api/v1/voice` | 查询或热切换播报音色（`xiaoxiao` / `xiaoyi` / `yunxi` / `yunjian`）与合成模式（`auto` 在线高拟真+离线兜底 / `local` 纯本机 8-bit MLX），支持 `preview: true` 试听 |
| `GET \| POST /api/v1/master-thread` | 查询或重新绑定 Mac Codex 主控会话 ID |

---

## 3. `/ws/bridge` 持久双向多路复用协议

单一 WebSocket 连接同时承载 **UTF-8 JSON 信令帧** 与 **二进制音频帧**：

### 3.1 二进制帧（Binary Frames）

仅出现在未上报 `audioInput = "codex_direct"` / `ttsEngine = "phone_edge"` 的旧版桥链路上；上报了这两项能力的手机在任何方向都不会收发二进制帧。

- **上行（Android → Mac）**：`16 kHz, 16-bit, Mono PCM LE` 麦克风实时采样流（每帧约 `40ms = 1280B`）。
- **下行（Mac → Android）**：`24 kHz, 16-bit, Mono PCM LE` 经过响度母带限幅处理的 TTS 播报音频流（`ttsCodec = "adpcm"` 时为 `JADP` 4:1 压缩帧）。

### 3.2 核心 JSON 信令方向速查
- **Android → Mac**：
  - `device.state`：上报眼镜连接状态、电量、充电盒电量、音量、`hinge`（镜腿开合）、`mount`（佩戴状态）、虚拟手环就绪度、自定义唤醒词与固件号，以及端侧能力 `ttsEngine = "phone_edge"` / `audioInput = "codex_direct"`；
  - `wake.detected` → `mic.started` / `mic.rollover` / `mic.stopped` / `mic.error`：硬件唤醒与连续麦克风生命周期；
  - `mic.local_start` / `mic.audio` / `mic.cancelled`：手机自持语音轮次的开启簿记、整段压缩语音上传与放弃（见 3.3）；
  - `hud.local_page`：手机自绘文稿翻页后的页码游标同步，`jarvisd` 只镜像不重绘；
  - `barge.start` / `barge.pcm` / `barge.abort`：播报期间全双工插话候选语音流（仅旧版桥）；
  - `tts.done`：Android `AudioTrack` 硬件真实播放完毕回执（驱动免唤醒追问续听与语音同步翻页收尾）；
  - `camera.preview_pushed` / `camera.hd_upgraded` / `camera.context_queued`：实体快门秒推、后台 12MP 原图自动升级与异步拍图/录视频入队；
  - `chat.send` / `chat.speak` / `chat.hud` / `hud.page` / `button.toggle` / `button.cancel` / `voice.set`：手机端 UI 交互事件；
  - `camera.result` / `rpc.result`：异步硬件 RPC 响应。
- **Mac → Android**：
  - `bridge.welcome` / `state.sync`：全量状态同步；
  - `mic.start` / `mic.stop` / `mic.cancel` / `earcon.play`：收音与提示音控制（`mic.start` 携带 `handsFree` / `autoEndpoint` / `noSpeechTimeoutSec` / `promptHud` 供手机端断句使用）；
  - `tts.start` / `tts.end` / `tts.interrupt`（含 `promoteBargeTurnId` 无损升格打断流）：音频播报控制；`tts.start.mode = "phone"` 时改为纯文本分句链路（见 3.3）；
  - `tts.clause`：下发给手机端合成的回答原文分句；
  - `hud.show` / `hud.close`：驱动 `svc28` 28sp 提词器 HUD；分页文稿额外携带 `pageIndex` / `pageCount` / `turnId`，翻页指令另带 `pageAction`；
  - `chat.turn_started` / `chat.activity` / `chat.delta` / `turn.summary`：手机对话流实时流式渲染（`chat.turn_started.pushHud` 声明该回答是否投屏镜片）；
  - `camera.*` / `glasses.control` / `band.control` / `phone.control`：带 `requestId` 的硬件 RPC 请求。

### 3.3 手机自持语音轮次（隧道零 PCM）

手机上报 `audioInput = "codex_direct"` 与 `ttsEngine = "phone_edge"` 后：麦克风在手机本地开启、断句并整段编码，回答在手机本地合成与播放；`jarvisd` 既不转写也不合成，隧道双向都没有实时音频帧。

**上行 · 整段语音**（WebSocket 帧或 `POST /api/v1/chat/audio` 请求体）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `type` | `"mic.audio"` | 走 HTTP 时不带此字段 |
| `turnId` | string | 与 `mic.local_start` 一致；`jarvisd` 以它去重，重传只回答一次 |
| `format` | `"m4a"` \| `"wav"` | AAC-LC `24kbps` 容器，或编码器不可用时的 16kHz PCM16 WAV 兜底 |
| `durationMs` | int | 录音时长，用于生成「语音指令 (x.xs)」气泡 |
| `handsFree` | bool | 免唤醒轮次；回答以问句结尾时在播报结束后自动打开追问麦克风 |
| `speak` / `pushHud` | bool | 是否播报、是否把回答投到镜片文稿 |
| `profileNote` | string | 用户个人偏好备注，原样附在提示词之后 |
| `audioBase64` | string | 整段语音文件的 Base64 |

**下行 · 文本分句**：

| 消息 | 字段 | 说明 |
| --- | --- | --- |
| `tts.start` | `turnId`、`mode = "phone"`、`voiceId`、`ttsMode`、`pushHud` | 开启一轮手机端播报；`voiceId` / `ttsMode` 为 Mac 端当前音色配置 |
| `tts.clause` | `turnId`、`index`、`text`、`charStart`、`charEnd` | 回答原文的连续切片；`charStart / charEnd` 是在最终回答中的字符偏移，与手机自绘文稿的分页偏移同一坐标系 |
| `tts.end` | `turnId`、`mode = "phone"` | 再无新分句；手机播完最后一帧后回 `tts.done`，`jarvisd` 才离开 `speaking` |

**轮次簿记**：`mic.local_start`（`turnId`、`source`、`handsFree`、`autoEndpoint`、可选 `barge`）让 `jarvisd` 登记手机自行开启的轮次并在需要时打断当前回答；`barge = true` 表示复用已在录音的麦克风、无需再等 `mic.started`。`mic.cancelled`（`turnId`、`reason = "cancelled" | "no_speech"`）表示手机已自行放弃该轮。`jarvisd` 以 `135s` 看门狗兜底复位失联轮次，上传的语音缓存在 `~/Library/Application Support/Jarvis/audio_cache`（仅保留最新 `30` 个文件），并作为 `{"type": "localAudio", "path": ...}` 输入交给 Codex 主控。

---

## 4. 三大常驻 MCP 服务全量工具清单（共 46 项）

通过 `register_mcp.py` 以 `approval_mode = "approve"` 热注册进本机 Codex 守护进程：

### 4.1 `jarvis_glasses`（眼镜全栈感知与控制 · 27 项）

| 类别 | 工具名 | 功能说明 |
| --- | --- | --- |
| **状态与 HUD** | `glasses_status` | 查看眼镜/充电盒电量、佩戴与镜腿状态、虚拟手环、固件及当前语音状态 |
| | `glasses_hud_show` | 在镜片 28sp 提词器投送文本（长文自动按 30 列×6 行分页并展示页码 `1/N`） |
| | `glasses_hud_page` | 控制镜片多页文档翻页（`next` / `prev` / `first` / `last` / `goto` / `close`） |
| | `glasses_hud_close` | 关闭镜片提词器 HUD |
| | `glasses_speak` | 用当前或指定贾维斯男女音色向眼镜播报语音通知 |
| **第一视角相机** | `glasses_take_photo` | 零界面无感触发原生快门并回传 `1920×2560`（或 `high_res=True` `3024×4032`）高清实拍图 |
| | `glasses_capture_video_clip` | 后台静默录制 2~15 秒短视频并自动抽取 1~6 张均匀时间线关键帧 |
| | `glasses_get_latest_photo` | 0ms 快门等待读取刚按实体快门或手机相册最新一张照片 |
| | `glasses_get_hd_photo` | 按 `capture_id`（或 `latest`）拉取 12.2MP 全分辨率原图 |
| | `glasses_list_captures` | 列出眼镜最近媒体句柄与高清同步状态 |
| | `glasses_start_video` / `glasses_stop_video` | 启动或停止普通录像 / 延时摄影 |
| **眼镜硬件控制** | `glasses_get_volume` / `glasses_set_volume` | 读取或设置眼镜媒体与提示音量（0~100%） |
| | `glasses_get_brightness` / `glasses_set_brightness` | 读取或设置光波导屏幕亮度百分比及自动亮度模式 |
| | `glasses_set_dnd` | 开启或关闭眼镜勿扰模式 |
| | `glasses_timer_list` / `glasses_timer_set` / `glasses_timer_cancel` | 查询、创建或取消眼镜原生倒计时器（`svc53210`） |
| | `glasses_captions_start` / `glasses_captions_stop` / `glasses_captions_read` | 启动/停止/读取眼镜原生实时字幕或面对面翻译流（`svc72`） |
| | `glasses_navigate` / `glasses_stop_navigation` / `glasses_open_url` | 在镜片上启动实景路线导航、停止导航或打开网页 |
| **虚拟肌电手环** | `glasses_band_status` / `glasses_band_gesture` | 查看虚拟手环状态，注入唤醒/确认/返回/上下左右滑/应用抽屉手势 |
| | `glasses_band_open_camera` / `glasses_band_take_photo` | 通过手环通道唤起取景或触发异步抓拍 |

### 4.2 `jarvis_phone`（随身 Android 手机感知与动作 · 14 项）

- **状态与定位**：`phone_status`（手机电量/网络/响铃模式/IP）、`phone_location`（实时 GPS 经纬度与街道地址）、`phone_weather`（当地或指定城市天气并推镜片卡片）、`phone_calendar`（读取系统日历日程）
- **媒体控制**：`phone_now_playing`（当前播放曲目）、`phone_media_control`（暂停/继续/切歌）、`phone_media_play`（搜索播放音乐）
- **消息与通讯**：`phone_notifications_list`（读取微信/短信/Telegram 等通知消息）、`phone_notification_reply`（免掏手机直接快捷回复通知）、`phone_recent_calls`（最近通话/未接来电）、`phone_place_call`（拨打电话或 WhatsApp 语音）、`phone_send_sms`（发送短信）
- **出行与寻机**：`phone_directions`（拉起手机地图路线导航）、`phone_find_ring`（让随身手机最大音量响铃找手机）

### 4.3 `codex_orchestrator`（Mac 全电脑多 Codex 会话编排 · 5 项）

- `codex_list_sessions`：列出本机活跃/最近的全部项目 Codex 会话；
- `codex_inspect_session`：读取指定会话的工作目录、运行状态与最近几轮对话进展；
- `codex_send_to_session`：向目标会话派发新任务，或向正在运行中的轮次无缝热注入补充指令（`turn/steer`）；
- `codex_create_session`：在任意项目目录下新建命名 Codex 会话并派发首条任务；
- `codex_interrupt_session`：紧急中止目标会话正在执行的任务。
