# Jarvis · 贾维斯 (v2)

通过 **Meta Ray-Ban Display**、**Android 硬件桥** 与 **Apple Watch 双指互点**，用自然中文操控这台 Mac 上的 **Codex「Jarvis · 眼镜主控」会话**，并由主控会话调度电脑上的其他活跃项目会话。

基于 [macedonga/visor](https://github.com/macedonga/visor) Android 客户端开发，保留完整的眼镜蓝牙/Airship 协议栈与 [AGPL-3.0 许可证](LICENSE)。

---

## 核心架构

```text
 [Meta Ray-Ban Display (v131)]
    ▲  蓝牙 (Opus 连续收音 / A2DP 播报 / svc28 提词器 28sp 中文 HUD / 快门与 Airship 高清原图)
    ▼
 [Android · JarvisBridge (纯硬件外设桥，锁屏常驻 + 60s 无感自动续流)]
    ▲  唯一 1 条持久双向 WebSocket (局域网 / USB / Tailscale 运行时动态配置)
    ▼
 [Mac · jarvisd 单端口常驻中枢 (:18768)]  ◄── HTTP/HTTPS ──► [Apple Watch (双指互点 / 快捷指令 / App)]
    ├── 统一语音引擎：Zipformer 实时上屏字幕 + SenseVoice 分段高精度定稿 + MLX Qwen3-TTS (Serena)
    ├── visor_glasses MCP：24/7 常驻，语音或电脑键盘均可随时拍照、拉高清原图、投送 HUD 卡片、查电量
    └── codex_orchestrator MCP：直连本机共享 Codex 守护进程，由「Jarvis · 眼镜主控」查看与指挥全电脑会话
```

---

## 快速开始

### 1. 启动 Mac 常驻中枢与双 MCP 服务

```sh
server/jarvis/jarvis.sh start
server/jarvis/jarvis.sh status
```

`jarvis.sh start` 会自动完成三件事：
1. 生成或读取本机 `secrets/jarvis.token`；
2. 将 `visor_glasses` 与 `codex_orchestrator` 两大 MCP 服务热加载进本机运行的 Codex 守护进程，并确保 **「Jarvis · 眼镜主控」** 会话就绪；
3. 通过 `launchd` 在后台启动 `jarvisd`（监听 `18768` 端口），若检测到 USB 手机则自动建立 `adb reverse tcp:18768 tcp:18768`，并打印局域网地址、Tailscale 地址（若已安装）和访问令牌。

### 2. 编译与安装 Android 客户端

包名保持 `com.macedonga.visor.lab`。在已有配对的手机上原地更新请使用同一签名配置：

```sh
./gradlew :app:assembleRelease
# 或调试构建：./gradlew :app:assembleDebug
```

打开手机 **「设置 → Meta AI → Jarvis · Mac 主控连接」**：
- 填入 `jarvis.sh status` 输出的 **Mac 服务地址**（如家庭 Wi-Fi `http://192.168.x.x:18768`、USB `http://127.0.0.1:18768`，或安装 Tailscale 后的 `http://100.x.y.z:18768`）与 **Bearer Token**，无需重编 APK 即可随时切换网络；
- 点击「测试 Mac 连接」确认延迟，首页即出现 **「对 Jarvis 说话」** 卡片；
- 开始收音后可随时锁屏揣入口袋，支持跨 60 秒固件限制的数分钟连续口述，也可直接在锁屏通知栏点击「停止并发送」或「取消」。

### 3. Apple Watch 双指互点遥控（免装 Xcode 即刻可用）

在 iPhone「快捷指令」App 新建一个同步到 Apple Watch 的快捷指令（如命名为 **Jarvis**）：
1. 添加单个操作 **「获取 URL 内容」**（Get Contents of URL）：
   - **URL**：填入 `jarvis.sh status` 打印的 `Watch Toggle URL`（或使用 `POST http://<Mac-IP-或-Tailscale-IP>:18768/api/v1/talk/toggle`，请求头加 `Authorization: Bearer <token>`）；
   - **方法**：`POST`。
2. 将该快捷指令放到 Apple Watch 表盘复杂功能、智能叠放或操作按钮（Action Button）上：
   - **第一次触发 / 双指互点**：等待眼镜麦克风确认收到首帧有效声音后返回成功并触发腕上反馈，镜片同步亮起 `● 正在听 00:00` 与实时中文字幕；
   - **第二次触发 / 双指互点**：停止收音并提交给「Jarvis · 眼镜主控」会话，眼镜流式播报回答并在镜片定格 3 行结论摘要；
   - **播报中再次触发**：立即打断当前播报并开启新一轮收音。

> 如后续在 Mac 上安装了完整版 Xcode，也可直接编译 [JarvisWatchApp.swift](prototypes/watchOS/JarvisWatchApp.swift) 原生 watchOS 应用，对接的是同一套接口。

---

## 目录导航

| 路径 | 说明 |
| --- | --- |
| [server/jarvis](server/jarvis/README.md) | Mac 常驻中枢 `jarvisd`、语音流水线、Codex 主控连接与两大常驻 MCP 服务 |
| [JarvisBridge.kt](app/src/main/kotlin/com/macedonga/visor/jarvis/JarvisBridge.kt) | Android 瘦硬件外设桥（单一持久 WS、60 秒自动续流、提词器 HUD、相机与 Airship 高清原图） |
| [JarvisUi.kt](app/src/main/kotlin/com/macedonga/visor/jarvis/JarvisUi.kt) | Android 首页一键对话卡片与运行时连接配置面板 |
| [JarvisWatchApp.swift](prototypes/watchOS/JarvisWatchApp.swift) | 原生 watchOS 双指互点客户端源码 |
| [PairRecovery.kt](app/src/main/kotlin/com/macedonga/visor/settings/PairRecovery.kt) | 从加密备份仅恢复当前眼镜配对密钥（保留本机设置） |
