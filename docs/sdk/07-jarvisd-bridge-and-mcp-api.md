# 07 · Jarvis Connector `jarvisd` 桥接协议与 MCP 工具手册

> **本文维护规则（Agent）**　接口或工具变化时，交叉核对调用端、接收端、注册表和契约测试，更新字段、权限、错误与兼容行为。明确区分注册配置和执行时的实际校验。（[项目总纲](../../AGENTS.md)）

[Jarvis App 桥接模块](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 与 [Jarvis Connector](../../server/jarvis/jarvisd.py) 通过 WebSocket 交换状态和事件，另有 HTTP 请求接口。配置和启动见[服务手册](../../server/jarvis/README.md)。

眼镜的日常语音经手机传入，手机对话页可查阅历史、确认清空上下文。小爱音箱单独接入下文的 JavaScript 网关。旧客户端的文字、附图、气泡重播、投屏和主对话重绑接口已移除。旧设备控制调用的存在不代表开放独立的手机对话入口。分工见[系统架构](../ARCHITECTURE.md)。

---

## 1. 鉴权与网络接入点

默认 IPv4 入口的 `GET /api/v1/health` 可以匿名访问。其他对外接口和 `/ws/bridge` 优先使用 `Authorization: Bearer <token>`。查询参数仅为兼容保留，不要把令牌拼到网址或日志里。无 `Origin` 的原生请求还可以通过对端地址校验。服务从运行中的 Tailscale 获取地址清单，短时缓存成功结果。仅凭网段或本机存在隧道接口不能放行。无法核实时需要有效令牌。内部工具接口同时检查本机来源和令牌。

[场景 14](../SPEC.md#设备与连接)中的多个连接地址指向同一台电脑、同一个主对话。手动启动时在同一 Tailscale 账号的本人 Mac 之间[自动接管](../../server/jarvis/README.md#主机登记与手动上线)。[换机](../../server/jarvis/README.md#迁移到另一台-mac)时每台 Mac 使用自己的主对话。无本机绑定时创建新对话，已有绑定时只按本机标识读取。

| 路径 | 默认地址或范围 |
| --- | --- |
| 局域网 Wi-Fi | `http://<Mac-LAN-IP>:18768` |
| USB 回环（`adb reverse tcp:18768 tcp:18768`） | `http://127.0.0.1:18768` |
| 移动网络下的 Tailscale 地址 | `http://<Mac-Tailscale-IP>:18768` |
| 可选的 IPv6 加密直连 | `https://mac.example.org:18770` 或 `https://[2001:db8::1]:18770` |
| 本机工具请求 | `/internal/glasses/*` 和 `/internal/phone/*` |

**优先 IPv6 直连。** [启用独立入口](../../server/jarvis/README.md#ipv6-加密直连)后，状态的 `endpoints.ipv6Url` 提供可手动选择的地址。手机选「自动」或「仅 IPv6」后，[直接连接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/Ipv6Route.kt)先用 IPv6 建立 WSS，校验证书链与主机名，不跟随重定向。收到 `bridge.welcome` 且 `state.ok` 为真才上线。「自动」在握手失败后查找 Tailscale，发现请求不带手动令牌。「仅 IPv6」不执行隧道发现、隧道配对或手动地址回退，认证失败、证书失效或网络不可用时保留原选择并提示重试。如两条路径均不可用，退避后重新尝试直连。手动配置的连接保持当前可用线路。

**云端自动配对。** [Linux 服务](../../server/jarvis/linux_bridge.py)只向已核验并绑定的 Android 设备响应配对请求。手机在 Tailscale 自动发现的 WebSocket 握手中带上 `X-Jarvis-Pair-IPv6: 1`，服务在该连接的 `bridge.welcome.ipv6Pairing` 中返回 `url`、`certificate` 和 `token`。这些凭据不出现在状态、日志或公网欢迎消息中。手机核对发现地址、IPv6 字面量和证书 SAN，独立信任该证书并固定公钥。手动填写的其他主机配置不被覆盖。

自动模式只向绑定主机的 Tailscale 地址回退。网络变化或回退期间约每 45 秒，手机在空闲时通过 IPv6 检查带认证的 `/api/v1/status`。同一主机在线且没有待处理工作时才切回。直连失败保留可用的回退连接，不尝试公网 IPv4。

[IPv6 入口](../../server/jarvis/ipv6_listener.py)只监听 IPv6，使用 TLS 1.2 或更高版本。所有请求都必须带 Bearer 请求头，包括健康检查。拒绝带 `Origin` 的请求，不接受仅带查询参数的令牌，也不根据隧道地址免验。只开放手机使用的 `/ws/bridge`、健康与状态、历史、录音与照片读取、语音补交、媒体传输和翻页接口。两个监听共用一个服务生命周期、手机连接和媒体请求表。语音和独立媒体连接沿用同一目标和鉴权。

**自动跟随。** 手机默认在首次启动和连接断开时[发现在线 Mac](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/TailnetDiscovery.kt)。仅在当前 VPN 有 Tailscale 地址特征时读取 Android 提供的 IPv4 单机路由，排除手机自身和内部 DNS。只请求这些设备默认端口的健康接口，不展开网段。每批最多 6 台，普通候选限时 2 秒。上次对话主机仍在当前 VPN 的单机路由中时，首次查找限时 5 秒。该主机超时或无路由且没找到其他在线主机时，下轮只为它延长到 20 秒（其中 TCP 建连最多 15 秒）。恢复期间将它放到最后一批，其他候选已就绪时最多再等它 5 秒核对冲突。延长等待不增加候选，也不改变身份校验。超过 32 个候选或同时发现多台可用 Jarvis 时暂停自动选择。多机在线时在目标机再次执行 `jarvis start`。已连通时不轮询其他设备。

发现请求和自动连接均绑定该 VPN，不跟随重定向，不带手动令牌。请求头 `X-Jarvis-Discovery: 1` 让 Mac 在健康响应中额外返回 `phoneDiscovery`，按连接来源核对当前[本人 Android 节点](../../server/jarvis/handoff.py)，在 WebSocket 握手时再次核对。仅在服务在线且身份为 `jarvisd` 时尝试连接，收到 `bridge.welcome` 并核对 `state.endpoints.tailscaleUrl` 与目标一致后才发送设备状态。旧服务缺少 `phoneDiscovery` 时沿用其 Tailscale 对端认证。Android 路由本身无法证明设备所有者，自动发现面向可信私人网络。请在可信私人网络中使用自动发现。

**核对连接。** [Mac 连接页](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisUi.kt)的「当前 Mac」突出显示已连接的主机名，下方保留 WebSocket 实际使用的地址，并标明 IPv6 加密直连、Tailscale 自动连接或手动连接。断线后清空名称和地址。旧桥接未提供有效名称时只显示地址。「测试连接」用当前连接的网络和认证请求 `/api/v1/status`，显示一次请求的往返时间，不测带宽。切换主机后丢弃旧结果。网络读写失败会触发当前 WebSocket 的存活检查，单次 HTTP 超时不会主动断开会话。上次连接的 Mac 没有响应时，即使另一台 Mac 拒绝连接，也先检查两端网络和 Tailscale。网络恢复后自动重试，也可点「重新查找」。可从主界面 Jarvis 状态卡或「我的 → Mac 连接」进入该页。

**高级网络设置。** 手机始终开启自动跟随。[读取配置](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/NetworkSettings.kt)时移除无效地址以及自动发现已覆盖的 Tailscale IPv4 默认端口 HTTP 地址，同时清理关联令牌和线路缓存。保留 HTTPS、局域网、USB 与自定义端口配置。升级不会改写历史和待发录音的主机归属。

没有发现在线服务时，跳过本轮已核对的设备，避免用旧令牌重试已拒绝的地址。[手动选址](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/BridgeLink.kt)先试已配置的直连地址。HTTPS 只使用所填地址，HTTP 再依次考虑这台 Mac 上报的同网段 Wi-Fi 地址、Tailscale 地址和 USB 回环，去重后逐个尝试。追加局域网地址和回环要求已配置令牌。更改地址会清空令牌并关闭优先开关。默认模式编辑这两项不会打断已建立的自动连接。切换优先模式会立即重连。自动连接不覆盖备用配置，HTTP 请求仅走当前自动连接。已完成的待发录音按原 Mac 上报的 Tailscale 地址归属，缺少时使用当前自动连接地址或已配置的直连地址。切到其他 Mac 时留在手机，切回后再补交。

`device.state` 分别声明输入与合成能力。两项同时上报时，手机与 Mac 之间不得传实时音频帧。第 3 节按方向说明兼容行为。

---

### 小爱音箱入口

[配对](../../server/xiaoai/README.md)后，`jarvisd` 按配置启动 [Node.js 子进程](../../server/xiaoai/gateway.mjs)。音箱以独立凭据向配对的 Mac 地址发起 HTTPS `POST /utterance`，使用 `Authorization: Bearer`。只信任配对文件内的证书。音箱不持有手机桥接令牌。网关与主服务用进程管道交换逐行 JSON，不开放通用文字对话、工具调用或远程命令接口。

- 新配对两端明确写入 `mode: "direct"`，不要求额外呼叫词。旧配对只有非空 `prefix`，设备和网关仍按前缀筛选，网关去掉前缀后转交。缺失或冲突的配置无法开启直连。
- [设备分流](../../server/xiaoai/device/route.go)只考虑 `SpeechRecognizer.RecognizeResult` 最终文字，去掉可能携带的「小爱同学」。直连模式先在本地保留常见家控、场景及无法明确归类的短指令。候选问题暂存 600 毫秒，每次先读完当批事件再提交。按 `header.dialog_id` 关联同轮设备动作，任一侧缺少标识时只在短窗口内保守让行。收到新的最终指令或同轮原生动作时，撤回待发问题、停止本地接收与播报。已发送的任务无法据此撤回。
- [小爱协议的智能家居示例](https://developers.xiaoai.mi.com/documents/Home?type=%2Fapi%2Fdoc%2Frender_markdown%2FVoiceserviceAccess%2FDevice%2Fdevelop%2FProtocolDocument%2FEndpoint)中，无屏设备可能只收到 `Template.Toast` 与 `SpeechSynthesizer.Speak`。这两类消息不能单独证明家控归属。设备动作的可见性和到达时间需逐机核对，文本规则可能误判。
- [抑制原生播报](../../server/xiaoai/device/gate.go)仅在直连并启用 `-quiet-native` 时工作。设备每 20 毫秒检查识别文件。在同批事件处理完、问题尚未提交且有对话标识时尝试压低 `mysoftvol`，保留原生语音服务。家控、已结束的交互、旧呼叫词和观察模式不启用。新指令或同轮原生动作会释放音量控制。
- 要求 `/usr/bin/amixer` 支持双声道数值读写，且 `/tmp/log/messages` 提供 `mico_aivs_lab` 的 `tts_start` 和 `mipns_speech_local_tts_finish`。只匹配新增状态，日志原文不转发。Mac 请求可并行处理，本地播放等待音量释放。未观察到开始时最多等待 4 秒，开始后最多等待 12 秒。守护进程在管道关闭或等待 18 秒后自行恢复。通道值被外部调高时不覆盖新值。混音器和播放结束标记没有对话标识，不能排除其他声音受影响、错误分流或超长回答漏声。
- [设备播放器](../../server/xiaoai/device/native_tts.go)对已识别的无解释器声明版本 `tts_play.sh` 使用固定的系统 shell，正文按 JSON 字符串转义后通过单独参数传递。以实际 `miplayer` 的返回值判断播放器是否成功。
- 请求带 `id` 和 `text`，标识优先由事件标识派生，缺失时用对话标识与文字派生，两者都缺失时随机生成。网关在进程内保留最近 512 个已接收标识，重复请求返回 409。单个请求未结束时其他请求返回 429。
- [主服务](../../server/jarvis/xiaoai_gateway.py)通过原有 `CodexHub.ask_master` 发送带音箱上下文的文字，复用同一主对话与轮次锁。眼镜交互或主对话忙时返回 `busy`。音箱输入不追加到眼镜语音轮次，不自动授予权限，不使用眼镜输出队列。历史中移除本次设备提示，保留识别原文与回答。
- 响应为逐行 JSON，`say` 是本句朗读文字，`done` 表示回答流正常结束，`error` 指示忙碌或结果未知。保留没有句末标点的尾句，代码块只读提示。Web 请求断开后已发出的电脑任务可能继续执行。网关不自动重发或把迟到回复转给另一轮。播放器实际发声、与系统回复是否重叠仍需真机核对。

## 2. REST API 接口清单（`/api/v1/*`）

| 方法与路径 | 用途与行为说明 |
| --- | --- |
| `GET /api/v1/health` | 存活探测，返回 `{"ok": true, "service": "jarvisd", "version": "<git-derived>", "phase": ...}` |
| `GET /api/v1/status` | 全局快照包含当前阶段（`idle\|starting\|recording\|thinking\|speaking`）、转写或占位文字、多页 HUD 页码状态（`hud.pageIndex / pageCount`）、音色配置、当前 Codex 思考强度（`reasoningEffort`）、手机与眼镜硬件遥测（含端侧能力 `device.ttsEngine / audioInput`）及绑定的 Codex 主控会话。`pendingWork` 标记仍有上传、补交、工具请求或后台工作，单看 `idle` 不足以判断可以交接。 |
| `POST /api/v1/talk/toggle` | 空闲时请求收音，准备或收音中请求停止并提交，思考或播报中请求打断并重开。支持 `source`，默认 `glasses`。另有[手表原型](../../prototypes/watchOS/JarvisWatchApp.swift)使用此接口 |
| `POST /api/v1/talk/start\|stop\|cancel\|interrupt` | 语音会话控制接口。对上报 `audioInput = "codex_direct"` 的手机，`start` 把 `handsFree / autoEndpoint / noSpeechTimeoutSec` 交给手机端断句，`stop` / `cancel` 只下发 `mic.stop` / `mic.cancel`，由手机完成编码上传或丢弃 |
| `POST /api/v1/chat/audio` | 补交一段眼镜语音，字段与 `mic.audio` 相同（不含 `type`）。重复文件返回 `duplicate: true`。无效标识、不支持的音频、超限或同标识内容冲突时返回错误。 |
| `GET /api/v1/recordings/{name}` | 按历史记录中的 `audioName` 回听原始录音。不可用时返回 404。 |
| `POST /api/v1/hud/page` | 镜片多页 HUD 翻页控制（`{"action": "next"\|"prev"\|"first"\|"last"\|"goto"\|"close", "page": 0}`）。手机负责分页时，Mac 发送游标，由手机显示本地页。见[手动阅读](05-display-hud-and-virtual-band.md#手动阅读) |
| `GET /api/v1/history` | 默认读取最近 80 个主对话轮次，手机按需扩大到 200 个。当前对话不足时从清空上下文前的历史补齐，旧记录不加入新对话。同轮多次发言可拆成多条记录。可选 `startedAtMs` 为 Unix 毫秒时间，按分段读取，只有第一段可回退到主轮次开始时间。没有可靠时间时省略。保留关联图片和已交付的视频元数据。可回听的轮次带 `audioName`，能还原原标识时带 `bridgeTurnId`。成功转写后更新问题文字。 |
| `GET \| POST /api/v1/media` | 仅供进行中的[媒体请求](#34-重传与留存)传送文件和提交校验信息。 |
| `GET /api/v1/photos/{name}` | 读取按需传回的历史图片或已有的兼容缓存。 |
| `GET \| POST /api/v1/reasoning` | 查询或设置主对话的 Codex 思考强度（`low\|medium\|high\|xhigh`，默认 `medium`），修改后立即生效并同步 `state.sync`。无效值返回 400。 |
| `GET \| POST /api/v1/voice` | 查询或设置 Mac 兼容路径的音色与合成模式。手机端固定本地离线音色，忽略这些设置。支持 `preview: true` 试听 |
| `GET /api/v1/master-thread` | 查询主对话。手机不能指定其他已有对话作为主对话。 |
| `POST /api/v1/master-thread/reset` | 手机确认后通过当前连接线路发送 `expectedThreadId`，值取自 `state.masterThread.threadId`。只允许切换到新建的空白对话。成功返回 `ok` 和新 `threadId`，同时推送 `state.sync` 和 `history.updated`。忙碌、绑定变化或重复提交返回 409，无法验证新对话或写盘失败返回 502，保留原绑定。手机不自动重试。支持配对 IPv6 直连，不接受浏览器来源或查询参数令牌。 |

---

## 3. `/ws/bridge` 持久双向多路复用协议

WebSocket 使用 UTF-8 JSON，二进制音频帧仅供兼容路径使用。

### 连接就绪与熄屏

[手机桥接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt)收到 `bridge.welcome` 才发布在线状态、上报设备和补交队列。自动发现的 WebSocket 建连含等待欢迎消息最多 20 秒，IPv6 直连与手动连接最多 9 秒。[Mac 端](../../server/jarvis/jarvisd.py)按连接串行写入。新连接通过身份校验后独立发送欢迎消息，旧连接在后台限时关闭，旧写入不能占用新连接的发送锁。补交仍按[原轮次](#34-重传与留存)处理。

**恢复连接。** 自动跟随开启时，默认网络或设备路由变化、眼镜唤醒、手动重试都会打断未完成的查找、握手和退避，重新核对当前网络。已连通时只向现有连接发送应用层 `ping`，服务返回 `pong`。收到有效下行就清除未应答计数。底层报告连接关闭或失败后直接重连。Jarvis App 不开关系统 VPN。

- 自动发现和优先 IPv6 直连的连接连续 5 秒没有下行消息后发心跳，前两次各等 3 秒，第三次等 8 秒，期间收到下行就保留原连接。手动连接仅在交互期间定期检查，每隔约 12 秒检查最近 10 秒的下行，各等 8 秒。发送队列有积压时，两种连接都保留最多四次、每次 8 秒的等待。计时使用手机运行时间，排除深睡。
- 未找到候选时，查找耗时计入 1 至 6 秒的退避。上次主机超时或无路由时，下一轮前只暂停 0.5 至 2 秒。其余情况至少暂停 1 秒。测量恢复速度要从手机到主机的路径恢复算到收到欢迎消息，单独记录此前网络不可用的时长。

[前台服务](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/GlassesService.kt)仅在眼镜可用且有交互时申请[限时 CPU 唤醒锁](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/InteractionPower.kt)，不点亮屏幕。启动、收音、思考、播报每阶段上限依次为 15、150、30、150 秒。轮次或阶段变化时重新计算，倒计时刷新不续期。全屏网页仅对已启用的本机页面端口按实际入站流量续期，静默 30 秒到期。语音和网页分别结束，最后一项结束、摘下眼镜、眼镜断连或服务停止时释放。仅保持桥接或配对不占锁。

### 镜片联网验证

眼镜可能在网页加载前验证联网。[LensPortal](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/LensPortal.kt) 在已安装的「Jarvis」地址与眼镜应用列表匹配，且已认证的 `/ws/bridge` 收到 `bridge.welcome` 中的 `lensPortal=true` 后自动生效。手机进程重启或桥接重连时重新核对，无需手动开关，没有会话总时限。移除入口或 Mac 不支持该能力时，新的请求沿用手机直连。网页关闭不触发探测，不改变语音和相机状态。

[DNS 匹配](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/PortalAnswers.kt) 只观察眼镜代理收到的 `portal.fb.com` 应答，按有效期限定目标 A 或 AAAA 地址、TCP 80 端口。手机不主动定时访问，其他目的地址和端口继续走原路径。Mac 连接失败、超时或不支持时保留手机原有直连。探测并发上限和单次超时不限制网页连接时长。

双方用 `type=lens.portal`、`id` 和 `op` 关联一次操作。Mac 兼容旧校准客户端发出的 `lab.portal`。[Mac 处理器](../../server/jarvis/portal_probe.py)异步处理 `open`，对固定站点发出 HEAD，检查实际响应后返回 `ready`，失败返回 `end`。若眼镜另行请求根路径，手机只传 `get` 或 `head`，Mac 在同一连接上请求并以 `reply` 返回 Base64 编码的响应，原始响应不超过 64 KiB。不能指定其他路径、目的地或请求头。手机以 `close` 结束，桥接断开时释放该连接的所有探测。无新增 MCP、监听端口或网页内容转发。

### 3.1 二进制帧（Binary Frames）

`phone_owns_voice_input()` 依据 `audioInput = "codex_direct"` 关闭实时麦克风上行。`phone_owns_tts()` 依据 `ttsEngine = "phone_edge"` 关闭音频下行。以下二进制格式只适用于缺少对应能力的兼容方向。

- Android 上行麦克风实时采样流为 `16 kHz, 16-bit, Mono PCM LE`，每帧约 40 毫秒、1280 字节。
- Mac 下行合成音频为 `24 kHz, 16-bit, Mono PCM LE`。`ttsCodec = "adpcm"` 时为 `JADP` 压缩帧。

### 3.2 JSON 信令

| Android → Mac | 用途 |
| --- | --- |
| `device.state` | 连接、电量、充电盒、音量、镜腿开合 `hinge`、佩戴状态 `mount`、虚拟手环、自定义唤醒词、固件、`reasoningEffort` 和 `ttsEngine`、`ttsBackend`、`audioInput`、`voiceQuestions`、`conversationEnd`、`assetTransfer`、`fullDuplexBargeIn`、`continuousFollowUp` 等能力。连接和佩戴要分别判断。 |
| `wake.detected`、`mic.started`、`mic.rollover`、`mic.stopped`、`mic.error` | 唤醒和麦克风生命周期。见[唤醒手册](03-voice-wake-and-audio.md)。 |
| `mic.local_start`、`mic.audio`、`mic.cancelled` | 手机启动一轮收音、提交文件或放弃。 |
| `hud.local_page`、`tts.done`、`presentation.stop` | 手机以 `turnId`、`pageIndex`、`pageCount` 同步页码。定稿或首次手动翻页可带 `pages` 字符串数组，供 Mac 按手机实际分页导航。旧端仅发页码时保留原文稿。另两项分别报告播放流程结束、按 `turnId` 停止本轮呈现。停止呈现不取消主对话任务。 |
| `barge.start`、`barge.pcm`、`barge.abort` | 旧桥的插话候选语音流。 |
| `hud.page`、`button.toggle`、`button.start`、`button.stop`、`button.cancel`、`voice.set`、`reasoning.set` | 翻页、兼容收音控制、音色设置与 Codex 思考强度即时切换（不中断 WebSocket 连接）。 |
| 旧版自动推图事件 | 服务端忽略，不保存、不附到对话。见[按需取图](04-camera-and-media-pipeline.md#按需取图)。 |
| `camera.chunk` | 由 `camera.asset` 请求触发，带 `requestId`、`captureId`、字节偏移 `offset` 和 Base64 编码的 `data`。 |
| `camera.result`、`rpc.result` | 设备调用的异步响应，需匹配请求。 |

| Mac → Android | 用途 |
| --- | --- |
| `bridge.welcome`、`state.sync` | 状态同步。只有鉴权通过的 `bridge.welcome` 携带可选的顶层 `macName`，与 `jarvis status` 的本机名同源。优先取 Tailscale 短名，缺失时取系统主机名。名称仅供显示，不参与选址、鉴权或语音补交。 |
| `mic.accepted`、`mic.rejected` | 按 `turnId` 确认文件接收或报告拒绝。拒绝带 `error`，存储失败保留待发文件。 |
| `history.updated` | 提示刷新历史，可能来自转写完成或停止播放后的回答留档。 |
| `mic.start`、`mic.stop`、`mic.cancel`、`earcon.play` | 收音与提示音控制。`mic.start` 可携带 `handsFree`、`autoEndpoint`、`noSpeechTimeoutSec` 和 `promptHud`。 |
| `tts.start`、`tts.clause`、`tts.end`、`tts.interrupt` | 播报控制。手机合成使用文本分句。旧桥打断时可用 `promoteBargeTurnId` 沿用插话录音。 |
| `hud.show`、`hud.close` | 控制全屏应用内文稿。分页文稿另带 `pageIndex`、`pageCount`、`turnId`，翻页指令另带 `pageAction`。 |
| `chat.turn_started`、`chat.activity`、`chat.delta`、`chat.attachments`、`turn.summary` | 同步对话过程。`pushHud` 控制镜片输出，`listenAfter` 表示 Codex 请求续听。仅等待具体问题的原声时带 `replyTurnId`。 |
| `conversation.end` | 按 `turnId` 结束眼镜交谈，手机用 `rpc.result` 回传 `requestId` 和 `turnId`。 |
| `camera.*`、`glasses.control`、`band.control`、`phone.control` | 带 `requestId` 的设备请求。 |

### Agent 内容展示协议 v1

[桥接服务](../../server/jarvis/jarvisd.py)只在手机上报 `device.state.contentVersion=1` 后，向本轮语音输入附加格式说明。回答仍是一份可直接阅读的 Markdown。正文、语音偏移、历史和镜片页共用这份原文。由 [Android 解析器](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/AgentContent.kt)判断哪些段落可以升级显示，不从普通段落猜测数值或补全数据。

下面是示例数据。回答中直接写段落，段间留空行，不包裹代码围栏。

```md
## 出行建议
- **午后**适合沿湖散步，傍晚带件薄外套。

### 天气 · 杭州
- 当前：21°C
- 降水概率：20%

### 趋势 · 今日气温
- 08:00：16°C
- 12:00：23°C
- 18:00：17°C
```

| 段落 | 规则 | 手机与全屏镜片 |
| --- | --- | --- |
| 正文 | 标题、强调、引用、行内代码、列表和链接文字 | 手机保留表格和代码块。镜片突出重点，代码块提示去电脑查看。 |
| 图文 | 独立一行写 Markdown 图片，方括号是简短图注，圆括号是本轮成功回执中的 `imageRef` 原值。 | 手机在正文中插图，点按预览。镜片按比例显示图片和图注。加载失败保留说明，不使用另一张图替代。 |
| 天气、日程、价格、指标 | 标题写成 `### 类型 · 标题`，下方用连续的 `- 标签：值` 列出 1 至 24 行纯文本。优先选三项。 | 手机展示全部字段。镜片每页至多三项，长字段换成可翻页正文。 |
| 趋势、对比 | 同样的标题与字段，按给定顺序排列 2 至 24 个同单位十进制数。允许负数，单位放在数字后。 | 折线按顺序等距排列。柱形以零为基线，跨页共用量程。手机支持点选、水平拖动、逐项切换和展开明细。镜片趋势页标出区间、末值和极值。 |

格式异常、混合单位、超出范围时保留原文。代码围栏内的示例不触发卡片或取图。加载图片只认本轮唯一匹配的附件，正文里的路径、网址、文件名不触发下载、拍摄或投图。已成功投送的语音轮结果图按 PNG 或 JPEG 保存到本机照片缓存。工具回执带 `voiceTurn` 和随机引用，`chat.attachments`、`turn.summary` 和历史通过 `images[].ref` 保持关联。迟到回执不能替换新轮图片。复制回答、搜索摘要和语音保留图注，隐藏引用。

直接调用 `glasses_hud_show` 时，兼容手机额外收到 `hud.show.document`、`contentVersion` 和 `requestedPage`，以手机回报的 `hud.local_page` 更新初算页码。直接文稿不关联语音附件。旧手机继续接收原有文字页。全屏渲染及回退见[镜片排版](05-display-hud-and-virtual-band.md#12-分页与跟读)。

### 3.3 手机负责收音和合成的轮次

手机上报 `audioInput = "codex_direct"` 与 `ttsEngine = "phone_edge"` 后，手机处理眼镜录音、分段、整段编码和回答合成。`phone_edge` 是旧协议保留的手机合成标识。手机通过 `ttsBackend` 上报所选引擎，Mei 对应 `neutts`，小爱对应 `xiaomi`。切换时刷新设备状态，状态快照保留协议标识与所选后端。确认实际引擎需核对[手机合成路径](03-voice-wake-and-audio.md#合成播放与翻页)。Mac 将原声交给 Codex，另行尝试留档转写。双向都没有实时音频帧。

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
| `voiceContext` | object | 可选的[开口时记录](#语音上下文)，随原件保存和补交。 |
| `playedChar` | int | 可选，插话时上轮大致播报位置。 |
| `deferred` | bool | 旧轮次延迟补交，仅传递输入和留档，不切换当前收音、播放或文稿。 |
| `audioBase64` | string | 整段语音文件的 Base64 |

**下行文本分句**

`chat.delta` 携带累计文字。首段立即发送，后续合并窗口约 80 毫秒，窗口末尾补齐最后一段文字。在播报分句、工具调用或提问交接前先发出待更新的正文。轮次取消后丢弃待发更新。等待时的 `hud.show` 可携带 `turnId` 和 `waitLabel`。仅在本轮仍等待且无正文时显示。Codex 报告正在重试时只更新提示，Jarvis 不重发原声。

| 消息 | 字段 | 说明 |
| --- | --- | --- |
| `tts.start` | `turnId`、`mode = "phone"`、`voiceId`、`ttsMode`、`pushHud` | 开启一轮手机端播报。`voiceId` / `ttsMode` 为 Mac 端当前音色配置，手机不据此切换音色或引擎 |
| `tts.clause` | `turnId`、`index`、`text`、`charStart`、`charEnd` | 回答原文的分句。`charStart / charEnd` 按原文 Unicode 码点计数。手机按连续原始分句换算为 UTF-16 偏移后与分页位置比较 |
| `tts.end` | `turnId`、`mode = "phone"` | 再无新分句。手机继续播放已排队的音频，服务端另有超时处理 |

手机收尾后回传 `tts.done`，包括 `turnId`、`playedMs` 和 `complete`。`playedMs` 按停止前观测到的播放帧数折算。`complete` 表示有音频、播放头到达末帧且未检测到合成或写入失败。`lastPlayback` 保存当前连接上最近匹配的手机回执。普通播报兼容缺少 `complete` 的回执，问题回话要求明确的 `true`。眼镜端听感仍需实测。

匹配本轮原声的 `tts.done` 可携带 [手机计时](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/VoiceTiming.kt)。服务合并为 `lastPlayback.timing`，并按 `turnId` 输出 `[voice-timing]`。只保留已观测的毫秒数，旧端没有计时字段仍能完成播报。两端各自用单调时钟。

| 分组 | 字段与起点 |
| --- | --- |
| `mac` | 从收到整段音频算起。`dispatchMs` 准备交给主对话，`codexAcceptedMs` 收到启动或补充输入回执，`firstTextMs` 首段助手文字，`firstToolMs` 首次工具活动，`firstRetryMs` 首次收到 Codex 的重试通知，`questionMs` 进入眼镜询问，`firstClauseMs` 首次下发播报文本。直接询问可以没有助手文字。 |
| `phone` | 从最后人声帧估算的收音结束到上传为 `voiceEndToUploadMs`。从手机发起上传到确认往返为 `uploadAckMs`，到收到首段回答为 `uploadToTextMs`，到首次收到本轮回答的网页绘制回执为 `uploadToWebDrawMs`，到首次观测播放头前进为 `uploadToPlaybackMs`。从首段文本到合成首块音频为 `clauseToPcmMs`，到首次观测播放头前进为 `clauseToPlaybackMs`。 |

**轮次状态**　`mic.local_start` 携带 `turnId`、`source`、`handsFree`、`autoEndpoint` 和可选的 `barge`、`followUp`。`barge` 表示复用已开始的收音，`followUp` 表示播报后的追问。`mic.cancelled` 带取消或无声原因。失联后的超时复位见 `_direct_turn_watchdog`。

### 3.4 重传与留存

**跨机状态查询**　[`jarvis status`](../../server/jarvis/manage.py) 复用接管时的本人 Mac 筛选规则，从本机 Tailscale IPv4 地址并发访问各候选的 `GET /api/v1/health`，使用本机配置的 HTTP 端口。查询不附带令牌、不跟随重定向、不申请接管。只有 HTTP 200 且服务为 `jarvisd`、`ok` 为真的响应才计为远程桥接在线。远程结果不能证明主对话或设备已连接。

**主机交接**　[接管服务](../../server/jarvis/handoff.py)只在本机 Tailscale IPv4 地址监听 TCP 18769，独立于手机 HTTP 端口。启动时从 Tailscale 获取同一用户的在线 macOS 节点，排除带标签、共享或过期的节点。接收端按 TCP 来源地址核对节点，要求回传本次连接的随机值，并在下线前再次核对账号与对端。并发启动用临时随机值决出一台。交接不传递主机密钥、令牌、语音或 Codex 会话数据。

[自动更新重启](../../server/jarvis/README.md#更新与卸载)沿用一次性启动许可。已有 SSH 登记时，发现其他主机持有上线许可即停止申请。通过 Tailscale 恢复时，只检查对端监听，不发送接管指令。手动启动优先。

旧机先关闭指令入口再应答，随后关闭监听、断开 WebSocket。失去上线资格后拒绝 HTTP 和本机工具调用，在 `turn/start` 与 `turn/steer` 前再次核对登记。既有 SSH 组继续通过共享登记中心确认交还，加入方[卸载并清理数据](../../server/jarvis/README.md#更新与卸载)时通过 `leave` 退出。独立安装的 Mac 不同步语音去重记录。

**断线补交**　[手机待发队列](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/VoiceOutbox.kt)在发送前保存已编码的文件请求。连接可用但 WebSocket 发送失败时可尝试 HTTP。自动跟随期间断线则等待原主机重新就绪，按原标识重发。HTTP 补交时若眼镜桥接与手机合成能力未就绪，关闭本轮播报与投屏。Mac 确认接收后删除对应待发项。已摘下、停止或被新一轮取代的输入按 `deferred` 补交。

**重传边界**　`turnId` 允许 1 至 40 个字母、数字、下划线或连字符。省略时生成新标识，不能据此去重。[VoiceArchive](../../server/jarvis/voice_archive.py)按标识保存原件，同标识同内容的重传直接确认，内容或格式不符返回 `TURN_ID_CONFLICT`。同机去重依赖原文件。跨机还要在[登记中心](../../server/jarvis/hosts.py)按标识与内容摘要核对，已登记的同一笔输入不会再次提交。登记中心不可达时，上传接口返回 503 或断开 WebSocket，手机保留待发项。接收回执只证明文件已保存。写入后若服务在提交 Codex 前退出，仍可能缺少回答。不可据此自动重试有副作用的操作。

**录音与派生文本**　应用支持目录下的 `audio_cache` 保存原声，默认在 `~/Library/Application Support/Jarvis` 下。原件按轮次命名，不按数量淘汰。同名 `.context.txt`、`.transcript.txt` 和 `.answer.txt` 分别保存有效的设备上下文、成功的转写与回答。历史按 `localAudio` 文件关联，转写失败不影响原声提交或回听。手机的历史快照和按需下载的录音仅供本地查阅。

**媒体。** 手机上报 `mediaHttp` 后，控制请求携带独立的短期凭据。`camera.asset` 还要求 `assetTransfer`。[手机](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/MediaTransfer.kt)固定使用发起请求的 Mac 路由、独立 HTTP 连接池和调度器。WebSocket 只下发命令、传送状态和小型回执。识图 JPEG、抽帧、HEIC、完整 MP4 和 Mac 发往镜片的图片走 `/api/v1/media`。旧手机仍使用旧协议。先升级 Mac，再升级手机。新手机遇到缺少凭据的旧服务会返回 `MEDIA_UPGRADE_REQUIRED`，不会回退到语音连接传文件。

- 接口沿用桥接身份校验，另核对请求编号、对端和本次请求的短期凭据。Linux 上使用专用手机令牌的 IPv6 入口要求控制连接和媒体连接都通过同一监听器的手机认证，允许手机更换 IPv6 临时地址。令牌错误、请求过期、跨入口使用凭据均拒绝。其余入口继续核对原来源地址。GET 按偏移读取镜片图片，图片显示仍以镜片回执为准。POST 在请求头指定帧序号和偏移，正文直接发送二进制。手机同时最多传送一块，收音和等待录音确认期间让出后续分块。根据响应时间调节上传块大小，范围 8 至 512 KiB。识图 JPEG 在 512 KiB 以内时按单块发送，保留原偏移重试和整图摘要回执。更大的 JPEG 和原件沿用自适应分块。
- [接收端](../../server/jarvis/media_upload.py)按序确认。短暂中断后重试未确认块，回执丢失时相同块不重复写入。更换语音连接不取消同一请求的上传。仅在本次请求有效期间支持续传，超时或重启后须重新按资产编号读取。完成时单独提交长度与 SHA-256，校验后才向工具交付。`photos` 保存识图 JPEG 与兼容抽帧，`assets` 保存完整文件，失败清理临时文件。手机只回传固定的错误码。认证、连接、会话失效和回执拒绝分别报告，日志不记录令牌、路径或图片。视频来源和音轨核对见[媒体分册](04-camera-and-media-pipeline.md#22-短视频)。

[历史分段](../../server/jarvis/media_history.py)以原声为界。设备工具可能在下一段录音之后才完成。优先按调用开始时的 `voiceTurn` 关联同轮原声。旧回执缺少标识时，用工具开始时间排除尚未开口的后续输入，缺少可靠时序时保持原顺序。检查多层 `content` 文本封装、结构化副本和失败结果，避免遗漏或重复。[历史解析](../../server/jarvis/codex_hub.py)读取工具结果的 `savedPath`、`savedPaths` 和已交付的 `videoPath`，向手机历史提供图片和视频元数据。[手机历史](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisMarkdown.kt)为新旧工具保留中文名称。调用记录和文件可用标记都不能证明执行成功或模型理解了文件。

---

## 4. 现有 MCP 注册清单

[注册脚本](../../server/jarvis/register_mcp.py)从[眼镜工具包](../../server/jarvis/device_mcp/glasses/__init__.py)生成唯一的 [`jarvis_glasses` 入口](../../server/jarvis/mcp_glasses.py)及加载标识。逐项定义见 [MCP 工具契约](../MCP.md)。手机相册工具同属该服务，通用手机控制、手环和设置接口不单独导出。手机上报 `phonePhotos` 与 `mediaHttp` 才能使用 `camera.phone_list` 和 `camera.phone_photo`，旧端不回退到眼镜相册。共享文件另以 `phoneFiles` 和 `mediaHttp` 声明支持，`camera.phone_files` 查询列表，`camera.phone_read` 复用分块上传。能力声明与系统授权分开，手机在访问时检查权限。

1. 通过 `config/read` 检查已有配置。注册使用服务当前虚拟环境的解释器。自定义端口和令牌文件位置随配置传入，不写入令牌值。配置一致时跳过重复写入和重载。只有 `jarvis_phone` 的 `args` 恰好指向本仓库旧手机脚本且仍启用时，才在 `config/batchWrite` 中把其 `enabled` 改为 `false`。同名但参数不同的配置保留。仅为 `jarvis_glasses` 配置 `tool_timeout_sec = 480`，覆盖定时录像与原件传送的等待时间。[卸载](../../server/jarvis/maintenance.py)按脚本路径与注册标记识别本机工具，核对无关配置不变后移除对应注册。核对新装、升级、实际加载范围及其他服务不受影响。
2. [注册器](../../server/jarvis/device_mcp/registry.py)把显式的 `read` 和 `direct` 映射为 `approve`，其他工具默认为 `prompt`。检查 Codex 实际请求、应答和执行结果。设备调用配置不能代替用户授权。
3. `glasses_status` 以 `lastReported` 返回 Mac 最近收到的状态。连接可用时通过 `glasses.control` 的 `runtime_status` 获取[手机运行状态](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/RuntimeStatus.kt)与当前交互。检查采样时间、实际播放路由、设备能力及 `runtimeError`，切勿把可用蓝牙设备当作正在播放的设备。

## 5. 交互缺口与验证

### 语音上下文

[会话适配](../../server/jarvis/codex_hub.py)使用 `VOICE_DIRECT_NOTE` 与 `localAudio` 提交语音。随输入说明眼镜交互、普通追问、插话和可用的播报位置。Codex 可以调用续听工具。桥接层不按关键词本地作答或附图。

`mic.audio` 有 `durationMs`、`barge`、`followUp` 与可选的 `playedChar`。`hud.local_page`、`tts.done` 和 `device.state` 分别提供页码、播放和设备信息。Mac 收到这些事件不能证明这些信息都已进入模型输入。

`voiceContext` 仅收录限定字段。`speechStartMs`、`speechEndMs`、`timeZone` 来自手机，`pageText` 与页码表示提示切换前的文稿。用[开口时的上下文](../SPEC.md#开口时的上下文)核对实际模型输入，区分设备上报、播放回执和佩戴者听感。

- **原声与时间。** 保留实际说话起止时间、时区和原标识。让同一笔输入经历 WebSocket 中断、HTTP 重试和 `deferred` 补交，核对时间不变、主对话只收到一次，补交不覆盖当前交互。
- **交互现场。** 在「正在听」覆盖页面前保留原文稿、当前页可见内容、页码、手动阅读状态及播报进度。关联与上次交互的间隔、插话或追问、待答问题、是否播完、中断原因和能否续听。验证「这一条」仍指向开口时看到的那一条。
- **设备环境。** 提交与这轮输入有关的佩戴、连接和能力信息。其余运行状态由统一查询按需读取，注明信息来源和采样时间，区分不可用和未知。后查的状态不能补写到先前的输入。

### 长任务期间的输入

[会话适配](../../server/jarvis/codex_hub.py)在语音轮次启动前建立事件队列。主对话的思考强度默认为 `medium`，支持通过 Jarvis App 的「我的 → 思考强度」、WebSocket `reasoning.set` / `device.state.reasoningEffort` 或 `POST /api/v1/reasoning` 在 `low` / `medium` / `high` / `xhigh` 间切换。手机连接时在首次设备状态中带上本地选择，后续电量等状态更新不重复写入。通过 HTTP 修改时，Mac 在 `state.sync` 中标记 `reasoningChanged`，已连接手机同步保存且不回发。主对话创建后，Mac 将强度保存在本机绑定文件中。新建主对话时在 `thread/start` 传入 `config.model_reasoning_effort`，每次 `turn/start` 传入当前 `effort`，下一轮提问立即生效且不受电脑端其他会话默认设置影响。`thread/resume` 设置 `excludeTurns=true`，只恢复订阅，不回传整段历史。遇到不支持该参数的旧服务，在提交用户输入前兼容原请求。历史页仍用 `thread/read` 显式读取轮次。新到的前台语音进入原队列，通过 `turn/steer` 携带当前 `threadId`、`expectedTurnId` 和 `localAudio`。回执匹配后，后续输出才转给新录音。原轮次已结束、连接断开或回执不符时不自动改为新命令。延迟补交不接管当前输出。询问回话另按问题标识匹配。

按[场景 11](../SPEC.md#操作与确认)用模拟主对话分别验证两种情况。

1. 保持首轮未完成，依次测试补充要求、查进度和要求停止。观察原轮次完成前 Codex 是否收到对应原声与上下文，分别记录收到输入、采纳要求及实际执行的证据。若在提交时原轮次刚好结束，旧答复或停止请求不得误用到下一轮。
2. 让原轮次先返回，电脑上的工作继续执行。用户再次唤醒时，输入仍进同一主对话。由 Codex 查询或停止目标任务。Jarvis 不另建任务控制工具，也不在后台主动播报进度。

`mic.accepted` 只确认收件。`presentation.stop` 和 `tts.interrupt` 控制眼镜输出。以上信令均不能证明电脑任务已停止。

### 结束本次眼镜交谈

当手机上报 `conversationEnd = true` 时，当前眼镜原声附带 `voice_turn`，即使关闭连续追问也可结束。Codex 根据语境决定是否调用 `glasses_end_conversation`。Jarvis 不匹配告别词。用户刚回答过询问时，使用最新回复的标识。

`POST /internal/glasses/end` 仅接受与处理或播报中的眼镜语音匹配的 `voiceTurn`。Mac 停止后续呈现，手机核对轮次后停播、取消本轮后续开麦、收起文稿并回到待机。成功回执表示手机已处理指令。`VOICE_TURN_UNAVAILABLE` 表示轮次或设备条件不符，`END_UNCONFIRMED` 表示没有匹配的完成回执。过期请求不能影响下一轮。

这项操作不修改追问偏好、不删除历史、不重建主对话，也不打断电脑任务。与[手动阅读](05-display-hud-and-virtual-band.md#手动阅读)分别验收。核对结束后没有二次开麦和迟到播报，再唤醒时仍能正常追问。

### Codex 询问与执行

**等待用户回答。** 手机上报 `voiceQuestions = true`，手机负责转交眼镜原声并按所选音色播报，且开启连续追问时，Mac 在眼镜输入中提供 `voice_turn`。`glasses_ask` 接受问题文字、语音标识和可选的有序 `options`，由 [Mac 桥接](../../server/jarvis/jarvisd.py) 在当前回答中呈现问题，避免重复朗读。默认模式能否发出原生结构化询问取决于 Codex 配置，Jarvis 不改全局开关。

1. `POST /internal/glasses/ask` 要求 `voiceTurn` 与当前语音匹配，同一时间只等待一个问题。普通 `glasses_listen_again` 只延长续听，不等待回话结果。
2. `turn.summary` 给出 `replyTurnId`（`qa_` 加 32 个小写十六进制字符）。只有匹配的 `tts.done` 报告完整播放，才接收携带该标识的 `mic.local_start` 和 `mic.audio`。沿用手机本地追问机制，问题播报期间不额外开麦。
3. 有选项时 `turn.summary` 另带 `questionTitle` 和按原顺序排列的 `options`。手机在问题播完、续听开麦后提供[全屏选择](05-display-hud-and-virtual-band.md#手动阅读)。单击确认后丢弃空白录音，仅向当前连接发送一次 `question.select`，带回复的 `turnId` 和从零开始的 `index`。Mac 仅在本题正在收音时按原始选项表取值。选择与原声共用同一回复位置，先到的有效回复生效，不补交选择。
4. [询问适配](../../server/jarvis/voice_questions.py)通过 [Codex App Server](https://developers.openai.com/codex/app-server/) 的 `turn/steer` 指定原主对话和 `expectedTurnId`，附上问题和标识。口答携带完整 `localAudio`，单击携带选项编号和原文。手机历史分开呈现，单击回复没有录音。同一 Codex 轮次可包含多段眼镜原声，手机历史按录音分开显示。核对实际模型输入是否包含音频，模型不支持音频时仅有路径和历史记录不能证明模型听到内容。
5. `audioSubmitted` 表示已提交原声，`choiceSubmitted` 与从一开始的 `optionNumber` 表示已提交明确选择。两者都不授予权限。沉默、播放失败、设备断开、手动停止或请求被撤销时不代答。失效的回话可以留档，但不作为下一条命令重试。修改文件或向外发送内容时，另核对 Codex 授权及实际执行结果。

| 现有入口 | 代码行为与局限 |
| --- | --- |
| `item/tool/requestUserInput` | 只处理当前语音轮次中单个、非保密的阻塞问题。`native_prompt` 保留选项顺序、编号、标签和说明。原声或选项通过同一轮次传入，原生文字答案映射留空。其他问题返回错误。 |
| `mcpServer/elicitation/request`、命令或文件审批、权限请求 | 仍返回拒绝或空权限。语音询问不能替代结构化授权。 |

按[场景 09、10](../SPEC.md#操作与确认)用模拟操作检查只读、按需拍摄、方案选择与需确认的修改。先让两项方案的区别只出现在说明中，核对镜片是否展示完整选项、顺序与原问题，再答「第二个」或自由补充。分别验证同意、改口、拒绝、无答复、迟到和结果未知。核对原问题、原声、Codex 授权及最终回执。不得由 Jarvis 把「确认」匹配成批准，或自行增设手机审批流程。
