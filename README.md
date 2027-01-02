<p align="center">
  <img src="docs/logo/jarvis-arc.svg" width="104" height="104" alt="Jarvis Arc-HUD Logo" />
</p>

<h1 align="center">Jarvis · 贾维斯</h1>

<p align="center">
  <strong>把电脑上的 Codex 戴在眼前与耳畔。</strong><br />
  面向 Meta Ray-Ban Display 的开源语音与镜片 HUD 伴侣，让你离开键盘、手机锁屏放进口袋，依然随时接入电脑上同一个 Codex 主对话。
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0-29D8FF?style=flat-square&labelColor=0D121A" alt="License: GNU AGPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Android-Kotlin%20%7C%20SDK%2037-29D8FF?style=flat-square&labelColor=0D121A" alt="Android Kotlin SDK 37" />
  <img src="https://img.shields.io/badge/Bridge-macOS%20%7C%20Ubuntu%2024.04-29D8FF?style=flat-square&labelColor=0D121A" alt="Bridge macOS and Ubuntu 24.04" />
  <a href="docs/MCP.md"><img src="https://img.shields.io/badge/MCP-16%20Glasses%20Tools-29D8FF?style=flat-square&labelColor=0D121A" alt="16 Glasses MCP Tools" /></a>
  <img src="https://img.shields.io/badge/Hardware-Meta%20Ray--Ban%20Display-29D8FF?style=flat-square&labelColor=0D121A" alt="Meta Ray-Ban Display" />
</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a> · <a href="#快速上手">快速上手</a> · <a href="#系统架构">系统架构</a> · <a href="#mcp-设备工具">MCP 工具</a> · <a href="#零硬件体验镜片原型">交互原型</a> · <a href="SECURITY.md">安全模型</a>
</p>

---

**Jarvis 不是又一个独立的语音助手，而是你电脑上 Codex 主对话的随身感官延伸。**

语义理解、代码分析、工具授权与 Agent 调度全部留在你本机或云端主机上的 Codex；Jarvis 只负责做好一件事——打通 **Meta Ray-Ban Display 眼镜**、**Android 手机伴侣** 与 **Linux / Mac 桥接主机** 之间的低延迟语音、视觉采集与镜片呈现，让你在散步、开会或离开工位时，依然能直接查项目、看测试报告、拍白板整理设计、在镜片上阅读图表并继续追问。

## 核心特性

- **口袋里的连续主对话** — 喊出自定义唤醒词或长按右镜腿，手机锁屏放在包里即可直连电脑上的同一个 Codex 主对话。手机端内置离线 NeuTTS（Mei）语音合成经蓝牙播报，播完后自动免唤醒连续追问，不看镜片也能完整听答。
- **600 × 600 镜片 HUD 与全屏阅读** — 无需登录 Meta 账号。留在 Jarvis 等镜片自然熄屏后，说唤醒词即可尝试恢复原页。听到收音提示音再提问。手动打开全屏「Jarvis」应用后，可在同一视野中阅读富文本、天气/指标卡片、趋势与对比图表以及交互选项；手动翻页立即停播，阅读永远优先。
- **按需视觉与严格本地隐私** — 镜腿快门自拍的照片、视频及双轨 Display Recording 留在手机本地，导入绝不自动上传服务器。仅当 Codex 需要看清当前视角或复盘某段操作时，才通过 `jarvis_glasses` MCP 按需拍摄或调取原件，且照片/视频经独立 HTTP 通道传输，不阻塞实时语音。
- **零配置漫游与多机无感交接** — 同时支持 macOS 与 Ubuntu 24.04（systemd）桥接主机。在个人 Tailscale 网络下，Jarvis App 自动发现并跟随当前在线主机；多台 Mac 之间一行 `jarvis start` 即可完成接管交接。同时也支持公网 IPv6 TLS 加密直连与 Tailscale 自动回退。
- **多终端扩展（小爱同学音箱）** — 除眼镜外，仓库还提供可选的 [小爱音箱入口](server/xiaoai/README.md)：音箱旁读识别事件并本地分流，常规家居控制保留给小爱原生链路，复杂问答与电脑任务直连同一个 Codex 主对话并流式逐句播报，支持可选原生抢答抑制（详见 [分流与播报条件](server/xiaoai/ROUTING.md)）。
- **手机端极简伴侣** — Jarvis App 专注于设备连接、历史回看、原声分段检索与断点回听、图库双轨合成、唤醒词录入与加密配对备份，不会与眼镜争夺对话入口。

## 零硬件体验镜片原型

还没有 Meta Ray-Ban Display 眼镜？仓库内置了一个零依赖的 **600 × 600 镜片交互原型**，与真机全屏网页共享同一套样式与光环动画。在浏览器中直接打开即可体验唤醒光环、连续追问、数据卡片、图表对比与选项确认：

```sh
# macOS
open -a "Google Chrome" prototypes/lens/index.html
# 或直接用任意现代浏览器打开 prototypes/lens/index.html
```

快捷键说明与交互路径见 [镜片交互原型说明](prototypes/lens/README.md)。

## 系统架构

Jarvis 坚持清晰的三端分工，名称与范围详见 [项目术语](docs/SPEC.md#项目术语) 与 [系统架构](docs/ARCHITECTURE.md)：

```mermaid
flowchart LR
    G["Meta Ray-Ban Display<br/>唤醒 · 收音 · 600×600 镜片 · 相机"]
    P["Jarvis App · Android<br/>AirShield/DataX 协议 · 离线 TTS · 媒体与历史"]
    H["Jarvis Connector · Mac / Linux<br/>单端口桥接 · 轮次留档 · 网络路由"]
    C["Codex 主对话<br/>语义理解 · 授权 · 电脑任务与 Agent 调度"]
    M["jarvis_glasses MCP<br/>16 项设备能力工具"]

    G <-->|蓝牙 & 按需 Wi-Fi| P
    P <-->|Tailscale / IPv6 TLS<br/>WebSocket + 独立媒体 HTTP| H
    H <-->|原声 + 开口上下文 / 流式文本| C
    C <-->|工具调用与真实回执| M
    M <--> H
```

| 组件 | 定位与职责 | 核心目录 |
| --- | --- | --- |
| **设备（眼镜）** | 佩戴者的第一人称输入与输出终端（当前面向 Meta Ray-Ban Display 开发与验收） | [SDK 文档索引](docs/sdk/README.md) |
| **Jarvis App** | Android 手机伴侣：接管蓝牙/Wi-Fi 协议、自定义唤醒、离线 Mei 语音合成、镜片页面服务、本地图库与只读对话历史 | [`app/`](app/) · [`core/`](core/) |
| **Jarvis Connector** | 运行在 Mac 或 Ubuntu 24.04 主机上的轻量桥接与守护服务：维护单一 Codex 主对话绑定、语音留档、多机交接与 MCP 导出 | [`server/jarvis/`](server/jarvis/) |

> 协议约束：日常语音路径中，手机与主机之间不传输实时 PCM——上行发送完整音频与上下文，下行流式发送文本分句由手机端离线合成，在移动弱网下依然稳定流畅。

## MCP 设备工具

Jarvis 向 Codex 导出统一的 **`jarvis_glasses`** MCP 服务，提供 **16 项**职责清晰的设备工具，让 Codex 自己决定何时续听、提问、拍照、录像或向镜片推图（完整契约与限制见 [MCP 工具契约](docs/MCP.md)）：

| 类别 | 工具名 | 用途 |
| --- | --- | --- |
| **状态与对话** | `glasses_status` · `glasses_listen_again` · `glasses_ask` · `glasses_end_conversation` | 读取设备与交互状态、延长续听、语音/镜片选项提问、优雅结束本次眼镜交谈 |
| **镜片呈现** | `glasses_hud_show` · `glasses_hud_page` · `glasses_show_image` | 推送结构化文稿、控制翻页或关闭、免登录 Meta 将主机截图或分析图推送到镜片 |
| **视觉与媒体** | `glasses_take_photo` · `glasses_get_photo` · `glasses_list_captures` · `glasses_record_video` · `glasses_get_video` | 按需拍照或录像、按时间/类型检索资产列表、按需取回高清原图或带音轨完整视频 |
| **手机相册** | `phone_list_photos` · `phone_get_photo` | 授权后按时间查找本地图片和截图，按编号读取指定图片的识图副本 |
| **手机共享文件** | `phone_list_files` · `phone_read_file` | 在「手机权限 → 共享文件」单独开启系统文件管理权限，Codex 只能查找和按需读取，支持分段 |

## 快速上手

### 1. 在 Mac 或 Ubuntu 24.04 主机启动 Jarvis Connector

无需手动安装 Python、uv 或 Codex CLI，脚本会按平台自动准备隔离的 Python 3.12 环境与经 SHA-256 校验的配套组件，并静默验收 `jarvis_glasses` MCP：

```sh
# 克隆仓库后在根目录执行
git clone https://github.com/parallelarc/Jarvis.git
cd Jarvis
./install.sh --start
```

按终端提示完成 Codex 与 Tailscale 登录及手机配对。之后在任意目录即可使用 `jarvis start` 上线、`jarvis status` 查看在线主机、`jarvis doctor` 自检、`jarvis update` 等待空闲无损升级。详细运维、Linux 云端部署、多台 Mac 自动接管与 IPv6 加密直连见 [Jarvis Connector 运行手册](server/jarvis/README.md)。

### 2. 构建并安装 Android 伴侣 App

按下方 [Android 构建与部署](#android-构建与部署) 准备签名并安装到 Android 手机。首次配对可在 Jarvis App 内完成（需 Meta 机主授权），已有眼镜也可直接通过 [加密配对备份](docs/sdk/06-settings-and-mobileconfig.md#眼镜配对与恢复) 恢复。

### 3. 连接网络

默认让手机与主机登录**同一个私人 Tailscale 账号**，打开 Jarvis App 即自动发现并跟随当前在线主机，无需手填 IP。也可在「我的 → Mac 连接 → 高级网络设置」配置 [IPv6 加密直连](server/jarvis/README.md#ipv6-加密直连)。

### 4. 戴上眼镜，开始第一轮对话

首次使用时，在手机「我的 → 唤醒词」选择录入本人声纹或仅检测人声。新录入先读三句，再用第四句话单独测试，通过后才启用。已录入的配对升级后继续验证声纹，确认删除声纹后改为仅检测人声，旁人也可能提交指令。未选择或未通过[本地检测](docs/sdk/03-voice-wake-and-audio.md#本人声纹)时不提交。构建时自动下载并校验所需模型。

戴上 Meta Ray-Ban Display，喊出已录入的唤醒词（或长按右镜腿），问一个只读问题（例如「查一下最近一次构建为什么失败」）。核对眼镜语音播报、镜片呈现与手机「对话」历史是否对应同一轮；切换网络后继续追问，验证是否仍在同一主对话中。

## 当前能力与已知限制

Jarvis 以 [15 个端到端产品体验场景](docs/SPEC.md) 作为验收基准，所有未完成真机验证的环节都在 [当前实现与差距](docs/ARCHITECTURE.md#当前实现与差距) 中如实记录：

| 使用环节 | 当前可体验的能力 | 已知限制与待实测项 |
| --- | --- | --- |
| **唤醒与收音** | 自定义唤醒词或长按右镜腿启动；眼镜原生提示音表示检测到唤醒词，上扬双音表示收音就绪，开口后轻响一声表示检测到人声，下行双音表示进入思考。 | 唤醒在本地触发，回答需连上主机 Codex；提示音听感与连说首字仍持续按真机环境调优。 |
| **听答与追问** | 播完自动免唤醒连续追问；[全屏对话](docs/sdk/05-display-hud-and-virtual-band.md#手动阅读)中返回可取消收音或退出等待，单击/双击或滑页立即停播。 | 退出等待或停止播报不会终止电脑端任务；部分镜腿按键映射与尾字表现仍需真机复核。 |
| **镜片全屏阅读** | [首次登记](app/src/webProbe/README.md#真实对话试用)后手动打开「Jarvis」查看待机光环、富文本、卡片、图表与图片。自然熄屏可用唤醒词恢复原页，主动退出后需手动重开。不自动打开提词器或简报。 | 首次全屏入口登记需同签名工具包与独立 HTTPS 开发证书；网页内连续换图仍在真机核对中。 |
| **电脑任务与确认** | 发起只读代码审查/报告分析，执行中可追加语音；带选项问题支持在全屏应用左右滑动选择、单击确认。 | 执行中追加是否采纳取决于 Codex 反馈；修改文件或对外发送的原生审批尚不能完全依赖眼镜确认。 |
| **照片与视频** | 自拍媒体仅留本地；Codex 可通过 MCP 按需拍摄或调取照片、视频，独立 HTTP 连接不阻塞语音。 | 完整视频传到主机后，Codex 实际读取画面与音轨的表现需按模型版本分别验证。 |
| **历史与设置** | 手机「对话」支持分段检索、原文定位、原声倍速回听；「我的」管理主机连接、四档思考强度、唤醒词与加密配对备份。 | 语音转写依赖主机识别环境；未缓存的录音需连接主机才能回听。 |

> 说明：眼镜体验在 **Meta Ray-Ban Display** 上开发与真机验收；[小爱音箱入口](server/xiaoai/README.md)按设备固件条件单独验收（需支持识别日志、原生播报与运行自有程序）；无屏 Meta 眼镜留待后续，见 [范围边界](docs/SPEC.md#范围边界)。

## Android 构建与部署

构建环境要求 **JDK 21**、**Android SDK 37** 与仓库自带的 Gradle Wrapper。配置 `JAVA_HOME`、`ANDROID_HOME` 后，可执行与 [CI](.github/workflows/build.yml) 一致的单测与编译检查：

```sh
./gradlew testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

如需构建内置离线 Mei 音色的安装包，请先按 [手机离线音色构建](docs/sdk/03-voice-wake-and-audio.md#手机离线音色构建) 准备模型资产。

Release 包签名通过标准环境变量注入（PKCS12 密钥库），不会将任何证书或密码写入仓库：

```sh
export JARVIS_KEYSTORE="/path/to/your-release.p12"
export JARVIS_KEYSTORE_PASSWORD="your-password"
export JARVIS_KEY_ALIAS="your-key-alias"
./gradlew :app:assembleRelease
```

> **已有配对手机覆盖升级**请使用 [`app/deploy.sh`](app/deploy.sh)，保留应用身份、原签名和本地配对数据。脚本面向单台 USB 调试手机和既有维护者签名路径。首次自行构建请先用自己的签名安装。切勿卸载或清除应用数据。
>
> Android 在覆盖安装时会重启应用，可能中断正在进行的问答。脚本先传完 APK，再检查 Jarvis 的前台通知和眼镜交互唤醒锁。检测到会话或镜片页面使用中就等待，连续三次空闲才提交安装。无法确认状态或等待期间安装已变化时中止。相同 APK 跳过安装。升级后脚本核对 APK 哈希，还需核对版本、原配对与自动重连。镜片页面改动另按[本机验证](app/src/webProbe/README.md#本机验证)核对。

## 安全与隐私

Jarvis 默认按**单人自托管**模型设计：

- 严禁向仓库提交任何凭据、私钥、签名文件、真实设备标识或个人录音/照片，本地提供 [pre-commit 安全门禁](.githooks/pre-commit)。
- 照片、视频与双轨录屏默认留在本机，绝不因导入而自动上传。
- 公网 IPv6 直连强制 TLS 1.2+ 与 `Bearer` 令牌强校验，仅开放最小手机路由白名单；Linux 云端桥接默认运行在最小权限 `systemd` 沙箱与 `nftables` 单设备过滤策略下。

更多信任边界、网络配置建议与漏洞披露流程见 **[SECURITY.md](SECURITY.md)**。

## 文档导航

| 文档 | 内容说明 |
| --- | --- |
| [产品体验规格 (`docs/SPEC.md`)](docs/SPEC.md) | 术语定义、15 个核心验收场景与产品边界 |
| [系统架构 (`docs/ARCHITECTURE.md`)](docs/ARCHITECTURE.md) | 三端职责、交互状态机与逐场景实现差距 |
| [MCP 工具契约 (`docs/MCP.md`)](docs/MCP.md) | 16 项 `jarvis_glasses` 工具定义与核对方式 |
| [设备与桥接 SDK 手册 (`docs/sdk/README.md`)](docs/sdk/README.md) | AirShield/DataX 传输、语音、相机、镜片 HUD、桥接 API 与排障分册 |
| [Connector 运行手册 (`server/jarvis/README.md`)](server/jarvis/README.md) | Mac / Ubuntu 24.04 安装、多机接管、IPv6 TLS 直连、更新与迁移 |
| [手机设计系统 (`core/design/README.md`)](core/design/README.md) | 极夜黑与电光青视觉主题、排版与字体许可 |
| [参与贡献 (`CONTRIBUTING.md`)](CONTRIBUTING.md) · [项目总纲 (`AGENTS.md`)](AGENTS.md) | 开发工作流、提交规范、测试命令与协作边界 |

## 参与贡献与开源致谢

欢迎提交 Issue、真机测试反馈与 Pull Request！开始前请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md) 并启用本地提交钩子（`git config core.hooksPath .githooks`）。

- 全仓库代码遵循 **[GNU AGPL-3.0 许可证](LICENSE)**。
- 眼镜 AirShield / DataX Android 底层协议栈衍生自开源项目 Visor，完整第三方归属与字体许可见 **[开源致谢 (`core/NOTICE.md`)](core/NOTICE.md)**。

<!-- 维护规则（Agent）：用户入口、运行条件或能力边界改变时，按实际使用路径核对简介、上手步骤与 Android 构建与部署章节。只介绍可用功能及限制，计划和实现细节链接到对应文档，遵循 AGENTS.md。 -->
