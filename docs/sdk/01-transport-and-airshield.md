# 01 · 物理传输层、AirShield 加密会话与 `svc10` 双链路

> **本文维护规则（Agent）**　连接、握手或切换流程变化时，对照收发两端实现和可复现的连接测试更新时序与失败处理。注明设备和链路适用条件，不从一次测量推导通用性能。（[项目总纲](../../AGENTS.md)）

本文记录手机与眼镜间的物理链路、会话及子流。模块路径见 [SDK 索引](README.md)，服务编号见[服务目录](02-service-catalog.md)。

## 1. 链路选择

[场景 13、14](../SPEC.md#设备与连接)规定一组设备共用一个主对话。同一副眼镜可为不同数据使用多种传输。排查时区分眼镜与手机的连接、实际佩戴状态、播放路由，以及[手机到同一台电脑的不同地址](07-jarvisd-bridge-and-mcp-api.md)。主会话可用不能单独证明用户戴着眼镜或声音会从眼镜播放。

| 链路 | 用途 | 检查点 |
| --- | --- | --- |
| BLE L2CAP CoC | 控制信令和状态同步 | 设备与连接状态是否就绪 |
| Bluetooth Classic RFCOMM | 主会话、语音、镜片、设置和虚拟手环子流 | 切换链路前后主会话能否继续工作 |
| Wi-Fi Direct | 大图、视频、设备报告等按需传输 | 区分建链、等待资产、传输与清理，分别记录失败阶段 |

## 2. AirShield 子流头与 DataX 帧格式

### 2.1 一字节流头（Sub-stream Header）

[Constants.kt](../../core/protocol/src/main/kotlin/com/parallelarc/jarvis/core/protocol/Constants.kt) 定义一字节流头。高 2 位表示帧类型，低 6 位表示 `streamId`。

- `FrameType.DATA (0x40)` 承载加密应用数据。`streamId = 0` 为手机和眼镜的主会话。其余编号可承载中继子流。虚拟手环使用子流 1，独立建立会话，由主链路透传。
- `FrameType.COMMAND (0x80)` 承载明文子流控制消息，操作码见 `StreamCommand`。主链路初始握手使用裸 DataX 帧。

### 2.2 DataX 分帧约束

1. [Header.kt](../../core/protocol/src/main/kotlin/com/parallelarc/jarvis/core/protocol/Header.kt) 的 `wireTotal` 为 `4 + length`。14 位长度包含扩展标签，最大值为 `DATAX_MAX_MESSAGE`。不能再加一次扩展头长度。
2. [DataXConnection.kt](../../core/session/src/main/kotlin/com/parallelarc/jarvis/core/session/DataXConnection.kt) 的 `splitMessages` 先去填充，再按消息长度切分，未收全的部分留到下一帧。`applyTypeCache` 按通道处理消息类型。显式的类型 `0` 会更新缓存，缺失类型标签时才可能沿用上次的类型。

---

## 3. AirShield 加密握手与设备信任认证

### 3.1 链路建立

[SecureLink.kt](../../core/session/src/main/kotlin/com/parallelarc/jarvis/core/session/SecureLink.kt) 使用 `svc5` 和 `LINK_SETUP_CHANNEL = 0x8001`。曲线由 `EC_CURVE` 指定为 `secp256r1`。按 `REQUEST_ENCRYPTION`、`ENABLE_ENCRYPTION`、`END_LINK_SETUP` 的顺序核对状态。消息编号见[服务目录](02-service-catalog.md)。

`EndLinkSetup` 和 `JoinAccessPoint` 使用符合版本与变体要求的 UUID v4。核对 [Messages.kt](../../core/protocol/src/main/kotlin/com/parallelarc/jarvis/core/protocol/Messages.kt) 和 `Wifi.kt` 的请求标识生成方式。接入点返回拒绝状态时还需检查接入点是否可用。

### 3.2 设备信任

- 主连接通过 [Trust.kt](../../core/identity/src/main/kotlin/com/parallelarc/jarvis/core/identity/Trust.kt) 处理 `svc36` 身份交换。握手与身份校验通过 `HandshakeBinding` 关联。已有签名函数接受预哈希摘要，使用 `NONEwithECDSA`，输出固定 64 字节、S 值归一化的签名。维护时核对调用方输入和序列化格式。
- 子流 1 的 `SmartBandTrustExchange` 根据收到的消息处理 `svc36` 或 `svc79`。后者见 [ConstellationTrust.kt](../../core/identity/src/main/kotlin/com/parallelarc/jarvis/core/identity/ConstellationTrust.kt)。租约前提与断开处理见[虚拟手环手册](05-display-hud-and-virtual-band.md)。

---

## 4. `svc10` 会话内传输

**约束**　导图时保留蓝牙主会话，禁止用 `connection.pause()` 作为切换到 Wi-Fi 的手段。暂停主会话可能触发重连横幅，也会影响依赖该会话的语音、提词器和虚拟手环。

### 主路径

眼镜打开网页时可能先发出 `svc41107` 高带宽请求。实测 `LinkLeaseRequest` 字段 6 为 2，未指定字段 7 的传输类型。仅这种请求允许沿用蓝牙，显式指定 Wi-Fi、SoftAP 或以吞吐量要求的连接仍按原规则处理。手机立即应答，在蓝牙主会话上继续处理网页请求。已登记 Jarvis 页面且尚未附加 Wi-Fi 时，后台最多等待 5 秒确认本地页面就绪。页面已就绪则释放该请求对 Wi-Fi 的占用。等待不阻塞媒体导入，其他仍有效的请求超时后按原规则建链。到期、被同编号新请求替代或主会话已切换的请求不能在等待后发起连接。

1. [MediaImport.overWifi](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MediaImport.kt) 与系统租约共用 [WifiLink](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/WifiLink.kt)。[WifiUsers](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/WifiUsers.kt) 串行处理建链、导入和回收。正在导入时到达的租约可沿用该链路，最后一份租约结束时请求回收，不额外保活。若有导入，等导入完成后再检查有无新租约。
2. 需要建链时，[Wifi.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Wifi.kt) 通过手机创建接入点，用蓝牙发送 `MT_JOIN_ACCESS_POINT (0x1010)`，携带网络名、口令、请求标识和带宽。检查 `MT_JOIN_ACCESS_POINT_RESULT (0x1011)` 的状态、地址和端口。
3. 使用 `connection.addWifi(wifiTarget)` 在已有会话上切换传输。成功后请求目标资产，调用 `awaitOnCurrentSession` 等待接收。文件收尾规则见[相机手册](04-camera-and-media-pipeline.md)。
4. 最后一个使用者完成后，`connection.dropWifi()` 先把通信切回蓝牙。仅对本次创建的手机直连组，在同一蓝牙会话中发送 `MT_LEAVE_ACCESS_POINT (0x1012)`。提交到队列不代表已发出。发送完成后查询本组的客户端列表，等眼镜先离开再撤组。发送与等待共限 3 秒，超时仍回收组，迟到的队列任务不得影响新会话。共用局域网时不要求眼镜退出网络。
5. 核对 `JarvisLink` 的 `direct departure`。仅 `LEFT` 表示观察到本组已空。未发送、设备未及时退出或系统拒绝查询时分别记录 `NOT_SENT`、`TIMED_OUT`、`UNKNOWN`。对照系统中 `AP_STA_DISCONNECTED_EVENT` 和 `REMOVE_GROUP` 的先后，确认照片可读、蓝牙主会话仍可追问，并由佩戴者核实镜片上有无弹窗。

### 切换失败与验证

`addWifi` 被拒时保留蓝牙，清理此次创建的组，导入报告 `NO_WIFI_SESSION`，重试沿用原资产编号。建立直连组或入网失败时，原有的蓝牙慢速导入仍可用。配置报告、独立镜像、实时视频有各自的传输流程，不应拿它们的蓝牙状态判断日常导入。验收时分别覆盖复用、首次切换、切换被拒和中途取消，检查蓝牙主会话、镜片内容、重连提示与后续导图。
