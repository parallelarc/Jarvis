# P9.0 · 列出并接续 Mac 上已有的 Codex 会话

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/6) · [现有语音链路](../hey-meta-streaming.md)

在桌面开始的任务可通过眼镜继续，回到电脑可以在原会话里看到新的一轮。

## 会话绑定

保留临时会话入口。在 Mac 侧验证桌面实际使用的服务与语音进程之间的关系。列出会话、恢复目标和在桌面实时可见分别验收。只对专用测试会话做验证，不在日志记录会话正文。

1. 通过 `thread/list` 验证分页、标题、项目标识、更新时间和状态。选择使用稳定的 thread ID。
2. 在选定后验证 `thread/resume` 及工作目录。收音时固定目标，提交时用 `turn/start` 传入同一 thread ID 和原生音频。
3. 以 thread ID 和 turn ID 过滤事件及设备工具返回。忙碌时报告状态，明确区分等待、追加与中止，避免干扰桌面正在执行的工作。
4. 主动解除绑定后，下一轮走原有临时会话。过期、归档或服务重启需向用户展示绑定是否仍有效。

## 最小交叉验证

新建两个同名测试会话 A 和 B，分别放入不同的虚构代号。选择 A，用眼镜追问代号并追加一个数字。回到桌面检查 A 的实际记录和 B 的不变性，再从桌面向 A 追问。区分实时显示、刷新后可见及只在独立进程中可见三种结果。仅能复述代号不足以证明接续成功。

## 代码入口

[agent.py](../../server/voice-lab/agent.py) · [test_agent.py](../../server/voice-lab/test_agent.py) · [glasses_bridge.py](../../server/voice-lab/glasses_bridge.py)
