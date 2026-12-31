# 小爱音箱接入 Jarvis

> **本文维护规则（Agent）**　维护音箱兼容条件、配对、运行和静默验证方法。变更时核对[音箱程序](device/main.go)、[网关](gateway.mjs)、[主对话转接](../jarvis/xiaoai_gateway.py)及[联测](../jarvis/test_xiaoai.py)。分开记录本机验证和真机反馈。产品目标见[场景 14](../../docs/SPEC.md#设备与连接)。

## 使用方式与限制

新配对默认只喊「小爱同学」。例如「小爱同学，帮我查看电脑上最近一次构建」，再次唤醒后说「失败的是哪一步」。两次都应进入眼镜使用的同一个 Codex 主对话。是否需要再次唤醒取决于小爱自身的收音状态。

- 「小爱同学，关客厅灯」沿用小爱原生家控。设备程序只旁读识别事件，不向米家发指令，不需要 Mac 代为执行。遇到「第二个」之类可能是小爱在确认设备的简短回答，默认留在小爱侧。
- [分流规则](device/route.go)结合本地文字和同轮原生动作筛选问题。只有被选中的最终文字会送出，没有原声附件。规则不能覆盖全部口语和自定义场景。小爱原生识别、家控和播报仍可能依赖小米服务。
- 音箱要能运行自己的 Linux 程序、读取 `/tmp/mico_aivs_lab/instruction.log` 中的最终识别事件，并能执行 `/usr/sbin/tts_play.sh`。音箱时钟需正确，网络需能访问 Mac 的配对地址。仅凭型号、处理器或小爱账号无法判断兼容性。
- 参考 [cxjava 的识别事件](https://github.com/cxjava/open-xiaoai/blob/main/apps/chat/engine.go)和 [coderzc 的设备播报路径](https://github.com/coderzc/open-xiaoai-bridge/blob/main/core/services/speaker.py)。Jarvis 自带设备程序与 JavaScript 网关，无需安装这两个项目。没有固件刷写、远程命令执行、音乐库或额外的模型服务。
- 程序保留小爱原生服务。已通过实际音箱识别、提交到原主对话和原生播报链路。不同固件需重新核对抢答、打断与家控。上游实现、已知误判和验收重点见[小爱音箱接入 Codex 调研报告](ROUTING.md)。

## 在 Mac 上配对

以下操作适用于已确认能运行设备程序的音箱。Mac 需要 Node.js 22 或更新版本、OpenSSL 和已连接 Codex 的 [Jarvis 服务](../jarvis/README.md)。网关只使用 Node.js 内置模块。未配对时不用 Node.js。编译设备程序需要 Go 1.22 或更新版本。

在仓库根目录把 `MAC_IP` 设为音箱可达的 Mac 固定局域网 IPv4 地址。默认端口为 18769。首次执行以下命令后，按[运行说明](../jarvis/README.md#操作及影响)在空闲时重启服务。

```sh
node server/xiaoai/pair.mjs "$MAC_IP"
server/jarvis/jarvis.sh restart
```

自定义端口时使用 `node server/xiaoai/pair.mjs "$MAC_IP" --direct 18769`，将末尾数字换成目标端口。以前显式指定呼叫词的配对继续要求该呼叫词。要切换为直接提问，按下文的更换凭据步骤重新配对并同步两端文件。

配对目录为 `~/Library/Application Support/Jarvis/xiaoai/`。自定义支持目录时，配对与服务应使用同一个 `JARVIS_APP_SUPPORT`。只将 `speaker.json` 通过设备已有的文件传输渠道保存到这台音箱的私有目录。它含配对凭据，不打印、不入库。服务端的 `server.json`、`server.key` 和 `server.crt` 留在 Mac。网关由 Jarvis 管理，无需手动执行 `gateway.mjs`。

## 设备程序

按设备实际架构从以下命令中选择一条，在仓库根目录执行。产物写到仓库外。只在设备允许自有程序运行的环境中使用。

```sh
out=$(mktemp -d)
(cd server/xiaoai/device && CGO_ENABLED=0 GOOS=linux GOARCH=arm GOARM=7 go build -trimpath -ldflags="-s -w" -o "$out/jarvis-xiaoai" .)
# ARM64 设备改用下面这条
(cd server/xiaoai/device && CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o "$out/jarvis-xiaoai" .)
```

将对应的 `jarvis-xiaoai` 和该音箱的 `speaker.json` 放在同一目录，前者需有执行权限。先在音箱上运行 `./jarvis-xiaoai -check`。它只检查配对文件格式、事件文件可读性和播报程序是否可执行，不发请求、不播放声音。程序从启动时的文件末尾开始读。默认 `./jarvis-xiaoai` 只旁读识别事件，可能听到两份答复。

### 先观察分流

在音箱上单独运行 `./jarvis-xiaoai -observe`。该命令模拟新配对，不需要配对文件，不向 Mac 发请求，也不调用播放器。只输出相对时间和事件类别。小爱原有服务照常工作，测试家控时选择可以实际操作的设备。

1. 先问构建进度，观察是否依次出现 `pending` 和 `codex`。看到 `system-speech` 只代表系统发出了播报指令，需听辨实际声音。
2. 再试家控、设备选择和自定义场景。应留在 `native`，不应出现 `codex`。如果 `native-action` 晚于同一轮的 `codex`，说明原生动作到达时问题已发出。
3. 退出观察模式，正式联测时再核对三个结果。问答应只听到一份答复，家控应只执行一次且主对话没有新增输入，Mac 不在线时原有家控仍应可用。

### 普通问答只听 Codex

在符合[设备侧播报条件](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#小爱音箱入口)的直连设备上，在配对目录运行 `./jarvis-xiaoai -quiet-native -trace`。只运行一个客户端。`-trace` 只输出相对时间和事件类别，可省略。此模式不重启语音服务、不切换麦克风、不改开机项。短时压低的软件混音通道可能也承载其他声音，第一次验证时避免同时播放媒体。

1. 问「十七加二十五是多少，回答前先说来自电脑」。应只听到 Codex 的回答。对照 `pending`、`gated`、`codex`、`native-end`、`released` 和 `player-ok`。系统仍可能产生 `system-speech`，需核对真实听感。
2. 查询实际设备状态，例如「客厅灯开着吗」，再选择自己愿意操作的家电说一次控制指令。应出现 `native`，没有 `gated` 和 `codex`。另行检查家电状态和原生反馈。
3. 看到 `gate-failed`、`gate-timeout`、`guard-exit` 或 `restore-failed` 时，检查固件日志、混音器和音量恢复。停止客户端即可退出试用。断线或进程异常退出后仍需确认声音正常。

## 行为与排查

| 现象 | 检查方法 |
| --- | --- |
| 完全没有回应 | 核对本地检查、事件格式、分流结果以及 [Mac 网关](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#小爱音箱入口)是否已启动。半句、空问题均不提交。 |
| 提示主对话忙 | 等当前交互结束再问。音箱不会将问题插入正在进行的眼镜轮次。 |
| 没有收到完整答复 | 分别核对局域网地址、证书、Mac 服务与主对话。已经发出的任务可能还在执行。先查进度，不自动重放原指令。 |
| 要停止朗读 | 说「小爱同学，停止播报」。设备程序停止接收本次答复并尝试停止自己启动的播放器。已交给小爱系统的声音能否立即停止需要实测。这个操作不取消电脑任务。 |

配对证书有效期为一年。更换地址或凭据时，停止设备程序，将 Mac 配对目录移到仓库外的私有备份位置，重新配对、更新音箱文件并重启服务。要停用时，移走配对目录后重启即可。眼镜配对和 Codex 主对话保持原样。

## 静默验证

在仓库根目录执行以下命令。联测临时生成回环证书，使用模拟 Codex 连接和内存播放回调。没有连接真实设备，也不会向日常主对话发送测试文字。缺少相关工具时核对跳过的用例。

```sh
node --test server/xiaoai/gateway.test.mjs
(cd server/xiaoai/device && go vet ./... && go test -race ./...)
(cd server/jarvis && "$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -B -m unittest -v test_xiaoai.py)
```
