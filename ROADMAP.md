# Jarvis 路线图

[首页](README.md) · [里程碑](https://github.com/parallelarc/Jarvis/milestones) · [需求与进度](https://github.com/parallelarc/Jarvis/issues) · [开发分支与评审](https://github.com/parallelarc/Jarvis/pulls)

**目标体验**　手机锁屏放在口袋里，抬腕选中电脑上正在做的任务。食指和拇指互点两下，手表震动确认眼镜已经收音。说完再互点两下，把整段话交给选中的 Codex 会话。眼镜播报回答，回到电脑可以沿着同一条对话继续工作。

## 从哪里开始

**第一优先级是眼镜高清显示。** 从 [#19](https://github.com/parallelarc/Jarvis/issues/19) 和 [草稿 PR #20](https://github.com/parallelarc/Jarvis/pull/20) 开始。只用 Android 手机和眼镜，先显示一张能读清中文与随机数字的测试卡，再比较原生文字、无损图片和缩放图片。用示例会话列表验证清晰度、可见行数和翻页。无需等待 Mac、手表或语音改造。

显示验证完成后，真实会话列表由 P9.2 接入。语音主线依次验证收音中锁屏（P7.0）和锁屏后启动收音（P7.1）。

| 阶段 | 交付结果 | 依赖 | 需求 | PR |
| --- | --- | --- | --- | --- |
| **最高优先** | **眼镜高清显示、中文和图片清晰度、示例列表** | 无 | [#19](https://github.com/parallelarc/Jarvis/issues/19) | [#20](https://github.com/parallelarc/Jarvis/pull/20) |
| P7.0 | 切应用或锁屏后保留本轮，通过通知发送或取消 | 可开始 | [#1](https://github.com/parallelarc/Jarvis/issues/1) | [#10](https://github.com/parallelarc/Jarvis/pull/10) |
| P7.1 | 从 Mac 远程开停，回读状态，打断后继续说 | P7.0 | [#2](https://github.com/parallelarc/Jarvis/issues/2) | [#11](https://github.com/parallelarc/Jarvis/pull/11) |
| P7.2 | 定位约一分钟停流，验证三分钟完整口述 | P7.0 | [#3](https://github.com/parallelarc/Jarvis/issues/3) | [#12](https://github.com/parallelarc/Jarvis/pull/12) |
| P7.3 | 手机在外使用移动数据，经私有 Mesh 连接家中 Mac | P7.1 | [#4](https://github.com/parallelarc/Jarvis/issues/4) | [#13](https://github.com/parallelarc/Jarvis/pull/13) |
| P8.0 | Apple Watch 按钮、双指互点及收音就绪震动 | P7.1 | [#5](https://github.com/parallelarc/Jarvis/issues/5) | [#14](https://github.com/parallelarc/Jarvis/pull/14) |
| P9.0 | 在 Mac 列出、绑定并接续已有 Codex 会话 | 可开始 | [#6](https://github.com/parallelarc/Jarvis/issues/6) | [#15](https://github.com/parallelarc/Jarvis/pull/15) |
| P9.1 | 手机和手表选择会话，同步当前目标 | P7.1、P8.0、P9.0 | [#7](https://github.com/parallelarc/Jarvis/issues/7) | [#16](https://github.com/parallelarc/Jarvis/pull/16) |
| P9.2 | 眼镜接入真实会话列表，无需 Meta 手环即可导航 | #19、P9.1 | [#8](https://github.com/parallelarc/Jarvis/issues/8) | [#17](https://github.com/parallelarc/Jarvis/pull/17) |
| P10.0 | Codex 通过 MCP 按需获取同一张照片的高清版本 | 可开始 | [#9](https://github.com/parallelarc/Jarvis/issues/9) | [#18](https://github.com/parallelarc/Jarvis/pull/18) |

编号用于定位工作。P7.2 和 P7.3 可以分别推进，手表首次联调可走局域网。P9.0 和 P10.0 可以独立验证。实时完成情况以关联 Issue 和 PR 为准。

## 设备分工

```mermaid
flowchart LR
    W["Apple Watch"] <-->|"控制指令和回执"| M["Mac 上的 Jarvis 服务"]
    M <-->|"加密控制和音频"| A["Android 手机"]
    A <-->|"蓝牙音频和设备操作"| G["Meta Ray-Ban Display"]
    M <-->|"所选会话和工具调用"| C["Codex"]
    M -->|"回答文字"| T["Mac 本地中文 TTS"]
    T -->|"合成音频"| M
```

- **Android 优先。** 保持眼镜配对、收音、播放和设备状态。手机按钮始终可用。控制连接待机时不持续开麦，眼镜无声时不自动切换手机麦克风。
- **手表负责控制。** 先做独立 watchOS 应用，验证当前界面的按钮和双指互点。配套 iPhone 应用暂缓。锁屏、手表灭屏、网络切换及异地连接需要分开验证。
- **Mac 管理会话。** 按键对话沿用整段音频输入，无需额外 ASR。保留 Hey Meta 中文追问和临时会话。选择已有会话后，在原线程核对实际结果。保留当前模型及推理配置。
- **Codex 决定何时调用工具。** 设备能力通过 MCP 提供，常用流程可以整理为技能。相机需区分快门、预览和高清图，显示需区分指令回执与实际可见画面。

## 当前基线和验收方式

已验证短时按键对话、Hey Meta 中文连续追问及语音触发快门。当前手表只有界面原型，已有桌面会话、眼镜列表和高清取图仍待实现。详见[语音与眼镜接口](docs/hey-meta-streaming.md)和[服务端说明](server/voice-lab/README.md)。

每个 Issue 写明目标、前置工作和验收清单，对应分支的 `docs/plans/` 中提供设计与复现步骤。草稿 PR 以设计文档起步。**完成实现和验收后再合并**，合并到 main 会自动关闭关联 Issue。里程碑按 Issue 统计进度，不重复计算 PR。

从第一项开始时，在干净的工作区运行以下命令。后续任务替换 PR 编号，并先同步已合入的前置工作。

```sh
gh pr checkout 20 --repo parallelarc/Jarvis
git fetch --no-tags origin main
git merge origin/main
```

按[开发检查](CONTRIBUTING.md)验证并更新 PR。分别记录自动化结果、模拟结果和佩戴者确认的实际体验，保留未通过的边界。只上传脱敏结论，不提交个人录音、照片、会话正文、密钥或个人构建。
