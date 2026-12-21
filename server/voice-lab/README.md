# Jarvis 语音服务

Mac 负责接收音频、驱动 Codex、处理工具请求和合成语音。手机维持与眼镜的连接并控制录音与播放。[项目首页](../../README.md) · [眼镜接口和已知限制](../../docs/hey-meta-streaming.md)

## 准备本机

在仓库根目录运行以下命令。需要 Python 3.12、uv、curl、OpenSSL 3 和已登录的 Codex CLI。首次安装需下载本地模型。

```sh
python3.12 server/voice-lab/setup.py
server/voice-lab/lab.sh wifi
server/voice-lab/lab.sh status
```

| 位置 | 用途 |
| --- | --- |
| `secrets/` | 本机共享密钥、开发证书、私钥和默认局域网地址。该目录被 Git 忽略 |
| `~/Library/Caches/visor-build/p1` | 模型、语音和 MCP 虚拟环境、运行日志 |
| `~/Library/Application Support/Visor Lab/Workspace` | 语音 Codex 工作目录和技能链接，沿用旧路径以保留本机工作区 |

手机 APK 在编译时读取共享密钥和公开证书。更换密钥或证书后须重新编译安装并重启服务。签名密钥和 TLS 私钥请留在本机。请勿上传包含个人连接配置的 APK。

## 连接与停用

- Wi-Fi 连接使用 Mac 的 `en0` 私有 IPv4 地址，端口为 `18768`。运行 `ipconfig getifaddr en0` 查看地址。在 Android 的「设置 → Meta AI → Jarvis · 流式语音」中启用 Wi-Fi，填入地址后点「测试连接」。测试不会录音。
- 服务使用 TLS 证书固定和共享密钥双向质询。服务每 10 秒检查一次当前地址。网络地址发生变化时，更新手机上的 IP 即可。
- USB 调试使用 `server/voice-lab/lab.sh start` 为单台 USB 手机建立 ADB 反向转发，端口为 `18767`。手机上关闭 Wi-Fi 选项即可切换。Mac 同时保留可用的局域网监听。
- `server/voice-lab/lab.sh stop` 结束服务并移除对应的 USB 转发。服务由当前用户的 launchd 托管，未配置开机自启。再次执行启动命令不会重启已有进程。

## 从 Mac 控制眼镜

手机语音设置开启「允许远程控制眼镜收音」后，从本目录运行 `"$HOME/Library/Caches/visor-build/p1/venv/bin/python" remote.py status` 检查。开始、提交、取消与打断示例见[远程操作和回执说明](../../docs/plans/p7-1-voice-control.md#在-mac-操作)。待机时只保持控制连接。请求丢失时先查询状态，避免重新发起录音。

## 模型与工具

- 按键模式直接传音频给 Codex。Hey Meta 模式下，Zipformer 产生中间转写，SenseVoice 负责首问，Paraformer 负责追问。
- 默认模型是 `gpt-6.3-astra`，推理强度 `medium`。服务会检查登录账号是否提供该模型。保持本机 Codex 配置并关闭跨会话记忆。需要输入或批准时请查看 Mac 对话框。
- 默认使用 [Qwen3-TTS 1.7B CustomVoice](https://huggingface.co/mlx-community/Qwen3-TTS-12Hz-1.7B-CustomVoice-4bit) 的 Serena 音色。由 MLX 在 Apple Silicon 上合成。语气指令和回答文字分开。模拟回放或首帧前合成失败时使用 MeloTTS。若只需轻量合成，可用 `setup.py --voice melo` 安装，再以 `VISOR_LAB_VOICE=melo server/voice-lab/lab.sh wifi` 启动。
- [眼镜 MCP](glasses_mcp.py) 通过私有 Unix 套接字连接到当前语音轮次。Codex 可以使用[三个技能](skills)选择查询设备、识别现场和拍照等操作。照片预览可能发送到 OpenAI。固件没有返回图片时不能可靠判断现场内容。

## 验证

以下命令在服务目录中运行。单元测试不需要眼镜或运行中的服务。

```sh
cd server/voice-lab
PY="$HOME/Library/Caches/visor-build/p1/venv/bin/python"
"$PY" -m unittest discover
```

服务启动后，可用 `"$PY" smoke.py mock --wifi` 做两段合成回放测试。下列测试会向 Codex 发送合成的内容。它们模拟手机和眼镜工具，不会触发真实快门。

| 命令参数 | 检查目标 |
| --- | --- |
| `button --wifi` | 原生音频输入及答复 |
| `partner --wifi --readback` | 唤醒、上下文追问、合成结果回查 |
| `status --wifi` | 模拟眼镜电量工具 |
| `view --wifi` 或 `attachment --wifi` | 模拟取景与附图，需要 ffmpeg |

用 `benchmark_asr.py` 和 `benchmark_voice.py asr` 回归中文识别。`benchmark_voice.py Serena` 测量合成首帧和时长。测试样音无法替代佩戴时的听感。
