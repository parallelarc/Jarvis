# P8.0 · 用 Apple Watch 按钮和双指互点控制眼镜说话

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/5) · [现有语音链路](../hey-meta-streaming.md)

手机留在口袋，抬腕打开 Jarvis，点按或双指互点开始，震动确认后说话，再操作一次提交。

## 手表交互

现有 `VoiceButton` 仅包含 SwiftUI 按钮。建立可运行的 watchOS 目标，以已认证的网络请求访问 Mac。Android 保持眼镜连接，手表不采集或转发语音。先用同一局域网，保留独立的设备凭据与撤销方式。

| 手机确认的状态 | 点击或双指互点 | 手表反馈 |
| --- | --- | --- |
| 空闲 | 请求开始 | 等待，不提前震动 |
| 正在收音 | 请求停止并提交 | 显示提交进度，可另选取消 |
| 眼镜停流 | 显式选择提交已有部分或取消 | 显示真实录音时长 |
| 正在播报 | 请求打断并开始下一轮 | 新一轮确认就绪后震动 |
| 失联或状态未知 | 查询状态 | 显示离线或重试，禁止盲目切换 |

## 佩戴测试

手机锁屏放入口袋。先点按钮，再在支持的设备上用食指与拇指互点两下。每轮收到一次就绪震动再说话，用第二次手势提交。再测试放下手腕、回到表盘、重复请求、手机离线和 Mac 不可达。分别记录局域网、经配对设备联网及蜂窝网络的实际可达性。双指互点先按当前界面的主操作设计，验证范围写进使用说明。

## 代码入口

[VoiceButton.swift](../../prototypes/watchOS/VoiceButton.swift) · [server.py](../../server/voice-lab/server.py) · [Assistant.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Assistant.kt)
