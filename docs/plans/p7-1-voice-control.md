# P7.1 · 统一手机和远程的开始、提交、取消、打断与状态查询

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/2) · [现有语音链路](../hey-meta-streaming.md)

从 Mac 控制已连接且锁屏的 Android，只有眼镜确实开始收音后才报告就绪。

## 命令约定

当前语音连接按轮建立。追加一个已认证且空闲时可收指令的连接，避免设备尚未收音就无法被唤起。Mac 转发控制，Android 返回实际状态。传输层收到请求与眼镜准备就绪分开回执。

| 请求 | 成功条件 | 重试行为 |
| --- | --- | --- |
| `start` | 确认音源且拿到有效帧才返回收音中 | 使用原 requestId 查询同一轮 |
| `submit` | 对指定轮次只发送一次 input.end | 返回既有结果 |
| `cancel` | 丢弃未提交的内容并释放音源 | 已提交时明确告知无法撤回 |
| `interrupt` | 停止旧播放、清空旧帧后再按需启动新一轮 | 旧轮次不能停止新一轮 |
| `status` | 返回轮次、阶段、音源和最后故障 | 无副作用 |

## 在 Mac 操作

启动包含本分支代码的语音服务，在手机语音设置中勾选「允许远程控制眼镜收音」，确认状态为 `ONLINE`。停用连接服务后需要重新允许。此开关不启动语音轮次。音频和控制各用单独的连接，相互独立。首次真机测试由佩戴者决定何时收音。

```sh
cd server/voice-lab
PY="$HOME/Library/Caches/visor-build/p1/venv/bin/python"
"$PY" remote.py status
"$PY" remote.py start --request "example-start-01"
# 将下面的 TURN 改成上一步返回的 state.turnId。每次新的操作都使用新的请求编号。
"$PY" remote.py submit --turn "$TURN"
```

- 发送前可以改用 `cancel --turn "$TURN"`。若输入中断，查看 `stalled` 和 `sentMs` 后选择取消或 `submit --partial --turn "$TURN"`。
- 等待回复或播放中用 `interrupt --turn "$TURN" --restart`。省略 `--restart` 仅停止接收和播报。已经在 Mac 执行的操作无法撤销。打断后等待播放器释放，下一轮会获得新的编号。
- 命令和语音均使用原有双向挑战校验。Mac 工具只连接本机 18767 端口。手机用独立 `phone-control` 通道主动连接，局域网沿用固定证书校验。控制消息没有录音、转写或回答。蓝牙断开、没有可用音源、认证失败与手机离线分别处理。
- `control.accepted` 表示 Mac 收到有效请求。仅当手机确认来自眼镜的非静音输入且累计至少 400 ms，有效阶段为 `recording` 时才发 `READY`。这不代表已完成提交。发送后查询 `status` 跟踪 `submitting`、`thinking` 和 `playing`。
- 请求有效期 15 秒，手机时间最多快 3 秒，手机和 Mac 需要校时。相同编号不允许改变动作、参数或轮次。Mac 最多缓存最近 256 个操作回执两分钟，重放回执附带 `replayed=true`，不能据此震动或推断当前状态。手机也保留有界去重表。超时或掉线先查新状态，不自动重发。音频连接断开立即结束本轮，即使正在等待手动发送已停流的录音。

## 并发用例

1. 发送 R1 开始，故意丢失回执，再发 R1。手机只能打开一次眼镜麦克风。断线恢复先读取状态，过期指令不排队执行。
2. 手机与远端同时提交 A，服务端只允许一次模型调用。开始 B 后注入 A 的取消和播放帧，B 继续工作。
3. 锁屏后分别测试服务正常、服务已退出、蓝牙断开。记录请求到有效帧耗时。打断语音播放与中止 Codex 后台任务分别记录。

## 自动化边界

`test_control.py` 在临时回环端口上使用真实 WebSocket 和临时凭据，模拟手机应答、并发状态查询、旧连接替换、错误凭据和伪就绪。Android 的 `RemoteCommandsTest` 验证收到有效音频前等待、并发去重、与手机同时提交、打断后重开、丢弃旧回调和停流时断线。需要佩戴者另测锁屏、实际提示音和回复。

## 代码入口

[Assistant.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Assistant.kt) · [LabTransport.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabTransport.kt) · [server.py](../../server/voice-lab/server.py) · [smoke.py](../../server/voice-lab/smoke.py)
