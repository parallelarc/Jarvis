<p align="center">
  <img src="docs/logo/jarvis-wave.svg" width="104" height="104" alt="Jarvis 声波标志" />
</p>

<h1 align="center">Jarvis · 贾维斯</h1>

<p align="center">
  <strong>把 Codex 主对话延伸到你的眼镜。</strong><br />
  戴上 Meta Ray-Ban Display，开口提问，在镜片上看答案，接着追问。手机可以锁屏放在口袋里。
</p>

<p align="center">
  <a href="README.en.md">English</a> ·
  <a href="#系统架构">系统架构</a> ·
  <a href="#快速上手">快速上手</a> ·
  <a href="#零硬件体验镜片原型">体验原型</a> ·
  <a href="#mcp-设备工具">设备工具</a> ·
  <a href="#安全与隐私">权限与隐私</a>
</p>

## 系统架构

你在眼镜里问「今天的构建比周一快多少？」手机把通过本地检测的语音交给主机。Codex 可以在主机上查看你授权的构建记录，手机收到回答后逐句播报，同时把文字送到镜片上。

```mermaid
flowchart LR
    G["Meta Ray-Ban Display<br/>收音 · 镜片 · 相机"]
    P["Jarvis App · Android<br/>设备连接 · 离线播报"]
    H["Jarvis Connector<br/>Mac 或 Ubuntu 24.04"]
    C["Codex 主对话<br/>理解 · 授权 · 执行"]
    M["jarvis_glasses MCP<br/>16 项设备工具"]
    G <-->|蓝牙与按需 Wi-Fi| P
    P <-->|Tailscale 或 IPv6 TLS| H
    H <-->|原声与上下文 · 流式文本| C
    C <-->|工具调用与回执| M
    M <--> H
```

<p align="center">
  <img src="docs/images/home-zh.png" width="31%" alt="待机，等待唤醒词" />
  <img src="docs/images/answer-zh.png" width="31%" alt="回答，今天的构建少用了 48 秒" />
  <img src="docs/images/choice-zh.png" width="31%" alt="选择是否查看最耗时的步骤" />
</p>

*镜片页面示例，使用虚构的构建数据。左右滑动切换选项，单击确认。*

**眼镜**负责收音、显示和拍摄。[Android 手机](app/)通过[设备协议](core/)连接眼镜，管理语音、媒体和历史。[Jarvis Connector](server/jarvis/) 运行在 Mac 或 Linux 主机上，让 Codex 在同一个主对话里处理问题和调用工具。

换网络后，只要连回同一台主机，就能接着问。切换主机时，任务、文件和对话留在原机。切回原机即可继续。详见[系统架构](docs/ARCHITECTURE.md)和[项目术语](docs/SPEC.md#项目术语)。

## 快速上手

准备一副 **Meta Ray-Ban Display**、一台 **Android 12 或更新版本**的手机，以及能运行 Codex 的 **Mac 或 Ubuntu 24.04** 主机。暂时没有眼镜，也可以[在浏览器里体验镜片](#零硬件体验镜片原型)。

### 1. 在 Mac 或 Ubuntu 24.04 主机启动 Jarvis Connector

在要交给 Codex 处理任务的主机上运行以下命令。已有仓库时，进入仓库根目录执行最后一行即可。

```sh
git clone https://github.com/parallelarc/Jarvis.git
cd Jarvis
./install.sh --start
```

首次安装需要联网和仓库读取权限。支持 ARM64 和 x86_64。Ubuntu 还需要 systemd 和有 sudo 权限的账号。

安装器准备 uv、独立的 Python 3.12 环境、Codex CLI 和工具执行器。按提示登录 Codex 和 Tailscale，完成手机绑定。启动后会静默核对工具清单并调用 `glasses_status`。这一步不会拍照或发声，手机尚未连上时主机会等待连接。

### 2. 构建并安装 Android 伴侣 App

按 [Android 构建与部署](#android-构建与部署)安装签名包。**Jarvis 的配对向导无需安装官方 Meta AI App。** 只有 Android 蓝牙配对记录还不够，Jarvis 也需要这副眼镜认可的配对密钥。

- **换手机，旧手机还能连上眼镜**　先在旧手机「我的 → 配对备份与恢复 → 仅备份眼镜配对」设置密码，保存加密文件。再在新手机「从备份恢复 → 仅恢复眼镜配对」选取文件并输入密码。如有系统蓝牙配对提示，按提示完成。有效备份可以免去重新登录 Meta。确认新手机连通前，请保留旧手机上的配对。
- **没有有效备份**　首次建立配对仍需 Meta 签发凭据。仓库不附带 Meta 应用配置。如果安装包也未内置配置，在向导中选择「导入配对配置」，导入获授权的 `.properties` 文件，再用机主的 Meta 账号登录。没有可用配置时，安装 APK 本身无法完成首次配对。详见[配对要求与恢复条件](docs/sdk/06-settings-and-mobileconfig.md#眼镜配对与恢复)。

配对备份只包含眼镜身份，不含账号、声纹或主机设置。眼镜重置或更换机主后，旧备份可能失效。

- **眼镜应用列表里没有 Jarvis**　按[首次登记说明](app/src/webProbe/README.md#真实对话试用)操作。登记需要同签名的 `-PwebProbe=true` Release 工具包和单独导入的 HTTPS 开发证书。登记后可以换回普通包。
- **切换语言**　在「我的 → 语言」选择「跟随系统」「简体中文」或「English」。镜片里的 Jarvis 跟随手机，当前页、已选项和对话原文保持不变。升级后从眼镜应用列表重新打开一次 Jarvis，就能加载新版页面。

### 3. 连接网络

手机和主机登录同一 Tailscale 账号。打开手机 Jarvis，在「我的 → Mac 连接」核对自动发现的主机名和地址。Linux 主机也在这里查看。

已配对的云端主机还可在「高级网络设置」配置 [IPv6 加密直连](server/jarvis/README.md#ipv6-加密直连)。「自动」优先直连，失败时回退到同一主机的 Tailscale。

### 4. 戴上眼镜，开始第一轮对话

先在手机「我的 → 唤醒词」选择[本人声纹验证](docs/sdk/03-voice-wake-and-audio.md#本人声纹)或「仅检测人声」。录入声纹时读三句话，再用第四句试读。**仅检测人声时，旁人的话也可能作为你的指令提交。** 未选择模式或未通过本地检测时，手机不会提交语音。

1. 打开眼镜里的 Jarvis，看到待机光环后说唤醒词，或长按右镜腿。等上扬双音响起再开口。
2. 说「一号是薄荷，二号是罗勒。只回答一号是什么。」你应该听到并看到“薄荷”。
3. 播报结束后直接追问「那二号呢？」听到“罗勒”后，到手机「对话」核对这两轮记录。

这次测试只用到你刚说的内容，无需访问私人文件。

## 核心特性

- **边听边看**　镜片可以显示文字、图片、图表和选项。[手动翻页](docs/sdk/05-display-hud-and-virtual-band.md#手动阅读)会停止播报，方便你自己阅读。
- **让 Codex 看现场**　让眼镜拍一张照片、录一段视频，或按时间找出相册里的旧照片。手机图库还可以在本地合成双轨 Display Recording。
- **回看和追问**　手机「对话」支持搜索、定位原文和断点回听。确认「清空上下文」后，空闲主机会开启新的主对话。历史、录音、媒体和设置都会保留。
- **接入小爱音箱**　家居控制交给小爱，复杂问题和电脑任务可以交给同一个 Codex 主对话。支持的设备和设置见[音箱接入](server/xiaoai/README.md)和[语音分流](server/xiaoai/ROUTING.md)。

## 零硬件体验镜片原型

下载仓库后，用浏览器打开 [`prototypes/lens/index.html`](prototypes/lens/index.html)。用示例数据试试唤醒、追问、翻页和确认选项。原型无需连接设备或主机，操作不会触发真实工具。参见[原型快捷键](prototypes/lens/README.md)。

## 当前能力与已知限制

| 你想做什么 | 怎么操作 |
| --- | --- |
| 熄屏后再问 | 留在 Jarvis 内自然熄屏时，试着说唤醒词恢复页面。主动退出后要手动重开。 |
| 确认已经开始收音 | 上扬双音表示可以说话，轻响一声表示检测到人声，下行双音表示开始思考。 |
| 打断或追问 | 播报时翻页可以停播，播报结束后可以直接追问。退出等待页面不会取消主机上已经开始的任务。 |
| 回答没到，看到「正在重新连接」 | 等待自动恢复。若提示「仍未连接 · 查看手机」，先到「对话」确认上次请求有没有执行，再检查主机连接，避免重复拍照或执行任务。 |
| 提交需要授权的操作 | 在镜片上选择回答。涉及文件修改、对外发送等操作时，仍要按主机上的审批提示确认。 |

当前以 Meta Ray-Ban Display 为验收设备。无屏眼镜暂不支持。能取回视频不代表当前模型能同时理解画面和音轨。完整范围见[产品规格](docs/SPEC.md#范围边界)与[待验证项](docs/ARCHITECTURE.md#当前实现与差距)。

### 维护主机

| 需要 | 命令 |
| --- | --- |
| 查看当前主机与连接 | `jarvis status` |
| 检查登录、依赖、工具和主对话绑定 | `jarvis doctor` |
| 补齐依赖并启动 | `jarvis start`。在另一台 Mac 上启动会接管连接，请等问答结束再切换。 |
| 更新 | `jarvis update`。在线主机会等待空闲再加载，离线主机保持离线。 |

终端语言可以单独指定，例如 `JARVIS_LANG=en jarvis doctor` 或 `JARVIS_LANG=zh jarvis doctor`。多机切换、云端部署和迁移见 [Connector 运行手册](server/jarvis/README.md)。

## 安全与隐私

Jarvis 供个人自托管使用。你可以按需要授权手机相册和共享文件。

| 数据 | 你允许的访问及去向 |
| --- | --- |
| 语音 | 手机通过本地检测后，整段原声和必要上下文交给绑定主机。主机保存录音，用于检索和回听。仅检测人声时请留意身边其他说话者。 |
| 眼镜相册 | 快门拍摄的照片、视频和双轨录屏导入手机时留在本地。Codex 按请求拍摄或调取的媒体会传给主机处理。 |
| 手机相册 | 在「手机权限」单独授予照片读取权限后，Codex 可按时间查找本地图片和截图，按编号读取选定图片的 JPEG 副本。 |
| 手机共享文件 | 「手机权限 → 共享文件」会申请 Android 的管理所有文件权限。Jarvis 提供给 Codex 的接口限于共享存储的查找与读取，不提供写入、删除或访问其他应用私有目录的能力。 |

公网 IPv6 入口要求 TLS 1.2 或更高版本、`Bearer` 令牌和受限的手机路由白名单。Linux 云端部署使用低权限 systemd 服务和 nftables 过滤。对外开放前，请阅读[安全说明与漏洞披露流程](SECURITY.md)，核对实际网络配置。

请勿将凭据、私钥、签名文件、真实设备标识、个人录音或照片提交到仓库。启用[本地提交检查](.githooks/pre-commit)并自行复核变更。

## MCP 设备工具

Codex 通过同一个 `jarvis_glasses` MCP 服务调用以下 16 项工具。参数、返回值、权限与失败条件见 [MCP 工具契约](docs/MCP.md)。

<details>
<summary>查看全部 16 项设备工具</summary>

| 类别 | 工具名 | 用途 |
| --- | --- | --- |
| **状态与对话** | `glasses_status` · `glasses_listen_again` · `glasses_ask` · `glasses_end_conversation` | 读取设备与交互状态、延长续听、语音/镜片选项提问、结束本次眼镜交谈 |
| **镜片呈现** | `glasses_hud_show` · `glasses_hud_page` · `glasses_show_image` | 推送结构化文稿、控制翻页或关闭、免登录 Meta 将主机截图或分析图推送到镜片 |
| **视觉与媒体** | `glasses_take_photo` · `glasses_get_photo` · `glasses_list_captures` · `glasses_record_video` · `glasses_get_video` | 按需拍照或录像、按时间/类型检索资产列表、按需取回高清原图或带音轨完整视频 |
| **手机相册** | `phone_list_photos` · `phone_get_photo` | 授权后按时间查找本地图片和截图，按编号读取指定图片的识图副本 |
| **手机共享文件** | `phone_list_files` · `phone_read_file` | 按目录、名称、修改时间查找和排序，按当次连接的文件编号读取完整文件或字节范围 |

</details>

## Android 构建与部署

使用 **JDK 21**、**Android SDK 37**、仓库自带的 Gradle Wrapper 和 `adb`。配置 `JAVA_HOME`、`ANDROID_HOME` 和平台工具路径，在仓库根目录操作。

**先准备播报音色。** 要在手机上离线使用 Mei 音色，请在构建前按[手机离线音色构建](docs/sdk/03-voice-wake-and-audio.md#手机离线音色构建)准备模型。未打包 NeuTTS 的开发构建依赖手机上的小爱语音引擎和离线中文音色。

**首次安装**　准备自己的 PKCS12 签名密钥库，妥善保存以便以后升级。替换下方路径与别名，在 Bash 中输入密码。密钥和密钥库应使用同一密码。

```bash
export JARVIS_KEYSTORE="/path/to/your-release.p12"
export JARVIS_KEY_ALIAS="your-key-alias"
read -r -s -p 'Keystore password ' JARVIS_KEYSTORE_PASSWORD
printf '\n'
export JARVIS_KEYSTORE_PASSWORD
./gradlew :app:assembleRelease
unset JARVIS_KEYSTORE_PASSWORD
```

连接一台已授权的 USB 调试手机，确认构建成功后执行 `adb -d install app/build/outputs/apk/release/app-release.apk`。

**升级已配对的手机**　保留原包名和签名，切勿卸载或清除数据。覆盖安装会重启应用，请先结束当前问答。使用维护者签名配置时，运行 [`app/deploy.sh`](app/deploy.sh)。它先传包，等待连续三次空闲，再覆盖安装并核对 APK。相同包会跳过，签名不符或状态无法确认时会中止。

升级后核对版本、配对和自动重连。镜片页面有改动时，按[显示验证](app/src/webProbe/README.md#本机验证)重新打开并检查。开发者可在本地运行与 [CI](.github/workflows/build.yml) 相同的检查。

```sh
./gradlew testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

## 文档导航

| 文档 | 内容说明 |
| --- | --- |
| [产品体验规格 (`docs/SPEC.md`)](docs/SPEC.md) | 术语定义、15 个核心验收场景与产品边界 |
| [系统架构 (`docs/ARCHITECTURE.md`)](docs/ARCHITECTURE.md) | 三端职责、交互状态机与逐场景实现差距 |
| [MCP 工具契约 (`docs/MCP.md`)](docs/MCP.md) | 16 项 `jarvis_glasses` 工具定义与核对方式 |
| [设备与桥接 SDK 手册 (`docs/sdk/README.md`)](docs/sdk/README.md) | AirShield/DataX 传输、语音、相机、镜片 HUD、桥接 API 与排障分册 |
| [Connector 运行手册 (`server/jarvis/README.md`)](server/jarvis/README.md) | Mac / Ubuntu 24.04 安装、多机接管、IPv6 TLS 直连、更新与迁移 |
| [手机设计系统 (`core/design/README.md`)](core/design/README.md) | 主题、排版与字体许可 |
| [参与贡献 (`CONTRIBUTING.md`)](CONTRIBUTING.md) · [项目总纲 (`AGENTS.md`)](AGENTS.md) | 开发工作流、提交规范、测试命令与协作边界 |

## 参与贡献与开源致谢

欢迎提交 Issue、真机测试反馈与 Pull Request。开始前请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md) 并启用本地提交钩子（`git config core.hooksPath .githooks`）。

- 项目代码遵循 **[GNU AGPL-3.0 许可证](LICENSE)**。
- 眼镜 AirShield / DataX Android 底层协议栈衍生自开源项目 Visor，完整第三方归属与字体许可见 **[开源致谢 (`core/NOTICE.md`)](core/NOTICE.md)**。

<!-- 维护规则（Agent）　用户入口、运行条件或能力边界改变时，按实际使用路径核对简介、上手步骤与 Android 构建与部署章节。只介绍可用功能及限制，计划和实现细节链接到对应文档，遵循 AGENTS.md。 -->
