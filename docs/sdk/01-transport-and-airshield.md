# 01 · 物理传输层、AirShield 加密会话与 `svc10` 无感双链路

本文档定义手机与 Meta 眼镜之间的物理管道、AirShield 帧级加密握手、多子流中继（Sub-streams）以及蓝牙与 5GHz Wi-Fi Direct 无缝并发切换的标准协议。

对应核心模块：`core/protocol`、`core/transport`、`core/session`、`core/identity`、`core/media/Wifi.kt`。

---

## 1. 三种物理传输管道（`core/transport`）

| 传输管道 | 用途 | 带宽特性 | 备注 |
| --- | --- | --- | --- |
| **BLE L2CAP CoC** | 低功耗控制信令与轻量状态同步 | ~50–120 KB/s | 功耗最低，适合待机与基础遥测 |
| **Bluetooth Classic RFCOMM** | 常驻主数据通道（语音 Opus 流、提词器 HUD、设置、虚拟手环子流） | ~200–320 KB/s | 日常佩戴全程保持 `LinkState.READY` |
| **Wi-Fi Direct (5GHz WPA2 P2P)** | 12.2MP 原图（3~4MB HEIC）、短视频、完整固件 BugReport 高速传输 | ~40–80 MB/s | 由手机建 P2P Group Owner，通过 `svc10` 邀请眼镜加入，**用完即退回纯蓝牙省电** |

---

## 2. AirShield 子流头与 DataX 帧格式

### 2.1 一字节流头（Sub-stream Header）

物理管道上的每个加密包以 1 字节流头起始：`[高 2 位 FrameType | 低 6 位 streamId (0..63)]`（定义见 `core/protocol/Constants.kt`）：

- `FrameType.DATA (0x40)`：加密应用数据帧。
  - `streamId = 0`（即 `0x40`）：**手机与眼镜的主会话**（承载 `svc10` ~ `svc53210` 所有主服务）。
  - `streamId = 1..63`（如 `0x41`）：**中继外设子流**。例如软件虚拟肌电手环（`VirtualBand`）运行在 `streamId = 1` 上，拥有独立的 ECDH 会话密钥，主链路 `SecureLink.substreams` 原样透传该字节流，不对其解密。
- `FrameType.COMMAND (0x80)`：明文子流控制帧（`OPEN = 0`、`LOST = 1`、`REJECTED = 2`、`NO_ROUTE = 3`、`OPEN_TO_ADVERTISE = 4`、`CONNECT = 5`、`ADVERTISEMENT = 0x80`）。注意：**主链路初始握手本身是裸 DataX 帧，不是 `COMMAND` 帧**。

### 2.2 DataX 分帧铁律（极易踩坑）

1. **长度字段基准是 `4 + length`**：DataX 帧总长计算固定为 `4 + payload_length`（14-bit 长度上限 `DATAX_MAX_MESSAGE = 16383`），**不是** `header_len + length`。
2. **仅首帧携带 `serviceId` 与 `messageType`**：当大消息分片时，只有第一帧头部包含非零 `serviceId` 和 `messageType`；后续续帧（Continuations）的 `serviceId` 与 `messageType` 均为 `0` 并按对齐规则填充（Padding）。

---

## 3. AirShield 加密握手与设备信任认证

### 3.1 `svc5` 链路加密建立（`SecureLink.kt`）

1. **算法曲线**：固定采用 **`secp256r1`（NIST P-256）**，**不是** `x25519`！
2. **专用安全通道号**：`LINK_SETUP_CHANNEL = 0x8001`（通道 1 置第 15 位安全标志）。
3. **三步握手（`svc5` `ServiceId.LINK_SETUP`）**：
   - `REQUEST_ENCRYPTION (1)`：双方交换 64 字节裸公钥（无 `0x04` 前缀的 `X||Y`）、16 字节随机 `challenge` 与加密参数表；
   - `ENABLE_ENCRYPTION (2)`：派生双向对称帧密钥（`txCrypto` / `rxCrypto`）与初始序列号 `seq`；
   - `END_LINK_SETUP (0x1000)`：确认加密就绪。
   - **UUID 版本铁律**：`EndLinkSetup` 中的 UUID **必须满足严格 RFC 4122 v4 位掩码**：`(b[6] & 0xf0) == 0x40` 且 `(b[8] & 0xc0) == 0x80`，随机填字节会被固件直接踢断！

### 3.2 `svc36` 主设备信任与 `svc79` 星座外设信任

握手完成后派生出通道绑定摘要 `HandshakeBinding`，进入身份信任校验：

- **主手机连接（`svc36` `ServiceId.IDENTITY`）**：
  - 手机发 `ENABLE_TRUST (0x1000)`：`{1: SHA256(app_pubkey)(32B), 2: ECDSA_sig(64B), 3: provisioningCapabilities = 2}`；
  - 眼镜回 `ENABLE_TRUST_EC (0x1001)`，验证通过后互发 `ENABLE_EC_AUTH (0x5001)` 空包确认。
- **子流 1 虚拟手环连接（自适应 `svc36` 或 `svc79`）**：
  - Display 固件在子流 1 上可能发起 `svc36` 或 `svc79`（`ConstellationTrustExchange`），由 `SmartBandTrustExchange` 自动识别并应答。
- **签名格式铁律**：必须对预哈希摘要使用 **`NONEwithECDSA`**（绝不可二次 SHA-256！），输出固定 `64` 字节 `R(32B) || S(32B)`（非 ASN.1 DER），且 **`S` 必须归一化到曲线阶的低半区（Low-S malleable normalization）**，否则眼镜会偶发 50% 概率报 `INVALID_SIGNATURE (0x1044)`！

---

## 4. `svc10` 无缝双链路 Wi-Fi Direct 提速规范（核心防断连机制）

### 4.1 为什么严禁使用 `connection.pause()` 切 Wi-Fi？

早期方案在导图时调用 `connection.pause()` 挂起蓝牙会话、单独建一条新的 Wi-Fi DataX 会话：
- 一旦蓝牙主会话断开，Meta Ray-Ban Display 系统 UI 会立刻弹出刺眼的 **`"Open the Meta AI to reconnect"`** 重连提示横幅；
- 同时正在显示的 `svc28` 提词器 HUD、`svc15` 语音监听与虚拟手环子流会全部中断！

### 4.2 标准做法：`svc10` 会话内热挂载 Wi-Fi（`addWifi` / `dropWifi`）

`SecureLink` 的对称加密上下文**属于 Session 而非单一物理 Socket**。正确的高速传图流程（见 `core/media/Wifi.kt` 与 `MediaImport.overWifi`）：

1. **手机建立本地 5GHz WPA2 P2P 热点**（`WifiP2pManager.createGroup`）：注意对眼镜而言手机 P2P Group 就是一个标准 WPA2 AP（固件中的 `JoinWifiDirectGroup` 从未启用，必须走 `JoinAccessPoint`）。
2. **通过蓝牙发送 `svc10` `MT_JOIN_ACCESS_POINT (0x1010)`**：
   - 字段：`{1: ssid, 2: passphrase, 3: v4_uuid(16B), 4: bandwidth}`（UUID 同样必须是合法 v4，否则回 `status = 2 INTERNAL_ERROR`）；
   - 眼镜连上热点后在 `svc10` 返回 `MT_JOIN_ACCESS_POINT_RESULT (0x1011)`：`status = 1 (SUCCESS)` 及眼镜的 IPv4 地址与 TCP 端口。
3. **热切换底层物理链路（`connection.addWifi(wifiTarget)`）**：
   - 手机直接连上眼镜返回的 TCP 端口，并通过 `svc10` `SwitchTransportLink` 将当前活跃 DataX 会话无缝切到 `LINK_WIFI (7)`（4096 字节大块高速传输）；
   - **实测性能**：3.0 MB 的 12.2MP HEIC 原图仅需 **0.45 秒**传完，主会话 ID、提词器 HUD 与所有通道 **100% 存活、零弹窗**！
4. **用完立即退回蓝牙（`connection.dropWifi()` + `MT_LEAVE_ACCESS_POINT 0x1012`）**：
   - 导图结束立刻将会话切回蓝牙 RFCOMM 并让眼镜关闭 Wi-Fi 射频，避免眼镜持续开 Wi-Fi 发热耗电。
