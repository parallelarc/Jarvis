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

## 已实现的测试入口

在对应分支启动本地语音服务后，进入 `server/voice-lab`。使用服务的 Python 3.12 环境。下面的 `list` 会访问当前账号的真实目录，仅在主动选择会话时运行。不要把实际输出贴到报告里。

```sh
PY="$HOME/Library/Caches/visor-build/p1/venv/bin/python"
"$PY" threads.py status
"$PY" threads.py list --limit 3
"$PY" threads.py list --limit 3 --cursor "$CURSOR"
"$PY" threads.py select "$THREAD_ID" --revision "$REVISION"
"$PY" threads.py clear --revision "$NEW_REVISION"
```

`CURSOR` 对应上一页的 `nextCursor`，选择和清除都要用最新回执的 `revision`。不同客户端并发修改时，旧请求收到 `STALE`。清空绑定恢复原有临时会话。录音与控制走独立的认证请求。音频目标在接入时固定，后来的选择只影响新一轮。

目录调用当前账号的 `thread/list`。省去会话正文、预览和完整路径。提交前重新检查是否归档、最近一轮是否运行及工作目录是否匹配。打开已选线程只恢复元数据，原始音频由 `turn/start` 提交。回答、工具请求、交互请求按线程和轮次核对。日志只记录阶段与错误种类。服务重启后，空标记文件 `secrets/thread-selected` 防止绑定悄悄变成临时会话。重新选择或显式解除即可恢复。

另一进程仍持有会话写入权时，目录可能显示空闲，实际续写会返回 `OTHER_WRITER`。先在桌面结束或退出该会话再试。Jarvis 不会结束桌面进程，也不会改动其锁或历史文件。Jarvis 自身用完所选会话后立即退出对应 app-server，便于桌面接续。只解除订阅不能保证及时释放写入权。

## 隔离验证

```sh
cd server/voice-lab
RUN_CODEX_LOCAL_FIXTURE=1 "$HOME/Library/Caches/visor-build/p1/venv/bin/python" -m unittest discover
```

在临时目录重建 HOME 与 CODEX_HOME，禁用记忆，并将模型服务指向随机本机端口。Codex CLI 0.177.4 实测两个独立 app-server 和两个同名测试会话。合成音频在选择改变后仍提交到原会话 A。重开 A 后能用原上下文再发一轮，B 未新增轮次。解除后临时对话中没有 A、B 的内容。55 项测试通过。模拟服务只核对模型请求中的内容与归属，不评估真实语音理解。仍需用授权的专用桌面窗口验证刷新行为和真实模型回答。
