# 眼镜与桥接 SDK 索引

> **本文维护规则（Agent）**　分册、场景编号、模块或调用入口变化时，对照产品规格和仓库路径更新阅读导航和跨模块指引。系统分工由架构文档维护，具体约束由对应分册维护。（[项目总纲](../../AGENTS.md)）

先用[产品体验规格](../SPEC.md)定位场景，用[系统架构](../ARCHITECTURE.md)确认各组件的分工，名称沿用[项目术语](../SPEC.md#项目术语)。修改下列模块前，按工作范围阅读涉及的分册。分册号与 SPEC 场景号独立。分册记录现有技术能力、限制与兼容路径。固件有某项服务、工具已注册或界面存在入口，均不代表产品要求开放这项功能。

## 按改动查分册

| 工作范围 | 源码入口 | 修改前阅读 |
| --- | --- | --- |
| 传输、主会话、设备身份、Wi-Fi 切换 | [protocol](../../core/protocol/)、[transport](../../core/transport/)、[session](../../core/session/)、[identity](../../core/identity/) | [01 传输与 AirShield](01-transport-and-airshield.md) |
| 服务号、消息类型、应用意图与字段 | [connection](../../core/connection/) 及相应服务实现 | [02 DataX 服务与操作码](02-service-catalog.md) |
| 唤醒、连续采集、断句、合成和打断 | [assistant](../../core/assistant/)、[手机语音模块](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/)、[Mac 语音模块](../../server/jarvis/) | [03 唤醒与语音](03-voice-wake-and-audio.md) |
| 快门、导入、原件传送和视觉输入 | [Shutter](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Shutter.kt)、[media](../../core/media/) | [04 相机与媒体](04-camera-and-media-pipeline.md) |
| Agent 回答、图文、卡片与图表 | [内容解析](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/AgentContent.kt)、[手机卡片](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/AgentPanel.kt)、[镜片文稿](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/AgentDeck.kt) | [Agent 内容展示协议](07-jarvisd-bridge-and-mcp-api.md#agent-内容展示协议-v1) |
| 镜片全屏网页与联网验证 | [对话页面](../../app/src/main/assets/live/)、[手机配对服务](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/PairedLens.kt)、[配置和验收](../../app/src/webProbe/README.md) | [05 显示交接](05-display-hud-and-virtual-band.md#手动打开全屏应用)、[07 联网验证](07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)、[08 故障排查](08-pitfalls-and-troubleshooting.md) |
| 镜片排版、翻页、显示工具与虚拟手环 | [Teleprompter](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Teleprompter.kt)、[band](../../app/src/main/kotlin/com/parallelarc/jarvis/band/) | [05 镜片与虚拟手环](05-display-hud-and-virtual-band.md) |
| 设备设置和固件参数 | [settings](../../core/settings/)、[GlassesConfig](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/GlassesConfig.kt) | [06 设置与 MobileConfig](06-settings-and-mobileconfig.md) |
| 小爱音箱接入 | [设备程序与 JavaScript 网关](../../server/xiaoai/README.md)、[主对话转接](../../server/jarvis/xiaoai_gateway.py) | [07 小爱音箱入口](07-jarvisd-bridge-and-mcp-api.md#小爱音箱入口) |
| Jarvis App 与 Jarvis Connector 的通信、历史、接口与工具 | [Jarvis App 桥接模块](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/)、[Jarvis Connector](../../server/jarvis/) | [07 桥接与 MCP](07-jarvisd-bridge-and-mcp-api.md)、[MCP 工具契约](../MCP.md) |
| 排查跨模块异常 | 先确认设备、触发入口及实际走过的分支 | [08 故障排查](08-pitfalls-and-troubleshooting.md) 和涉及的分册 |

## 按产品场景交叉检查

| SPEC 场景 | 相关分册 | 应核对的边界 |
| --- | --- | --- |
| [01–05 语音与阅读](../SPEC.md#语音与阅读) | 03、05、07，唤醒设置另查 06 | 实际收音与就绪提示，开口时的上下文与说话时间，语音分段、播放进度与手动翻页。 |
| [06–08 媒体与留存](../SPEC.md#媒体与留存) | 03、04、07，导入切换另查 01 | 本地保存、按需传送、主对话实际输入与事后回看。 |
| [09–11 操作与确认](../SPEC.md#操作与确认) | 07，语音与呈现另查 03、05 | 电脑任务的只读结果、询问与确认、执行中追加要求，以及停止播报、结束交谈和停止任务的区别。 |
| [12–15 设备与连接](../SPEC.md#设备与连接) | 01、05、06、07，声音路由另查 03 | 佩戴与连接、主对话身份、离线补交、镜片呈现与虚拟手环。 |

涉及设备消息时，用 02 核对服务号和字段。用 08 查历史故障，再回到对应模块确认适用条件。

这些记录主要针对 Meta Ray-Ban Display（`greatwhite`，原设备基线固件 `v131.0.0.187.270`）。固件观察和性能结果仅适用于注明的测试条件。
