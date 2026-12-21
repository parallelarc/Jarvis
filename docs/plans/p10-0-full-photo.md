# P10.0 · 让 Codex 通过 MCP 按需获取眼镜高清照片

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/9) · [现有语音链路](../hey-meta-streaming.md)

读小字或查看细节时，Codex 可以自主选择获取同一张照片的高清版本，并知道实际得到的分辨率。

## 从预览追溯同一张原件

在收到唯一匹配的拍照结果后返回不包含真实文件路径的引用。让 Codex 通过 MCP 自主决定是否需要高清版本。以引用读取同一张原件，先核对现有图库导入逻辑，避免触发批量导入或删除。分别评估蓝牙和 Wi-Fi 传输是否打断语音。

| 结果 | 需要验证的证据 |
| --- | --- |
| 原件字节 | 用本机测试文件核对内容、编码、方向及元数据携带情况 |
| 全分辨率转换图 | 核对解码方向、输出像素、格式、元数据清理和实际大小 |
| 仅预览 | 明确标为预览，给出原图不可用原因 |
| 无图或匹配不唯一 | 不猜测选片，不重新触发快门 |

## 测试卡

使用两张编号不同的自制小字测试卡。连续各拍一次，按相反顺序请求高清版本，对照返回编号、分辨率和细字。记录眼镜原件、手机解码、Mac 接收及 MCP 返回各阶段大小。单测超限、超时和取消后清理，区分工具交付的分辨率和模型实际可辨认的细节。确认眼镜仍保留两张照片，仓库不收录测试媒体。

## 代码入口

[LabPhoto.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabPhoto.kt) · [MediaImport.kt](../../core/media/src/main/kotlin/com/macedonga/visor/core/media/MediaImport.kt) · [Vision.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Vision.kt) · [glasses_mcp.py](../../server/voice-lab/glasses_mcp.py) · [glasses_bridge.py](../../server/voice-lab/glasses_bridge.py)
