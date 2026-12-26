# Jarvis 的 Mac 服务

> **本文维护规则（Agent）**　运行依赖、启动方式或服务行为变化时，对照管理脚本和服务入口更新命令、影响与验证方法。只记录可复用的操作，不记录特定机器某次运行的结果。（[项目总纲](../../AGENTS.md)）

## 运行条件

以下命令从仓库根目录执行。服务分工见[系统架构](../../docs/ARCHITECTURE.md)，连接方式与接口字段见[桥接手册](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md)。

- [管理脚本](jarvis.sh) 使用 macOS 用户会话中的 `launchctl` 和已安装依赖的 `$HOME/Library/Caches/jarvis-build/p1/venv/bin/python`。脚本不负责创建环境或安装开机自启项。
- [Codex 会话适配](codex_hub.py) 需要已登录的本机共享控制服务。默认套接字为 `~/.codex/app-server-control/app-server-control.sock`。日常对话使用持久的「Jarvis · 眼镜主控」会话。局域网、USB 转发和远程网络地址应指向同一台 Mac。
- [服务入口](jarvisd.py) 默认监听端口 `18768`。自定义端口时检查服务、手机、工具请求和 USB 转发是否一致。

## 操作及影响

| 命令 | 行为 |
| --- | --- |
| `server/jarvis/jarvis.sh status` | 查看进程和候选连接地址。脚本会输出令牌及含令牌的手表链接。使用下方过滤命令查看状态。 |
| `server/jarvis/jarvis.sh start` | 加载或创建令牌，配置本仓库钩子，更新 [Jarvis 工具注册](register_mcp.py) 并确保主会话存在，必要时启动后台任务。连接 USB 手机时尝试建立端口反向转发。 |
| `server/jarvis/jarvis.sh stop` | 移除后台任务，尝试清理 USB 反向转发。 |
| `server/jarvis/jarvis.sh restart` | 先停止再启动，会中断连接并重新注册工具。 |
| `server/jarvis/jarvis.sh logs` | 跟踪本机服务日志。对外提供排查信息前先脱敏。 |

启动和重启会运行 `register_mcp.py`，重新注册包括 `codex_orchestrator` 在内的工具，更新本机 Codex 的全局审批与沙箱配置，并尝试结束已有的相关工具进程。启动、重启和状态命令都可能输出凭据，避免原样展示或收集输出。注册清单用于核对运行环境。它不能证明相关操作已获用户确认，也不要求 Jarvis 管理其他 Agent。职责见[操作与确认](../../docs/SPEC.md#操作与确认)。

## 验证与重新加载

1. 按[开发指南](../../CONTRIBUTING.md)运行 Mac 测试。独立测试进程不会更新常驻进程。
2. 修改 `server/jarvis/*.py` 后，要使常驻服务加载新代码，必须执行 `server/jarvis/jarvis.sh restart`。重启前查看状态与当前轮次，避免打断正在进行的对话。
3. 比对重启前后的进程号。等待启动完成，再检查健康接口的 `ok` 和 `phase`。脚本退出并不保证服务已经就绪。

```sh
server/jarvis/jarvis.sh status | grep -E 'PID|LastExitStatus|is not running|Jarvis Hub'
curl --fail --silent --show-error --max-time 5 "http://127.0.0.1:${JARVIS_PORT:-18768}/api/v1/health"
```

健康接口只说明服务可响应。排查时分别检查手机桥接是否在线、眼镜是否可用、主对话是否已绑定。验证[断网与换网](../../docs/SPEC.md#设备与连接)时，区分网络恢复补交与重戴后旧回答重播。服务重启会清空进程内去重记录，不能仅凭连接恢复认定问题只提交了一次。若仍异常，按[故障排查表](../../docs/sdk/08-pitfalls-and-troubleshooting.md)区分服务未启动、手机不可达和主会话不可用。
