# 05 · 光波导镜片 HUD（`svc28` 提词器 / Display 工具）与软件虚拟手环 SDK

本文档定义 Meta Ray-Ban Display 右眼 `600×600` 全彩光波导屏幕的文字排版分页标准、内置系统工具调用，以及运行在 AirShield 子流 1 上的软件虚拟肌电手环（`VirtualBand`）协议。

对应源码：`core/connection/Teleprompter.kt`、`app/.../display/DisplaySquare.kt`、`app/.../band/VirtualBand.kt`、`server/jarvis/speech_engine.py`、`server/jarvis/jarvisd.py`。

---

## 1. Display 光波导物理视窗与 `svc28` 提词器 HUD

### 1.1 光学屏幕物理规格

- **物理像素与密度**：**`600 × 600 px`**，基准密度 `160 dpi`（即 **`1 sp = 1 px`**，见 `DisplaySquare.kt`）。
- **提词器安全内边距**：四周约 `28~36 px` 留白，实际可用文本排布区约为 **`528 × 520 px`**。
- **底层承载协议**：无需申请 Meta 私有的第三方 AR Toolkit Manifest Token，直接复用系统原生提词器 `APP_TELEPROMPTER = 35L`（通过 `svc28` `MT_START_APP 2000` 启动）：
  - `text`：UTF-8 字符串（原生完美渲染简体中文、英文与常用符号 `● ◐ ▶ ▸ ✓`）；
  - `layout_type`：`1`（`LAYOUT_PAGED` 分页布局，从顶部向下排布）或 `0`（`LAYOUT_SCROLL` 滚动布局）；
  - `text_size_sp`：Jarvis 标准字号为 **`28.0`**（清晰易读且视野遮挡最小，支持 `24..56`）；
  - **无闪烁热更新**：提词器处于 `SHOWING` 状态时，直接再次发送 `MT_START_APP (35)` 即可原地替换画面文本，严禁先 `close()` 再 `show()`。

### 1.2 多页自动排版与语音播放时间轴同步翻页（`paginate_for_hud`）

为彻底解决长回答在镜片底部被裁切或无法翻页的问题，所有发往镜片的正式回答均经过 `speech_engine.paginate_for_hud` 处理：

1. **视觉列宽折行（30 半角列/行）**：
   - ASCII / 数字计 `1` 列，中文汉字 / 全角符号计 `2` 列，每行上限 **`30` 列（即 15 个汉字或 30 个英文字母）**；
   - 自动在句末或空格处优先断行（保护小数如 `3.14` 与版本号不断裂），并执行**避头标点（Kinsoku）吸收**，确保任何一行绝不以孤立的 `。`、`，` 开头。
2. **单页与多页高度预算**：
   - `28sp` 字号在 `1.3em` 行高下每行约 `37 px`；
   - **单页模式（总行数 `<= 7` 行）**：直接完整渲染全部 7 行（约 `259 px` 高），不显示多余的页码栏；
   - **多页模式（总行数 `> 7` 行）**：每页由 **`1 行页眉 + 6 行正文`** 组成（共 7 行）：
     - 播报中页眉：`▶ 贾维斯 1/3`
     - 待机阅读页眉：`▸ 贾维斯 1/3 · 说下一页`（末页为 `▸ 贾维斯 3/3 · 已到末页`）
3. **真实音频时钟同步自动翻页 + 四种手动控页**：
   - `paginate_for_hud` 同时计算每一页起始处的累计可发音字数偏移 `page_char_offsets`；
   - `jarvisd.tts_worker` 按已发送的 24kHz PCM 字节时长（`48,000 B = 1.0s`）构建音频-字数时间轴 `timeline`，独立跟随协程按 **`真实蓝牙已播秒数 - 100ms A2DP 预缓冲 + 350ms 阅读提前量`** 实时插值当前读到的字数，在声音即将跨页时自动切到下一页（直到 Android 回传 `tts.done` 才结束）；
   - 同时支持 **免唤醒/唤醒语音口令**（`「下一页」「上一页」「第一页」「最后一页」「关屏」` 毫秒级快路）、**手机主界面与对话页翻页条**、**虚拟手环四向键** 及 **`glasses_hud_page` MCP 工具** 随时翻页（一旦检测到用户手动翻页，本轮自动跟随自动让出控制权）。

---

## 2. Display 内置系统应用 MCP 工具（`svc15`）

Meta Ray-Ban Display 固件在 `svc15` 上暴露了一组原生系统工具，可通过 `assistant.callDisplayTool(name, args)`（或 Mac 侧 `jarvis_glasses` MCP）直接调用：

- `navigateTo` / `stopNavigation`：在镜片上启动/结束原生逐向步行、骑行或驾车实景导航（传入经纬度、目的地名与出行方式）；
- `openMap`：在镜片地图中搜索地点；
- `openUrl`：在镜片内置浏览器中打开指定网页；
- `startApp`：按包名拉起镜片内置系统应用；
- `setDisplayBrightness` / `setVolume` / `setDoNotDisturb`：调节光波导亮度、音量与勿扰状态。

---

## 3. 软件虚拟肌电手环（`VirtualBand` · `svc52822`）

当物理 Neural Band 损坏或未佩戴时，`VirtualBand.kt` 在手机内存中完整模拟一只硬件肌电手环（`BAND_PRODUCT = 1537`），使手机按钮与 AI Agent 均能向眼镜注入原生手环手势。

### 3.1 子流 1 建立的四步握手顺序（严禁打乱）

1. **安装手环星座清单（Constellation Manifest）**：确保眼镜的受信星座表中已登记虚拟手环的 `secp256r1` 公钥；
2. **等待或响应 `svc150` 租约请求（`DeviceLease`）**：当 Display 在主连接 `svc150` 询问手环 `keyHint` 时，手机必须先回 `NotifyLease.OK`；
3. **打开 AirShield 子流 1（`streamId = 1`）并完成自适应信任校验**：
   - 在子流 1 上运行独立的 `SecureLink` ECDH 握手；
   - 使用 `SmartBandTrustExchange` 自动匹配眼镜发起的 `svc36` 或 `svc79` 信任挑战；
4. **`svc52822`（`WIRELESS_INPUT`）通道就绪**：
   - 响应眼镜在 `svc52822` 发来的配置查询、电源模式切换（`mode -> 3 ACTIVE`）及手势流订阅请求，记录 `gestureStreamChannel`（如 `ch=0x37e`）。

> **稳定性死命令**：子流 1 **绝对禁止**使用 `GlassesSession.supervise()` 无限重试循环！当眼镜休眠或主动关闭子流 1 时，必须干净调用 `tearDownSession()` 并等待下一次 `svc150` 租约或用户手动重连，否则会引发 `"sub-stream closed"` 高频闪烁并拖垮外层蓝牙主连接。

### 3.2 支持注入的标准手势表（`VirtualGesture`）

| 手势枚举 | `wireName` | 物理手势映射 | 参数 `(finger, action, derived)` | 镜片原生作用 |
| --- | --- | --- | --- | --- |
| `WAKE` | `wake` | 双击捏合 | `(3, 4, 2)` `DOUBLE_PINCH` | 唤醒或休眠镜片屏幕 |
| `APPS` | `apps` | 长按捏合 (`140ms`) | `(3, 1, 3)` `HOLD_PINCH` | 打开眼镜原生应用抽屉 |
| `SELECT` | `select` | 食指单击捏合 | `(2, 3, 1)` `SINGLE_PINCH` | 确认 / 点击当前焦点项 |
| `BACK` | `back` | 中指单击捏合 | `(3, 3, 1)` `SINGLE_PINCH` | 返回上一级 / 关闭当前卡片 |
| `SCROLL_UP` | `scroll_up` | 上滑 | `(1, 6, 5)` `SWIPE` | 向上滚动（多页 HUD 时联动上一页） |
| `SCROLL_DOWN` | `scroll_down` | 下滑 | `(1, 7, 6)` `SWIPE` | 向下滚动（多页 HUD 时联动下一页） |
| `SCROLL_LEFT` | `scroll_left` | 左滑 | `(1, 8, 7)` `SWIPE` | 向左切换（多页 HUD 时联动上一页） |
| `SCROLL_RIGHT` | `scroll_right` | 右滑 | `(1, 9, 8)` `SWIPE` | 向右切换（多页 HUD 时联动下一页） |
