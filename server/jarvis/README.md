# Jarvis Connector 运行手册

> **本文维护规则（Agent）**　运行依赖、启动方式或服务行为变化时，对照[安装入口](jarvis.sh)、[服务管理](manage.py)、[更新与卸载](maintenance.py)、[终端界面](terminal.py)、[主机登记](hosts.py)、[迁移工具](migration.py)和[服务入口](jarvisd.py)更新步骤及验证边界。只记录可复用的操作，不记录特定机器的配置或运行结果。（[项目总纲](../../AGENTS.md)）

本手册介绍如何在 Mac 上安装、启动和维护 Jarvis Connector，以及[如何维护 Linux 云端桥接](#linux-云端桥接)。Jarvis App 和设备的名称见[项目术语](../../docs/SPEC.md#项目术语)。

终端界面可用 `JARVIS_LANG=zh` 或 `JARVIS_LANG=en` 指定语言。未指定时按 `LANGUAGE`、`LC_ALL`、`LC_MESSAGES`、`LANG` 依次取值。中文、C、POSIX 或未设置时显示中文，其他语言回退到英文。语言只影响 Jarvis 终端提示，协议字段、用户内容和手机语言保持原样。

## 运行条件

首次安装需要联网和仓库读取权限。Mac 使用日常登录账号，Linux 首次自动配置面向 Ubuntu 24.04、systemd 和有 sudo 权限的管理员。两端都支持 x86_64、ARM64。已有仓库时执行 `./install.sh --start`。首次的 Codex、Tailscale 登录和手机绑定按终端提示完成。保留已有账号和主对话。

[小爱音箱](../xiaoai/README.md)按需启用。Mac 服务启动时检测支持目录中的 `xiaoai/server.json`，存在时才启动 JavaScript 网关（需确保服务的 `PATH` 能找到 `node`）。未配对时不监听音箱端口，不改变眼镜的连接条件；网关异常时独立重试。

| 命令 | 行为 |
| --- | --- |
| `jarvis install` | 准备运行环境和工具执行器，离线时保持离线。 |
| `jarvis start` | 补齐依赖并启动。已在线也会检查，正常时不重复重启。 |
| `jarvis update` | 检查安装分支，准备依赖，在线时等待空闲再加载新版。相同提交也检查运行环境，离线时不接管。 |

[启动程序](bootstrap.sh)按平台验证 uv 下载包并自动准备 Python 3.12。[运行环境](runtime_setup.py)核对锁定的依赖版本和实际导入，残缺或升级时在新目录重建。自动获取经过 SHA-256 校验的同版本 Codex、`codex-code-mode-host` 和 `codex-exec-server`，版本固定在 0.180.0。Mac 优先复用匹配的桌面端组件，独立副本放在 Jarvis 的运行目录，不覆盖 PATH 上其他安装。正常运行时无需重复下载。

**[静默验收](mcp_check.py)** 先用本机临时目录和本地模拟响应运行一次 `functions.exec`，再在已上线的主对话检查 MCP 工具清单，调用 `glasses_status` 并解析回执。不会发起主对话轮次、拍照或播放语音。手机离线、眼镜暂不可用（包括折叠或未佩戴）、手机未回执和工具本身失败分开报告。前三种情况下桥接可以继续等待重连。离线安装或更新时只运行本地检查，真实 MCP 验收在上线时进行。

### 新电脑一行安装

已有代码时不需要另装 Python、uv 或 Codex CLI。也可以在有 Git 和已登录 GitHub CLI 的终端确认[安装脚本](../../install.sh)来源后，执行以下命令。管道读取远端分支，未合入的改动请用对应的本地工作区。

```sh
gh api repos/parallelarc/Jarvis/contents/install.sh -H 'Accept: application/vnd.github.raw+json' | bash -s -- --start
```

Mac 首次启动[自动登记和接管](#主机登记与手动上线)。在同一私人 Tailscale 账号下，Jarvis App 会自动连接在线的 Jarvis Connector。打开「我的 → Mac 连接」，在「当前 Mac」核对主机名和连接地址。以后只需 `jarvis start`。

已有本地代码时，在仓库根目录运行 `./install.sh --start`。如果只想安装，去掉本地命令的 `--start` 或把管道末尾换成 `| bash`。默认安装后 Jarvis Connector 保持离线。[换机](#迁移到另一台-mac)时若要迁移媒体，先安装并恢复资料，再手动上线。

<details>
<summary>其他安装方式与目录</summary>

公开仓库或已配置认证时，也可直接使用 `curl` 获取安装脚本。不要把访问令牌粘贴到命令或网址中。

```sh
curl -fsSL https://raw.githubusercontent.com/parallelarc/Jarvis/main/install.sh | bash -s -- --start
```

如需从私有 Fork 安装且已配置 netrc 认证，可使用：

```sh
curl -fsS --netrc -H 'Accept: application/vnd.github.raw+json' https://api.github.com/repos/parallelarc/Jarvis/contents/install.sh | bash -s -- --start
```

管道安装默认下载 `main` 到 `~/Library/Application Support/JarvisServer/source`。再次运行会复用已有的同仓库同分支目录，保留本地改动，不自动拉取更新。只补注册命令用 `./install.sh --cli-only` 或在管道末尾使用 `| bash -s -- --cli-only`。请保留安装目录，命令、后台服务和眼镜 MCP 都会引用它。

</details>

### 命令和 Python 环境

[命令注册器](register_cli.py)写入 `~/.local/bin/jarvis`，可在任意目录使用。同一份代码可重复安装，遇到其他同名命令、不同目录的旧入口或链接时停止并保留原文件。用 `command -v jarvis` 确认终端实际执行的命令。移动仓库前先核对并移除由该仓库创建的入口，再从新目录安装。

如果 `~/.local/bin` 尚未加入 PATH，安装会在 zsh 的 `.zshrc` 或 Bash 登录配置中追加一次路径设置，已有内容保持不变。遇到配置文件为软链接、不可写或其他 shell 时会给出手动设置提示。新开终端即可加载已写入的配置。当前窗口可用 `~/.local/bin/jarvis` 或执行 `export PATH="$PATH:$HOME/.local/bin"`。

Mac 的 [Python 依赖清单](requirements.txt)对应 `~/Library/Application Support/JarvisServer/venvs` 下的独立目录。启动会尝试连接本地共享 Codex 控制服务，默认使用 `~/.codex/app-server-control/app-server-control.sock`。私有软件包和缓存保存在 JarvisServer 下。

## 主机登记与手动上线

在要使用的 Mac 上执行 `jarvis start`。第一次启动自动完成本机登记，无需选角色、填别名或配置 SSH。以后换机也只需在目标 Mac 上执行同一条命令。重复执行会检查其他主机并显示本机地址，已运行的本机桥接不会重启。

**Mac mini 和 MacBook 轮流用。** 在两台 Mac 上更新 Jarvis Connector 并登录同一 Tailscale 账号。在 Mac mini 上执行 `jarvis start` 后，MacBook 上的 Jarvis Connector 会下线。Mac mini 就绪后，终端提示「本机已接管 Jarvis，其他主机已下线」。切回来时在 MacBook 上执行同一命令。Jarvis App 默认在原连接断开后重新发现并连接新主机，无需改填 IP。

**只查看，不切换。** 在任一台 Mac 上执行 `jarvis status`。即使本机从未上线，也会按 Tailscale 设备名列出同一私人账号下当前可见的在线 Mac。看到「在线（远程）」表示那台 Mac 的 Jarvis 桥接已响应，无需在本机执行 `jarvis start`。多台同时响应时会逐台列出并提示冲突。手机、眼镜和主对话详情只显示本机结果。

远程查询使用本机配置的 HTTP 端口（默认 18768）。「未监听」表示该端口拒绝连接。「未确认」表示超时或未能验证响应。网络不可达、Tailscale 离线或各机端口不同都可能影响结果。采用自定义端口时，请在查询端使用相同的 `JARVIS_PORT`。旧版 SSH 组另列登记中心的上线许可。`jarvis hosts` 只查看登记记录。

**切换的影响。** 旧机立即停止接收新指令，录音、播报、传输和待确认的语音交互可能中断。Jarvis Connector 不退出 Codex，也不向旧机发送任务取消指令。对话和文件留在各自的 Mac 上。若启动失败，请检查本机提示和 `jarvis status`，必要时手动启动原机。

**连接条件。** [自动接管](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)要求本人名下的在线 Mac 能通过 Tailscale IPv4 互访 TCP 18769。无需开放公网端口。连接被拒绝表示没有接管监听，超时或未收到有效确认时停止本次启动。不运行 Tailscale 时，手机仍可直连独立部署的 Mac，但多台独立部署的 Mac 无法自动交接。旧版、离线、被网络策略隐藏的 Mac 无法自动交接，网络隔离时无法保证跨机互斥。恢复连接后在目标机再次执行 `jarvis start`。

**升级已有安装。** 先在其他 Mac 上停掉不支持自动接管的旧桥接，更新各机后再启动目标机。若有旧登录项，用 `jarvis disable` 清理。已有 SSH 登记的主机继续使用原登记中心，不会在连接失败时另建一份。

<details>
<summary>兼容已有 SSH 登记</summary>

已有多机登记的用户先更新固定 Mac，再更新其余主机。固定 Mac 须保持唤醒，能通过 SSH 免交互登录同一用户并执行 `~/.local/bin/jarvis`。显式配置仍支持 `jarvis hosts init main` 和 `jarvis hosts join mini laptop`。其中 `mini` 为已验证主机密钥的 SSH 别名，`laptop` 为本机别名。请勿使用设备序列号。

固定 Mac 上的 SQLite 事务协调交接。原机停止接收指令并退出后交还上线资格。资格有效期 30 秒，通常每 4 秒续期，按本地时间提前 3 秒停止接收。未续期的旧机不能自动恢复上线。

</details>

**身份与数据。** `~/Library/Application Support/JarvisServer` 下的 `host.json`、`session.json` 和登记机的 `registry.sqlite3` 只供本机使用。不要复制、同步或重置这些文件，不要把它们放入归档。登记中心记录别名、主机身份校验信息、上线资格和语音请求去重摘要，不收集 Codex 会话标识、原声、对话正文或 Codex 凭据。只允许可信用户登录登记机。登记文件丢失时应先让所有桥接下线并核实原数据。

首次上线创建本机令牌，按需注册[眼镜工具](../../docs/MCP.md)。每台 Mac 只使用本机的 `master_thread.json` 绑定主对话。没有绑定时新建对话，不按标题查找同名会话。如果本机绑定损坏、对话已归档或无法读取，Jarvis 会拒绝启动。请检查本机数据和 Codex 访问权限。

交互终端优先显示 Tailscale 地址，其次显示局域网地址。重定向输出时省略地址。同一私人 Tailscale 账号下，Jarvis App 自动查找默认端口上的在线 Jarvis Connector。局域网、USB 或自定义端口可在「Mac 连接 → 高级网络设置」填写直连地址和访问令牌。可用地址与认证条件见[桥接手册](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点)。

## Linux 云端桥接

在已部署的 Linux 主机上直接运行 `jarvis` 或 `jarvis status` 查看桥接版本、当前线路和眼镜上报。`jarvis doctor` 另查 Codex 登录、工具执行器、主对话绑定、IPv6 入口和隧道过滤。`jarvis --version` 显示当前运行版本。`jarvis start` 启用并启动桥接，`jarvis stop` 下线并取消开机启动，`jarvis restart` 在空闲时重启桥接。后两项在无法核实空闲状态时退出，不修改 Codex 登录或主对话。

[Linux 安装程序](install_linux.sh)首次创建服务账号、数据目录和 systemd 单元。网络入口默认只允许本机和选定的 Tailscale 手机访问。首次上线需在终端确认同账号下的手机。公网 IPv6 是可选配置。已有部署保留服务单元、过滤策略、配对和凭据。`./install.sh --cli-only` 仅在已有环境使用，用来更新[管理命令](linux_cli.py)及其配套脚本。管理入口位于 `/usr/local/bin/jarvis`，其依赖在 `/opt/jarvis/manager`，不单独拷贝 Python 文件。受信任的管理代码和桥接版本分别维护，`jarvis update` 不执行远端仓库提供的管理员脚本。

[Linux 入口](linux_bridge.py)由独立的 `jarvis` 用户运行。`jarvis-codex.service` 使用 ChatGPT 登录和私有 Unix 套接字，`jarvis-bridge.service` 负责手机连接。Mac 的启动脚本和多机接管机制不管理这两个服务。迁回 Mac 前先停用云端桥接并确认没有连接，避免两台主机同时在线。各端保留各自的主对话。

- **连接**　首次配对由 Tailscale 完成。`/etc/jarvis/phone.json` 中的 `id`、`ip` 分别绑定手机的稳定节点标识和隧道地址。只允许同一账号名下未共享、未加标签的已绑定 Android 设备访问隧道端口。公网只放行目标实例的 IPv6 TCP 18770，保留本机及隧道的 18768 端口限制。
- **凭据**　`/etc/jarvis/tls/` 中的 `address` 为本机公网 IPv6，`phone.pem` 的 SAN 须包含该地址，`phone.key` 只供服务账号读取。服务另行生成手机令牌，不下发本机管理令牌。地址变化或证书到期前更新这三项，在空闲时重载并通过同一台手机的 Tailscale 连接[同步配对信息](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点)。私钥、令牌和地址不得提交到仓库。
- **升级**　在 Linux 主机运行 `jarvis update`，从 Jarvis 仓库读取 `main`。新安装默认通过 HTTPS 或管理员的 GitHub CLI 读取，已有专用只读密钥时继续使用。后续更新只允许快进。管理命令单独安装，桥接升级不会覆盖它。
- **验收**　检查本机健康接口、IPv6 监听和 TLS 验证，核实公网无凭据请求被拒绝。在手机连接页核对实际路径。确认回退和切回都保持同一个主对话，并通过 `glasses_status` 检查手机及眼镜的实时回执。不要只依据 Tailscale 节点在线判断实际路径。

### Linux 更新配置与恢复

如使用独立只读密钥，在主机上创建仅 root 可访问的 `/etc/jarvis/update`（权限 0700）。在其中生成专用的 `id_ed25519`，私钥权限 0600，仅将公钥登记为 `parallelarc/Jarvis` 的只读 Deploy Key。在同目录的 `known_hosts` 写入已核验的 `github.com` SSH 主机公钥。仅在尚无 Git 缓存时用 root 创建并配置来源。

```sh
sudo git init --bare /etc/jarvis/update/source.git
sudo git --git-dir=/etc/jarvis/update/source.git remote add origin git@github.com:parallelarc/Jarvis.git
```

`jarvis update` 通过本机 sudo 运行。命令只提取桥接目录和测试所需的 Git 钩子，在 systemd 临时用户、独立网络和临时目录中检查 `/opt/jarvis/venv` 的依赖版本，运行 Linux 桥接、管理命令、IPv6、对话、媒体和镜片联网测试。依赖不符时自动构建并验证新环境，失败保留原版本。获取、测试或等待期间可按 Ctrl+C 取消。

在线时等问答、播报、待确认问题和后台任务结束，再切换 `/opt/jarvis/current`、同步 `/etc/jarvis/jarvis.env` 版本并重启 `jarvis-bridge`。命令核对实际运行版本和原主对话，失败时恢复原目录与配置并验证旧服务。若提示回滚未能验证，检查 `systemctl status jarvis-bridge`、版本配置和 `/opt/jarvis/releases/` 中保留的旧版。原本离线或等待中下线时只更新文件，下次 `jarvis start` 生效。凭据、历史与绑定保留在 `/var/lib/jarvis`。

## IPv6 加密直连

单台 Mac 可以通过 IPv6 与手机通信，无需手机登录 Tailscale。此入口默认关闭，和原有 IPv4 服务共用同一个主对话。它只负责手机连接，多台 Mac 间的自动接管仍需满足[接管条件](#主机登记与手动上线)。

1. 确认 Mac 有手机可达的 IPv6 地址。公网使用时，把域名的 AAAA 记录指向 Mac 的公网 IPv6，准备与域名匹配且手机信任的完整 PEM 证书链和私钥。也可直接指定本机 IPv6 地址，证书须包含该 IP。运行 Jarvis 的用户须能读取密钥，服务启动时无法交互输入密钥口令。
2. 将示例域名和文件换成自己的配置。域名模式监听本机所有 IPv6 接口，指定 IP 时只绑定该地址。命令不会修改路由器或防火墙。如需放行，只为手机入口设置 IPv6 TCP 端口，默认 `18770`，不要把 `18768` 或 `18769` 暴露到公网。

   ```sh
   jarvis ipv6 enable --host mac.example.org --port 18770 \
     --cert "$HOME/.jarvis-tls/fullchain.pem" --key "$HOME/.jarvis-tls/privkey.pem"
   jarvis restart
   jarvis ipv6 status
   ```

3. 上例适用于已上线的 Mac。未上线时用 `jarvis start` 代替 `restart`。核对 `jarvis ipv6 status` 中的实际监听状态，启动成功仍需从手机验证可达性。证书更新后在空闲时重启服务。
4. 进入手机「我的 → Mac 连接 → 高级网络设置」。填写 `https://mac.example.org:18770`，或填写带方括号的地址，如 `https://[2001:db8::1]:18770`。已通过其他路径连接该 Mac 时，可点「IPv6」填入地址。核对地址后，单独填写本机的 `jarvis.token`，选择「自动」或「仅 IPv6」。令牌保存在[本机凭据目录](runtime_paths.py)，新装托管版通常是 `~/Library/Application Support/JarvisServer/secrets/`，源码安装默认在仓库的 `secrets/`。请用可信渠道传递，勿粘贴到网址、聊天或日志。
5. 确认「当前 Mac」显示目标主机名和「IPv6 加密直连」，点「测试连接」，再试语音和媒体。「自动」模式直连失败会显示已回退到 Tailscale。「仅 IPv6」失败时提示并重试，不切换线路。核对[排查表](../../docs/sdk/08-pitfalls-and-troubleshooting.md)。

手动配置的主机可选择「发现优先」恢复原有发现顺序。要彻底停止使用直连，清空直连地址，在 Mac 上执行 `jarvis ipv6 disable` 并在空闲时重启服务，撤销相应的防火墙放行。证书和私钥由使用者管理，关闭监听不会删除它们。

## 操作及影响

下表适用于 Mac。Linux 命令见[云端桥接](#linux-云端桥接)。

| 常用命令 | 用途 |
| --- | --- |
| `jarvis start` | 本机上线，其他主机下线 |
| `jarvis stop` | 下线并保留本机数据 |
| `jarvis status` 或 `jarvis` | 查看哪台 Mac 的桥接在线，以及本机设备状态 |
| `jarvis update` | [升级到最新版](#更新与卸载)，在线时等空闲后自动重启，离线时保持离线 |
| `jarvis uninstall` | [卸载](#更新与卸载)，选择是否保留本机数据 |

<details>
<summary>维护与排查命令（jarvis help --all）</summary>

下表的命令都接在 `jarvis` 后面。也可在本地仓库运行 `server/jarvis/jarvis.sh` 加相同参数。

| 命令 | 行为 |
| --- | --- |
| `install`、`install --prepare` | 安装并检查 Python 环境，注册全局命令。不会启动桥接、创建绑定、修改 Codex 配置或安装登录项。 |
| `hosts` | 查看本机登记记录和已有 SSH 组的成员。独立安装的其他 Mac 由 Tailscale 发现。 |
| `start`、`promote` | 手动申请接管并显示手机连接地址。 |
| `status` | 只读查询同账号 Mac 的桥接，核实本机主对话绑定，显示本机手机和眼镜连接状态。 |
| `doctor` | 另查 Python 依赖、Codex 登录和本机主对话可读性、MCP 配置和可选转写模型。使用与自动接管相同的命令核对 [Tailscale 状态](../../docs/sdk/08-pitfalls-and-troubleshooting.md)。核心检查失败时返回非零。不会开启麦克风或进行试播。 |
| `ipv6 status`、`ipv6 enable`、`ipv6 disable` | [检查或配置 IPv6 加密直连](#ipv6-加密直连)，设置在下次启动时生效。 |
| `addresses` | 在本机显示候选地址。请勿公开设备地址或令牌。 |
| `restart` | 空闲时重新加载代码，手机会短暂断开。无法确认旧服务空闲时保留现状。 |
| `stop`、`demote` | 停止本机桥接并交还上线资格，保留主机身份。 |
| `disable` | 停止任务并移除 Jarvis 管理的登录项，保留对话、归档、凭据和 Python 环境。 |
| `logs` | 跟踪本机服务日志，分享前先脱敏。新服务写到 `~/Library/Logs/Jarvis`。 |
| `test`、`tools` | 分别运行[服务回归测试](#验证与重新加载)和[本地工具检查](../../docs/MCP.md#如何核对)。 |

</details>

**仅手动启动。** 临时任务配置位于 `~/Library/Application Support/JarvisServer/session.plist`，由启动命令显式加载和运行。不会在登录、开机、进程异常退出或重连时自动启动。重启 Mac 后需登录、解锁并执行 `jarvis start`。主机需保持通电、唤醒且网络可用。手机在网络切换后仍按[连接就绪规则](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#连接就绪与熄屏)重连。

**连接参数。** 默认端口为 `18768`。使用自定义 `JARVIS_PORT`、`JARVIS_APP_SUPPORT`、`JARVIS_SECRETS_DIR`、`JARVIS_MODELS_HOME` 或 `JARVIS_CODEX_SOCK` 时，在每次管理操作中使用相同环境，目录和套接字用绝对路径。安装时会把这些非秘密参数传给后台进程。管道新安装的令牌位于 `~/Library/Application Support/JarvisServer/secrets/jarvis.token`。本地仓库安装使用仓库内的 `secrets/jarvis.token`。已有安装继续沿用原文件。请勿把令牌值写进命令行、登录项或备份。

连接 USB 调试手机时，管理命令会尝试维护本端口的反向转发。用 `JARVIS_SKIP_USB_REVERSE=1 jarvis restart` 可跳过本次转发操作。已有转发需另行核对。服务启动后支持[镜片联网验证](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)，实际站点响应、手机回执和眼镜联网结果应分别检查。

## 更新与卸载

**更新**　执行 `jarvis update`。管道安装会跟随安装分支，默认是 `main`。开发仓库只在 `main` 上更新。需要能访问配置的上游仓库。更新会核对仓库来源、工作区和提交历史，在临时目录检查新版代码和依赖，再快进到已检查的提交。遇到本地改动、分叉或依赖校验失败时保留原代码。没有 Git 记录的安装包需用新版安装包更新。

**新版何时生效。** 在线时，命令会在前台等问答、播报、传输、待确认操作和 Codex 主对话都空闲，再重启本机桥接。手机会短暂断开并自动重连。命令会核对服务就绪状态和实际加载的提交。已经运行最新版时跳过重启。原本离线、等待期间被停止或已由另一台 Mac 接管时，更新不会主动上线。离线时下次 `jarvis start` 加载新版。

**取消和重试。** 等待空闲时可按 Ctrl+C，已更新的代码保留，原桥接继续运行。再次执行 `jarvis update` 可以继续加载。服务状态或 Codex 空闲情况无法核实时，先用 `jarvis doctor` 检查。新版上线验收失败时，若本轮快进前的提交与原进程相符且工作区仍干净，会恢复旧提交和旧环境。无法安全回退时保留用户改动，提示检查。

**从旧命令升级。** 若首次更新后仍提示手动重启，说明本轮由旧命令执行。再执行一次 `jarvis update`，新版命令可识别旧进程并等待空闲后加载。已有 SSH 登记时请先更新固定主机。若管道安装的旧命令尚不支持 `update`，在有仓库访问权限的终端一次性运行 `git -C "$HOME/Library/Application Support/JarvisServer/source" pull --ff-only --no-tags`，再用 `jarvis install` 检查依赖。

**卸载**　执行 `jarvis uninstall`，选择后回车。按 q 取消。桥接有任务、待确认操作或无法确认运行状态时会停止卸载。卸载会停止本机桥接，移除对应的工具注册、命令、安装器追加的 PATH 配置及专用 Python 环境。管道安装的干净源码副本会一并移除。用户开发仓库、含本地内容的副本、Codex 登录和对话始终保留。

| 选择 | 结果 |
| --- | --- |
| 1 保留数据（默认） | 保留主机登记、令牌、主对话绑定、语音偏好、日志及媒体归档。同一安装方式重装后可继续使用。 |
| 2 删除本机数据 | 输入 `DELETE` 后删除上述默认位置的 Jarvis 数据。重装后需重新登记主机、绑定新对话并按需更新手机凭据。 |

手动安装的模型、备份、自定义资料目录和无法确认归属的文件保留。卸载不会重启 Codex，已打开的客户端可能需要刷新工具列表。无交互终端时须显式使用 `jarvis uninstall --keep-data`。仅在确认永久清理默认数据时使用 `jarvis uninstall --purge --yes`。

**已有 SSH 登记的多台 Mac**　固定主机下线后仍负责登记。另一台 Mac 在线时禁止卸载固定主机。保留数据卸载后，其他 Mac 需等固定主机重装才可上线。要永久清理整组，先在各加入方删除本机数据以退出登记，再清理固定主机。退出时需要能通过 SSH 连接已更新的固定主机。

## 迁移到另一台 Mac

**每台 Mac 保留独立的主对话。** Mac mini 使用自己的 Codex 主对话，切回 MacBook 后继续 MacBook 上的对话。无需复制 `master_thread.json`、Codex 数据目录或旧项目路径。需要访问的项目请另行准备。

1. 登录目标机 Codex。使用自动发现时让手机和目标机加入同一 Tailscale 网络。使用 IPv6 直连时请为目标机单独配置[证书和地址](#ipv6-加密直连)。若要保留语音偏好或媒体，先看[可选资料迁移](#可选资料迁移)。
2. **仅旧版未登记的桥接需要手动停用。** 在旧机空闲时执行 `jarvis disable`。未注册命令时在仓库根目录用 `server/jarvis/jarvis.sh disable`。同一中心的主机会自动交接。
3. 在目标机[一行安装并启动](#新电脑一行安装)，已安装时直接运行 `jarvis start`。[自动接管](#主机登记与手动上线)完成后核对终端提示。

在 Jarvis App 的「我的 → Mac 连接」中核对「当前 Mac」的主机名和地址，确认已通过 Tailscale 自动连接目标机。先做一次只读问答，再拔掉手机 USB、关闭 Wi-Fi，用移动网络和 Tailscale 复测。若登记中心在 Mac mini，可在 MacBook 断网后验证 Mac mini 能否独立使用。

**切回旧机。** 使用 SSH 登记时，先确认旧机已加入同一登记中心。在旧机执行 `jarvis start`，Jarvis App 会自动重新连接旧机。非 Tailscale 环境可在「高级网络设置」切回旧机的地址和凭据。两台 Mac 的历史不会合并。

### 可选资料迁移

使用更新后的工具。旧机空闲时停止桥接，在仓库外的新目录或空目录备份。已停用旧服务时跳过第一条命令。

```sh
jarvis stop
jarvis backup "$HOME/JarvisTransfer/snapshot"
jarvis verify "$HOME/JarvisTransfer/snapshot"
```

备份仅包含语音偏好及 `audio_cache`、`photos`、`assets` 中的[归档数据](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)。每个文件记录大小和 SHA-256，发现链接、未完成传输或异常格式会停止。**备份可能含私人原声、转写、回答和照片等资料，文件校验不能代替加密。** 请使用加密存储和私有通道传输整个目录，核对来源并在验收后妥善处置临时副本。

将备份复制到目标机相同的相对位置，在目标机首次启动前执行以下命令。

```sh
jarvis verify "$HOME/JarvisTransfer/snapshot"
jarvis restore "$HOME/JarvisTransfer/snapshot"
```

目标目录必须为空或尚未创建。恢复工具会校验备份，在目标目录旁暂存并复核文件，然后整体移入目标目录。旧备份中的主对话绑定仅参与文件校验，恢复时跳过。手机历史来自当前 Mac 的 Codex 主对话，复制媒体不会重建旧会话。恢复完成后按上方步骤启动。

归档默认位于 `~/Library/Application Support/Jarvis`。旧版语音偏好从模型目录的上一级读取。本机令牌、登录凭据、设备密钥、模型、项目代码和其他独立服务配置不随备份迁移。离线转写需另行准备识别模型，默认模型目录为 `~/Library/Caches/jarvis-build/p1/models`。视频检查可使用 `ffprobe`，解码使用 `ffmpeg` 或系统 `afconvert`。可选 MLX 合成及权重不在基础安装内。

## 验证与重新加载

首次在开发机准备环境时，从仓库根目录执行 `./install.sh`，它会[注册当前用户的命令](#命令和-python-环境)。日常回归执行 `server/jarvis/jarvis.sh test`，使用当前检出的代码独立运行，无需启动桥接。

依赖变化时，在 macOS 的 `server/jarvis` 目录核对[直接依赖](requirements.in)，执行 `uv pip compile --python 3.12 --no-header --no-annotate --no-emit-index-url requirements.in -o requirements.txt` 刷新[锁定清单](requirements.txt)，再验证新环境的安装和完整回归。

按[交付约定](../../AGENTS.md#协作与交付)在目标主机执行，先用 `jarvis status` 和 `jarvis doctor` 确认在线主机、主对话与连接，记录原运行版本。按代码所在位置选择加载方式。

- 安装分支已包含目标提交时，用 [`jarvis update`](#更新与卸载) 等待空闲并加载。直接使用开发仓库时，核实工作区和提交，依赖变化先执行 `jarvis install --prepare`，空闲后执行 `jarvis restart`。
- 未合入的版本通过已验证的 SSH 连接传输已测试的提交，在目标机独立检出并复测。保留原安装分支、命令入口、数据和凭据目录。按原环境设置绝对路径 `JARVIS_SECRETS_DIR`，从独立检出调用[更新流程](manage.py)的内部入口 `server/jarvis/jarvis.sh _apply_update "$pid" "$revision"`。`pid` 为核实过的原服务进程号，`revision` 为完整提交号。它会复核进程、主对话空闲和接管状态。服务已下线或易主时停止，不执行 `start` 抢回。
- 核对 `~/Library/Application Support/JarvisServer/session.json` 的 `revision` 字段、手机重连和改动路径。用 MCP 所在目录的 `server/jarvis/jarvis.sh doctor` 核实主对话和工具注册。独立检出与安装目录不同时，诊断会检查各自的脚本路径。若 MCP 代码和依赖均未变化，沿用原安装目录的[工具注册](register_mcp.py)，复核 `jarvis doctor`。仅检查 HTTP 健康接口无法验证问答、手机和眼镜。
- 独立版本生效期间保留其目录。原命令的下一次 `restart` 或 `update` 会回到安装分支，合入后用 `jarvis update` 核对正式版本。加载失败时按[重试步骤](#更新与卸载)恢复已验证的版本。确认服务和 MCP 均不再使用旧目录后清理。
