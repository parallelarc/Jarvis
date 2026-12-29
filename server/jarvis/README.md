# Jarvis 的 Mac 服务

> **本文维护规则（Agent）**　运行依赖、启动方式或服务行为变化时，对照[安装入口](jarvis.sh)、[服务管理](manage.py)、[主机登记](hosts.py)、[迁移工具](migration.py)和[服务入口](jarvisd.py)更新步骤及验证边界。只记录可复用的操作，不记录特定机器的配置或运行结果。（[项目总纲](../../AGENTS.md)）

## 运行条件

用日常登录 Mac 的用户操作。安装需要 Git 和 Python 3，macOS 命令行工具可提供这两项。首次下载依赖需要联网。启动前请登录本机 Codex，默认使用 `~/.codex/app-server-control/app-server-control.sock`。远程使用时在手机和这台 Mac 上登录同一 Tailscale 网络。

### 新电脑一行安装

Jarvis 使用私有仓库。先用有访问权限的账号登录 GitHub CLI（`gh auth login`）。从 GitHub 安装时，以下命令读取 `main` 的[安装脚本](../../install.sh)，下载代码并注册当前用户的 `jarvis` 命令。请先核对脚本来源。

```sh
gh api repos/parallelarc/Jarvis/contents/install.sh -H 'Accept: application/vnd.github.raw+json' | bash
```

如果已经为 GitHub API 配置了可供 curl 使用的 netrc 认证，而且 Git 可以读取此私有仓库，也可以使用下列命令。不要把访问令牌粘贴到命令或网址中。

```sh
curl -fsS --netrc -H 'Accept: application/vnd.github.raw+json' https://api.github.com/repos/parallelarc/Jarvis/contents/install.sh | bash
```

默认使用 `~/Library/Application Support/JarvisServer/source`。再次运行会复用已有的同仓库同分支目录，保留本地改动，不自动拉取更新。已有本地代码时直接从仓库根目录执行 `./install.sh`。请保留该目录，命令、后台服务和眼镜 MCP 都会引用它。

| 使用目的 | 本地入口 | 上述管道末尾使用 |
| --- | --- | --- |
| 迁移到 Mac mini 或仅准备环境 | `./install.sh` | `bash` |
| 已登记，准备环境后手动上线 | `./install.sh --start` | `bash -s -- --start` |
| 已有环境，只补注册命令 | `./install.sh --cli-only` | `bash -s -- --cli-only` |

**默认安装完成后不启动服务。** 请先[登记主机](#主机登记与手动上线)，然后执行 `jarvis start`，用 `jarvis doctor` 和 `jarvis addresses` 检查连接。[换机](#迁移到另一台-mac)无需复制 Codex 会话。需要带走语音偏好或媒体时，请在目标机首次启动前恢复资料。

### 命令和 Python 环境

[命令注册器](register_cli.py)写入 `~/.local/bin/jarvis`，可在任意目录使用。同一份代码可重复安装，遇到其他同名命令、不同目录的旧入口或链接时停止并保留原文件。用 `command -v jarvis` 确认终端实际执行的命令。移动仓库前先核对并移除由该仓库创建的入口，再从新目录安装。

如果 `~/.local/bin` 尚未加入 PATH，安装会在 zsh 的 `.zshrc` 或 Bash 登录配置中追加一次路径设置，已有内容保持不变。遇到配置文件为软链接、不可写或其他 shell 时会给出手动设置提示。新开终端即可加载已写入的配置。当前窗口可用 `~/.local/bin/jarvis` 或执行 `export PATH="$PATH:$HOME/.local/bin"`。

安装优先使用 uv 或带有 venv 和 pip 的 Python 3.12。两者都没有时，通过 Python 3 在用户目录准备独立的 uv。按[依赖锁定清单](requirements.txt)在 `~/Library/Application Support/JarvisServer/venvs` 建立环境，验证包兼容性和导入。新清单使用独立目录。旧开发机未安装新环境时可以继续使用原有缓存环境。无须在服务器上安装 Android SDK 或构建 APK。

## 主机登记与手动上线

**只在一台固定 Mac 上初始化一次。** 推荐使用 Mac mini。其他 Mac 加入同一份登记。以下名称都是示例，请使用自选别名，不填设备序列号。

1. 在 Mac mini 上执行 `jarvis hosts init mini`。这会在本机建立登记中心并登记本机，不启动桥接。
2. 在其他 Mac 上执行 `jarvis hosts join mini laptop`。第一个参数是能免交互登录登记机同一用户的 SSH 别名，第二个是这台 Mac 的唯一名称。使用前确认已验证 SSH 主机密钥，且该用户的 `~/.local/bin/jarvis` 可执行。只使用 Mac mini 时无需 SSH。
3. 执行 `jarvis hosts` 查看主机列表和本机角色。在要用的 Mac 上执行 `jarvis start`，用 `jarvis status` 核实连接。

**从旧版升级。** 已有登记中心时，在桥接空闲后执行 `jarvis stop`，先更新登记机，再更新其余主机。登记中心沿用已有身份，后续写入时清除旧的共享会话摘要。尚未支持主机登记的旧服务无法参与交接，切换前须在空闲时执行 `jarvis disable` 停止旧版并移除已有登录项。未注册命令时在仓库根目录用 `server/jarvis/jarvis.sh disable`。不要在每台 Mac 各建一份登记中心，不同中心之间没有互斥。

**接管。** 手动上线前检查本机 Codex 登录状态和本机已绑定的主对话。若已有主机，新机等待旧机退出。旧机有任务、录音、传输或待确认操作时拒绝交接，空闲后手动重试。旧机下线仅停止 Jarvis，不退出 Codex，也不关闭其他对话。若新机接管后启动失败，先用 `jarvis hosts` 核查，再在可用的机器手动启动。手机地址与凭据仍需切到对应主机。

**网络中断。** 登记中心使用固定 Mac 上的 SQLite 文件，本机直接访问，其他 Mac 经 SSH 调用，无额外监听端口。登记机需保持唤醒并可访问，即使它没有运行桥接。上线资格有效期 30 秒，服务通常每 4 秒续期，按本地时间提前 3 秒停止接收。新机只有在旧机交还资格或过期后才能获得资格。未手动发起上线时不会选出下一个主机。联系不到登记中心时，不能重新上线或向 Codex 提交新语音。断网不会撤销已送达 Codex 的任务，无法确认执行结果时请先核实，避免重复发令。

**身份与数据。** `~/Library/Application Support/JarvisServer` 下的 `host.json`、`session.json` 和登记机的 `registry.sqlite3` 只供本机使用。不要复制、同步或重置这些文件，不要把它们放入归档。登记中心记录别名、主机身份校验信息、上线资格和语音请求去重摘要，不收集 Codex 会话标识、原声、对话正文或 Codex 凭据。只允许可信用户登录登记机。登记文件丢失时应先让所有桥接下线并核实原数据。

首次上线创建本机令牌，按需注册[眼镜工具](../../docs/MCP.md)。每台 Mac 只使用本机的 `master_thread.json` 绑定主对话。没有绑定时新建对话，不按标题查找同名会话。如果本机绑定损坏、对话已归档或无法读取，Jarvis 会拒绝启动。请检查本机数据和 Codex 访问权限。

在手机「我的 → Jarvis 语音助手」填写这台 Mac 的地址并测试连接。局域网、Tailscale 和 USB 地址都要指向同一台 Mac。令牌只填在单独的凭据栏。可用地址与认证条件见[桥接手册](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点)。

## 操作及影响

下表的命令都接在 `jarvis` 后面。也可在本地仓库运行 `server/jarvis/jarvis.sh` 加相同参数。

| 命令 | 行为 |
| --- | --- |
| `install`、`install --prepare` | 安装并检查 Python 环境，注册全局命令。不会启动桥接、创建绑定、修改 Codex 配置或安装登录项。 |
| `hosts` | 查看当前主机和备用机。初次配置见[主机登记](#主机登记与手动上线)。 |
| `start`、`promote` | 手动申请接管，已在本机运行时只检查服务。 |
| `status` | 查看本机角色、服务响应和主对话绑定，显示手机和眼镜最近的连接状态。 |
| `doctor` | 另查 Python 依赖、Codex 登录和本机主对话可读性、MCP 配置、Tailscale 和可选转写模型。核心检查失败时返回非零。不会开启麦克风或进行试播。 |
| `addresses` | 在本机显示候选地址。请勿公开设备地址或令牌。 |
| `restart` | 空闲时重新加载代码，手机会短暂断开。无法确认旧服务空闲时保留现状。 |
| `stop`、`demote` | 停止本机桥接并交还上线资格，保留主机身份。 |
| `disable` | 停止任务并移除 Jarvis 管理的登录项，保留对话、归档、凭据和 Python 环境。 |
| `logs` | 跟踪本机服务日志，分享前先脱敏。新服务写到 `~/Library/Logs/Jarvis`。 |
| `test`、`tools` | 分别运行[服务回归测试](../../CONTRIBUTING.md#2-构建与测试)和[本地工具检查](../../docs/MCP.md#如何核对)。 |

**仅手动启动。** 临时任务配置位于 `~/Library/Application Support/JarvisServer/session.plist`，由启动命令显式加载和运行。不会在登录、开机、进程异常退出或重连时自动启动。重启 Mac 后需登录、解锁并执行 `jarvis start`。主机需保持通电、唤醒且网络可用。手机在网络切换后仍按[连接就绪规则](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#连接就绪与熄屏)重连。

**连接参数。** 默认端口为 `18768`。使用自定义 `JARVIS_PORT`、`JARVIS_APP_SUPPORT`、`JARVIS_SECRETS_DIR`、`JARVIS_MODELS_HOME` 或 `JARVIS_CODEX_SOCK` 时，在每次管理操作中使用相同环境，目录和套接字用绝对路径。安装时会把这些非秘密参数传给后台进程。服务使用本机令牌文件，默认位于仓库的 `secrets/jarvis.token`。请勿把令牌值写进命令行、登录项或备份。

连接 USB 调试手机时，管理命令会尝试维护本端口的反向转发。用 `JARVIS_SKIP_USB_REVERSE=1 jarvis restart` 可跳过本次转发操作。已有转发需另行核对。服务启动后支持[镜片联网验证](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)，实际站点响应、手机回执和眼镜联网结果应分别检查。

## 迁移到另一台 Mac

**每台 Mac 保留独立的主对话。** Mac mini 使用自己的 Codex 主对话，切回 MacBook 后继续 MacBook 上的对话。无需复制 `master_thread.json`、Codex 数据目录或旧项目路径。需要访问的项目请另行准备。

1. 在目标机[安装](#新电脑一行安装)，登录本机 Codex。远程使用时让手机和目标机加入同一 Tailscale 网络。
2. 按[主机登记说明](#主机登记与手动上线)登记。首次把 Mac mini 设为固定登记机时，在 Mac mini 执行一次 `jarvis hosts init mini`。已有登记中心时加入该中心。
3. 如果旧机还在运行未登记的桥接，先在旧机空闲时执行 `jarvis disable`。已登记到同一中心的桥接可直接交接。若要保留语音偏好或媒体，先完成下方的[可选资料迁移](#可选资料迁移)。
4. 在目标机执行以下命令，确认只有它显示为主机。

```sh
jarvis start
jarvis hosts
jarvis doctor
jarvis addresses
```

在手机「我的 → Jarvis 语音助手 → Mac 服务地址」改用目标机地址，按需更新凭据。先做一次只读问答，再拔掉手机 USB、关闭 Wi-Fi，用移动网络和 Tailscale 复测。若登记中心在 Mac mini，可在 MacBook 断网后验证 Mac mini 能否独立使用。

**切回旧机。** 确认旧机已加入同一登记中心，在旧机执行 `jarvis start`，将手机切回对应地址和凭据。两台 Mac 的历史不会合并。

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

按[开发指南](../../CONTRIBUTING.md)运行独立测试。代码变更后在空闲时执行 `restart`，依赖清单变化则先执行 `install --prepare`。分别检查进程变化、`doctor`、手机重连和佩戴状态。`GET /api/v1/health` 仅证明 HTTP 能响应，不能单独确认主对话、手机和眼镜均可用。应用被系统保活也不代表佩戴者听到了声音。
