# Jarvis MCP 工具契约

> **本文维护规则（Agent）**　本文维护面向 Codex 的目标工具名、用途、边界及与源码的差异。用户确认范围变化时，对照 [SPEC](SPEC.md) 修订目标表。实现或注册变化时，对照[工具声明](../server/jarvis/device_mcp/)、[注册脚本](../server/jarvis/register_mcp.py)、[桥接手册](sdk/07-jarvisd-bridge-and-mcp-api.md)和契约测试更新现状与迁移说明，移除已解决的差异。按工具名关联代码和测试，表内编号仅供阅读。注册成功不能代替设备验收。

## 目标工具清单

**目标是一个设备服务 `jarvis_glasses`，共 12 项工具。** 下表列出用户确认的范围和对应的 [SPEC 验收场景](SPEC.md)。现有源码仍导出两个服务，差异见[源码与目标的差异](#源码与目标的差异)。

| 编号 | 工具名 | 验收场景 | Codex 何时使用 | 预期结果与边界 |
| --- | --- | --- | --- | --- |
| 01 | `glasses_status` | 01–05、12–14 | 需要了解眼镜、手机或当前呈现状态时 | 统一读取两端的[交互与运行状态](SPEC.md#开口时的上下文)。区分当前查询与开口时的记录，说明状态是否可知。不能通过查询修改设备。 |
| 02 | `glasses_listen_again` | 02、05 | 佩戴者可能没说完，需要再听一段 | 请求延长续听，Codex 可暂不回答。已安排续听不保证麦克风已就绪。 |
| 03 | `glasses_ask` | 05、10 | 澄清需求、询问方案或确认具体操作 | 眼镜播出问题，镜片显示问题和完整选项。将自由回答或「第二个」等原声交回对应询问。提交原声不表示同意。 |
| 04 | `glasses_end_conversation` | 05、11 | 结合语境判断佩戴者希望结束交谈 | 结束匹配的这次交互，停止播报、显示和免唤醒追问，安静待机。保留主对话、历史、任务和下次唤醒偏好。 |
| 05 | `glasses_hud_show` | 03、09 | 单独展示摘要、报告、清单等文字 | 展示指定文稿并分页。新文稿与在原文稿中翻页分开处理，普通回答不必再次投送。 |
| 06 | `glasses_hud_page` | 03、05 | 控制当前文稿 | 上下页、首尾页、指定页或关闭。尊重手动阅读，不把关闭文稿当成结束交谈。 |
| 07 | `glasses_show_image` | 15 | 向佩戴者展示 Mac 上的截图、分析图或其他指定图片 | 适配镜片，能切回文字。区分已发出、实际呈现、失败和未知。打开链接或手机预览不足以证明已显示。 |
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

[注册脚本](../server/jarvis/register_mcp.py)目前导出 `jarvis_glasses` 27 项、`jarvis_phone` 14 项，共 **41 项**。其中 8 项与目标同名，4 项目标名称尚未导出。名称相同也可能只实现了部分行为。运行中的 Codex 可能仍加载其他配置，需[另行核对](../server/jarvis/README.md#验证与重新加载)。

| 范围 | 当前证据与迁移方向 |
| --- | --- |
| [状态与语音](../server/jarvis/device_mcp/glasses/voice.py) | 4 项同名。`glasses_status` 读取 Mac 快照，手机状态另走 `phone_status`，音量、亮度等另有单独入口。合并需要的只读信息，补齐语音上下文、结构化询问与回执。 |
| [镜片](../server/jarvis/device_mcp/glasses/display.py) | 已有文字和翻页，`glasses_hud_close` 与翻页的 `close` 重复。保留后者，补齐 `glasses_show_image`。新文字误用旧页等问题见[显示手册](sdk/05-display-hud-and-virtual-band.md#文稿与翻页的已知差距)。 |
| [照片与资产列表](../server/jarvis/device_mcp/glasses/camera.py) | 已有拍照和分页列表，尚缺时间与类型筛选。将 `glasses_get_latest_photo` 和 `glasses_get_hd_photo` 合为 `glasses_get_photo`。`glasses_band_take_photo` 与普通拍摄共用手机抓拍实现，合并前核对回执和留档。 |
| [录像](sdk/04-camera-and-media-pipeline.md#22-短视频) | `glasses_start_video`、`glasses_stop_video` 只控制录制，`glasses_capture_video_clip` 只返回抽帧。统一到 `glasses_record_video`，补齐 `glasses_get_video`。尚未验证完整文件及音轨能否被 Codex 使用。 |
| 退出日常工具集 | 取消独立 [`jarvis_phone`](../server/jarvis/device_mcp/phone.py) 服务。独立播报、[设备控制](../server/jarvis/device_mcp/glasses/controls.py)、[手环入口](../server/jarvis/device_mcp/glasses/band.py)等不在目标表内。保留底层协议、原生操作、手机历史与设置及内部调试，范围见 [SPEC](SPEC.md#范围边界)。 |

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

迁移验收要比较服务名和工具名全集，不能只核对总数。对照[注册与加载](sdk/07-jarvisd-bridge-and-mcp-api.md#4-现有-mcp-注册清单)检查新装、已有配置和主对话实际可见的工具。[主对话提示](../server/jarvis/codex_hub.py)的 `MASTER_INSTRUCTIONS` 仍介绍 `jarvis_phone`，[契约测试](../server/jarvis/test_jarvis.py)仍校验两个注册项和部分旧工具名。迁移时同步修订提示和断言，保留旧记录的可读性。实际体验按[场景差距](ARCHITECTURE.md#当前实现与差距)核对设备回执与用户看到、听到的结果。
