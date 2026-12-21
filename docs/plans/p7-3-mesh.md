# P7.3 · 通过私有 Mesh 在外网连接家中的 Mac

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/4) · [现有语音链路](../hey-meta-streaming.md)

手机离开家庭 Wi-Fi 后仍能与家中 Mac 建立控制和语音连接，不依赖 USB。

## 网络边界

在 Android 的语音设置中选择 USB、Wi-Fi 或 Tailscale。旧 Wi-Fi 配置继续生效，局域网与 Mesh 分别存放地址。USB 只用回环 18767。两种无线方式共用 18768、固定的实验室 TLS 证书、主机名校验和双方随机数质询。禁止 URL、主机名、代理跳转与明文回退。

- Wi-Fi 只接受 RFC 1918 的 IPv4 地址。服务端取 en0 的局域网地址。
- Mesh 需要手动填写 [Tailscale 节点 IPv4](https://tailscale.com/docs/concepts/tailscale-ip-addresses)。只接受 100.64.0.0/10 内的规范十进制地址，排除网段首尾及 100.100.100.100。Mac 用 `tailscale ip -4` 和 `ifconfig -a` 复核唯一启用的地址归属，每 10 秒重新检查。撤销或地址变化会关闭旧监听和其连接，USB 与 Wi-Fi 各自运行。
- Android 每次连接都检查当前 VPN、节点地址和匹配目的地的路由，通过该 [Network 的套接字工厂](https://developer.android.com/reference/android/net/Network#getSocketFactory()) 创建连接。手机已有其他 VPN 时不会擅自停用。单独一个 100 网段地址、运营商 CGNAT、全局默认路由均不足以启用。TLS 和密钥继续验证另一端身份。

| 路径 | 测试动作 | 成功证据 |
| --- | --- | --- |
| USB 与家庭 Wi-Fi | 分别执行连接检查和一轮对话 | 旧入口仍可使用 |
| 手机蜂窝网络 → 私网 Mac | 关闭家庭 Wi-Fi 并拔掉 USB，发起一次新录音 | 控制回执、完整上传、佩戴者听到回答 |
| Wi-Fi 切蜂窝网络 | 在待机、收音、提交后分别切换 | 恢复后显示真实状态，不重放开麦或重复提交 |
| 撤销节点或使用错误证书 | 重新连接 | 返回可定位的错误，不降级为明文 |

## 可复现记录

1. 沿用语音实验的本地密钥和构建环境。在 `server/voice-lab` 用实验环境的 Python 运行 `lan.py`，再构建客户端，使其包含同一张证书。已有证书不会被覆盖。密钥和证书仅留本机。
2. 两端加入允许互访的同一 Tailscale 网络，在管理端仅授权测试手机到这台 Mac 的 TCP 18768。确认 Mac 的 Tailscale CLI 可用。无需公网转发。待当前语音结束后运行下列命令。

```sh
./lab.sh stop
export VISOR_MESH_IP="$(tailscale ip -4)"
./lab.sh wifi
```

3. 在手机选择 Tailscale，填写同一个 Mac 地址并测试连接。若控制状态为 `MESH_VPN`，检查 Android 的 VPN 及分应用设置。若为 `MESH_ROUTE`，检查路由和目的节点。证书或认证错误需要重新核对两端配置。掉线只重连控制通道，使用状态查询核对当前轮，继续录音需再次明确操作。
4. 恢复旧路径时先在管理端撤销手机访问权限，手机切回 Wi-Fi 或 USB。Mac 运行 `./lab.sh stop`、`unset VISOR_MESH_IP`、`./lab.sh start`。只用局域网时最后一步用 `./lab.sh wifi`。已运行的 launchd 任务仅在重启后读取新值。

## 本轮验证

- 在测试进程内创建两套临时证书，用回环 WSS 核验正确证书和凭据成功、错误证书、主机名和凭据失败。模拟 Tailscale 地址丢失、非 VPN 接口、重复地址、CLI 超时、端口不可用和证书缺失。单独验证错误地址不回退，以及旧控制连接上的命令不会在新连接上重放。
- 测试设备尚未配置同一 Tailscale 网络。手机移动数据、切网、USB 和局域网的实机时延及语音播放均待记录。未更改现有 VPN。手表另行验证。

## 代码入口

[LabTransport.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabTransport.kt) · [LabVoicePanel.kt](../../app/src/main/kotlin/com/macedonga/visor/settings/LabVoicePanel.kt) · [lan.py](../../server/voice-lab/lan.py) · [server.py](../../server/voice-lab/server.py)
