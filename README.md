<p align="center">
  <img src="docs/logo/jarvis-arc.svg" width="96" height="96" alt="Jarvis Arc-HUD Logo" />
</p>

<h1 align="center">Jarvis · 贾维斯</h1>

> **本文维护规则（Agent）**　用户入口、运行条件或能力边界改变时，按实际使用路径核对简介和上手步骤。只介绍可用功能及限制，计划和实现细节链接到对应文档。（[项目总纲](AGENTS.md)）

Jarvis 让你戴着 Meta Ray-Ban Display 眼镜，用中文请 Mac 上的同一个 Codex 主对话查阅项目、分析报告，听取结论，在镜片上阅读和追问。

在眼镜场景中，手机上的 **Jarvis App** 连接眼镜并提供历史和设置，Mac 上的 **Jarvis Connector** 连接 Codex 主对话。眼镜和小爱同学音箱统称为**设备**。名称和适用范围见[项目术语](docs/SPEC.md#项目术语)。

日常语音问答无需打开镜片应用。已配置全屏入口的用户可以在眼镜应用列表手动打开「Jarvis」，在同一页查看对话和图片，无需登录 Meta。

[产品体验规格](docs/SPEC.md)列出 15 个验收场景。[当前实现与差距](docs/ARCHITECTURE.md#当前实现与差距)逐项说明哪些已有实现，哪些仍需修正或实测。

## 使用提示与已知限制

| 使用环节 | 目前可以尝试 | 已知限制 |
| --- | --- | --- |
| 开始对话 | 喊已录入的唤醒词，或长按右镜腿。上扬双音表示正在听，下行双音表示开始思考。 | 提示音的实际听感和连说时的首字仍需在眼镜上核对。唤醒可在本地触发，回答需要连到电脑上的 Codex。 |
| 听答与追问 | [全屏对话](docs/sdk/05-display-hud-and-virtual-band.md#手动阅读)中，返回可取消收音或退出等待，单击或双击可停读。滑动翻页也会停读。播完后自动免唤醒连续追问。 | 退出等待后电脑任务仍可继续。镜腿按键和尾字仍需真机验证。 |
| 全屏阅读 | [首次登记](app/src/webProbe/README.md#真实对话试用)后，手动打开「Jarvis」，看到待机光环后照常唤醒。退出后仍可用原来的文稿和图片简报。 | 首次配置需要同签名的工具包和单独的网页证书。[真机已验证](docs/sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)长答跟页、手动停播和追问，网页内连续换图仍待核对。 |
| 在电脑上处理任务 | 试着让 Codex 查看项目里的测试报告，再追问失败原因。 | 可以在执行中追加语音，是否采纳需看 Codex 反馈。停止播报或结束眼镜交谈不会停止电脑任务。 |
| 使用照片和视频 | 自行拍摄的媒体留在本地。可让 Codex 按需拍摄或调取照片、视频。 | 完整视频传到 Mac 后，仍需核对 Codex 是否实际使用画面和音轨。 |
| 查记录与设置 | 在「对话」查看已同步的历史、搜索和回听，在「我的」管理 Mac 连接、唤醒词、眼镜配对备份与权限。 | 转写依赖 Mac 识别环境。未缓存的录音需要连接 Mac 才能回听。 |

Jarvis 提问时可以直接回答。带选项的问题读完会在[全屏应用](docs/sdk/05-display-hud-and-virtual-band.md#手动阅读)中显示选择列表，左右滑动切换，单击确认。修改文件或对外发送内容前，尚不能依赖眼镜完成所有确认。未打开全屏页面时，可在未登录 Meta 的情况下把 Mac 上的图片送到镜片简报，连续换图后回到文字。从音量、亮度等快捷设置页也可以进入图片。若图片未出现，见[镜片排查](docs/sdk/08-pitfalls-and-troubleshooting.md)。

## 安装与首次使用

1. 在 Mac 上登录 Codex，用[一行命令](server/jarvis/README.md#新电脑一行安装)安装并启动 Jarvis Connector。已有代码可直接运行 `./install.sh --start`。在要使用的 Mac 上运行 `jarvis start` 即可[自动接管](server/jarvis/README.md#主机登记与手动上线)，首次也无需选择角色。同一 Tailscale 账号下其他可达的本人 Mac 会停止各自的 Jarvis Connector，启动端显示结果和手机连接地址。用 [`jarvis update` 升级](server/jarvis/README.md#更新与卸载)，在线时自动等空闲后重启，离线时保持离线。`jarvis uninstall` 卸载时可选择保留数据。[换机](server/jarvis/README.md#迁移到另一台-mac)时每台 Mac 使用自己的 Codex 主对话。
2. 按[手机构建说明](#android-构建与部署)构建 Jarvis App 并安装到 Android 手机上。已有设备配对时，使用原应用身份与签名覆盖安装。首次配对需要 Meta 机主授权和应用配置。已有眼镜可用[加密配对备份](docs/sdk/06-settings-and-mobileconfig.md#眼镜配对与恢复)恢复。
3. 默认让手机和 Mac 登录同一私人 Tailscale 账号。也可配置 [IPv6 加密直连](server/jarvis/README.md#ipv6-加密直连)。打开 Jarvis App，默认会[自动发现并跟随在线 Mac](docs/sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点)，无需填写 IP。点主界面的 Jarvis 状态卡，或进入「我的 → Mac 连接」，在「当前 Mac」核对主机名和地址并测试延迟。Tailscale 换机时会自动跟随。需要 IPv6 直连时，进入「高级网络设置」填写地址和令牌。
4. 戴上眼镜问一个只读问题，核对眼镜播报、镜片内容和手机历史是否对应同一轮。换网后继续询问，检查是否仍在同一主对话中。

## Android 构建与部署

在仓库根目录使用 JDK 21、Android SDK 37 和仓库的 Gradle Wrapper。设置 `JAVA_HOME`、`ANDROID_HOME`，运行与 [CI](.github/workflows/build.yml) 相同的检查。手机使用离线 Mei 音色时，先按[语音构建说明](docs/sdk/03-voice-wake-and-audio.md#手机离线音色构建)准备模型。

```sh
./gradlew testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

已有配对的手机连接 USB 并授权调试。确认目标唯一、没有正在进行的问答、录像或导入。按[交付约定](AGENTS.md#协作与交付)执行 [`app/deploy.sh`](app/deploy.sh)。脚本从本机 `~/.android/jarvis-lab/` 的 `lab.p12` 和 `lab.pass` 加载签名，使用 SDK Build Tools 37.0.0 核对应用身份和证书，执行 `adb install -r` 并比对安装后的 APK。失败时先检查目标、签名和版本，保留现有安装。

安装后核对版本、原配对、设置和手机自动重连。镜片页面改动另做[显示验证](app/src/webProbe/README.md#本机验证)。首次安装需要自行准备签名，未签名的 Release 包无法安装。

## 开发导航

[项目总纲](AGENTS.md) 说明开发和维护边界。[系统架构](docs/ARCHITECTURE.md) 解释设备、Jarvis App 和 Jarvis Connector 的分工。[MCP 工具契约](docs/MCP.md)区分目标工具和源码现状。修改具体模块时，按 [SDK 索引](docs/sdk/README.md) 查阅分册。

## 致谢与许可证

全仓库代码遵循 [GNU AGPL-3.0 许可证](LICENSE)。底层协议栈的来源见[开源致谢](core/NOTICE.md)。
