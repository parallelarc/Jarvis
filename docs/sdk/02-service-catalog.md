# 02 · Meta 眼镜 DataX 服务号与消息操作码全量字典

本文档按 `serviceId` 升序汇总 Meta Ray-Ban Display（`greatwhite` `v131`）固件上已打通并验证的全部 DataX 服务、关键消息类型（`messageType` / NetEvent ID）与仓库内对应的源码入口。

---

## 1. 核心 DataX 服务总线一览表

| Service ID | 常量名 | 固件/协议角色 | 核心操作码 / 消息类型 | 源码实现入口 |
| --- | --- | --- | --- | --- |
| **`svc4`** | Heartbeat / Ping | 链路与子流底层保活探测 | `type 0`（4B 心跳帧） | `GlassesSession.kt` / `VirtualBand.kt` |
| **`svc5`** | `ServiceId.LINK_SETUP` | AirShield 会话加密握手（跑在 `ch=0x8001`） | `1` `REQUEST_ENCRYPTION`<br>`2` `ENABLE_ENCRYPTION`<br>`0x1000` `END_LINK_SETUP` | `core/session/SecureLink.kt` |
| **`svc10`** | `SVC_ATC` | ATC LinkManager2 网络与物理链路热切换 | `0x1010` `MT_JOIN_ACCESS_POINT`<br>`0x1011` `JOIN_RESULT`<br>`0x1012` `LEAVE_ACCESS_POINT`<br>`SwitchTransportLink` (`LINK_WIFI=7`) | `core/media/Wifi.kt`<br>`core/media/MediaImport.kt` |
| **`svc15`** | `SVC_ASSISTANT` | 语音助手总线：硬件唤醒、连续 Opus 麦克风流、录入唤醒词、Display 系统内置 MCP 工具调用 | 外层：`1023` `MT_START_INTERACTION`、`MT_ENVELOPE`、`MT_STREAM_HEADER / AUDIO / END`<br>NetEvent：`390/391` 录入会话起止、`394` `EV_CAPTURE_CONTROL`、`386/368` 唤醒词训练、`71/52/342/60/392` 关浮层、Display MCP RPC | `core/assistant/Assistant.kt`<br>`core/assistant/Oxide.kt`<br>`core/assistant/CustomWakeWord.kt` |
| **`svc18`** | `SVC_MEDIA` | 眼镜相册媒体索引列表（句柄、时间戳、预览资产 ID） | 查询捕获列表、监听新拍摄项 | `core/media/Captures.kt`<br>`core/media/MediaImport.kt` |
| **`svc20`** | `SVC_AIRSHIP` | Airship 可靠文件块传输引擎（预览图、12.2MP HEIC 原图、视频、BugReport） | Offer / Accept / Data Chunk / **`type 7` Drop（强制收尾帧）** | `core/media/AirshipReceiver.kt` |
| **`svc22`** | `SVC_DEVICE_INFO` | 设备时钟同步与基础硬件信息 | 时区与系统时间校准 | `core/connection/Clock.kt` |
| **`svc28`** | `SVC_STATUS` | 系统状态遥测 + App 管理器 + `SNIntent` 意图总线 | `2000/2001` `MT_START_APP`（如 `APP_TELEPROMPTER = 35`、`APP_HEARING = 22`、`APP_TRANSLATION = 31`）<br>`2002/2003` `MT_STOP_APP`<br>`2300` `MT_SNINTENT`（`Shutter` 快门/录像、文本查询）<br>`2000..3002` 电量/充电盒/音量/镜腿 `hinge`/佩戴 `mount`/相机状态推送 | `core/connection/Status.kt`<br>`core/connection/SnApp.kt`<br>`core/connection/Teleprompter.kt`<br>`core/connection/Shutter.kt` |
| **`svc29`** | `SVC_OTA` | 固件与语音资源包 OTA 服务 | 固件版本与语言包状态 | `core/protocol/Constants.kt` |
| **`svc31`** | `SVC_SETTINGS` | 眼镜设置读写 RPC（`v131` 上部分键返回 `0xc001` 并交由 `svc33` 落盘） | 设置项读取与变更请求 | `core/settings/GlassesSettings.kt` |
| **`svc33`** | `SVC_RLDRIVE` | RLDrive 持久化命名空间键值数据库（4 大命名空间共 ~114 个对象） | 直接读写 `<deviceUuid>@individual_device_settings`（含 `wakeword_enabled`、`custom_wake_word_enabled`、`screen_brightness` 等） | `core/settings/RlDrive.kt`<br>`core/settings/GlassesSettings.kt` |
| **`svc36`** | `ServiceId.IDENTITY` | 设备归属权与主连接 ECDSA 双向信任 | `0x1000` `ENABLE_TRUST`<br>`0x1001` `ENABLE_TRUST_EC`<br>`0x2000..0x2005` 换绑 Owner<br>`0x3000/0x3001` `IDENTITY_REQ/RESP`<br>`0x5000` `MANIFEST_KEY`<br>`0x5001` `ENABLE_EC_AUTH` | `core/identity/Trust.kt`<br>`core/identity/provision/Provision.kt` |
| **`svc47`** | `SVC_CLOUD_CONFIG` | 眼镜直连 Wi-Fi 网络管理与云配置 | 扫描、保存与切换眼镜 Wi-Fi 网络 | `core/connection/GlassesWifi.kt` |
| **`svc53`** | `SVC_GLASSES_PHOTO` | 助手辅助拍照照片回传通道 | 蓝牙照片载荷接收 | `core/assistant/GlassesPhotos.kt` |
| **`svc56`** | `SVC_LEASE` | 眼镜端应用功能特性租约 | 特性驻留保活 | `core/protocol/Constants.kt` |
| **`svc72`** | `SVC_TRANSLATION` | 实时字幕（Live Captions）与面对面实时翻译会话流 | `2` `MT_INVITE_TO_JOIN`（会抢占提词器屏幕）、实时转写行推送 | `core/connection/Captions.kt` |
| **`svc79`** | Constellation Trust | 星座多设备（如子流 1 肌电手环）ECDSA 信任认证 | 星座清单（Constellation Manifest）与子流密钥信任交换 | `core/identity/ConstellationTrustExchange.kt`<br>`app/.../band/VirtualBand.kt` |
| **`svc100`** | `SVC_PEER_BUILD_INFO` | Canary 固件构建号、机型（`greatwhite`）与序列号探针 | 连接建立初期读取 `DeviceInfo` | `core/connection/Canary.kt` |
| **`svc150`** | `CONN_DEVICE_LEASE` | 外设连接租约协调（Display 请求手机中继或连接手环） | 匹配手环公钥 `keyHint` 并回 `NotifyLease.OK`，随后方可建立子流 1 | `app/.../dat/DeviceLease.kt`<br>`app/.../band/VirtualBand.kt` |
| **`svc7006`** | `SVC_BUG_REPORTER` | 诊断报告与 `MobileConfig` 固件开关全表导出/覆写 | 拉取压缩报告解析 `McParam` 表、下发 `wearables_robusta.demo_enabled` 等固件级开关 | `core/media/GlassesConfig.kt` |
| **`svc9002`** | Companion Telemetry | Display 伴侣状态同步包 | 周期状态帧（2B / 141B） | `GlassesConnection.kt` |
| **`svc23463` / `23464`** | `SVC_HN_SCREENCAST` | Display 镜片画面实时投屏镜像（Mirror） | 启动/停止光波导 UI 镜像流 | `core/media/Screencast.kt` |
| **`svc31337`** | `SVC_HEARING` | 对话聚焦（Conversation Focus）与助听增强控制 | 波束成形增益与环境声调节 | `core/assistant/Hearing.kt` |
| **`svc51350`** | `SVC_MEDIA_STREAMING_CONTROL` | 实时第一视角视频流控制（`LiveStream` 与 `MMAI_LIVE` 摄像头流） | 视频编码分辨率/码率协商、帧流开关、蓝牙单帧快拍 | `core/media/LiveStream.kt` |
| **`svc52822`** | `ServiceId.WIRELESS_INPUT` | Neural Band 肌电手环完整无线输入协议（`wireless_input_service`） | 电源模式同步（`ACTIVE = 3`）、手势流订阅、单击/双击捏合/长按/四向滑动手势注入与 `0x314` ACK | `app/.../band/VirtualBand.kt` |
| **`svc53210`** | `SVC_TAR` | 原生倒计时器、闹钟与提醒（Timers / Alarms / Reminders） | 查询活跃计时器、创建倒计时、取消计时器 | `core/assistant/Timers.kt` |

---

## 2. `svc28` 原生应用 ID 与 `SNIntent` 速查

### 2.1 `SnApp` 应用生命周期（`SVC_STATUS = 28`）

- **启动或更新应用**：`MT_START_APP (2000)`，负载为 `{1: appId, 2: policy?, 3: repeated SNIntentData}`；眼镜回复 `MT_START_APP_RESPONSE (2001)`，字段 `1` 为状态码（`1 = SUCCESS`、`12 = ALREADY_STARTED` 均代表运行成功；`6 = 低电量`、`7 = 过热限流`、`15 = 峰值功率拒绝`）。
- **关闭应用**：`MT_STOP_APP (2002)`，负载 `{1: appId}`；回复 `MT_STOP_APP_RESPONSE (2003)`。
- **常用原生 `appId`**：
  - `22`：`APP_HEARING`（助听/对话聚焦）
  - `31`：`APP_TRANSLATION`（实时字幕/翻译）
  - `35`：`APP_TELEPROMPTER`（**Jarvis 核心 28sp 中文多页 HUD 载体**，运行中再次发 `MT_START_APP` 即原地丝滑替换屏幕文本！）

### 2.2 `SNIntentData` 类型编码（`SnApp.kt`）

每个参数项为 `{1: key(string), <type_field>: value}`：
- 字段 `2`：`bool`（varint `0/1`）
- 字段 `3`：`int`（varint）
- 字段 `4`：`double`（64-bit IEEE 754，如 `text_size_sp = 28.0`、`scroll_speed = 32.0`）
- 字段 `5`：`string/bytes`（UTF-8，如 `text`、`session_id`）
