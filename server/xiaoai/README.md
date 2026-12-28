# 小爱音箱接入 Jarvis

> **本文维护规则（Agent）**　维护音箱兼容条件、配对、运行和静默验证方法。变更时核对[音箱程序](device/main.go)、[网关](gateway.mjs)、[主对话转接](../jarvis/xiaoai_gateway.py)及[联测](../jarvis/test_xiaoai.py)。分开记录本机验证和真机反馈。产品目标见[场景 14](../../docs/SPEC.md#设备与连接)。

## 使用方式与限制

用原来的方式唤醒小爱，接着说「贾维斯，帮我查看电脑上最近一次构建」。再次唤醒后说「贾维斯，失败的是哪一步」。两次都进入眼镜使用的同一个 Codex 主对话。每次都要说呼叫词。默认呼叫词可在配对时更换。

- 只转交最终识别文字。普通小爱指令留在音箱上。没有原声附件，原生识别和播报仍可能依赖小米服务。
- 音箱要能运行自己的 Linux 程序、读取 `/tmp/mico_aivs_lab/instruction.log` 中的最终识别事件，并能执行 `/usr/sbin/tts_play.sh`。音箱时钟需正确，网络需能访问 Mac 的配对地址。仅凭型号、处理器或小爱账号无法判断兼容性。
- 参考 [cxjava 的识别事件](https://github.com/cxjava/open-xiaoai/blob/main/apps/chat/engine.go)和 [coderzc 的设备播报路径](https://github.com/coderzc/open-xiaoai-bridge/blob/main/core/services/speaker.py)。Jarvis 自带设备程序与 JavaScript 网关，无需安装这两个项目。没有固件刷写、远程命令执行、音乐库或额外的模型服务。
- 程序不会关闭小爱原来的回复服务。需在设备上验证能否收到事件、有无重复回答、播报是否顺序完整、打断后是否真的停声。当前只完成了本机模拟联测和交叉编译。

## 在 Mac 上配对

以下操作适用于已确认能运行设备程序的音箱。Mac 需要 Node.js 22 或更新版本、OpenSSL 和已连接 Codex 的 [Jarvis 服务](../jarvis/README.md)。网关只使用 Node.js 内置模块。未配对时不用 Node.js。编译设备程序需要 Go 1.22 或更新版本。

在仓库根目录把 `MAC_IP` 设为音箱可达的 Mac 固定局域网 IPv4 地址。默认端口为 18769。首次执行以下命令后，按[运行说明](../jarvis/README.md#操作及影响)在空闲时重启服务。

```sh
node server/xiaoai/pair.mjs "$MAC_IP" 贾维斯 18769
server/jarvis/jarvis.sh restart
```

配对目录为 `~/Library/Application Support/Jarvis/xiaoai/`。自定义支持目录时，配对与服务应使用同一个 `JARVIS_APP_SUPPORT`。只将 `speaker.json` 通过设备已有的文件传输渠道保存到这台音箱的私有目录。它含配对凭据，不打印、不入库。服务端的 `server.json`、`server.key` 和 `server.crt` 留在 Mac。网关由 Jarvis 管理，无需手动执行 `gateway.mjs`。

## 设备程序

按设备实际架构从以下命令中选择一条，在仓库根目录执行。产物写到仓库外。只在设备允许自有程序运行的环境中使用。

```sh
out=$(mktemp -d)
(cd server/xiaoai/device && CGO_ENABLED=0 GOOS=linux GOARCH=arm GOARM=7 go build -trimpath -ldflags="-s -w" -o "$out/jarvis-xiaoai" .)
# ARM64 设备改用下面这条
(cd server/xiaoai/device && CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o "$out/jarvis-xiaoai" .)
```

将对应的 `jarvis-xiaoai` 和该音箱的 `speaker.json` 放在同一目录，前者需有执行权限。先在音箱上运行 `./jarvis-xiaoai -check`。它只检查配对文件格式、事件文件可读性和播报程序是否可执行，不发请求、不播放声音。随后在同一目录运行 `./jarvis-xiaoai`，保持进程运行。程序从启动时的文件末尾开始读。

## 行为与排查

| 现象 | 检查方法 |
| --- | --- |
| 完全没有回应 | 核对本地检查、事件格式、识别出的呼叫词以及 [Mac 网关](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#小爱音箱入口)是否已启动。普通指令、半句、空问题均不提交。 |
| 提示主对话忙 | 等当前交互结束再问。音箱不会将问题插入正在进行的眼镜轮次。 |
| 没有收到完整答复 | 分别核对局域网地址、证书、Mac 服务与主对话。已经发出的任务可能还在执行。先查进度，不自动重放原指令。 |
| 要停止朗读 | 说「贾维斯，停止播报」。设备程序停止接收本次答复并尝试停止自己启动的播放器。已交给小爱系统的声音能否立即停止需要实测。这个操作不取消电脑任务。 |

配对证书有效期为一年。更换地址或凭据时，停止设备程序，将 Mac 配对目录移到仓库外的私有备份位置，重新配对、更新音箱文件并重启服务。要停用时，移走配对目录后重启即可。眼镜配对和 Codex 主对话保持原样。

## 静默验证

在仓库根目录执行以下命令。联测临时生成回环证书，使用模拟 Codex 连接和内存播放回调。没有连接真实设备，也不会向日常主对话发送测试文字。缺少相关工具时核对跳过的用例。

```sh
node --test server/xiaoai/gateway.test.mjs
(cd server/xiaoai/device && go vet ./... && go test -race ./...)
(cd server/jarvis && "$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -B -m unittest -v test_xiaoai.py)
```
