# Jarvis 的 Mac 服务

> **本文维护规则（Agent）**　运行依赖、启动方式或服务行为变化时，对照管理脚本和服务入口更新命令、影响与验证方法。只记录可复用的操作，不记录特定机器某次运行的结果。（[项目总纲](../../AGENTS.md)）

## 运行条件

以下命令从仓库根目录执行。服务分工见[系统架构](../../docs/ARCHITECTURE.md)，连接方式与接口字段见[桥接手册](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md)。

- [管理脚本](jarvis.sh) 使用 macOS 用户会话中的 `launchctl` 和已安装依赖的 `$HOME/Library/Caches/jarvis-build/p1/venv/bin/python`。脚本不负责创建环境或安装开机自启项。
- [Codex 会话适配](codex_hub.py) 需要已登录的本机共享控制服务。默认套接字为 `~/.codex/app-server-control/app-server-control.sock`。日常对话使用持久的「Jarvis · 眼镜主控」会话。局域网、USB 转发和远程网络地址应指向同一台 Mac。
- [服务入口](jarvisd.py) 默认监听端口 `18768`。自定义端口时检查服务、手机、工具请求和 USB 转发是否一致。

[小爱音箱](../xiaoai/README.md)按需启用。服务启动时检测支持目录中的 `xiaoai/server.json`。存在时才启动 JavaScript 网关，需确保服务的 PATH 能找到 `node`。未配对时不监听音箱端口，不改变眼镜的连接条件。网关失败时独立重试。

## 操作及影响

| 命令 | 行为 |
| --- | --- |
| `server/jarvis/jarvis.sh status` | 查看进程和候选连接地址。输出凭据文件路径，不显示令牌内容。 |
| `server/jarvis/jarvis.sh start` | 加载或创建令牌，配置本仓库钩子，更新 [Jarvis 工具注册](register_mcp.py) 并确保主会话存在，必要时启动后台任务。连接 USB 手机时尝试建立端口反向转发。 |
| `server/jarvis/jarvis.sh stop` | 移除后台任务，尝试清理 USB 反向转发。 |
| `server/jarvis/jarvis.sh restart` | 先停止再启动，会中断连接并重新注册工具。 |
| `JARVIS_SKIP_USB_REVERSE=1 server/jarvis/jarvis.sh restart` | 脱线验收时跳过启动脚本的 USB 反向转发。只影响这次启动，不控制镜片联网验证。 |
| `server/jarvis/jarvis.sh logs` | 跟踪本机服务日志。对外提供排查信息前先脱敏。 |

服务启动后即支持[镜片联网验证](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)。只在已认证的手机发来匹配请求时访问固定站点。Mac 需要能直连该站点，或通过本机已配置的回环 HTTP 代理访问。看到 `[lens-portal] origin` 说明 Mac 收到了真实站点响应，还需核对手机的 `originOk` 和网页长连接记录。

启动和重启会更新 [`jarvis_glasses`](../../docs/MCP.md)。注册脚本检查旧 `jarvis_phone` 的启动参数，仅当路径明确指向本仓库旧入口时才将其停用。其他位置的旧注册和旧调度服务需另行核对。迁移条件见[注册手册](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#4-现有-mcp-注册清单)。

原始语音、开口时的上下文、转写、回答和按需取回的媒体保存在仓库外的应用支持目录。`assets` 保存完整视频和可用的 HEIC 原件。若服务环境能找到 `ffprobe`，视频回执还会给出流检查结果与音轨数。详见[媒体交付](../../docs/sdk/04-camera-and-media-pipeline.md#22-短视频)。录音不按条数轮换，需要留意可用空间。后台转写需要离线识别模型，解码使用 `ffmpeg`，未安装时尝试系统 `afconvert`。转写失败时原始语音仍可用于主对话。

## 验证与重新加载

1. 按[开发指南](../../CONTRIBUTING.md)运行 Mac 测试。独立测试进程不会更新常驻进程。
2. 修改 Mac 服务或[设备工具包](device_mcp/)后，要使常驻服务加载新代码，必须执行 `server/jarvis/jarvis.sh restart`。重启前查看状态与当前轮次，避免打断正在进行的对话。
3. 比对重启前后的进程号。等待启动完成，再检查健康接口的 `ok` 和 `phase`。脚本退出并不保证服务已经就绪。

```sh
server/jarvis/jarvis.sh status
curl --fail --silent --show-error --max-time 5 "http://127.0.0.1:${JARVIS_PORT:-18768}/api/v1/health"
```

健康接口只说明服务可响应。分别检查手机桥接、眼镜可用性和主对话绑定。验证[断网与换网](../../docs/SPEC.md#设备与连接)时，按[重传与留存](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)核对同一标识的文件、提交记录和回答。收到文件后若服务异常退出，不能仅凭去重回执推断 Codex 已执行。其他故障见[排查表](../../docs/sdk/08-pitfalls-and-troubleshooting.md)。
