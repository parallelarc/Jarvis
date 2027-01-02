# Jarvis for iPhone

[English](README.en.md) · [iPhone 工程](Jarvis.xcodeproj) · [主机协议](../docs/sdk/07-jarvisd-bridge-and-mcp-api.md)

这是面向 iOS 17 及以上的 SwiftUI 只读伴侣。iPhone 可以连接已授权的 Jarvis Connector，查看主机上报的眼镜状态和对话。眼镜的配对、收音、播报和全屏页面仍由 Android 端负责。iPhone 不打开 `/ws/bridge`，不会抢占现有眼镜连接。

## 先试用

从仓库根目录进入 `ios`。Mac 需要 Swift 6 和 macOS 14 或更高版本。以下命令运行与 iPhone 目标共用源码的 Mac 窗口，使用本地示例，不读取已存凭据或连接主机。

```sh
cd ios
swift run Jarvis --demo
```

- **主界面**显示主机状态、Android 中继、佩戴和电量。手机或眼镜断开后不显示上一次的电量。
- **对话**按最近的分段倒序展示。可检索问题、回答或工具，打开详情后长按或选中文字复制。真实连接下，只有点开图片或原声时才请求对应文件。离开详情或切到后台会暂停回听。
- **我的 → 语言**可选择「跟随系统」「简体中文」「English」，即时生效并记住选择。示例切换为相应语言，实际问题和回答保留原文。只更新本机界面，眼镜继续跟随负责连接它的手机。

也可在尚未配置主机的 App 内选择「试用离线演示」。退出演示回到连接页。演示中的状态和问答均为示例。

## 连接自己的主机

1. 确认已有包含有效主机名和受系统信任证书的 HTTPS 入口，并有权使用对应的访问令牌。在「我的」或主界面选择「连接主机」。
2. 输入完整的 HTTPS 主机地址，可带端口，例如 `https://jarvis.example.org:18770`。只填主机，不加路径、查询参数、账号或片段。在独立安全输入框输入令牌。
3. 选择「验证并连接」。成功后，地址和令牌一起保存在本机钥匙串，限定解锁时读取且不跨设备同步。修改连接时必须重新输入令牌。验证失败保留原连接。
4. 下拉刷新或使用「我的 → 测试连接」。短时断线可以继续阅读内存中已加载的记录。换主机、移除连接或结束进程后，暂存记录不保留。「移除连接」只移除这台设备上的连接配置，不删除主机历史或眼镜配对。

**当前接入限制**　现有 Linux 自动配对将自签证书和手机专用令牌发给已绑定的 Android。此首版不导入现有 Android 凭据、不接管配对、不向 HTTP 降级。如果主机只有此类入口，先使用离线演示。还需独立配置可被 iPhone 信任并获授权的入口，方可读取真实数据。

[连接实现](Sources/Jarvis/Connector.swift)只使用 HTTPS GET，不跟随跳转。令牌放在 Authorization 请求头中。客户端只读限制不改变令牌在服务端的权限。请勿使用不受信任的主机或在聊天、截图和代码里粘贴真实令牌。

| 请求 | 内容 | 客户端上限 |
| --- | --- | --- |
| `/api/v1/status` | 主机状态和 Android 上报的设备数据 | 2 MiB |
| `/api/v1/history?limit=80` | 最近 80 个主对话轮次，单轮可包含多个语音分段 | 10 MiB |
| `/api/v1/recordings/{name}` | 用户点开的原声 | 每个 24 MiB |
| `/api/v1/photos/{name}` | 用户点开的历史图片 | 每张 24 MiB |

## 构建与验证

在带有 iOS SDK 的 Xcode 16 或更新版本中打开 `Jarvis.xcodeproj`，选择 `Jarvis` 方案和目标 iPhone。模拟器编译不需要真机签名。安装到真机前，先在目标的签名设置中选择自己的开发团队，必要时换用可签名的 Bundle ID。工程没有预置开发团队、地址或访问令牌。

```sh
# 在 ios/ 内执行
./test.sh
JARVIS_PREVIEW_DIR="$PWD/.build/previews" ./test.sh --filter renderExamples
swift build -c release

# 仅在已配置完整 Xcode 和 iOS SDK 时执行
xcodebuild -project Jarvis.xcodeproj -scheme Jarvis \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
```

[测试脚本](test.sh)使用 Swift Testing。在独立 Command Line Tools 环境中自动补齐自带框架路径。测试用 URLProtocol 拦截所有模拟请求，不访问真实服务。第二条命令用 Mac 的 NSHostingView 在屏幕外绘制中英双语示例，不会启动眼镜或播放声音。

**验证范围**　[仓库构建检查](../.github/workflows/build.yml)在 macOS 上运行 Swift 测试并用 Xcode 构建无签名 iOS 模拟器包。单元测试覆盖模拟请求、错误恢复、迟到结果隔离、语言资源和工程文件关联。仍需用授权真机验证钥匙串、信任链、历史附件、音频路由、后台恢复及大字体。

## 下一步设备接入

| 路径 | 先验证什么 |
| --- | --- |
| 主机授权 | 对照[云端自动配对](../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点)，为只读伴侣设计独立可撤销的凭据和证书交付，验证不会替换已绑定手机。 |
| 眼镜配对 | 对照[设备身份](../core/identity/)、[会话](../core/session/)和[传输](../docs/sdk/01-transport-and-airshield.md)。先在获授权的独立测试设备上核对 iOS 可用的 BLE L2CAP、经典蓝牙 RFCOMM 或厂商提供的受支持链路，并验证重连和配对轮换。 |
| 声音与显示 | 对照[唤醒与语音](../docs/sdk/03-voice-wake-and-audio.md)和[镜片显示](../docs/sdk/05-display-hud-and-virtual-band.md)。分别验证眼镜麦克风来源、系统音频路由、前后台和熄屏恢复，再考虑让 iPhone 承担主动桥接。 |
| 媒体 | 对照[相机与媒体](../docs/sdk/04-camera-and-media-pipeline.md)核对大文件传输链路、媒体授权和断线恢复。当前只展示主机历史中已有的图片和原声，不读取 iPhone 系统相册或文件。 |

设计使用[Jarvis 声波标志](App/Assets.xcassets/AppIcon.appiconset/Jarvis.png)与[项目配色](../core/design/README.md)。[协议与许可](../LICENSE)
