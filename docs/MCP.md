# Jarvis MCP 工具契约

> **本文维护规则（Agent）**　本文维护面向 Codex 的目标工具名、用途、边界及与源码的差异。用户确认范围变化时，对照 [SPEC](SPEC.md) 修订目标表。实现或注册变化时，对照[工具声明](../server/jarvis/device_mcp/)、[注册脚本](../server/jarvis/register_mcp.py)、[桥接手册](sdk/07-jarvisd-bridge-and-mcp-api.md)和契约测试更新现状与迁移说明，移除已解决的差异。按工具名关联代码和测试，表内编号仅供阅读。注册成功不能代替设备验收。

## 目标工具清单

**目标是一个设备服务 `jarvis_glasses`，共 12 项工具。** 下表列出用户确认的范围和对应的 [SPEC 验收场景](SPEC.md)。[注册清单](sdk/07-jarvisd-bridge-and-mcp-api.md#4-现有-mcp-注册清单)已与表内名称一致，能力限制见[源码与目标的差异](#源码与目标的差异)。

| 编号 | 工具名 | 验收场景 | Codex 何时使用 | 预期结果与边界 |
| --- | --- | --- | --- | --- |
| 01 | `glasses_status` | 01–05、12–14 | 需要了解眼镜、手机或当前呈现状态时 | 统一读取两端的[交互与运行状态](SPEC.md#开口时的上下文)。区分当前查询与开口时的记录，说明状态是否可知。不能通过查询修改设备。 |
| 02 | `glasses_listen_again` | 02、05 | 佩戴者可能没说完，需要再听一段 | 请求延长续听，Codex 可暂不回答。已安排续听不保证麦克风已就绪。 |
| 03 | `glasses_ask` | 05、10 | 澄清需求、询问方案或确认具体操作 | 眼镜播出问题，镜片显示问题和完整选项。把自由回答的原声或佩戴者在全屏应用确认的选项送回对应询问。回执不表示授权。 |
| 04 | `glasses_end_conversation` | 05、11 | 结合语境判断佩戴者希望结束交谈 | 结束匹配的这次交互，停止播报、显示和免唤醒追问，安静待机。保留主对话、历史、任务和下次唤醒偏好。 |
| 05 | `glasses_hud_show` | 03、09 | 单独展示摘要、报告、清单等文字 | 展示指定文稿并分页。新文稿与在原文稿中翻页分开处理，普通回答不必再次投送。 |
| 06 | `glasses_hud_page` | 03、05 | 控制当前文稿 | 上下页、首尾页、指定页或关闭。尊重手动阅读，不把关闭文稿当成结束交谈。 |
| 07 | `glasses_show_image` | 15 | 向佩戴者展示 Mac 上的截图、分析图或其他指定图片 | 无需登录 Meta，按顺序换图并能切回文字。区分已发出、实际呈现、失败和未知。打开链接或手机预览不足以证明已显示。 |
| 08 | `glasses_take_photo` | 07、08 | 需要看清当前视角 | 按需拍摄，返回可关联的资产标识与清晰原图。无法取得目标图像时说明原因。 |
| 09 | `glasses_get_photo` | 07、08 | 问到刚拍的照片或指定历史照片 | 按标识或最新一张读取眼镜照片，包含已导入手机的眼镜资产。不以其他照片替代。 |
| 10 | `glasses_list_captures` | 07、08 | 需要从已拍摄媒体中选择素材 | 按时间范围、类型和分页检索，返回资产标识、拍摄时间、类型与可用状态。列表请求不附原件或预览。 |
| 11 | `glasses_record_video` | 07、08 | 需要记录一段动态过程 | 支持指定时长、开始和停止录像。按请求交付完整视频及原有音轨，关联原始语音。分别报告录制和文件交付结果。 |
| 12 | `glasses_get_video` | 07、08 | 需要查看指定历史视频 | 按资产标识取回完整视频及原有音轨。若只有封面、抽帧或文件位置，说明实际取得的内容。 |

## 工具与桥接的分工

- **开口时由桥接记录。** 原声、说话时间与当时的交互环境一起送达。稍后查询 `glasses_status` 无法还原已被「正在听」替换的页面。
- **任务交给主对话。** 普通输入、长任务中途追加、进度追问和明确停止电脑任务都沿用 Codex 原生交互。`glasses_end_conversation` 只控制眼镜。Jarvis 不增设任务派发、监控、中断或其他 Agent 管理工具。
- **询问与授权分开。** `glasses_ask` 负责设备问答。Codex 的结构化询问、审批及实际执行回执由桥接分别处理，见[询问与执行](sdk/07-jarvisd-bridge-and-mcp-api.md#codex-询问与执行)。普通回答自动播报和跟页，无需独立朗读工具。
- **输入与输出方向不同。** [眼镜采集的素材](sdk/04-camera-and-media-pipeline.md)由 Codex 按需取用。[Mac 上的结果图片](sdk/05-display-hud-and-virtual-band.md#2-display-内置工具与图片显示)由 Codex 指定后送往镜片。两者都应核对请求与实际内容的关联。

## 源码与目标的差异

[注册脚本](../server/jarvis/register_mcp.py)只导出 `jarvis_glasses`。下表区分源码已接入的路径与仍需验证的体验，运行中的 Codex 加载结果需[另行核对](../server/jarvis/README.md#验证与重新加载)。

| 范围 | 现有路径和限制 |
| --- | --- |
| [状态与语音](../server/jarvis/device_mcp/glasses/voice.py) | 状态查询合并最近设备上报与手机按需采样，实时采样失败时保留原因。开口时的页面与时间另随原声传送。提问支持有序选项，原生权限请求仍有限制，见[询问与执行](sdk/07-jarvisd-bridge-and-mcp-api.md#codex-询问与执行)。 |
| [镜片](../server/jarvis/device_mcp/glasses/display.py) | 关闭文稿使用 `glasses_hud_page(action="close")`。投新文稿与移动游标分开处理。[全屏网页](sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)在前台就绪时接收文稿和图片，其他时候使用提词器与[图片简报](sdk/05-display-hud-and-virtual-band.md#2-display-内置工具与图片显示)。仍用同一组工具。逐张核对回执，网页的 `route=web` 与 `drawn=true` 表示浏览器已报告绘制。两条路径的 `displayed=null` 都不能证明佩戴者看到了图片。 |
| [照片与列表](../server/jarvis/device_mcp/glasses/camera.py) | `glasses_get_photo` 接受 `latest` 或资产标识，列表支持类型、时间与分页。识图 JPEG 和可用的 HEIC 原件分别交付。原件不可用时检查 `originalError`。 |
| [录像与历史视频](sdk/04-camera-and-media-pipeline.md#22-短视频) | `glasses_record_video` 支持 `timed`、`start`、`stop`。`glasses_get_video` 需要明确资产标识。完整文件交给 Mac，MCP 返回本地资源链接和路径。实际模型能否读取画面、使用音轨需独立验证。 |
| 升级范围 | 原独立手机服务、单独朗读与关闭文稿、通用设备控制和手势工具不再导出。保留设备协议、手动设置和调试能力。旧记录仍可回看，升级检查见[桥接手册](sdk/07-jarvisd-bridge-and-mcp-api.md#4-现有-mcp-注册清单)。 |

## 如何核对

从仓库根目录在[本机开发环境](../CONTRIBUTING.md#2-构建与测试)执行。只导入声明并枚举本地工具，不写 Codex 配置、不调用设备。

```sh
(
  cd server/jarvis || exit 1
  "$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -B - <<'PY'
import asyncio
from register_mcp import SERVICES

async def check():
    for service in SERVICES:
        names = sorted(tool.name for tool in await service.mcp.list_tools())
        assert names == sorted(service.tools), service.name
        print(service.name, len(names))
        for name in names:
            print(name, service.tools[name]["approval_mode"])

asyncio.run(check())
PY
)
```

[契约测试](../server/jarvis/test_jarvis.py)比对完整工具名和注册项，并用模拟请求验证旧配置的处理。修改工具时，同步检查[主对话提示](../server/jarvis/codex_hub.py)、旧记录解析、设备端回执及[场景差距](ARCHITECTURE.md#当前实现与差距)。
