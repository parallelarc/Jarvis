# 02 · Meta 眼镜 DataX 服务号与消息操作码参考表

> **本文维护规则（Agent）**　新增或变更服务号、操作码时，对照常量定义和实际分发入口更新对应表项。保留适用条件和源码定位，未核实的字段含义标为待验证。（[项目总纲](../../AGENTS.md)）

本文按 `serviceId` 汇总 Meta Ray-Ban Display（`greatwhite`，基线固件见 [SDK 索引](README.md)）的 DataX 服务、关键消息类型（`messageType` / NetEvent ID）与源码入口。

表内保留原生计时器、翻译、视频流和手环输入等协议项，便于识别设备消息。[产品范围](../SPEC.md#范围边界)决定哪些用于日常交互。设备侧工具、[Mac 端实际导出的 MCP 工具](../MCP.md#源码与目标的差异)与最终可用体验需要分别验证。

---

## 1. 核心 DataX 服务总线一览表

| Service ID | 常量名 | 固件/协议角色 | 核心操作码 / 消息类型 | 源码实现入口 |
| --- | --- | --- | --- | --- |
| **`svc4`** | `CONNECTION_MONITOR` | 主链路传送检查 | `type 0` 计数请求，回复 OK 状态 | [GlassesSession.kt](../../core/session/src/main/kotlin/com/parallelarc/jarvis/core/session/GlassesSession.kt) |
| **`svc5`** | `ServiceId.LINK_SETUP` | AirShield 会话建立（`ch=0x8001`） | `1` `REQUEST_ENCRYPTION`<br>`2` `ENABLE_ENCRYPTION`<br>`0x1000` `END_LINK_SETUP` | [SecureLink.kt](../../core/session/src/main/kotlin/com/parallelarc/jarvis/core/session/SecureLink.kt) |
| **`svc10`** | `SVC_ATC` | ATC LinkManager2 网络与物理链路热切换 | `0x1010` `MT_JOIN_ACCESS_POINT`<br>`0x1011` `MT_JOIN_ACCESS_POINT_RESULT`<br>`0x1012` `MT_LEAVE_ACCESS_POINT`<br>`SwitchTransportLink` (`LINK_WIFI=7`) | [Wifi.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Wifi.kt)<br>[MediaImport.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MediaImport.kt) |
| **`svc15`** | `SVC_ASSISTANT` | 硬件唤醒、Opus 收音、短语录入和设备侧工具调用 | `1023` 发起交互，`9000` 封装消息，`5002/5003/6000` 为流头、音频与结束。<br>录入事件见[唤醒手册](03-voice-wake-and-audio.md)。`dismissNativeWakeOverlayNow` 根据交互分支发送 `71/52/342`、`53`、`60` 和 `392` 中的相应事件，顺序以实现为准。 | [Assistant.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Assistant.kt)<br>[Oxide.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Oxide.kt)<br>[CustomWakeWord.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/CustomWakeWord.kt) |
| **`svc18`** | `SVC_MEDIA` | 眼镜相册媒体索引列表（句柄、时间戳、预览资产 ID） | 查询捕获列表、监听新拍摄项 | [Captures.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Captures.kt)<br>[MediaImport.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MediaImport.kt) |
| **`svc20`** | `SVC_AIRSHIP` | Airship 可靠文件块传输引擎（预览图、12.2MP HEIC 原图、视频、BugReport） | Offer / Accept / Data Chunk / **`type 7` Drop（强制收尾帧）** | [Airship.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Airship.kt) |
| **`svc22`** | `SVC_DEVICE_INFO` | 设备时钟同步与基础硬件信息 | 时区与系统时间校准 | [Clock.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Clock.kt) |
| **`svc28`** | `SVC_STATUS` | 系统状态遥测 + App 管理器 + `SNIntent` 意图总线 | `2000/2001` `MT_START_APP`（如 `APP_TELEPROMPTER = 35`、`APP_HEARING = 22`、`APP_TRANSLATION = 31`）<br>`2002/2003` `MT_STOP_APP`<br>`2300` `MT_SNINTENT`（`Shutter` 快门/录像、文本查询）<br>`2005` 为设备快照，`DEVICE_STATE_TYPES` 覆盖 `2005..2037` 与 `2039..2044`。检查电量、镜腿 `hinge`、佩戴 `mount` 与相机等字段。 | [Status.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Status.kt)<br>[SnApp.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/SnApp.kt)<br>[Teleprompter.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Teleprompter.kt)<br>[Shutter.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Shutter.kt) |
| **`svc29`** | `SVC_OTA` | 固件与语音资源包 OTA 服务 | 固件版本与语言包状态 | [Constants.kt](../../core/protocol/src/main/kotlin/com/parallelarc/jarvis/core/protocol/Constants.kt) |
| **`svc31`** | `SVC_SETTINGS` | 眼镜设置读写 RPC，回读与重试条件见[设置手册](06-settings-and-mobileconfig.md) | 设置项读取与变更请求 | [GlassesSettings.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/GlassesSettings.kt) |
| **`svc33`** | `SVC_RLDRIVE` | RLDrive 设置命名空间与键值存储 | 直接读写 `<deviceUuid>@individual_device_settings`（含 `wakeword_enabled`、`custom_wake_word_enabled`、`screen_brightness` 等） | [RlDrive.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/RlDrive.kt)<br>[GlassesSettings.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/GlassesSettings.kt) |
| **`svc36`** | `ServiceId.IDENTITY` | 设备归属权与主连接 ECDSA 双向信任 | `0x1000` `ENABLE_TRUST`<br>`0x1001` `ENABLE_TRUST_EC`<br>`0x2000..0x2005` 换绑 Owner<br>`0x3000/0x3001` `IDENTITY_REQ/RESP`<br>`0x5000` `MANIFEST_KEY`<br>`0x5001` `ENABLE_EC_AUTH` | [Trust.kt](../../core/identity/src/main/kotlin/com/parallelarc/jarvis/core/identity/Trust.kt)<br>[Provision.kt](../../core/identity/src/main/kotlin/com/parallelarc/jarvis/core/identity/provision/Provision.kt) |
| **`svc47`** | `SVC_CLOUD_CONFIG` | 眼镜直连 Wi-Fi 网络管理与云配置 | 扫描、保存与切换眼镜 Wi-Fi 网络 | [GlassesWifi.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/GlassesWifi.kt) |
| **`svc53`** | `SVC_GLASSES_PHOTO` | 助手辅助拍照照片回传通道 | 蓝牙照片载荷接收 | [GlassesPhotos.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/GlassesPhotos.kt) |
| **`svc56`** | `SVC_LEASE` | 眼镜端应用功能特性租约 | 特性驻留保活 | [Constants.kt](../../core/protocol/src/main/kotlin/com/parallelarc/jarvis/core/protocol/Constants.kt) |
| **`svc72`** | `SVC_TRANSLATION` | 实时字幕（Live Captions）与面对面实时翻译会话流 | `2` `MT_INVITE_TO_JOIN`（需留意与提词器的显示冲突）、实时转写行推送 | [Captions.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Captions.kt) |
| **`svc79`** | `SVC_CONSTELLATION_TRUST` | 星座多设备（如子流 1 虚拟手环）ECDSA 信任认证 | 星座清单（Constellation Manifest）与子流密钥信任交换 | [ConstellationTrust.kt](../../core/identity/src/main/kotlin/com/parallelarc/jarvis/core/identity/ConstellationTrust.kt)<br>[VirtualBand.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/band/VirtualBand.kt) |
| **`svc100`** | `SVC_PEER_BUILD_INFO` | Canary 固件构建号、机型（`greatwhite`）与序列号探针 | 连接建立初期读取 `DeviceInfo` | [Canary.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Canary.kt) |
| **`svc150`** | `CONN_DEVICE_LEASE` | 外设连接租约协调（Display 请求手机中继或连接手环） | 匹配手环公钥 `keyHint` 并回 `NotifyLease.OK`，随后方可建立子流 1 | [DeviceLease.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/band/DeviceLease.kt)<br>[VirtualBand.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/band/VirtualBand.kt) |
| **`svc7006`** | `SVC_BUG_REPORTER` | 诊断报告请求 | 从报告解析 `McParam`。覆写使用 `svc20`，见[设置手册](06-settings-and-mobileconfig.md)。 | [MediaImport.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MediaImport.kt)<br>[GlassesConfig.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/GlassesConfig.kt) |
| **`svc9002`** | `Panels.SVC` | 眼镜主页简报面板 | `0` 打开、`1/2` 查询启用状态和应答、`3/4` 预热和应答 | [Panels.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/Panels.kt) |
| **`svc23463` / `23464`** | `SVC_HN_SCREENCAST` / `SVC_HN_SCREENCAST_MANAGER` | 镜片投屏数据流与控制 | 启动/停止光波导 UI 镜像流 | [Screencast.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Screencast.kt) |
| **`svc31337`** | `SVC_HEARING` | 对话聚焦（Conversation Focus）与助听增强控制 | 波束成形增益与环境声调节 | [Hearing.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Hearing.kt) |
| **`svc41107`** | Lease Service | 设备网络租约 | 链路请求 `4`、应答 `5`、到期 `3`。未指定传输类型的高带宽请求可让就绪的 Jarvis 页面沿用蓝牙，其他 Wi-Fi 请求与导入共用[附加链路](01-transport-and-airshield.md#主路径)。 | [LeaseService.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/LeaseService.kt) |
| **`svc41111`** | Internet Proxy | IP 数据包与 HTTP 转发 | `3` 启动隧道，同通道已有会话会被关闭。`1` 为隧道数据，`8–10` 为结构化请求，`11–13` 为应答。简报图片使用结构化请求。[网页 WSS](05-display-hud-and-virtual-band.md#手动打开全屏应用) 需核对实际路由。 | [PhoneInternet.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/PhoneInternet.kt) |
| **`svc51350`** | `SVC_MEDIA_STREAMING_CONTROL` | 实时第一视角视频流控制（`LiveStream` 与 `MMAI_LIVE` 摄像头流） | 视频编码分辨率/码率协商、帧流开关、蓝牙单帧快拍 | [LiveStream.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/LiveStream.kt) |
| **`svc52822`** | `ServiceId.WIRELESS_INPUT` | 手环输入接口，供[虚拟手环](05-display-hud-and-virtual-band.md)复用 | `0x0314` 为 RPC 请求。应答和流更新的低字节为 `21` 和 `22`，手势事件另行编码 | [Band.kt](../../core/protocol/src/main/kotlin/com/parallelarc/jarvis/core/protocol/Band.kt)<br>[VirtualBand.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/band/VirtualBand.kt) |
| **`svc55074`** | Web Apps | 网页管理和扫描消息 | `17` 开始、`20` 应答、`18` 广播、`19` 停止。仅[网页蓝牙对照](05-display-hud-and-virtual-band.md#校准与通信对照)使用扫描消息。全屏对话走 `svc41111`。 | [WebApps.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/WebApps.kt)、[WebBleScans.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/WebBleScans.kt) |
| **`svc53210`** | `SVC_TAR` | 原生倒计时器、闹钟与提醒（Timers / Alarms / Reminders） | 查询活跃计时器、创建倒计时、取消计时器 | [Timers.kt](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Timers.kt) |

---

## 2. `svc28` 原生应用 ID 与 `SNIntent` 速查

### Display recording 状态

带屏眼镜从系统菜单发起的录屏有独立的 `device_odc_state`。真机在 `svc28` 类型 `2043` 的 `HNDeviceState.state_common`（字段 1）内用字段 37 上报，依次为 1 准备、2 已开始、3 停止中、4 已停止。回到未知状态时可省略字段 37。[状态解码](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Status.kt)只在该更新或完整快照中把缺省值视作重置，其余增量保留原状态。普通相机使用字段 3，不能据此判断录屏是否开始。参见[录屏时序](04-camera-and-media-pipeline.md#display-recording-双视频导入与镜片叠加)。

### 2.1 `SnApp` 应用生命周期（`SVC_STATUS = 28`）

| 操作 | 请求与负载 | 应答 |
| --- | --- | --- |
| 启动或更新 | `MT_START_APP (2000)`，`{1: appId, 2: policy?, 3: repeated SNIntentData}` | `MT_START_APP_RESPONSE (2001)`，字段 `1` 为状态码。 |
| 关闭 | `MT_STOP_APP (2002)`，`{1: appId}` | `MT_STOP_APP_RESPONSE (2003)` |

启动应答中 `1 = SUCCESS`、`12 = ALREADY_STARTED` 表示成功或已经运行。`6` 表示低电量，`7` 表示过热限流，`15` 表示峰值功率拒绝。启动成功仍要检查显示内容。

常用应用包括助听或对话聚焦（`22 APP_HEARING`）、实时字幕或翻译（`31 APP_TRANSLATION`）和[镜片提词器](05-display-hud-and-virtual-band.md)（`35 APP_TELEPROMPTER`）。提词器运行中可再次发送启动请求更新文稿。

### 2.2 `SNIntentData` 类型编码（`SnApp.kt`）

每个参数项按 `{1: key(string), <type_field>: value}` 编码。

| 字段 | 类型 | 编码或示例 |
| --- | --- | --- |
| `2` | `bool` | varint `0/1` |
| `3` | `int` | varint |
| `4` | `double` | 64-bit IEEE 754，如 `text_size_sp = 28.0`、`scroll_speed = 32.0` |
| `5` | `string/bytes` | UTF-8 文本，如 `text`、`session_id` |
