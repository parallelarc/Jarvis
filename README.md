# Jarvis · 贾维斯

通过 Meta Ray-Ban Display 和 Android 手机，用中文与 Mac 上的 Codex 对话。可以按键说一整段话，也可以用 Hey Meta 唤醒后连续追问。Codex 能通过 MCP 调用眼镜相机和设备工具。

基于 [macedonga/visor](https://github.com/macedonga/visor/tree/d859fd6) 的 Android 客户端开发，保留原项目历史、协议实现和 [AGPL-3.0 许可证](LICENSE)。本项目独立于 Meta 和 OpenAI。

[项目路线图](ROADMAP.md) · [里程碑](https://github.com/parallelarc/Jarvis/milestones) · [需求列表](https://github.com/parallelarc/Jarvis/issues) · [开发中的 PR](https://github.com/parallelarc/Jarvis/pulls)

**当前优先开发**　[眼镜高清显示 #19](https://github.com/parallelarc/Jarvis/issues/19) · [草稿 PR #20](https://github.com/parallelarc/Jarvis/pull/20)　先在眼镜上验证中文、图片和示例列表的实际清晰度。

## 选择对话方式

|  | 按键直连（默认） | Hey Meta 中文问答 |
| --- | --- | --- |
| 开始 | 首页点「开始收音」，出现「正在收音」后说话 | 启用 3P 中文问答后说 Hey Meta |
| 提交 | 点「停止并发送」 | 语音停顿后自动判断结束 |
| Codex 输入 | 整段 WAV，保留中间停顿 | Mac 本地识别的中文，按需附图 |
| 回答 | 蓝牙媒体通道播放到眼镜 | 眼镜原生会话播放 |
| 追问 | 再按一次开始，约 3 分钟内复用临时会话 | 回答后直接追问，最长等待约 8 秒 |

两种模式共用本机 Qwen3-TTS 1.7B 的 Serena 音色。按钮模式默认使用眼镜麦克风，只有显式选择才会使用手机麦克风。

## 快速开始

需要已配对的兼容眼镜、Android 12 或更高版本的手机和一台 Mac。默认语音合成使用 Apple Silicon。新设备配对另需本地 Meta 配置，见[构建与配对](#构建与配对)。

1. 在 Mac 上准备 JDK 21、Android SDK 37.0、Python 3.12、uv、curl、OpenSSL 3 和已登录的 Codex CLI。
2. 在仓库根目录执行以下命令。首次安装会下载模型并生成本机连接凭据，请先完成初始化再构建 APK。

```sh
python3.12 server/voice-lab/setup.py
server/voice-lab/lab.sh wifi
./gradlew :app:assembleRelease
```

3. 使用自己的签名安装。手机和 Mac 接入同一局域网，打开「设置 → Meta AI → Jarvis · 流式语音」，核对 Mac 地址并点「测试连接」。
4. 保持模拟回放、单轮问答及 3P 关闭，回到首页试一次按键对话。需要免手持时，按[中文连续对话说明](docs/hey-meta-streaming.md#hey-meta-中文连续对话)切换。

## 构建与配对

- 包名沿用 `com.macedonga.visor.lab`。从 Visor Lab 原地更新时须用同一签名。请保留已有安装和配对数据。未配置签名时，Release 只生成未签名 APK。
- Gradle 通过环境变量 `VISOR_KEYSTORE`、`VISOR_KEYSTORE_PASSWORD`、`VISOR_KEY_ALIAS` 读取本地签名配置。
- 从新设备登录和设置所有权时，Visor 依赖 `VISOR_META_HW_TOKEN`、`VISOR_META_AR_TOKEN`、`VISOR_META_FRL_TOKEN`。由环境变量或本地 `local.properties` 提供。缺少它们仍可编译，不能依此判定新设备配对可用。
- 不带 `secrets/` 的干净检出可以编译和运行单元测试。语音入口需要初始化后重新构建。个人构建包含共享密钥，**不要上传 APK、密钥、配对备份或音视频样本**。

### 原版 Visor 能连接，Jarvis 提示重新设置

手机蓝牙已配对时，眼镜仍可能拒绝 Jarvis 之前保存的配对。此时可以只更换配对，保留语音、模型、账号和其他设备的设置。

1. 在同一部手机的[原版 Visor](https://github.com/macedonga/visor/releases) 中使用原来的 Meta 账号连接这副眼镜，确认显示「就绪」和电量。在「设置 → 备份与恢复」开启「包含密钥与账号」，将新的加密备份保存在手机本地。请保管好口令和文件。
2. 暂停原版，避免两个客户端争用连接。打开 Jarvis，选中断开连接的这副眼镜。进入「设置 → 备份与恢复 → 仅更新眼镜配对」。若看到缺少配置的提示，也可点「从备份恢复」进入这个页面。
3. 选择刚保存的文件，在手机输入口令，核对提示后点「更新并连接」。只会替换当前眼镜的配对。确认眼镜重新显示就绪和实时电量。完整「恢复」还会写入账号和设置。
4. 备份仍包含原版的登录信息。请勿上传或分享，确认连接正常后妥善保存或删除。

该流程用于同手机、同眼镜的重连。首次配对、换手机、地址不匹配及其他眼镜不能通过此入口替换已有配对。它不会补齐 Meta 应用配置。

## 数据流与限制

眼镜通过蓝牙把声音传给手机，手机分块发到 Mac。按键模式在确认发送后才将整段音频提交给 OpenAI Codex。取消会丢弃尚未提交的录音。唤醒模式会将本机转写结果交给 Codex。启用视觉工具后，照片预览也可能发给 OpenAI。语音回复在 Mac 上合成。

- **长录音**曾在约一分钟后停流。若与 Mac 的连接仍正常，可发送已录部分或取消。停流后不会自行续录。
- **相机**已验证语音触发快门。眼镜不一定回传预览，能拍照不代表模型已看到图片。
- **会话**目前由语音服务创建临时线程。桌面已有会话的接续、眼镜上的会话列表和 Apple Watch 远程控制尚未接通。

## 开发导航

| 路径 | 内容 |
| --- | --- |
| [app](app) | Android 界面、配对、声音设置、显示及手势入口 |
| [core/assistant](core/assistant) | 眼镜收音、3P 会话、音频传输、播放与相机请求 |
| [server/voice-lab](server/voice-lab/README.md) | Mac 服务、Codex App Server、ASR、TTS 和测试命令 |
| [skills](server/voice-lab/skills) | 设备操作、拍照留存、现场辨认三个 Codex 技能 |
| [语音与眼镜接口](docs/hey-meta-streaming.md) | 数据流、故障处理、MCP 工具和实测边界 |
| [prototypes/watchOS](prototypes/watchOS) | 独立的手表按键原型 |

提交前的本机检查见 [CONTRIBUTING.md](CONTRIBUTING.md)。
