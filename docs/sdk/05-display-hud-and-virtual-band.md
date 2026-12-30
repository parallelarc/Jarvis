# 05 · 镜片显示、阅读与虚拟手环

> **本文维护规则（Agent）**　显示或手势行为变化时，对照排版测试、手势映射和设备反馈核对可见结果。注明适用屏幕与输入设备，区分发出指令和实际显示或响应。（[项目总纲](../../AGENTS.md)）

手动打开的[全屏应用](#手动打开全屏应用)就绪后接收当前文稿。未打开时由 [Teleprompter.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Teleprompter.kt) 投送。Android 中的 [DisplaySquare.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/display/DisplaySquare.kt) 仅用于预览。阅读与打断见[场景 03、04](../SPEC.md#语音与阅读)，显示图片与设备范围见[场景 15](../SPEC.md#设备与连接)。

---

## 1. 镜片视窗与 `svc28` 提词器

### 1.1 光学屏幕物理规格

- **排版基准**　Display 按 `600 × 600 px`、`160 dpi` 的设备基准设计。预览使用 `DISPLAY_PX` 缩放，文字、内边距与遮挡需在镜片上核对。
- **承载协议**　`svc28` 的 `MT_START_APP` 消息类型为 `2000`，提词器应用标识为 `APP_TELEPROMPTER = 35`。
  - `text` 传 UTF-8 文本，核对中英文、标点与状态符号。
  - `layout_type` 为 `1` 时使用 `LAYOUT_PAGED` 从顶部向下分页，为 `0` 时使用 `LAYOUT_SCROLL` 滚动布局。
  - `text_size_sp` 在 Jarvis 语音文稿中使用 `28.0`，通用提词器的默认值可能不同。
  - 在 `SHOWING` 状态更新内容时直接调用 `show`，避免先关闭再启动造成闪烁。

### 1.2 分页与跟读

- 手机自绘的回答使用 [AgentDeck.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/AgentDeck.kt) 的 `paginateLocalHudWithOffsets`。Mac 生成文稿使用 `speech_engine.paginate_for_hud`。两者都需遵守每行最多 30 半角视觉列、单页至多 7 行的约束。每行约 15 个汉字。多页时留一行页眉与六行正文。长回答按朗读进度自动跟页，手动翻页后停止跟随，不能截成固定几行。避免标点落到行首时仍须遵守行宽。
- 手机按原文偏移和播放头位置估计当前页。自绘文稿存在期间，Mac 的状态快照不能改变手机的页数和页码。手机在定稿或首次手动翻页时同步文稿，后续只同步游标，见[桥接协议](07-jarvisd-bridge-and-mcp-api.md)。提词器续听时若正文已满七行，优先保留末行，省略续听页眉。原生提词器清理行内格式，围栏代码可替换为「代码详见电脑」，因此不应把当前输出称作逐字全文显示。验证时对照完整回答检查中英文、标点、跨页数字和末页。
- 现有翻页入口包括全屏镜片滑动/点击、调试用虚拟手势及 `glasses_hud_page`（手机首页翻页条与独立提词器入口已移出日常界面）。旧桥按发送的音频字节估算时间轴。直通语音交给 Codex 处理。

[Agent 内容展示协议](07-jarvisd-bridge-and-mcp-api.md#agent-内容展示协议-v1)为普通文字页提供可选的 `visual`。全屏页接受版本 1 的样式区间、图注与 JPEG 预览、字段及归一化图表数据，不解析任意 HTML。先出图注，离页取消取图。无全屏页、旧页面或内容放不下时使用文字页，长趋势的文字摘要标记为节选。手动翻页与朗读跟页沿用原文偏移。

### 无回答时的收尾

若 Codex 没有输出，手机在同轮空回答或明确的空闲回执到达时只清理仍由本轮占用的「思考中」。普通唤醒收起提示，连续追问恢复同一份文稿的当前页，不恢复声音。用迟到的旧轮回执、重复空闲回执、手动阅读、投图和新唤醒复测，均不得覆盖已有内容。眼镜系统是否回到之前的网页仍需观察，手机不模拟手势。

### 手动阅读

[全屏对话](#手动打开全屏应用)把返回和点按交给手机处理。按 [Meta 的返回导航说明](https://github.com/meta/meta-wearables-webapp/blob/main/AGENTS.md)，活动交互共用一条浏览器历史记录，[页面](../../app/src/main/assets/live/live.js)在 `popstate` 时发出打断。交互自然结束时移除记录，隐藏、断线或拍照切走不视为按返回。

| 全屏页面上的操作 | 手机处理 |
| --- | --- |
| 开麦、正在听、续听或回答询问时返回 | 取消本轮收音，丢弃录音，发送 `mic.cancelled`。续听显示的可能是上一轮文稿，取消目标取正在收音的轮次。 |
| 思考中返回 | 退出等待，停止本轮后续呈现和自动追问。已交给 Codex 的任务可能继续执行。 |
| 朗读时单击、双击或返回 | 立即停声，保留当前页，单页和末页同样有效。之后单击可继续向后翻页，滑动仍可翻页。 |
| 问题读完并显示高亮选项 | 左右滑动切换，单击提交高亮项，返回取消。也可直接说话，检测到语音后收起选择列表。 |

打断时页面发送 `interrupt:<绘制编号>`。[LiveLens](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/LiveLens.kt) 核对当前连接、已绘制画面、交互轮次与阶段。同一轮同一阶段内的计时或正文刷新不阻塞打断。旧连接和过期轮次不得打断新交互。原生提词器没有同等的按键回传。实测需要区分系统截获、网页收到事件、手机处理和佩戴者听到停止。

[JarvisBridge.requestHudPage](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 通过 `beginManualReading` 停止本轮播报和自动跟页，取消待开始的追问，保留所选文稿。`presentation.stop` 按轮次通知 Mac 停止输出，主对话仍可完成并留档。迟到的分句和刷新不得恢复已停止的呈现。

按场景 03，在回答仍有分句到达时手动翻回前页。核对声音立即停止、所选页面保持、后续分句与追问提示不抢占页面、完整回答仍留档。翻页不应触发继续播报按钮或代替用户取消任务。区别于[说话打断](03-voice-wake-and-audio.md)，翻页本身没有新的语音输入。

### 文稿与翻页的已知差距

[镜片工具](../../server/jarvis/device_mcp/glasses/display.py)通过 [Mac 桥接](../../server/jarvis/jarvisd.py)的 `/internal/glasses/hud` 控制显示。以下分支有自动化覆盖，镜片与声音仍需实测。

- **新文稿。** `pageAction = "show"` 使用新文字。只有游标操作、非空目标和手机现有文稿标识匹配且有分页时，[手机桥接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt)才使用本地页。用两份首行不同的文稿检查切换及迟到的刷新。
- **翻页。** 工具使用 `manual = false`，不触发手动阅读的停播操作。关闭文稿后再翻页或无页可翻时返回 `NO_HUD_CONTENT`，不会重建上次回答。佩戴者手动翻页仍立即停止播报和自动跟页。核对手动阅读期间拒绝抢占、下次唤醒恢复，以及实际显示内容和请求回执的区别。

## 2. Display 内置工具与图片显示

[Assistant.callDisplayTool](../../core/assistant/src/main/kotlin/com/parallelarc/jarvis/core/assistant/Assistant.kt) 调用设备侧工具。下列是设备方法名。向 Codex 暴露的范围见 [MCP 工具契约](../MCP.md)，设备方法与对外工具分别核对。

| 方法 | 设备侧用途 |
| --- | --- |
| `navigateTo`、`stopNavigation` | 启停导航，按请求提供经纬度、目的地名与出行方式。 |
| `openMap`、`openUrl`、`startApp` | 搜索地点、打开网页或按包名启动应用。 |
| `setDisplayBrightness`、`setVolume`、`setDoNotDisturb` | 调节亮度、音量和勿扰状态。 |

[DisplayCards.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/phone/DisplayCards.kt) 有天气、日历等专用卡片。`openUrl` 能请求打开网页。两者都不能证明任意一张 Codex 回答中的图片已正确显示。验收须在镜片上核对目标图片和关联文字，手机预览、环境字幕与网页启动回执均不足以通过。

[场景 15](../SPEC.md#设备与连接)使用 [glasses_show_image](../../server/jarvis/device_mcp/glasses/display.py)。输入为 Mac 上可读的静态 PNG 或 JPEG 绝对路径，文件上限 8 MiB。无需登录 Meta、安装 Toolkit 或在手机上确认。其他应用的 Toolkit 设置与此路径独立。前台全屏页面就绪时按[网页图片回执](#手动打开全屏应用)验收。以下步骤描述未打开全屏页面时的简报路径。

- [LensImage](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/LensImage.kt) 在手机按方向和比例缩放至简报卡片可用区域，内存只保留当前图片。每次投送都使用新地址，即使再次显示同一文件，卡片内容和缓存标识也会变。临时地址只由 [DataFetcher](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/DataFetcher.kt) 或 [PhoneHttpRelay](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/PhoneHttpRelay.kt) 在手机上响应，旧地址不返回新图。
- [手机桥接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 只在已佩戴、显示控制就绪、空闲或思考中且未手动阅读时接受投图。录像、取景期间不切换页面。收音、播报、手动阅读和新文稿优先，取消旧图后不得迟到翻页或恢复旧文字。未被接管时，计时结束后恢复可用的当前文稿。
- **打开[简报](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/Panels.kt)**　提示页关闭后可能仍停在快捷设置。首次进入先发一次返回，等页面切换后再上滑。若返回后收到休眠信号，只再用提示页唤屏一次。每步检查交互和连接是否仍然有效，不点选设置、不重连补发。手势直接发送给[虚拟手环](../../app/src/main/kotlin/com/parallelarc/jarvis/band/VirtualBand.kt)，避免改变文字页码。
- **连续换图**　主页可能预取卡片甚至图片。即使图片已传完，首次导航完成前仍不允许新图替换。已打开且未休眠时先等简报刷新，同页换图不重复手势。休眠或未收到刷新请求时，重新走打开流程。
- 每次调用等待卡片请求和独立图片请求。回执的 `submitted` 表示手机已发送卡片，`imageTransferred` 表示手机已完成该地址的图片传输，`displayed = null` 表示没有像素证明。分别检查未打开卡片、图片获取超时和被新交互取消。`glasses_status` 的 `runtime.imageSetup = briefing` 标明图片路径，`imageActive` 表示手机正在处理或持有临时图。`imageDelivery` 中的请求次数和缓存命中次数只用于定位传输问题。
- 验收时从音量亮度页和普通文稿分别进入，连续投两张容易辨认的不同照片，最后换回第一张。逐张比对佩戴者看到的顺序、方向和裁切，再核对回到文字及语音追问。只收到卡片回执、显示旧图或手机预览均不足以通过。

### 手动打开全屏应用

[真实对话试用](../../app/src/webProbe/README.md#真实对话试用)在眼镜应用列表登记「Jarvis」。[镜片状态](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/LiveLens.kt)复用 [JarvisBridge](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 的首帧门控、思考、回答分页和播报游标。打开或重连只发送当前视图。等待追问时保留整页回答，检测到说话后才切换收音页。[带选项的问题](07-jarvisd-bridge-and-mcp-api.md#codex-询问与执行)读完且收音就绪后显示选择列表。网页只回答当前问题，不处理权限审批。

- [全屏页面](../../app/src/main/assets/live/index.html)按 600 × 600 坐标等比缩放。用[佩戴校准页](../../app/src/webProbe/README.md#测量佩戴时的可见范围)实测，佩戴者自然佩戴时能看到四边中点和四角的零号方框、完整外框及上下文字。此结果只代表该次佩戴。图片等比放入完整画布，文字留出 36 像素的阅读边距。待机和收音页的光环按标题和提示以外的剩余高度缩放。思考约三秒后显示等待时长，只有收到实际活动或重试事件才显示对应状态。
- 网页正文从 34 像素开始适配，保持手机分行，先收紧行距，再按实际宽高适配字号，极宽字符无法容纳时再允许折行。阅读页上方居中显示标题与时间或 30 像素的页码，下方居中显示语音状态。用七行、每行十五个汉字检查首尾，再用多页回答核对翻页前后的页码、播报和追问提示，以及重连后的原页。网页绘制回执不能证明文字实际可读。
- 网页按流式文字更新。提词器的连续原生启动请求单独限频，保留最新待显示内容，翻页和定稿优先。每次网页心跳可携带最近绘制编号。连续两次缺少同一画面的绘制记录时，只重送当前视图。切回前台重测视窗，连接失效时重连。
- 前台页面建立同源 WSS 并报告就绪后接管显示。页面隐藏时主动交还显示。若网络隧道意外中断，手机在最近一次心跳的剩余有效期内暂存最新文字，避免马上弹出提词器。短时重连只重新绘制当前页。到期仍未恢复时只交接尚未绘制且未被取代的更新。后续显示请求使用原提词器或简报。不会用系统手势重开页面，也不补播声音。
- 选项页显示原问题、编号和高亮项。至多同时显示三项，较长的说明优先单独显示，放不下时提示口答，禁止确认被截断的内容。滑动仅移动选项，手机以新画面编号回传高亮。单击发送 `select:<绘制编号>`，仅对当前已绘制选项生效。重连不重交。普通正文中的编号不生成选项。
- 手动翻页须来自当前连接，且页面已回传当前画面编号。手机核对轮次、页码与页数后，调用同一套手动阅读逻辑。重复操作、旧连接和过期页面均不能作用于下一轮。
- Codex 可能先播报进度，再执行工具。手机保留本轮语音会话，直到最终回答结束。前台全屏网页允许在同轮进度播完且未收音的空档接收结果图。手机核对已入队的每句都有音频、末句合成及写入已完成、播放头已到达末尾。还有排队语句、正在播报、手动阅读或相机占用时不放行。此例外不适用于系统简报。
- 展示结果图时，同轮正文继续更新，收图后恢复最新文稿。验收时先让 Codex 说明进度，再调用工具投图并给出正文。核对图片绘制、后续朗读和返回文稿，另测手动翻页与新唤醒。
- 网页前台的图片在手机上按镜片尺寸等比缩小。对应视图完成图片加载和绘制回调后才上报传输，`route=web` 且 `drawn=true`。保留 `displayed=null`，由佩戴者或录屏核对实际可见性。展示图片期间不另开简报。
- 验收依次检查实际唤醒、短答与追问、长答时翻页停播、从文字看图、离开页面后的普通问答。分别记录网页回执、实际看到的内容和实际听到的声音。桌面原型的预设台词、选择按钮和图表样例不作为真实对话证据。

在 Meta Ray-Ban Display 上，未登录 Meta 时可手动打开待机光环。锁屏、无线连接时，静音投送文字已收到绘制回执。手机连接 USB 时，按[可见视窗](08-pitfalls-and-troubleshooting.md)缩放后，佩戴者确认待机信息、七行正文首尾、真实回答的页码与底栏完整。两页回答的网页回执显示页面随播放进度切换，追问期间保留末页。沿镜腿向耳朵滑动可返回上一页。单击与双击原页停声、返回取消收音和退出等待仍需实测。手动阅读时短按快门，网页曾短暂断连，重连后佩戴者确认仍在原页且能继续翻页。连续换图、录像和高清导入期间的全屏表现仍需分别验证。

[自动联网验证](07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)启用后，真机在拔线、手机锁定的近十四分钟内保持同一条镜片 WSS，双向心跳持续返回，没有复现周期性重连。期间手机曾短暂亮屏，系统锁屏并未解除。严格要求持续熄屏时，最长连续段不足十分钟。手机与 Mac 的桥接曾断开重建，不能从镜片稳定推断 Codex 始终可达。[复测方法](../../app/src/webProbe/README.md#通过已连接的-mac-验证联网)把这两条连接分别计量。

### 校准与通信对照

[独立网页实验](../../app/src/webProbe/README.md#校准实验)只在用户打开的页面内操作。未登录 Meta 时已在 Display 上看到校准页四角，视窗报告 600×600。中继模式已收到按键、换图和重连后的绘制回执。语音唤醒会使网页失去前台，恢复时应回到当前内容。收到了回执仍需核对镜片可见性。不要根据应用排列推断焦点或向系统菜单发送点选手势。

[手机托管实验](../../app/src/webProbe/README.md#手机独立托管与断线复测)用手机独立进程提供 HTTPS 页面和同源 WSS。真机已验证图文状态、按键和 600×600 绘制回执。试验中的局域网地址和 Wi-Fi Direct 地址都经过手机代理。判定是否直连要核对连接两端，不能只看目标地址。

网页保持前台时，眼镜可能重新发起 [`svc41111`](02-service-catalog.md) 网络隧道。未通过联网验证时，曾多次约半分钟后出现 WSS 异常关闭，与代理启动事件几乎同步。此时附加 Wi-Fi 链路可以保持连接。心跳未阻止隧道重建，按[周期重连排查](08-pitfalls-and-troubleshooting.md)核对联网验证。短断线时网页保留原图，收到新快照并绘制后恢复按键。真机观察到恢复前后同一图像节点仍在，较长等待的提示和清图时限由网页测试覆盖。

[网页蓝牙实验](../../app/src/webProbe/kotlin/com/parallelarc/jarvis/connection/LabScanTransport.kt)复用 `svc55074` 扫描通道。网页打开时用 `requestLEScan` 建立订阅。实验消息的制造商字段包含 `JLV1`、本轮地址中的随机值和本页标识。输入使用同前缀的短请求，回复沿订阅通道返回，保留完整前缀供浏览器过滤。收到绘制回执后，手机才接受同页同版本的翻页操作。重开时重发当前位置，过期和重复事件不生效。

实验处理器只在网页包注册。眼镜扫描请求不提供来源，登记本地模式期间仅响应当前测试前缀，不转给实际扫描器和通用工具。手机检查来源与眼镜报告一致。实测即使报告中包含本次授权，浏览器也可能返回 `NotAllowedError` 且手机未收到扫描请求。浏览器是否转发过滤字段、连续请求是否需要额外手势、通道容量及实机延迟均待核对。消息沿眼镜现有连接传输，不能由接口名推断底层始终是蓝牙。网页蓝牙权限按来源生效，参见[网页蓝牙设置](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/WebAppBluetooth.kt)。

## 3. 虚拟手环（`VirtualBand` · `svc52822`）

[VirtualBand.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/band/VirtualBand.kt) 在手机上实现手环通信与手势注入，手环租约由 [DeviceLease.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/band/DeviceLease.kt) 应答。虚拟手环复用设备手环接口，用于内部控制和[手机调试](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/BandPart.kt)。手势注入不列入日常 MCP 工具。日常使用不依赖实体手环。

### 3.1 子流 1 的建立顺序与约束

1. 在受信星座清单中核对虚拟手环的 `secp256r1` 公钥。
2. 等待或响应 `svc150` 租约请求。Display 在主连接询问手环 `keyHint` 时，手机必须先回 `NotifyLease.OK`。
3. 打开子流 1，在该子流运行独立的 `SecureLink` 握手，使用 `SmartBandTrustExchange` 匹配 `svc36` 或 `svc79` 信任挑战。
4. `svc52822` 就绪后，响应配置查询、电源模式切换（`mode = 3 ACTIVE`）与手势流订阅，记录 `gestureStreamChannel`。

**断开处理**　禁止在子流 1 上用 `GlassesSession.supervise()` 无限重试。眼镜休眠或关闭子流后调用 `tearDownSession()` 清理，避免高频重连干扰蓝牙主链路。

**已知差距**　建立子流前要求已有有效租约或收到租约请求并回复 `NotifyLease.OK`。现有代码用 `withTimeoutOrNull` 等待租约，超时后仍可进入 `openSingleAttempt`。核对已有租约、正常应答和超时三种情况，不能仅凭“尝试连接”判定握手成功。

### 3.2 支持注入的标准手势表（`VirtualGesture`）

下表列出手机可发送的手势及预期作用。`WAKE` 的屏幕唤醒与 `ASSISTANT` 的机内助手调用都不能证明手势可以唤醒 Jarvis。多页文稿中的翻页和关闭来自 [JarvisBridge.triggerVirtualGesture](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 的额外处理。实际响应取决于当前焦点和手环连接状态。

| 手势枚举 | `wireName` | 模拟的手势 | 参数 `(finger, action, derived)` | 预期作用 |
| --- | --- | --- | --- | --- |
| `WAKE` | `wake` | 双击捏合 | `(3, 4, 2)` `DOUBLE_PINCH` | 唤醒或休眠镜片屏幕 |
| `APPS` | `apps` | 长按捏合 (`140ms`) | `(3, 1, 3)` `HOLD_PINCH` | 打开眼镜原生应用抽屉 |
| `SELECT` | `select` | 食指单击捏合 | `(2, 3, 1)` `SINGLE_PINCH` | 确认 / 点击当前焦点项 |
| `BACK` | `back` | 中指单击捏合 | `(3, 3, 1)` `SINGLE_PINCH` | 返回上一级，多页文稿中请求关闭 |
| `SCROLL_UP` | `scroll_up` | 上滑 | `(1, 6, 5)` `SWIPE` | 向上滚动（多页 HUD 时联动上一页） |
| `SCROLL_DOWN` | `scroll_down` | 下滑 | `(1, 7, 6)` `SWIPE` | 向下滚动（多页 HUD 时联动下一页） |
| `SCROLL_LEFT` | `scroll_left` | 左滑 | `(1, 8, 7)` `SWIPE` | 向左切换（多页 HUD 时联动上一页） |
| `SCROLL_RIGHT` | `scroll_right` | 右滑 | `(1, 9, 8)` `SWIPE` | 向右切换（多页 HUD 时联动下一页） |
| `ASSISTANT` | `assistant` | 双击捏合 | `(1, 4, 2)` `DOUBLE_PINCH` | 唤醒眼镜机内助手 |
