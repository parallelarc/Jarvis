# Jarvis 架构演进与里程碑

[返回首页](README.md) · [服务端手册](server/jarvis/README.md)

## 设计原则（Jarvis v2）

1. **单一主控会话调度全局**：手机、手表、眼镜始终只连接 Mac 上唯一的 **「Jarvis · 眼镜主控」** Codex 会话，无需在小屏幕或镜片上翻页挑选会话 ID；跨项目任务由主控会话通过 `codex_orchestrator` MCP 直接查看、新建或指挥电脑上的其他 Codex 会话。
2. **Android 纯硬件外设化**：Android 客户端不维护对话历史或模型状态，仅通过一条持久双向 WebSocket 向 `jarvisd` 提供麦克风连续流（自动跨 60 秒固件采样边界续流）、蓝牙音频流式播放、28sp 提词器中文 HUD 与相机快门/Airship 高清原图拉取。
3. **运行时网络解耦**：废除编译期写死证书与 IP，统一单端口 HTTP/WebSocket + Bearer Token，局域网、USB 与 Tailscale 外网 5G 随时切换无需重新编译 APK。

## 能力矩阵

| 模块 | 状态 | 说明 |
| --- | --- | --- |
| Mac 单端口常驻中枢 (`jarvisd`) | 已落地 | 统一承载 Android 持久 WS、Watch Toggle REST API 与内部硬件 RPC |
| Codex 共享守护进程直连 | 已落地 | 通过 `ws+unix://` 直连 `~/.codex/app-server-control/app-server-control.sock`，零 `OTHER_WRITER` 抢锁 |
| `codex_orchestrator` 常驻 MCP | 已落地 | 支持列出、检查、新建、打断及向本机任意 Codex 会话派发/追加（`steer`）指令 |
| `visor_glasses` 常驻 MCP | 已落地 | 24/7 可用，支持电量/状态查询、提词器 HUD 投屏、语音通知播报、快门预览与 Airship 全分辨率原图获取 |
| 长语音流式转写与自动续流 | 已落地 | Android 驱动层捕获 `6101` 自动无缝续开下一段 `svc15` 流；Mac 端 `Zipformer` 实时上屏 + `SenseVoice` 分段定稿 |
| 锁屏通知与 Apple Watch 遥控 | 已落地 | 前台服务持有会话，锁屏通知栏与 `/api/v1/talk/toggle`（快捷指令 / 原生 watchOS 双指互点）同步控制 |
| 单眼镜加密配对恢复 | 已落地 | 从 Visor 加密备份仅更新当前眼镜配对密钥，保留本机其余设置 |
