# 05 · 镜片显示、阅读与虚拟手环

> **本文维护规则（Agent）**　显示或手势行为变化时，对照排版测试、手势映射和设备反馈核对可见结果。注明适用屏幕与输入设备，区分发出指令和实际显示或响应。（[项目总纲](../../AGENTS.md)）

镜片文稿由 [Teleprompter.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Teleprompter.kt) 投送。Android 中的 [DisplaySquare.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/display/DisplaySquare.kt) 仅用于预览。阅读与打断见[场景 03、04](../SPEC.md#语音与阅读)，显示图片与设备范围见[场景 15](../SPEC.md#设备与连接)。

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

- 手机自绘的回答使用 `JarvisBridge.kt` 的 `paginateLocalHudWithOffsets`。Mac 生成文稿使用 `speech_engine.paginate_for_hud`。两者都需遵守每行最多 30 半角视觉列、单页至多 7 行的约束。每行约 15 个汉字。多页时留一行页眉与六行正文。长回答按朗读进度自动跟页，手动翻页后停止跟随，不能截成固定几行。避免标点落到行首时仍须遵守行宽。
- 手机按原文偏移和播放头位置估计当前页，并以 `hud.local_page` 同步页码。行内格式会清理，围栏代码可替换为「代码详见电脑」，因此不应把当前输出称作逐字全文显示。验证时对照完整回答检查中英文、标点、跨页数字和末页。
- 现有翻页入口包括手机翻页条、虚拟手势及 `glasses_hud_page`。旧桥按发送的音频字节估算时间轴。直通语音交给 Codex 处理。

### 手动阅读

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

[场景 15](../SPEC.md#设备与连接)使用 [glasses_show_image](../../server/jarvis/device_mcp/glasses/display.py)。输入为 Mac 上可读的静态 PNG 或 JPEG 绝对路径，文件上限 8 MiB。无需登录 Meta、安装 Toolkit 或在手机上确认。其他应用的 Toolkit 设置与此路径独立。

- [LensImage](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/LensImage.kt) 在手机按方向和比例缩放至简报卡片可用区域，内存只保留当前图片。每次投送都使用新地址，即使再次显示同一文件，卡片内容和缓存标识也会变。临时地址只由 [DataFetcher](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/DataFetcher.kt) 或 [PhoneHttpRelay](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/PhoneHttpRelay.kt) 在手机上响应，旧地址不返回新图。
- [手机桥接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 只在已佩戴、显示控制就绪、空闲或思考中且未手动阅读时接受投图。录像、取景期间不切换页面。收音、播报、手动阅读和新文稿优先，取消旧图后不得迟到翻页或恢复旧文字。未被接管时，计时结束后恢复可用的当前文稿。
- **打开[简报](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/Panels.kt)**　提示页关闭后可能仍停在快捷设置。首次进入先发一次返回，等页面切换后再上滑。若返回后收到休眠信号，只再用提示页唤屏一次。每步检查交互和连接是否仍然有效，不点选设置、不重连补发。手势直接发送给[虚拟手环](../../app/src/main/kotlin/com/parallelarc/jarvis/band/VirtualBand.kt)，避免改变文字页码。
- **连续换图**　主页可能预取卡片甚至图片。即使图片已传完，首次导航完成前仍不允许新图替换。已打开且未休眠时先等简报刷新，同页换图不重复手势。休眠或未收到刷新请求时，重新走打开流程。
- 每次调用等待卡片请求和独立图片请求。回执的 `submitted` 表示手机已发送卡片，`imageTransferred` 表示手机已完成该地址的图片传输，`displayed = null` 表示没有像素证明。分别检查未打开卡片、图片获取超时和被新交互取消。`glasses_status` 的 `runtime.imageSetup = briefing` 标明图片路径，`imageActive` 表示手机正在处理或持有临时图。`imageDelivery` 中的请求次数和缓存命中次数只用于定位传输问题。
- 验收时从音量亮度页和普通文稿分别进入，连续投两张容易辨认的不同照片，最后换回第一张。逐张比对佩戴者看到的顺序、方向和裁切，再核对回到文字及语音追问。只收到卡片回执、显示旧图或手机预览均不足以通过。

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
