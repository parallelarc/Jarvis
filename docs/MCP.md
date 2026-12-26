# Jarvis MCP 工具清单与审查建议

> **本文维护规则（Agent）**　本文维护 Jarvis 向 Codex 提供的设备工具、能力边界与待审建议。工具、注册方式、设备行为或用户决定变化时，对照[工具声明](../server/jarvis/device_mcp/)、[桥接手册](sdk/07-jarvisd-bridge-and-mcp-api.md)、两端实现和测试逐项更新，复核合计与交叉引用。审查期间保留编号，已裁决的建议就地更新。产品目标以 [SPEC](SPEC.md) 为准，不把建议、注册记录或模拟结果写成用户决定或真机结论。

## 审查摘要

Jarvis 通过眼镜接入一个 Codex 主对话。审查每个工具时，先问**佩戴者能多完成什么，去掉它会失去什么**。手机提供设备能力，Codex 决定何时调用、如何理解答复、是否取得授权及如何调度任务。范围见 [SPEC](SPEC.md#范围边界)。

- **源码事实**　[注册脚本](../server/jarvis/register_mcp.py)管理两个服务，共 41 项工具。下文 01–41 是审查编号，与 SPEC 场景号相互独立。
- **已确认但有缺口**　优先核对镜片显示指定图片、按需取回历史视频、新录完整视频并交给 Codex。还要验证眼镜回话能否真正完成一次经确认的操作。
- **提交审查的建议**　[三组合并](#可合并的入口)、[五组去留问题](#需要判断去留的入口)和 [A–J 十项候选](#候选能力)都等待裁决。已确认的体验不限定工具名称、数量或实现方式。

## 如何读清单

[01–05 对话与语音](#对话与语音) · [06–08 镜片阅读](#镜片阅读) · [09–15 拍摄与媒体](#第一视角拍摄与历史媒体) · [16–23 硬件与导航](#硬件导航与网页) · [24–27 虚拟手环](#虚拟手环) · [28–41 手机](#手机工具) · [审查与验证](#交给审查者的核对项)

工具集中在 [`device_mcp/`](../server/jarvis/device_mcp/)，眼镜按能力拆分模块，手机工具在 [`phone.py`](../server/jarvis/device_mcp/phone.py)。两个服务共用[请求客户端](../server/jarvis/device_mcp/client.py)。审查一项能力时，从工具声明跟到 [Mac 请求处理](../server/jarvis/jarvisd.py)和 [Android 设备操作](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt)，再核对 Codex 收到的结果与佩戴者实际体验。

| 源码服务 | `read` | `direct` | `prompt` | 合计 |
| --- | ---: | ---: | ---: | ---: |
| `jarvis_glasses` | 7 | 16 | 4 | 27 |
| `jarvis_phone` | 7 | 2 | 5 | 14 |
| 合计 | 14 | 18 | 9 | 41 |

[注册器](../server/jarvis/device_mcp/registry.py)将信息查询 `read` 和直接操作 `direct` 共 32 项配置为 `approve`，另 9 项配置为 `prompt`。这些标签描述生成的 Codex 配置。读取天气或日历也可能弹出镜片卡片。`prompt` 无法证明用户已在眼镜上确认，`approve` 也无法保证 Android 权限、执行成功或用户实际看到、听到了结果。

**区分源码和运行环境。** 若会话仍列出 `glasses_captions_*`、`glasses_timer_*` 或独立的 `codex_orchestrator`，或缺少 02、04、05，先按[服务手册](../server/jarvis/README.md)核对加载情况。旧配置、眼镜固件内置方法和 Android 内部操作均不计入这 41 项。核查清单无需重启服务或改写 Codex 配置。

## 眼镜工具

### 对话与语音

[语音工具](../server/jarvis/device_mcp/glasses/voice.py) · [场景 01–05](SPEC.md#语音与阅读) · [询问与执行](sdk/07-jarvisd-bridge-and-mcp-api.md#codex-询问与执行)

| 编号 | 工具 | 声明 | 能做什么及限制 |
| --- | --- | --- | --- |
| 01 | `glasses_status` | `read` | 查桥接、佩戴、眼镜与充电盒电量、固件、音量、虚拟手环、收音、插话与追问开关、待答问题、HUD 页码和手机播放回执。播完回执不能证明佩戴者听清。 |
| 02 | `glasses_listen_again` | `direct` | 请求本轮结束后继续听，允许 Codex 暂不回答。开启连续追问时，手机将[无声等待](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/GlassesInteraction.kt)从 [8 秒](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhoneVoiceCapture.kt)延至 16 秒。回执只表示已安排，不保证已开麦。 |
| 03 | `glasses_speak` | `prompt` | 单独朗读指定文字。手机使用小爱，忽略 `voice_id`。正常回答已有自动播报路径。 |
| 04 | `glasses_ask` | `direct` | 用当前 `voice_turn` 问一个简短问题，等待眼镜原声回到同一 Codex 轮次。需要手机支持并开启连续追问。`audioSubmitted` 仅表示已提交原声。 |
| 05 | `glasses_end_conversation` | `direct` | 用最新 `voice_turn` [结束本次交谈](sdk/07-jarvisd-bridge-and-mcp-api.md#结束本次眼镜交谈)，停止本轮播报、显示与自动追问。保留主对话、历史、后台任务、下次唤醒和追问偏好。 |

**三种不同意图。** 用户说「等我想想」，Codex 可用 02 多听一会儿。需要问「发给哪位张先生」并等答复时用 04。用户说「可以了，没你事了」时可用 05 安静结束。听到「他刚才说退下吧」仍需结合语境判断，Jarvis 不按关键词结束交谈。

### 镜片阅读

[显示工具](../server/jarvis/device_mcp/glasses/display.py) · [手动阅读](sdk/05-display-hud-and-virtual-band.md#手动阅读) · [场景 15](SPEC.md#设备与连接)

| 编号 | 工具 | 声明 | 能做什么及限制 |
| --- | --- | --- | --- |
| 06 | `glasses_hud_show` | `direct` | 投送文字到镜片提词器，指定字号和起始页，长文分页。没有图片参数。 |
| 07 | `glasses_hud_page` | `direct` | 上下翻页、到首尾页、按从 0 开始的页码跳转或关闭。手动翻页应停播并停止自动跟随。 |
| 08 | `glasses_hud_close` | `direct` | 关闭提词器。与 07 的 `close` 重叠。需要结束整次交谈时用 05。 |

### 第一视角拍摄与历史媒体

[相机工具](../server/jarvis/device_mcp/glasses/camera.py) · [场景 06–08](SPEC.md#媒体与留存) · [按需取图](sdk/04-camera-and-media-pipeline.md#按需取图)

| 编号 | 工具 | 声明 | 能做什么及限制 |
| --- | --- | --- | --- |
| 09 | `glasses_take_photo` | `direct` | 拍摄眼前画面，成功时取回拍摄标识和 JPEG。小字可请求 `high_res`，可能需要 Wi-Fi 导入。检查返回尺寸和清晰度。 |
| 10 | `glasses_capture_video_clip` | `direct` | 请求录制 2–15 秒短片，提取 1–6 张关键帧。工具返回文字和可取得的 JPEG，缺少完整视频与原音轨。 |
| 11 | `glasses_get_latest_photo` | `read` | 取最近的眼镜照片，包含已导入手机的眼镜照片，不查通用手机相册。`high_res` 在 Mac 的此分支未参与选图。 |
| 12 | `glasses_get_hd_photo` | `read` | 按 `capture_id` 取指定照片，`latest` 取最新一张。核对实际返回的资产和分辨率，名称不能保证拿到原文件。 |
| 13 | `glasses_list_captures` | `read` | 按时间倒序分页查眼镜照片与视频的标识、导入和同步状态。`limit` 每页 1–20 项，`offset` 跳过记录。没有时间或类型筛选参数，不返回媒体原件。 |
| 14 | `glasses_start_video` | `direct` | 请求开始普通录像或延时摄影。 |
| 15 | `glasses_stop_video` | `direct` | 请求停止录像。14、15 只控制录制，不能把成片交给 Codex。 |

**两条媒体路径。** 按镜腿自行拍摄后，原件、预览和封面都应留在本地。问天气不附图，问「昨天拍的是什么」才由 Codex 按需选择资产，无固定时间窗口。问「拍张照看看」时 Codex 可直接请求拍摄并关联本轮语音。两条路径均须区分拍摄、导入、传送、Codex 收到及实际使用。

### 硬件、导航与网页

[设备控制工具](../server/jarvis/device_mcp/glasses/controls.py) · [Android 执行端](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) · [场景 10](SPEC.md#操作与确认)

| 编号 | 工具 | 声明 | 能做什么及限制 |
| --- | --- | --- | --- |
| 16 | `glasses_get_volume` | `read` | 查眼镜音量、手机蓝牙媒体音量和可用的提示音量。设备音量缺失时主字段可取媒体音量。 |
| 17 | `glasses_set_volume` | `direct` | 设 0–100% 音量。会调手机媒体音量，并尝试写入提示音量及眼镜音量，分项核对结果。 |
| 18 | `glasses_get_brightness` | `read` | 查镜片亮度百分比与自动亮度状态。 |
| 19 | `glasses_set_brightness` | `direct` | 设 1–100% 镜片亮度或恢复自动亮度。 |
| 20 | `glasses_set_dnd` | `direct` | 开关眼镜原生勿扰。Android 有 `dnd_get` 分支，当前没有对应的独立 MCP 查询工具。 |
| 21 | `glasses_navigate` | `direct` | 请求镜片原生导航，支持步行、驾车、骑行、公交参数。地点解析失败时可能只打开地图，`openMap_fallback` 不能证明导航已开始。 |
| 22 | `glasses_stop_navigation` | `direct` | 请求停止镜片原生导航，不控制 40 打开的手机地图。 |
| 23 | `glasses_open_url` | `prompt` | 请求眼镜浏览器打开网页。需实测网页能否加载及内容是否可读，打开链接不能证明指定图片上屏。 |

### 虚拟手环

[手环工具](../server/jarvis/device_mcp/glasses/band.py) · [手势与设备通道](sdk/05-display-hud-and-virtual-band.md) · [场景 15](SPEC.md#设备与连接)。虚拟手环用于内部控制与调试，佩戴者无需实体 Neural Band。

| 编号 | 工具 | 声明 | 能做什么及限制 |
| --- | --- | --- | --- |
| 24 | `glasses_band_status` | `read` | 读取虚拟手环是否就绪、手势订阅、发送与确认计数等。 |
| 25 | `glasses_band_gesture` | `prompt` | 模拟亮灭屏、应用菜单、选择、返回、四向滑动或唤起机内助手。取景器中可变焦或按快门。`wake` 控制镜片，`assistant` 指机内助手，均不能据此认定可唤醒 Jarvis。 |
| 26 | `glasses_band_open_camera` | `prompt` | 请求打开眼镜原生相机取景器，供用户构图。打开取景器不产生照片。 |
| 27 | `glasses_band_take_photo` | `direct` | 从手环接口请求抓拍并附带手环状态。Android 与 09 共用拍摄实现，不能据此认定有另一条手势快门路径。 |

## 手机工具

[手机工具](../server/jarvis/device_mcp/phone.py) · [手机能力实现](../app/src/main/kotlin/com/parallelarc/jarvis/phone/PhoneLine.kt) · [场景 09–11](SPEC.md#操作与确认)。这些工具由眼镜主对话调用。[场景 12](SPEC.md#设备与连接)明确排除了独立的手机对话入口。

| 编号 | 工具 | 声明 | 能做什么及限制 |
| --- | --- | --- | --- |
| 28 | `phone_status` | `read` | 查手机电量、充电、网络、响铃模式、局域网与 Tailscale 连接信息。 |
| 29 | `phone_location` | `read` | 读取位置、精度和可用地址。可能采用缓存定位，检查时间和权限。 |
| 30 | `phone_weather` | `read` | 用当前位置或城市查询 Open-Meteo 的 1–7 天天气，尝试展示眼镜天气卡片。 |
| 31 | `phone_calendar` | `read` | 从指定日期起读取 1–14 天的系统日程，尝试展示眼镜日历卡片。无日程写入能力。 |
| 32 | `phone_now_playing` | `read` | 查当前播放器、曲目、作者或歌手、播放状态。 |
| 33 | `phone_media_control` | `direct` | 控制手机播放器暂停、继续、上一首、下一首、停止或重新播放。与 Jarvis 语音播报独立。 |
| 34 | `phone_media_play` | `direct` | 请求播放器搜索并播放歌曲、歌手或歌单，可指定应用。需区分应用已打开和实际开始播放。 |
| 35 | `phone_notifications_list` | `read` | 按需读取通知栏可见的聊天消息、来源、发送者、会话标识和快捷回复能力。不能查完整聊天历史，也不负责主动推送。 |
| 36 | `phone_notification_reply` | `prompt` | 对 35 返回的唯一可回复会话 `key` 发起快捷回复。目标缺失、失效或有歧义时失败，不能给任意联系人发微信。 |
| 37 | `phone_recent_calls` | `read` | 查询最近 1–30 条通话记录，可只看未接来电。 |
| 38 | `phone_place_call` | `prompt` | 按联系人姓名或号码请求拨打电话，可选 WhatsApp 语音。 |
| 39 | `phone_send_sms` | `prompt` | 按联系人姓名或号码请求发送短信。与 36 的通知回复分开。 |
| 40 | `phone_directions` | `prompt` | 在手机地图应用打开目的地路线，支持步行、驾车、骑行、公交参数。结果可能只在手机可见。 |
| 41 | `phone_find_ring` | `prompt` | 请求手机以最大音量响铃寻机，`stop=true` 请求停止。 |

## 可合并的入口

以下是建议。合并前检查现有调用方、模型能否选对工具、返回格式、超时和失败行为。优先保留用户能完成的操作。

| 编号 | 重叠证据 | 建议与反例 |
| --- | --- | --- |
| 07、08 | [Mac 的 `internal_hud`](../server/jarvis/jarvisd.py)把 `action="close"` 和 `close=true` 都交给 `navigate_hud_page("close")`。 | 优先保留 07，审查能否移除 08。验证「关掉这页」不会被误解为 05「结束交谈」。 |
| 11、12 | [Mac 相机处理](../server/jarvis/jarvisd.py)中 `latest_phone` 与 `fetch_hd` 取最新照片时都走 `_fetch_photo("latest")`。 | 倾向保留 12，兼顾最新与指定照片。验证已导入手机的照片、指定旧照片、传入 `high_res` 和指定资产取不到的情况。 |
| 09、27 | [Android 桥接](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt)两路都用 `captureBackgroundIspPhotoPayload`，按 AI 请求拍摄。手环入口另带状态，超时和返回处理有差异。 | 倾向保留 09。先核对 27 的调用方是否依赖手环状态、媒体留档或失败回执。26 的实时取景和 25 的手势快门单独评估。 |

## 需要判断去留的入口

| 编号 | 可能保留的理由 | 建议审查的取舍 |
| --- | --- | --- |
| 03 | 用户可以只要求朗读一段指定内容。 | 普通回答已自动播报。测试「再读一遍刚才那段」是否需要单独调用，防止同一句播两次。 |
| 23 | 镜片直接阅读网页可能有独立价值。 | 在日常网络条件下，尤其在中国大陆使用手机流量时，验证能否打开、读完并返回对话。若只能打开空白页，不能用它满足图片需求。 |
| 24–26 | 状态诊断、控制原生界面与取景构图各有用途。 | 虚拟手环作为内部能力已确认保留。评估 Codex 是否需要直接操作底层手势，哪些只供调试，哪些可由「打开取景器」等明确动作覆盖。 |
| 30 | 位置、预报与原生天气卡片一次完成。 | 对比 29 加 Codex 查询，验证天气数据的可达性、准确性和卡片价值。检查手动阅读时是否被卡片抢屏。 |
| 40 | 手机地图在某些地区可能提供更可用的路线。 | 与 21 对比锁屏、手机在口袋里的实际收益。核查常用地图在中国大陆能否启动并把指引送到眼镜。场景 10 允许直接打开导航，40 当前配置为 `prompt`，需要查明有无额外阻塞。 |

## 候选能力

下列名称仅用于讨论，均未在两个设备服务中注册。**A–C 对应已确认的体验缺口，D–J 是待评估的扩展方案。** 优先判断能否扩展现有工具，再决定是否需要增加独立入口。

| 编号 | 候选名 | 使用场景与审查要点 |
| --- | --- | --- |
| A | `glasses_show_image` | **场景 15**。把 Codex 指定的图片显示到镜片，并能回到对话文字。06 只能显示文字，23 只请求打开网页。图片已确认，图表和标注未单独确认。 |
| B | `glasses_get_video` | **场景 07、08**。从 13 选定历史视频，按标识取回完整文件和原有音轨。检查选中资产、传送范围及 Codex 实际收到的内容。 |
| C | `glasses_record_video` | **场景 08**。按请求录一段并把完整视频和原有音轨关联到本轮语音。评估组合 14、15 与 B 能否完成。10 的抽帧只适合查看部分画面。持续观察另属后续范围。 |
| D | `glasses_record_audio` | 「听一下机器的异响」。单次环境录音与佩戴者正常说话用途不同。先确认是否需要、如何结束、能否交给 Codex，不能据此引入持续监听。 |
| E | `glasses_get_settings` | 查询可用眼镜设置和当前值。先查 01、16、18 与 Android 已有读取能力，列出还缺哪些用户确实需要的状态。 |
| F | `glasses_set_settings` | 调整更多眼镜设置。先明确 17、19、20 之外的具体需求与确认边界，不把通用写入都归为可直接操作。 |
| G | `glasses_search_captures` | 「找昨天上午拍的视频」。Codex 自主选择媒体和时间范围已确认。评估给 13 增加时间、类型筛选能否解决翻页开销。 |
| H | `glasses_get_display_state` | 核实当前镜片内容、页码和显示状态。先判断 01 已有信息是否够用，区分 Mac 记录的页面、手机已发送和眼镜实际呈现。 |
| I | `phone_contacts_search` | 同名联系人或一人多号码时，先查候选再由 Codex 询问。验证 38、39 已有能力，不能用联系人结果替代 36 所需的通知会话标识。 |
| J | `phone_calendar_create` | 用户确认后创建日程。31 只读。场景 10 规定修改日历前须确认，是否提供创建工具仍待决定。 |

## 交给审查者的核对项

**先查能否完成具体场景，再看工具数量。** 对照[场景与实现差距](ARCHITECTURE.md#当前实现与差距)，将证据标明为源码、模拟测试、运行时加载或真机观察。缺少证据的环节标待验证。

| 审查重点 | 复现或反例 | 应核对的证据 |
| --- | --- | --- |
| 02、04、05 的边界 | 说到一半停顿、回答追问、转述「退下吧」、真正告别，再唤醒。模拟过期请求和迟到语音。 | 追问是否开启、手机是否支持 `voiceQuestions` 和 `conversationEnd` 分别核对。04 要求连续追问，05 可在关闭追问时使用。旧标识不能影响新轮次。 |
| 04 与 36、38、39 的确认 | 模拟「回复张三，晚十分钟」后同意、改口、拒绝、无答复、目标过期和执行结果未知。 | 检查 [`turn/steer` 与原声](../server/jarvis/voice_questions.py)是否到达原主对话的 `expectedTurnId`，模型是否实际收到 `localAudio`。再检查 Codex 判断、结构化审批、Android 权限与最终操作回执。 |
| 06–08、30、31 和 A 的显示 | 长回答中手动翻页，再收到后续文字或卡片。检查指定图片及切回文字。 | 核对佩戴者实际看到的内容。手动阅读后应停止播报与自动翻页，不抢回页面。 |
| 09–15、27 和 B、C 的媒体 | 自行拍照后问无关问题，再指定更早的照片或视频。另试请求现拍、录像及目标文件缺失。 | 查请求前有无上传封面或预览、资产标识是否匹配、原图质量、视频时长和音轨、语音关联与历史留档。不能以另一个文件、抽帧或录制回执代替。 |
| 连接与设备结果 | 播报时摘下眼镜、换网后恢复、晚些时候重新佩戴。 | 分别检查手机播放回执、眼镜实际声音、是否意外外放或重播旧回答、补交是否重复执行。 |

**确认流程仍有缺口。** 按[场景 10](SPEC.md#操作与确认)，读取、按需拍摄及指定的日常设备控制可以直接进行。拨号、发送消息、修改日历或文件、删除数据需由 Codex 先取得确认。Jarvis 传递原声，不把「确认」两字换算成授权。 [桥接手册](sdk/07-jarvisd-bridge-and-mcp-api.md#codex-询问与执行)记录了单个阻塞问题的支持范围、仍会被拒绝的结构化权限请求以及电话与短信的可选确认卡。不能把「已提交原声」、工具配置或设备弹卡当成 Codex 已获授权。审查发送、拨号等外部动作使用模拟回执，不向真实联系人试发。

**复核入口。** 从仓库根目录运行以下命令可在本地枚举工具，核对注册声明与 MCP 实际导出是否一致。它不执行注册脚本的配置写入，也不调用设备。测试证据另见 [Mac 契约与语音交互测试](../server/jarvis/test_jarvis.py)和 [Android 交互测试](../app/src/test/kotlin/com/parallelarc/jarvis/jarvis/GlassesInteractionTest.kt)。

```sh
(
  cd server/jarvis || exit 1
  "$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -B - <<'PY'
import asyncio
from register_mcp import SERVICES

async def check():
    for service in SERVICES:
        names = [tool.name for tool in await service.mcp.list_tools()]
        assert sorted(names) == sorted(service.tools), service.name
        print(service.name, len(names))
        for name in sorted(names):
            print(name, service.tools[name]["approval_mode"])

asyncio.run(check())
PY
)
```

**建议的审查输出**　每条意见附工具或候选编号、对应 SPEC 场景、结论（保留、合并、移除、补充或待验证）、源码或复现依据、对佩戴者的影响、可能的反例和仍需用户决定的事项。将对既有实现的纠错与新增产品建议分开。
