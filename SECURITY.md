# Security Policy · 安全策略

Jarvis 连接个人智能眼镜、手机伴侣与可操作主机文件/终端的 Codex 主对话，安全性与隐私边界是项目的第一优先级。部署前请务必阅读以下信任模型与安全说明。

## 信任模型与部署边界

Jarvis 面向**单人自托管**场景设计，依赖以下核心安全假设：

1. **私人 Tailscale 网络假设**：
   - 在 macOS 上，`jarvisd` 默认信任同一 Tailscale 网络（`100.64.0.0/10`、`fd7a:115c:a1e0::/48`）内通过本机 `tailscale status --json` 校验的同网节点，且校验 `Origin` 头以防浏览器 CSRF。
   - **重要提示**：请仅在**个人专属的私人 Tailnet** 中运行 macOS 桥接。如果您的 Tailnet 与他人或企业团队共享，请通过 Tailscale ACL 严格限制 TCP `18768` / `18769` 的访问来源，或使用具备单设备绑定与 `nftables` 过滤的 Linux 云端桥接模式。
2. **Linux 云端桥接隔离**：
   - `install_linux.sh` 默认创建最小权限系统用户 `jarvis`，开启 `systemd` 沙箱（`ProtectSystem=strict`、`ProtectHome=yes`、`PrivateDevices=yes`、`NoNewPrivileges=yes` 及云元数据地址阻断），并通过 `/etc/jarvis/phone.json` 与 `nftables` 仅放行已绑定的单台 Android 手机节点。
3. **公网 IPv6 直连**：
   - 可选的公网 IPv6 监听（默认 TCP `18770`）强制 TLS 1.2+ 与 `Authorization: Bearer` 恒定时间比对，拒绝浏览器 `Origin` 请求与 URL Query Token，且仅暴露最小化的手机路由白名单（不暴露本地管理或 `/internal/*` 接口）。
   - **切勿**将 `18768`（主桥接）或 `18769`（多机接管）暴露到公网。
4. **本地媒体与数据最小化**：
   - 用户自行拍摄的照片、视频和 Display Recording 留在手机本地，图库导入不会自动上传至主机或第三方服务。
   - 语音录音与按需传回的媒体仅保存在主机用户数据目录（如 `~/Library/Application Support/Jarvis` 或 `/var/lib/jarvis`），绝不写入代码仓库。
   - Android 应用显式关闭了系统自动备份（`android:allowBackup="false"`），眼镜配对导出采用用户口令加密。
5. **Android 明文流量说明**：
   - 当前 `AndroidManifest.xml` 中启用了 `android:usesCleartextTraffic="true"`，用于连接局域网或 Tailscale（底层已由 WireGuard 加密）内的桥接地址。公网跨网访问请务必使用 Tailscale 或 HTTPS/WSS IPv6 直连。
6. **凭据与签名保护**：
   - 切勿将 `jarvis.token`、TLS 私钥、Android 签名文件（`.p12`/`.jks`/`.keystore`/`.pass`）或设备配对备份提交到 Git、写入命令行参数、粘贴进 URL 或随日志公开。
   - 开发者在本地请启用仓库安全钩子：`git config core.hooksPath .githooks`。

## 漏洞披露（Reporting a Vulnerability）

如果您发现安全漏洞（例如鉴权绕过、路径穿越、命令注入、凭据泄露、跨设备越权访问等），**请勿直接提交公开 Issue 或 Pull Request**。

请通过以下方式负责任地私密披露：

1. **首选**：在 GitHub 仓库的 **Security → Advisories → Report a vulnerability** 提交私密安全报告（GitHub Private Vulnerability Reporting）。
2. 提交时请尽量包含：
   - 影响组件（Android App / Jarvis Connector / MCP / 安装脚本）与对应提交哈希或版本；
   - 清晰的问题原理与最小复现步骤；
   - 影响评估与修复建议（如有）。
   - **请务必脱敏**：移除所有真实 Token、IP 地址、主机名、设备序列号与个人媒体。

我们会在收到报告后尽快确认影响范围、评估修复方案并在发布补丁后致谢（除非您希望保持匿名）。
