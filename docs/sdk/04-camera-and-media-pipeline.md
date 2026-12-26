# 04 · 眼镜拍摄、导入与按需传送

> **本文维护规则（Agent）**　媒体流程变化时，按来源核对拍摄、导入、上传和模型使用各环节的实际回执。区分预览、原图、抽帧和完整视频，注明失败时能确认到哪一步。（[项目总纲](../../AGENTS.md)）

[Shutter.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Shutter.kt) 负责发起原生拍摄，[MediaImport.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MediaImport.kt) 负责导入。导图时保持主会话的约束及失败分支见[传输手册](01-transport-and-airshield.md)。

## 1. 眼镜资产与识图输入

下面是 `greatwhite` 基线设备上的典型资产。实际尺寸以收到的图像为准。

| 资产字段 | 格式示例 | 用途 |
| --- | --- | --- |
| `capture.preview` | `240 × 320` JPEG，视频也可能有封面 | 仅作占位预览，禁止把蓝牙缩略图直接交给视觉模型。 |
| `capture.still` | `3024 × 4032` HEIC | 原生高清照片。导入时处理 EXIF 方向，再按请求生成识图用 JPEG。 |

> **清晰度检查**　`jarvisd.py` 的 `image_min_side` 检查 JPEG 帧头中的短边。眼镜图像和短视频帧未能确认达到 480 像素时不得作为视觉输入。部分路径可请求高清原图，部分仍会依赖上报尺寸或返回预览。需要单独核对各入口是否拦截不合格图像，尺寸合格也不代表对焦清晰。

---

## 2. 原生快门（`Shutter.kt`）

`Shutter` 使用 `svc28`（`SVC_STATUS`）的 `MT_SNINTENT (2300)` 请求拍摄，检查 `device.camera` 中的 `CAMERA_PHOTO_STARTED` 或 `CAMERA_VIDEO_STARTED`。

### 2.1 12.2MP 原生静态快门（`ROBUSTA`）

- 该路径依赖眼镜的 `wearables_robusta.demo_enabled`。按[设置手册](06-settings-and-mobileconfig.md)回读并确认生效。
- `Shutter.photo` 使用 `action.robusta.capture`。请求参数使用源码中的 `LAUNCH_TYPE`、`REFERRER` 与 `IS_MODAL` 常量，避免把常量名误用作报文字段。
- 方法成功表示眼镜报告拍摄开始。检测到新资产、导入相册和传至 Mac 分别需要后续回执。

### 2.2 短视频

- `Shutter.video` 通过 `AGENTIC_START_RECORDING` 请求录像，`Shutter.stop` 使用 `CLOSE_APP_CAPTURE`。完整意图字符串由 `Shutter.kt` 维护。
- [相机工具](../../server/jarvis/mcp_glasses.py)的 `glasses_start_video` 和 `glasses_stop_video` 控制录制。`glasses_capture_video_clip` 目前请求 2 至 15 秒短片，从导入视频中抽取 1 至 6 帧，返回文字和 JPEG。`collectFinishedVideoClipPayload` 可能选择新的非视频资产，抽帧失败时还可能返回蓝牙封面。`handleVideoClip` 可能在已有录像时复用并停止它。验收时检查资产是否匹配，不能用无关照片补缺或中止已有录像。
- [会话适配](../../server/jarvis/codex_hub.py)的 `localImage` 与 `localAudio` 分别用于图像和语音。工具返回抽帧无法证明原视频与原声已交给 Codex。按[场景 08](../SPEC.md#媒体与留存)核对原文件、音轨和关联的用户语音。持续观察另属后续能力。

## 3. 媒体来源与传送条件

按[场景 07、08](../SPEC.md#媒体与留存)分别追踪两条路径。照片和视频使用相同规则。

| 来源 | 期待结果 | 如何核对 |
| --- | --- | --- |
| 用户按眼镜快门 | 自行拍摄和导入仅本地保存。Codex 可按问题读取任意时间的指定媒体。 | 连拍两次、问无关问题、再询问较早一张。核对请求前无预览、封面或原件上传，取回的资产与所问内容一致。 |
| Codex 根据问题请求拍摄 | 按请求拍摄并传回所需媒体，保留原始请求与结果的关联。 | 区分快门确认、文件可读、媒体传送与 Codex 实际可用，逐项检查。 |

### 现有自动推送与附图

以下为 [Android 桥接](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt)和 [Mac 服务](../../server/jarvis/jarvisd.py)中仍需处理的路径。只停止自动附图仍可能上传文件。

- `forAiContext=false` 的留念请求可在快门确认后返回。`scheduleIdleGallerySync` 尝试空闲导入。手机监听新预览与导入完成事件，可能分别发送 `camera.preview_pushed` 和 `camera.hd_upgraded`。
- Mac 在 `starting`、`recording` 或 `thinking` 阶段可能把预览交给 `ingest_async_visual_context`。`camera.context_queued` 也会进入该流程。`_fresh_visual_queue` 默认保留 180 秒，可能影响后续轮次。
- `latest_pushed_photo` 按接收时间 `receivedAt` 判断新旧，高清更新也可能刷新时间。直通语音未带其他图片时，约 45 秒内收到的合格照片可被自动附上，未判断用户是否提到照片。
- `latest_phone` 非高清请求可能复用 60 秒内收到的缓存。手机 `handleCameraLatestPhone` 会比较眼镜资产和系统相册，最近一张可能是截图。`glasses_get_latest_photo` 不能覆盖按指定时间或多项选择媒体的需求。

这些时长仅用于复现已有行为。验收时不设置固定上传窗口。旧文字入口的关键词触发和手动选图不能代替 Codex 对语音请求的选择。

## 4. `svc20` Airship 收尾

[Airship.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Airship.kt) 中的 `AirshipReceiver` 在文件接收完成或拒收资产时都必须向对应通道返回 `MT_DROP`（消息类型 `7`），携带对应文件标识。漏发可能阻塞后续资产。用连续两项传输验证，分别覆盖首项收完、首项拒收后第二项仍能开始。
