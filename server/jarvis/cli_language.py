"""Localize operator-facing text. Protocol values and user content never go through the catalog."""
import argparse
import os
import sys


def english() -> bool:
    """Recognize BCP 47 and POSIX locales. Keep the original Chinese UI for a neutral shell."""
    for key in ("JARVIS_LANG", "LANGUAGE", "LC_ALL", "LC_MESSAGES", "LANG"):
        raw = os.getenv(key, "").strip().lower()
        if not raw:
            continue
        code = raw.split(":", 1)[0].replace("-", "_").split(".", 1)[0].split("_", 1)[0]
        if key == "JARVIS_LANG" and code not in ("zh", "en"):
            continue
        return code not in ("zh", "c", "posix")
    return False


def tr(message: str, **fields) -> str:
    """Select a fixed label or template before inserting names, paths or other literal values."""
    text = _EN.get(message, message) if english() else message
    return text.format_map(fields) if fields else text


class _CommandHelp(argparse.RawDescriptionHelpFormatter):
    def add_usage(self, usage, actions, groups, prefix=None):
        # argparse passes an empty prefix when computing the parent command of a subparser.
        super().add_usage(usage, actions, groups, tr("用法  ") if prefix is None else prefix)

    def start_section(self, heading):
        if not english():
            heading = {"positional arguments": "位置参数", "options": "选项",
                       "optional arguments": "选项"}.get(heading, heading)
        super().start_section(heading)


class CommandParser(argparse.ArgumentParser):
    """Use the same language for nested help, without changing the process locale."""
    def __init__(self, **kwargs):
        super().__init__(add_help=False, formatter_class=_CommandHelp, **kwargs)
        self.add_argument("-h", "--help", action="help", help=tr("显示帮助并退出"))

    def error(self, message):
        if english():
            return super().error(message)
        self.print_usage(sys.stderr)
        if message.startswith("the following arguments are required: "):
            message = "缺少必填参数 " + message.split(": ", 1)[1]
        elif message.startswith("unrecognized arguments: "):
            message = "无法识别的参数 " + message.split(": ", 1)[1]
        elif message not in _EN:
            message = f"请检查命令和参数，运行 {self.prog} --help 查看用法。"
        self.exit(2, f"{self.prog}  {message}\n")


_EN = {
    "用法  ": "Usage  ",
    "显示帮助并退出": "Show this help and exit",
    # manage.py
    "此 Mac": "This Mac",
    "请检查 JARVIS_PORT。": "Check JARVIS_PORT.",
    "常驻服务使用本机令牌文件，请取消 JARVIS_TOKEN 环境变量后重试。":
        "The service reads its local token file. Unset JARVIS_TOKEN and try again.",
    "{key} 必须是绝对路径。": "{key} must be an absolute path.",
    "数据目录必须在仓库外，且不能是链接。": "Keep the data directory outside the repository. Do not use a symlink.",
    "本机桥接令牌文件异常，未覆盖，请先检查本地配置。":
        "The local bridge token file looks invalid. Check the configuration. Nothing was overwritten.",
    "Python 依赖不完整，请执行 jarvis.sh install --prepare。":
        "Python dependencies are missing. Run jarvis.sh install --prepare.",
    "无法读取本机主对话绑定，请检查本机数据。": "Cannot read the local conversation link. Check the local data.",
    "无法连接 Codex，请打开本机 Codex 并检查共享控制服务。":
        "Cannot connect to Codex. Open Codex on this Mac and check the shared control service.",
    "请先在本机登录 Codex。": "Sign in to Codex on this Mac first.",
    "Codex 无法读取本机主对话，请检查账号及会话可用性。未创建替代对话。":
        "Codex could not open the main conversation. Check the account and conversation. No new conversation was created.",
    "本机主对话不匹配或已归档，未切换对话。": "The main conversation has changed or was archived. The link is unchanged.",
    "本机主对话的工作目录不可用，请先恢复该目录。":
        "Restore the working directory of the main conversation before continuing.",
    "Codex 主对话正在执行任务或等待确认，请空闲后再试。":
        "Codex is working or waiting for confirmation. Try again when idle.",
    "无法确认 Codex 主对话空闲，请检查执行任务和待确认操作。":
        "Could not confirm that Codex is idle. Check active tasks and pending approvals.",
    "眼镜 MCP 尚未注册或配置过期，请执行 jarvis restart。":
        "The glasses MCP is missing or out of date. Run jarvis restart.",
    "登录项是链接，未修改。": "The login item is a symlink. No changes were made.",
    "存在同名的其他登录项，请先核对。": "Another login item has the same name. Check it first.",
    "launchctl {command} 失败，请在当前用户已登录的 Mac 会话中检查后台项目权限。":
        "launchctl {command} failed. Check background item permissions in the current Mac login session.",
    "主对话绑定发生变化，未启动桥接。": "The main conversation link changed. Bridge not started.",
    "Tailscale 连接已断开，更新后未重新上线。": "Tailscale disconnected. The bridge stayed offline after the update.",
    "接管期间上线许可已失效，请重试。": "The activation lease expired during handoff. Try again.",
    "桥接接口不可用，请检查端口和本机令牌。": "Bridge API unavailable. Check the port and local token.",
    "端口上的服务不是可用的 Jarvis 桥接。": "No usable Jarvis bridge on this port.",
    "无法确认桥接服务状态。": "Cannot verify bridge status.",
    "桥接尚未就绪，请检查服务、端口和本机令牌。": "Bridge not ready. Check the service, port and local token.",
    "桥接与本机主对话绑定不一致。": "The bridge and this Mac have different main conversation links.",
    "眼镜 MCP 自检失败，未确认桥接可用。请检查 Codex 和连接状态。":
        "Glasses MCP check failed. Check Codex and the bridge connection.",
    "服务已加载，仍在等待就绪。请用 jarvis doctor 检查，启动失败后请手动重试。":
        "Service loaded. Waiting for startup. Run jarvis doctor and retry if startup fails.",
    "无法核实桥接状态，未重启。请执行 jarvis doctor。":
        "Cannot verify bridge status. Restart skipped. Run jarvis doctor.",
    "桥接未报告完整任务状态，未重启。请执行 jarvis doctor。": "Incomplete task status. Restart skipped. Run jarvis doctor.",
    "正在对话、传输或等待确认，请空闲后再试。": "A conversation, transfer or approval is in progress. Try again when idle.",
    "无法核实旧服务是否空闲，未重启。请先执行 jarvis doctor。":
        "Cannot verify that the old service is idle. Restart skipped. Run jarvis doctor.",
    "本机服务已变化，未自动重启。": "The local service changed. Automatic restart skipped.",
    "正在对话或等待确认，请空闲后再试。": "A conversation or approval is in progress. Try again when idle.",
    "旧进程尚未退出，未启动第二个服务。": "Waiting for the old process to exit. A second service was not started.",
    "IPv6 直连  ": "Direct IPv6  ",
    "局域网": "Local network",
    "手机连接": "Phone connection",
    "手机登录同一 Tailscale 账号即可自动连接。":
        "Sign in to the same Tailscale account on your phone to connect automatically.",
    "在手机「Mac 连接 → 高级网络设置」中填写直连地址和访问令牌。":
        "Enter the direct address and token in the phone’s Mac connection settings under Advanced network settings.",
    "连接 Tailscale 或局域网后，用 jarvis addresses 查看地址。":
        "Connect to Tailscale or the local network, then run jarvis addresses.",
    "启动": "Start",
    "重启": "Restart",
    "检查本机环境和 Codex 连接": "Checking this Mac and the Codex connection",
    "旧版桥接正在运行，请先在空闲时停止并完成主机登记。":
        "An older bridge is running. Stop it when idle, then register this Mac.",
    "确认其他 Mac 已下线": "Checking that other Macs are offline",
    "运行中的旧版桥接尚未启用自动接管，空闲时请用 jarvis restart。":
        "The running bridge lacks automatic handoff. Run jarvis restart when idle.",
    "本机启动时未连接 Tailscale。连接后用 jarvis restart 启用自动接管。":
        "Tailscale was disconnected at startup. Reconnect, then run jarvis restart to enable handoff.",
    "本机已接管 Jarvis，其他主机已下线": "This Mac took over Jarvis. Other hosts are offline",
    "本机已上线": "This Mac is online",
    "Codex 已连接": "Connected to Codex",
    "启动桥接": "Starting the bridge",
    "等待桥接就绪": "Waiting for the bridge",
    "启动期间上线状态已变化，请查看 jarvis status。": "Host status changed during startup. Run jarvis status.",
    "Jarvis 已在本机上线": "Jarvis is online on this Mac",
    "未连接 Tailscale，无法自动切换其他独立安装的 Mac。":
        "Connect to Tailscale to switch between independent Macs automatically.",
    "原服务已下线或已被替换，跳过自动重启。": "The old service stopped or was replaced. Automatic restart skipped.",
    "桥接已运行最新版本，无需重启。": "The bridge is up to date. No restart needed.",
    "等待期间代码已变化，未重启。请重新执行 jarvis update。":
        "Code changed while waiting. Restart skipped. Run jarvis update again.",
    "其他主机正在接管，跳过自动重启。": "Another host is taking over. Automatic restart skipped.",
    "无法确认 Tailscale 连接，未重启。请恢复连接后重新执行 jarvis update。":
        "Cannot verify Tailscale. Restart skipped. Reconnect and run jarvis update again.",
    "无法确认桥接已加载新版，请执行 jarvis doctor。":
        "Cannot verify that the new version is running. Run jarvis doctor.",
    "旧版启动后未通过版本核对。": "Failed to verify the previous version after startup.",
    "新版未通过启动验收，已恢复原版本。": "The new version failed startup checks. Restored the previous version.",
    "更新完成，桥接已运行新版  {revision}": "Update complete. Bridge running  {revision}",
    "等待桥接和 Codex 空闲，随后自动重启。按 Ctrl+C 可取消等待。":
        "Waiting for Jarvis and Codex to become idle before restarting. Press Ctrl+C to cancel.",
    "服务保持离线。下次 jarvis start 将使用新版。":
        "The service remains offline. The next jarvis start will use the new version.",
    "未确认": "Unverified",
    "在线": "Online",
    "未监听": "Not listening",
    "运行状态": "Status",
    "发现旧登录项，请用 jarvis disable 清理。": "Found an old login item. Remove it with jarvis disable.",
    "未就绪": "Not ready",
    "备用": "Standby",
    "未登记": "Unregistered",
    "{name}  ·  {role}（本机）": "{name}  ·  {role} (local)",
    "未命名 Mac {index}": "Unnamed Mac {index}",
    "{name}  ·  {result}（远程）": "{name}  ·  {result} (remote)",
    "未能通过 Tailscale 核实其他 Mac。": "Could not check other Macs through Tailscale.",
    "部分 Mac 的桥接状态未确认，请检查网络和服务端口。": "Cannot verify some Macs. Check the network and service ports.",
    "检测到多台 Mac 的桥接同时在线，请核对主机。": "Multiple Mac bridges are online. Check the active hosts.",
    "登记状态未确认。{error}": "Could not verify registration. {error}",
    "远程桥接在线，本机桥接未启动。": "A remote bridge is online. The local bridge is stopped.",
    "本机桥接未启动。": "The local bridge is stopped.",
    "桥接在线  ·  已绑定本机主对话": "Bridge online  ·  Local main conversation linked",
    "空闲": "Idle",
    "正在听": "Listening",
    "思考中": "Thinking",
    "朗读中": "Speaking",
    "状态  ": "Status  ",
    "处理中": "Working",
    "已连接": "Connected",
    "未连接": "Disconnected",
    "手机 {phone}    眼镜 {glasses}": "Phone {phone}    Glasses {glasses}",
    "本地工具与 MCP 注册表不一致。": "Local tools do not match the MCP registry.",
    "Python 依赖正常": "Python dependencies ready",
    "Codex 可连接，眼镜 MCP 配置匹配": "Codex reachable and glasses MCP configured",
    "本机主对话可读取": "Local main conversation accessible",
    "尚无本机主对话，请执行 jarvis start 手动上线。":
        "No linked local conversation yet. Run jarvis start to go online.",
    "已运行，已核实本机账号": "Running, local account verified",
    "未检测到在线状态，可使用局域网": "Offline. Local network access is available",
    "未找到可选的离线转写模型。": "Optional offline transcription model not found.",
    "请先在空闲时执行 jarvis stop，避免迁移期间继续写入数据。":
        "When idle, run jarvis stop to prevent writes during migration.",
    "{action} 完成，已校验 {count} 个文件。": "{action} complete. Verified files  {count}",
    "管理目录或锁文件是链接，请先核对 JarvisServer 目录。":
        "Management directory or lock file is a symlink. Check the JarvisServer directory.",
    "已有管理操作进行中，请稍后再试。": "Another management command is running. Try again later.",
    "桥接仍有任务，未卸载。请空闲后重试。": "Bridge busy. Uninstall canceled. Try again when idle.",
    "保留数据并卸载": "Uninstall and keep local data",
    "删除默认目录中的 Jarvis 数据": "Delete Jarvis data in the default directories",
    "与 --purge 一起使用，跳过删除确认": "Skip deletion confirmation with --purge",
    "--yes 仅适用于 --purge": "--yes requires --purge",
    "配置独立的 IPv6 HTTPS 和 WSS 入口。": "Configure a separate IPv6 HTTPS and WSS endpoint.",
    "配置加密直连，下一次启动生效": "Enable encrypted direct access on next start",
    "证书覆盖的域名或 IPv6 地址": "Domain or IPv6 address covered by the certificate",
    "PEM 格式完整证书链的路径": "Path to the full PEM certificate chain",
    "PEM 私钥文件的路径": "Path to the PEM private key",
    "下次启动时关闭独立监听": "Disable the separate listener on next start",
    "查看配置和当前监听状态": "Show configuration and listener status",
    "已保存 IPv6 配置": "IPv6 configuration saved",
    "已清除 IPv6 配置": "IPv6 configuration removed",
    "仅下次启动生效。正在运行时请在空闲时执行 jarvis restart。":
        "Takes effect on next start. If running, use jarvis restart when idle.",
    "已配置 IPv6": "IPv6 configured",
    "未配置 IPv6": "IPv6 not configured",
    "当前 IPv6 监听已开启": "IPv6 listener active",
    "当前 IPv6 监听未开启": "IPv6 listener inactive",
    "当前连接地址  ": "Active address  ",
    "配置地址  ": "Configured address  ",
    "JARVIS_PORT 必须为 1 到 65535 的整数。": "JARVIS_PORT must be an integer between 1 and 65535.",
    "查看登记主机，初始化登记中心或通过 SSH 加入。": "List registered hosts, create a registry or join over SSH.",
    "在固定 Mac 上创建唯一登记中心": "Create the registry on the designated Mac",
    "加入已有登记中心": "Join an existing registry",
    "请提供固定 Mac 的 SSH 别名。": "Provide the SSH alias for the designated Mac.",
    "命令": "Commands",
    "本机上线，其他主机下线": "Bring this Mac online and others offline",
    "下线，保留本机数据": "Go offline and keep local data",
    "查看在线 Mac 与本机设备状态": "Check active Macs and local devices",
    "更新版本，在线时等空闲后自动重启": "Update and restart when idle if online",
    "卸载并选择是否保留数据": "Uninstall and choose whether to keep data",
    "更多命令  jarvis help --all": "More commands  jarvis help --all",
    """
维护与排查
  restart       空闲时重启        doctor        检查环境和连接
  addresses     列出连接地址      logs          查看服务日志
  hosts         查看主机，登记选项见 jarvis hosts --help
  ipv6          查看或配置 IPv6 直连，详见 jarvis ipv6 --help
  disable       下线并清理旧登录项
  backup 目录   备份资料          verify 目录   校验备份
  restore 目录  恢复到空目录
  install       准备运行环境并注册命令，保留离线状态
  register      仅注册命令        test / tools  测试服务或检查工具
  promote / demote  兼容旧脚本，分别等同 start / stop""":
        """
Maintenance and troubleshooting
  restart        Restart when idle
  doctor         Check setup and connections
  addresses      List connection addresses
  logs           Show service logs
  hosts          List hosts. See jarvis hosts --help to register
  ipv6           Inspect or configure direct IPv6 access
                 See jarvis ipv6 --help for details
  disable        Go offline and remove the old login item
  backup DIR     Back up local data
  verify DIR     Verify a backup
  restore DIR    Restore to an empty directory
  install        Prepare the runtime and command. Stay offline
  register       Register the command only
  test / tools   Run tests or check tools
  promote / demote   Legacy aliases for start / stop""",
    "jarvis [命令]": "jarvis [command]",
    "查看全部命令请用 jarvis help --all。": "Run jarvis help --all to list all commands.",
    "命令名称": "COMMAND",
    "backup、verify 和 restore 需要指定目录。": "Specify a directory for backup, verify or restore.",
    "请使用 jarvis help 或 jarvis help --all。": "Run jarvis help or jarvis help --all.",
    "Jarvis 已下线": "Jarvis is offline",
    "操作已中断。": "Interrupted.",
    "操作未完成（{kind}），请检查环境和数据格式。": "Operation failed ({kind}). Check the environment and data format.",
    # terminal.py
    "选择 1 / 2，输入 q 取消": "Choose 1 or 2, or press q to cancel",
    "选择 1 / 2，回车取消": "Choose 1 or 2, or press Enter to cancel",
    "↑ ↓ 或 1 / 2 选择    回车确认    q 取消": "↑ ↓ or 1 / 2   Enter to confirm   q to cancel",
    # maintenance.py
    "此副本没有 Git 来源。请用新版安装包更新，或从仓库安装。":
        "This copy has no Git origin. Use a newer installer or install from the repository.",
    "此副本的来源不是 Jarvis 官方仓库，已保留。":
        "This checkout does not point to the official Jarvis repository. No changes were made.",
    "开发目录仅支持更新 main 分支。当前分支未改动。": "Development checkouts can only update main. Branch unchanged.",
    "源码目录有本地改动，请先保存改动再更新。": "Save your local changes before updating.",
    "新版缺少安装入口，已保留当前版本。": "The installer is missing from the new release. Version unchanged.",
    "新版环境检查失败，代码未切换。请检查网络和可用空间。":
        "Preflight failed. Check the network and available disk space. Version unchanged.",
    "更新": "Update",
    "检查版本": "Checking version",
    "代码已是最新版本  {revision}": "Code is up to date  {revision}",
    "本机与远端分支无法快进合并，已保留全部本地提交。":
        "Cannot fast-forward to the remote branch. All local commits are intact.",
    "检查新版代码和依赖": "Checking the new code and dependencies",
    "更新期间工作区发生变化，已取消切换。": "Working tree changed during update. Switch canceled.",
    "更新未完成，请检查 Git 工作区、网络和 GitHub 仓库权限。":
        "Update incomplete. Check the working tree, network and GitHub access.",
    "代码已更新  {revision}": "Updated code  {revision}",
    "安装状态已变化，未回退代码。": "Installation changed. Code rollback skipped.",
    "无法安全回退，已保留现有文件。": "Cannot roll back safely. Current files preserved.",
    "卸载": "Uninstall",
    "移除本机服务、工具注册、运行环境和命令。": "Remove the local service, tool registration, runtime and command.",
    "保留开发仓库、Codex 登录和 Codex 对话。": "Keep the development checkout, Codex sign-in and conversations.",
    "请在终端选择，或使用 --keep-data 保留数据。": "Choose in a terminal or use --keep-data to keep your data.",
    "保留数据  ·  重装可继续使用（默认）": "Keep data for reinstall (default)",
    "删除本机数据  ·  重装需重新配置": "Delete data and set up again",
    "已取消卸载。": "Uninstall canceled.",
    "将永久删除默认目录中的媒体、偏好和日志。":
        "Permanently delete media, preferences and logs from the default directories.",
    "本机绑定、令牌和主机登记也将删除。":
        "The local conversation link, token and host registration will also be deleted.",
    "输入 DELETE 确认，回车取消": "Type DELETE to confirm or press Enter to cancel",
    "安装或数据路径含链接，已停止。请先核对目录。":
        "Stopped because the installation or data path contains a symlink. Check the paths.",
    "无法安全移除 Jarvis 工具，请检查 Codex 配置和 Python 环境。":
        "Cannot safely remove Jarvis tools. Check the Codex configuration and Python environment.",
    "Codex 配置已变化，请重试卸载。": "Codex configuration changed. Retry the uninstall.",
    "发现非常规数据文件，已停止卸载。": "Uninstall stopped because the data contains a special file.",
    "本机登记与登记中心冲突，请先检查主机身份。": "Local registration conflicts with the registry. Check the host identity.",
    "另一台主机仍在使用本机登记中心。请先让它下线。": "Another host is using this registry. Take it offline first.",
    "其他 Mac 仍在此登记。请在它们上面先卸载并删除登记，或选择保留数据。":
        "Other Macs are registered here. Remove their registrations first or keep the data.",
    "卸载期间，其他 Mac 将无法通过此登记中心上线。": "Other Macs cannot use this registry to go online during uninstall.",
    "没有找到由这份代码注册的 jarvis 命令。": "No jarvis command registered by this checkout.",
    "发现多份令牌或路径异常，请先核对。": "Found multiple tokens or an unexpected path. Check the configuration first.",
    "检查桥接和主机登记…": "Checking the bridge and host registry…",
    "移除本机程序和工具注册…": "Removing the local app and tool registration…",
    "源码副本含本地内容或来源未确认，已保留。":
        "Kept the source checkout because it has local files or an unverified origin.",
    "手动安装的模型、外部备份和自定义数据目录保留。":
        "Kept manually installed models, external backups and custom data directories.",
    "卸载完成 · 已清理本机默认数据": "Uninstalled  ·  Default local data deleted",
    "卸载完成 · 已保留本机数据": "Uninstalled  ·  Local data preserved",
    # hosts.py
    "本机登记文件缺失或权限异常，请检查 JarvisServer 目录。":
        "Local registration is missing or has incorrect permissions. Check the JarvisServer directory.",
    "本机登记文件损坏，未重置身份。": "Local registration is damaged. The identity was preserved.",
    "本机桥接仍在运行，请等待退出。": "The local bridge is running. Wait for it to exit.",
    "请使用 1 至 32 位字母、数字、点、横线或下划线命名，首位用字母或数字。":
        "Use 1–32 letters, digits, periods, hyphens or underscores. Start with a letter or digit.",
    "登记中心与本机绑定不一致，拒绝操作。": "The registry and local registration do not match. Operation refused.",
    "名称已被其他主机使用，请换一个名称。": "That name is in use. Choose another.",
    "本机已经登记，请沿用原名称。": "This host is already registered. Use its current name.",
    "本机身份不匹配，请核对主机登记。": "Host identity mismatch. Check the registration.",
    "上线请求无效。": "Invalid activation request.",
    "主机仍在线或正在交接，请稍后重试。": "The host is still online or handing off. Try again later.",
    "主机状态已变化，请重新查看 jarvis hosts。": "Host status changed. Run jarvis hosts again.",
    "旧机仍有任务、待确认操作或交接已过期，未接管。":
        "The previous host is busy, awaiting confirmation or the handoff expired. No takeover.",
    "已有另一台主机正在申请上线。": "Another host is already requesting activation.",
    "本次上线已失效，桥接已离线。": "The activation expired. The bridge is offline.",
    "正在切换主机，请稍后重试。": "Switching hosts. Try again later.",
    "无效的语音请求。": "Invalid voice request.",
    "未知主机操作。": "Unknown host operation.",
    "未找到登记中心，请在固定 Mac 上初始化一次。": "No registry found. Initialize it once on the designated Mac.",
    "登记中心不可用，未获得上线许可。": "Registry unavailable. Activation denied.",
    "登记中心有其他操作，请稍后重试。": "Registry busy. Try again later.",
    "请在登记机本地初始化。": "Initialize the registry on its host.",
    "登记请求无效。": "Invalid registration request.",
    "请使用 SSH 配置中的主机别名。": "Use a host alias from your SSH configuration.",
    "无法连接登记中心，请检查 SSH 别名、主机信任与免交互登录。":
        "Cannot reach the registry. Check the SSH alias, host trust and noninteractive login.",
    "本机未登记。请在终端执行 jarvis start，或用 jarvis hosts --help 查看手动登记方法。":
        "This Mac is not registered. Run jarvis start in a terminal or see jarvis hosts --help.",
    "本机已登记，不允许改名或另建登记中心。":
        "This Mac is already registered. It cannot be renamed or create another registry.",
    "本机正在登记，请沿用原名称与登记方式。": "Registration in progress. Use the same name and method.",
    "请使用简短的主机名称和 SSH 别名，以字母或数字开头。":
        "Use a short host name and SSH alias beginning with a letter or digit.",
    "发现已有登记中心但缺少本机身份，请先检查 JarvisServer 目录。":
        "Registry found but local identity missing. Check the JarvisServer directory.",
    "登记未完成，请重试原登记命令。": "Registration incomplete. Repeat the original registration command.",
    "登记中心已改变，拒绝操作。": "Registry changed. Operation refused.",
    "无人持有": "Unassigned",
    "共享登记中心  ·  上线许可  {holder}": "Shared registry  ·  Active host  {holder}",
    "（本机）": " (local)",
    "此登记中心没有主机持有上线许可。": "No active host in this registry.",
    "已有主机在线，更新不会申请接管。": "Another host is online. Updating will leave it in control.",
    "正在切换到本机…": "Switching to this Mac…",
    "未收到交接确认，请查看 jarvis hosts。": "No handoff confirmation received. Run jarvis hosts.",
    "本机已离线，未提交请求。": "This Mac is offline. The request was not submitted.",
    "本机已离线。": "This Mac is offline.",
    "本次手动启动已使用，请重新执行 jarvis start。": "Manual start already used. Run jarvis start again.",
    # handoff.py
    "无法核实本机的 Tailscale 账号，请检查连接后重试。":
        "Cannot verify the local Tailscale account. Check the connection and retry.",
    "读取 Tailscale 状态超时，请确认应用已启动后重试。":
        "Tailscale status timed out. Check that Tailscale is running and retry.",
    "无法运行 Tailscale 命令，请检查应用和命令行工具。": "Cannot run Tailscale. Check the app and CLI.",
    "Tailscale 返回的状态格式异常，请检查命令行工具能否输出 JSON。":
        "Unexpected Tailscale status format. Check that the CLI can return JSON.",
    "其他 Mac 已上线或正在启动，本机更新后保持离线。":
        "Another Mac is online or starting. This Mac stays offline after the update.",
    "其他 Mac 的接管服务未就绪，请检查 Jarvis 版本。":
        "The handoff service on another Mac is not ready. Check the Jarvis version.",
    "另一台 Mac 已接管，本机未上线。": "Another Mac took over. This Mac stayed offline.",
    "另一台 Mac 正在启动，本机未上线。": "Another Mac is starting. This Mac stayed offline.",
    "未收到其他 Mac 的下线确认，本机未上线。": "Another Mac did not confirm shutdown. This Mac stayed offline.",
    "无法确认其他 Mac 已下线，请检查 Tailscale 连接。": "Cannot verify that other Macs are offline. Check Tailscale.",
    "本机 Tailscale 连接已变化。": "The local Tailscale connection changed.",
    "本机已失去 Tailscale 连接，无法确认接管。": "Lost the local Tailscale connection. Cannot verify handoff.",
    "无法在本机 Tailscale 地址上启动接管服务。": "Cannot start handoff on the local Tailscale address.",
    # migration.py
    "数据目录不能是链接，也不能放在代码仓库内。": "Keep the data directory outside the repository. Do not use a symlink.",
    "源目录和目标目录不能相互包含。": "The source and destination cannot contain each other.",
    "目标目录已有内容，已保留原数据。请使用新的空目录。": "The destination already contains data. Choose an empty directory.",
    "缺少可读取的数据目录。": "No readable data directory found.",
    "备份包含未知内容。": "The backup contains unrecognized files.",
    "媒体目录包含链接。": "The media directory contains symlinks.",
    "存在未完成或未知格式的媒体文件，请先检查归档。": "Check the archive for incomplete or unrecognized media.",
    "数据包含链接或非常规文件。": "The data contains symlinks or special files.",
    "语音偏好格式不符合预期。": "Invalid voice preferences format.",
    "可用空间不足。": "Insufficient disk space.",
    "缺少备份清单或清单是链接。": "The backup manifest is missing or is a symlink.",
    "备份内容与清单不一致。": "Backup contents do not match the manifest.",
    "复制后校验失败，未启用迁移数据。": "Copy verification failed. The original data is still in use.",
    # runtime_paths.py
    "主对话绑定不能是符号链接": "The main conversation link cannot be a symlink",
    "主对话绑定无效": "Invalid main conversation link",
    # ipv6_listener.py
    "请检查 IPv6 主机、端口和证书设置。": "Check the IPv6 host, port and certificate settings.",
    "请填写有效的 IPv6 地址，不含端口或接口名。": "Enter an IPv6 address without a port or interface name.",
    "请填写有 AAAA 记录的域名或 IPv6 地址，不含协议和路径。":
        "Enter a domain with an AAAA record or an IPv6 address. Omit the scheme and path.",
    "无法加载 TLS 证书链和私钥，请核对文件权限、配对和 PEM 格式。":
        "Could not load the TLS certificate chain and key. Check permissions, the key pair and PEM format.",
    "IPv6 配置文件是链接，请先检查。": "The IPv6 configuration file is a symlink. Check it before continuing.",
    "IPv6 配置不可读，请重新配置或关闭 IPv6 监听。":
        "Cannot read the IPv6 configuration. Configure it again or disable the IPv6 listener.",
    "IPv6 配置文件是链接，未修改。": "The IPv6 configuration file is a symlink. No changes were made.",
    "IPv6 端口无法绑定，请检查 IPv6 支持和端口占用。":
        "Could not bind the IPv6 port. Check IPv6 support and whether the port is in use.",
    # register_cli.py
    "~/.local/bin/jarvis 已被占用或指向另一份代码，未覆盖。":
        "~/.local/bin/jarvis is in use or points to a different checkout. It was left untouched.",
    "新开终端后，输入 jarvis 即可查看状态。": "Open a new terminal and run jarvis to check the status.",
    "未能写入终端配置，请把下面一行加入 PATH 配置。":
        "Could not write to the shell configuration. Add the line below to your PATH settings.",
    "未修改终端配置，请把下面一行加入 PATH 配置。":
        "Shell configuration unchanged. Add the line below to your PATH settings.",
    "当前终端可直接使用 ~/.local/bin/jarvis，或执行 export PATH=\"$PATH:$HOME/.local/bin\"":
        "In this terminal, run ~/.local/bin/jarvis or export PATH=\"$PATH:$HOME/.local/bin\"",
    "PATH 中已有其他 jarvis 命令，未覆盖。请检查 command -v jarvis。":
        "Another jarvis command is on PATH. Check command -v jarvis. Nothing was overwritten.",
    "找不到可执行的 Jarvis 管理脚本。": "Could not find an executable Jarvis management script.",
    "已注册 jarvis 命令": "Registered the jarvis command",
    "无法写入 Jarvis 命令，请检查 ~/.local/bin 的权限。":
        "Could not write the jarvis command. Check permissions on ~/.local/bin.",
    # linux_cli.py
    "正常": "OK",
    "请检查": "Check",
    "离线": "Offline",
    "近期未收到响应": "No recent response",
    "在线，正在核对线路": "Online, checking route",
    "IPv6 加密直连": "Direct IPv6 (TLS)",
    "桥接已停止，无法读取运行版本": "Bridge stopped. No running version available.",
    "Jarvis 桥接已停止，可运行 jarvis start 上线。":
        "The Jarvis bridge is stopped. Run jarvis start to bring it online.",
    "收音中": "Listening",
    "播报中": "Speaking",
    "桥接    ": "Bridge  ",
    "任务进行中": "Working",
    "运行中": "Running",
    "已停止": "Stopped",
    "手机    ": "Phone   ",
    "眼镜上报 ": "Glasses ",
    "Codex 登录": "Codex sign-in",
    "工具执行器 codex-code-mode-host": "Tool runner codex-code-mode-host",
    "主对话绑定": "Main conversation link",
    "隧道过滤": "Tunnel filter",
    "IPv6 入口": "IPv6 endpoint",
    "{label}    {health}": "{label}    {health}",
    "\n运行 jarvis --help 查看可用命令。": "\nRun jarvis --help for available commands.",
    "桥接有任务或暂时无法核实空闲状态，请稍后重试。": "Bridge busy or idle state unknown. Try again later.",
    "桥接已下线，登录和主对话已保留。": "Bridge offline. Sign-in and the main conversation link are saved.",
    "桥接尚未就绪，请检查 systemctl status jarvis-bridge。":
        "Bridge not ready. Check systemctl status jarvis-bridge.",
    "更新来源无效，请检查 Jarvis 更新仓库。": "Invalid update source. Check the Jarvis update repository.",
    "无法确认 main 提交。": "Could not verify the main commit.",
    "获取 main 失败，请检查更新来源、网络和仓库读取权限。":
        "Failed to fetch main. Check the source, network and repository read access.",
    "原版本提交记录无效。": "Invalid commit record for the previous version.",
    "main 无法从当前版本快进，已保留原版本。": "Cannot fast-forward to main. The previous version is still installed.",
    "无法通过 Codex 调用眼镜 MCP，未确认桥接就绪。":
        "Codex could not reach the glasses MCP. Bridge readiness is unverified.",
    "运行环境准备失败，请检查网络、磁盘空间和依赖版本。":
        "Setup failed. Check network access, free space and dependency versions.",
    "Codex 工具执行器自检": "Codex tool runner check",
    "桥接测试": "Bridge tests",
    "{label}失败，未切换版本。": "{label} failed. Version unchanged.",
    "新版包含不受支持的文件类型。": "The new release contains unsupported file types.",
    "新版缺少 Linux 桥接入口。": "The new release is missing the Linux bridge entry point.",
    "无法确认桥接运行状态，请稍后重试。": "Could not verify bridge status. Try again later.",
    "桥接进程已更换，请重新执行更新。": "The bridge process changed. Run the update again.",
    "无法核实任务和主对话状态，未切换版本。": "Could not verify task and conversation status. Version unchanged.",
    "正在等待桥接空闲，可按 Ctrl+C 取消。": "Waiting for the bridge to become idle. Press Ctrl+C to cancel.",
    "桥接未就绪或版本、主对话不匹配。": "The bridge is not ready, or the version or main conversation does not match.",
    "无法核实原版本配置。": "Could not verify the previous configuration.",
    "等待期间安装状态已变化，未切换版本。": "Installation changed while waiting. Version unchanged.",
    "升级失败，回滚未能验证，请立即检查 jarvis-bridge 服务。":
        "Upgrade failed and rollback is unverified. Check jarvis-bridge now.",
    "升级失败，已恢复原版本。": "Upgrade failed. Restored the previous version.",
    "更新完成  {version}  ": "Updated to {version}  ·  ",
    "已验证运行版本和主对话": "Running version and main conversation verified",
    "桥接保持离线，下次启动生效": "Bridge offline. The update takes effect on next start.",
    "当前安装目录无效，未更新。": "Invalid installation directory. Nothing was updated.",
    "正在检查 Jarvis main …": "Checking Jarvis main…",
    "已安装最新版，但运行版本不同，请检查 jarvis doctor。":
        "The latest version is installed but a different version is running. Run jarvis doctor.",
    "已是最新版本  {version}": "Up to date  {version}",
    "  桥接保持离线": "  ·  Bridge offline",
    "正在检查依赖并测试  {version}": "Checking dependencies and testing  {version}",
    "请让 Android 手机登录同一 Tailscale 账号，再运行 jarvis start。":
        "Sign in to the same Tailscale account on Android, then run jarvis start.",
    "首次配对，请选择本人手机编号：": "First pairing. Enter the number for your phone",
    "未确认手机，未启动。": "Phone not confirmed. Bridge not started.",
    "已有过滤配置，请核对原有手机绑定。": "A filter already exists. Check the current phone pairing.",
    "现有安装路径异常，未覆盖。": "Unexpected installation path. The existing installation is unchanged.",
    "原有安装缺少 current，未覆盖。": "Missing current link. The existing installation is unchanged.",
    "准备依赖期间桥接已变化，请重试。": "Bridge changed during setup. Try again.",
    "运行环境验证失败，已恢复原环境。": "Setup verification failed. Restored the previous environment.",
    "桥接未能启动。": "Bridge failed to start.",
    "运行环境已就绪，桥接保持离线。": "Environment ready. Bridge remains offline.",
    "另一项 Jarvis 更新正在进行。": "Another Jarvis update is in progress.",
    "安装完成，桥接保持离线。": "Installation complete. Bridge remains offline.",
    "已取消更新。": "Update canceled.",
    "Jarvis 云端桥接管理": "Manage the Jarvis cloud bridge",
    "查看状态、诊断、版本、上线、下线、重启、更新或安装桥接":
        "Show status, diagnostics or version, or start, stop, restart, update or install the bridge",
    "显示运行版本": "Show the running version",
    "无法完成操作，请检查本机服务状态和管理权限。":
        "Could not complete the operation. Check local services and administrator permissions.",
    # runtime_setup.py
    "正在准备 Codex CLI 和工具执行器 ": "Preparing the Codex CLI and tool runner ",
    "Codex 下载校验失败": "Codex download verification failed",
    "Codex 组件启动失败": "A Codex component failed to start",
    "Codex 安装验证失败": "Codex installation check failed",
    "依赖清单必须使用精确版本": "Dependency versions must be pinned",
    "正在准备 Python 3.12 和桥接依赖…": "Preparing Python 3.12 and bridge dependencies…",
    "Python 运行环境检查失败": "Python environment check failed",
    "无法准备 Jarvis 运行环境，请检查网络、磁盘及文件权限。":
        "Could not prepare Jarvis. Check network access, free space and file permissions.",
    # mcp_check.py
    "Codex 工具执行器自检失败": "Codex tool runner check failed",
    "眼镜工具清单不匹配": "Unexpected glasses tool list",
    "眼镜状态调用失败": "Glasses status request failed",
    "眼镜状态回执无效": "Invalid glasses status receipt",
    "无法确认手机状态": "Could not verify phone status",
    "手机离线": "Phone offline",
    "手机已响应，眼镜已折叠": "Phone responded, glasses folded",
    "手机已响应，眼镜未佩戴": "Phone responded, glasses off head",
    "手机已响应，眼镜暂不可用": "Phone responded, glasses unavailable",
    "手机暂未回执": "No phone response yet",
    "手机状态查询失败": "Phone status check failed",
    "手机已响应": "Phone responded",
    "主对话未绑定": "Main conversation not linked",
    "眼镜 MCP 调用正常  ·  ": "Glasses MCP verified  ·  ",
    "Codex 工具执行器自检失败。": "Codex tool runner check failed.",
    "眼镜 MCP 自检失败，请检查注册和桥接连接。":
        "Glasses MCP check failed. Check registration and the bridge connection.",
    # register_mcp.py
    "请使用 jarvis start，只有上线的主机可以注册眼镜工具。":
        "Run jarvis start. Only the active host can register glasses tools.",
}
