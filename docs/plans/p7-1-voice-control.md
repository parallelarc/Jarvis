# P7.1 · 统一手机和远程的开始、提交、取消、打断与状态查询

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/2) · [现有语音链路](../hey-meta-streaming.md)

从 Mac 控制已连接且锁屏的 Android，只有眼镜确实开始收音后才报告就绪。

## 命令约定提案

当前语音连接按轮建立。追加一个已认证且空闲时可收指令的连接，避免设备尚未收音就无法被唤起。Mac 转发控制，Android 返回实际状态。传输层收到请求与眼镜准备就绪分开回执。

| 请求 | 成功条件 | 重试行为 |
| --- | --- | --- |
| `start` | 确认音源且拿到有效帧才返回收音中 | 使用原 requestId 查询同一轮 |
| `submit` | 对指定轮次只发送一次 input.end | 返回既有结果 |
| `cancel` | 丢弃未提交的内容并释放音源 | 已提交时明确告知无法撤回 |
| `interrupt` | 停止旧播放、清空旧帧后再按需启动新一轮 | 旧轮次不能停止新一轮 |
| `status` | 返回轮次、阶段、音源和最后故障 | 无副作用 |

## 并发用例

1. 发送 R1 开始，故意丢失回执，再发 R1。手机只能打开一次眼镜麦克风。断线恢复先读取状态，过期指令不排队执行。
2. 手机与远端同时提交 A，服务端只允许一次模型调用。开始 B 后注入 A 的取消和播放帧，B 继续工作。
3. 锁屏后分别测试服务正常、服务已退出、蓝牙断开。记录请求到有效帧耗时。打断语音播放与中止 Codex 后台任务分别记录。

## 代码入口

[Assistant.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Assistant.kt) · [LabTransport.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabTransport.kt) · [server.py](../../server/voice-lab/server.py) · [smoke.py](../../server/voice-lab/smoke.py)
