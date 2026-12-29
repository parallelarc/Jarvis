# Jarvis 的 Mac 服务

> **本文维护规则（Agent）**　运行依赖、启动方式或服务行为变化时，对照[安装入口](jarvis.sh)、[服务管理](manage.py)、[迁移工具](migration.py)和[服务入口](jarvisd.py)更新步骤及验证边界。只记录可复用的操作，不记录特定机器的配置或运行结果。（[项目总纲](../../AGENTS.md)）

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
| 全新使用，安装并启动服务 | `./install.sh --start` | `bash -s -- --start` |
| 已有环境，只补注册命令 | `./install.sh --cli-only` | `bash -s -- --cli-only` |

**默认安装完成后不启动服务。** 换机时先按[迁移流程](#迁移到另一台-mac)检查原主对话。首次使用且没有要迁入的历史时执行 `jarvis install` 启动，然后用 `jarvis doctor` 和 `jarvis addresses` 检查连接。

### 命令和 Python 环境

[命令注册器](register_cli.py)写入 `~/.local/bin/jarvis`，可在任意目录使用。同一份代码可重复安装，遇到其他同名命令、不同目录的旧入口或链接时停止并保留原文件。用 `command -v jarvis` 确认终端实际执行的命令。移动仓库前先核对并移除由该仓库创建的入口，再从新目录安装。

如果 `~/.local/bin` 尚未加入 PATH，安装会在 zsh 的 `.zshrc` 或 Bash 登录配置中追加一次路径设置，已有内容保持不变。遇到配置文件为软链接、不可写或其他 shell 时会给出手动设置提示。新开终端即可加载已写入的配置。当前窗口可用 `~/.local/bin/jarvis` 或执行 `export PATH="$PATH:$HOME/.local/bin"`。

安装优先使用 uv 或带有 venv 和 pip 的 Python 3.12。两者都没有时，通过 Python 3 在用户目录准备独立的 uv。按[依赖锁定清单](requirements.txt)在 `~/Library/Application Support/JarvisServer/venvs` 建立环境，验证包兼容性和导入。新清单使用独立目录。旧开发机未安装新环境时可以继续使用原有缓存环境。无须在服务器上安装 Android SDK 或构建 APK。

`jarvis install` 会启用当前用户的登录项并立即启动服务。首次启动创建本机令牌，按需注册[眼镜工具](../../docs/MCP.md)，恢复或初始化唯一主对话。已保存的绑定损坏、已归档或无法读取时，先恢复原绑定或解决 Codex 访问问题。工具不会自动换到同名对话。

在手机「我的 → Jarvis 语音助手」填写这台 Mac 的地址并测试连接。局域网、Tailscale 和 USB 地址都要指向同一台 Mac。令牌只填在单独的凭据栏。可用地址与认证条件见[桥接手册](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点)。

## 操作及影响

下表的命令都接在 `jarvis` 后面。也可在本地仓库运行 `server/jarvis/jarvis.sh` 加相同参数。

| 命令 | 行为 |
| --- | --- |
| `install --prepare` | 安装并检查 Python 环境，注册全局命令。不会启动桥接、创建绑定、修改 Codex 配置或安装登录项。 |
| `install` | 准备环境，注册全局命令，安装登录项并启动服务。已有运行实例时，先检查 Codex、主对话和服务空闲状态。 |
| `start` | 启动或检查现有服务。未安装登录项时只在当前登录期间运行。 |
| `status` | 检查登录项、服务响应和主对话绑定是否一致，显示手机和眼镜最近的连接状态。 |
| `doctor` | 另查 Python 依赖、Codex 登录和原对话可读性、MCP 配置、Tailscale 和可选转写模型。核心检查失败时返回非零。不会开启麦克风或进行试播。 |
| `addresses` | 在本机显示候选地址。请勿公开设备地址或令牌。 |
| `restart` | 空闲时重新加载代码，手机会短暂断开。无法确认旧服务空闲时保留现状。 |
| `stop` | 卸载当前后台任务，保留登录项，下次登录时仍可启动。启动失败无法响应时也可用此命令停止重试。 |
| `disable` | 停止任务并移除 Jarvis 管理的登录项，保留对话、归档、凭据和 Python 环境。 |
| `logs` | 跟踪本机服务日志，分享前先脱敏。新服务写到 `~/Library/Logs/Jarvis`。 |
| `test`、`tools` | 分别运行[服务回归测试](../../CONTRIBUTING.md#2-构建与测试)和[本地工具检查](../../docs/MCP.md#如何核对)。 |

**登录与恢复。** 安装的 LaunchAgent 位于 `~/Library/LaunchAgents/com.parallelarc.jarvisd.plist`。macOS 用户登录后启动。进程退出或 Codex 暂未就绪时由 launchd 间隔重试。首次等待超时后用 `doctor` 查看进展。进程恢复不会自动重放中断的命令。网络切换时由手机按[连接就绪规则](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#连接就绪与熄屏)重连。

服务器需要保持通电、网络可用且主机不休眠，可以关闭显示器。重启后仍要完成用户登录及必要的磁盘解锁。退出登录、关机或睡眠时无法接收请求。登录项只监护桥接进程，不能代替 Codex 登录，也无法单靠进程存活判断应用是否卡住。

**连接参数。** 默认端口为 `18768`。使用自定义 `JARVIS_PORT`、`JARVIS_APP_SUPPORT`、`JARVIS_SECRETS_DIR`、`JARVIS_MODELS_HOME` 或 `JARVIS_CODEX_SOCK` 时，在每次管理操作中使用相同环境，目录和套接字用绝对路径。安装时会把这些非秘密参数传给后台进程。服务使用本机令牌文件，默认位于仓库的 `secrets/jarvis.token`。请勿把令牌值写进命令行、登录项或备份。

连接 USB 调试手机时，管理命令会尝试维护本端口的反向转发。用 `JARVIS_SKIP_USB_REVERSE=1 jarvis restart` 可跳过本次转发操作。已有转发需另行核对。服务启动后支持[镜片联网验证](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)，实际站点响应、手机回执和眼镜联网结果应分别检查。

## 迁移到另一台 Mac

### 先检查目标机

两台 Mac 使用同一份代码。旧机先保持运行。在目标机先完成[默认安装](#新电脑一行安装)，登录 Codex，准备原主对话需要的项目和工作目录。仅将旧机应用支持目录下的 `master_thread.json` 通过私有通道复制到目标机的临时目录。它含对话标识和本地路径，请勿提交到仓库。

以下示例假设绑定副本放在目标机的 `~/JarvisTransfer/master_thread.json`。

```sh
jarvis preflight "$HOME/JarvisTransfer/master_thread.json"
```

预检要求目标机没有运行中的 Jarvis 和既有数据。使用 Codex 的 `thread/read` 核对原标识、归档状态和工作目录，不读取往轮正文。**绑定文件只保存引用，Codex 管理的对话历史不会随它复制。** 登录相同账号后仍要通过预检。如果目标机无法读取该对话，保留旧机运行，先解决原会话在目标机上的可用性。不要删除旧绑定、复制整个 Codex 配置目录或以同名新对话替代。Jarvis 不负责导入 Codex 的内部数据库。

### 停写与备份

确认预检通过，旧机没有进行中的语音、传输或待确认操作。以下命令在旧机执行。目标目录必须是仓库外的新目录或空目录。

```sh
jarvis stop
jarvis backup "$HOME/JarvisTransfer/snapshot"
jarvis verify "$HOME/JarvisTransfer/snapshot"
```

备份包含主对话绑定、语音偏好及 `audio_cache`、`photos`、`assets` 中的[归档数据](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)。每个文件记录大小和 SHA-256，检测到链接、未完成传输或异常格式会停止。**备份目录含私人原声和媒体，文件校验不能代替加密。** 请使用加密存储和私有通道传输整个目录，核对来源并在验收后妥善处置临时副本。

本机令牌、登录凭据、设备密钥、模型、项目代码和其他独立服务配置不随备份迁移。归档默认位于 `~/Library/Application Support/Jarvis`。旧版语音偏好从模型目录的上一级读取。离线转写需另行准备识别模型，默认模型目录为 `~/Library/Caches/jarvis-build/p1/models`。视频检查可使用 `ffprobe`，解码使用 `ffmpeg` 或系统 `afconvert`。可选 MLX 合成及权重不在基础安装内。

### 恢复与切换

将备份复制到目标机相同的相对位置，确认旧机没有因重新登录而再次启动。在目标机执行以下命令。

```sh
jarvis verify "$HOME/JarvisTransfer/snapshot"
jarvis restore "$HOME/JarvisTransfer/snapshot"
jarvis install
jarvis doctor
jarvis addresses
```

恢复会在目标目录旁暂存、复核文件并再次核对原主对话，然后整体移入空数据目录。失败时不覆盖原有数据。目标机使用自己的令牌。将手机切到目标机的服务地址，按需更新凭据，用一次只读问答和一段历史回听验证。再断开 MacBook 的网络，拔掉手机 USB、关闭 Wi-Fi，借助移动网络和 Tailscale 复测。确认无误后在旧机执行 `jarvis disable`，防止下次登录时双机同时接管。

**切回旧机。** 若尚未启用新服务，直接在旧机执行 `jarvis start`。若已启用，先在目标机执行 `disable` 并保留新增资料，再启动旧服务并恢复手机原地址和凭据。两边新增的记录不会自动合并。旧机的登录项若已移除，可用 `install` 恢复。

## 验证与重新加载

按[开发指南](../../CONTRIBUTING.md)运行独立测试。代码变更后在空闲时执行 `restart`，依赖清单变化则先执行 `install --prepare`。分别检查进程变化、`doctor`、手机重连和佩戴状态。`GET /api/v1/health` 仅证明 HTTP 能响应，不能单独确认主对话、手机和眼镜均可用。应用被系统保活也不代表佩戴者听到了声音。
