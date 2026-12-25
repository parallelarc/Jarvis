# 04 · 相机快门、高清媒体传输与异步视觉上下文 SDK 指南

本文档定义在不打断当前语音对话、不跳出镜片当前 HUD 界面的前提下，驱动 Meta Ray-Ban Display 拍摄 12.2MP 静态高清照片与短视频关键帧的标准管线。

对应源码：`core/connection/Shutter.kt`、`core/media/MediaImport.kt`、`core/media/AirshipReceiver.kt`、`app/.../jarvis/JarvisBridge.kt`、`server/jarvis/jarvisd.py`。

---

## 1. 固件媒体资产结构与“模糊缩略图”禁区

在 `greatwhite`（`v131`）固件上，每次眼镜拍摄完成后，`svc18`（`SVC_MEDIA`）会列出一项 `Capture` 元数据，其中包含两类资产：

| 资产字段 | 真实分辨率与格式 | 体积 | 传输通道 | 适用范围 |
| --- | --- | --- | --- | --- |
| **`capture.preview`** | **`240 × 320` JPEG**（含视频首帧海报图） | ~20–24 KB | 纯蓝牙 `svc20`（~1s） | **仅限**相册九宫格占位预览；**严禁直接喂给 Codex / 视觉大模型（文字和细节完全不可辨认）！** |
| **`capture.still`** | **`3024 × 4032`（12.2MP）HEIC**（竖幅需按 EXIF Orientation 6 旋转） | ~2.8–3.8 MB | `svc10` Wi-Fi Direct + `svc20` Airship（**~0.45s**） | **所有 AI 视觉识图与手机系统相册落盘的唯一标准图像源**（解码旋转后输出 `1920×2560` 或 `3024×4032` JPEG） |

> **服务端硬门禁**：`jarvisd.py` 内置纯 Python JPEG `SOF` 头部解析器 `image_min_side(path)`。凡检测到缓存图像短边 `< 480px`，在送入 Codex 前会自动调用 `camera.fetch_hd` 升级为高清原图，并在拉图期间并发播放 0.8 秒自然过渡语音（`"好，我看一下。"`）。

---

## 2. 零界面后台原生快门（`Shutter.kt`）

眼镜相机由 `svc28`（`SVC_STATUS`）上的 `MT_SNINTENT (2300)` 意图直接驱动，状态反馈由眼镜在 `svc28` 推送 `device.camera`（`CAMERA_PHOTO_STARTED` / `CAMERA_VIDEO_STARTED`）：

### 2.1 12.2MP 原生静态快门（`ROBUSTA`）

- **前置条件**：眼镜固件 `MobileConfig` 中的 `wearables_robusta.demo_enabled`（代码常量 `ROBUSTA`）已写入 `true` 并重启过一次眼镜生效。
- **调用报文**：
  ```kotlin
  SnApp.intent(
      "action.robusta.capture",
      listOf(
          SnApp.data("launch_type", "CAPTURE_EXTRA_LAUNCH_TYPE_PHOTO"),
          SnApp.data("referrer", "SHORT_BUTTON"),
          SnApp.data("is_modal", true),
      )
  )
  ```
- **优势**：**~0.25 秒**硬件级 ISP 响应，不切出当前提词器 HUD、不返回眼镜主菜单、照片同时保存在眼镜与手机相册中。

### 2.2 后台静默短视频录制（`AGENTIC_START_RECORDING`）

- **开始录制**：`SnApp.intent("AGENTIC_START_RECORDING", listOf(SnApp.data("capture_type", "video" | "hyperlapse")))`
- **停止录制**：`SnApp.intent("CLOSE_APP_CAPTURE")`
- **AI 动态多帧视觉（`glasses_capture_video_clip`）**：后台录制 `2~15` 秒短视频 → `svc10` 无感同步至手机 → `MediaMetadataRetriever` 按时间轴均匀抽取 `1~6` 张高清关键帧并回传给 Codex，用于观察连续动作或环顾房间。

---

## 3. 两种拍照意图的差异化极速管线

`JarvisBridge` 与 `jarvisd` 将拍照明确区分为两条链路：

1. **纯相册留念指令（`!forAiContext`，如“贾维斯，帮我拍张照”）**：
   - 命中 `classify_fast_hardware_command` -> `fast:photo`（**零大模型耗时**）；
   - 触发 `ROBUSTA` 快门，约 `0.8s` 确认 `svc18` 列表新增句柄后**立即返回语音反馈“拍好了，已保存到相册”**；
   - 后台空闲协程（`scheduleIdleGallerySync`）随即在语音结束后通过 `svc10` 无感将 12.2MP 原图导入手机相册，并通过 `camera.hd_upgraded` 热升级 Mac 缓存。
2. **AI 视觉问答（`forAiContext = true`，如“拍张照看看屏幕上的报错是什么”）**：
   - 若用户 45 秒内刚按过眼镜实体快门且高清图已就绪：**0ms 直接命中缓存附图**；
   - 否则触发 `ROBUSTA` 12.2MP 快门 → `svc10 addWifi` 0.45 秒拉回原图 → `decodeUprightJpeg` 处理 EXIF 旋转并编码为 `1920×2560`（常规识图）或 `3024×4032`（当命中“小字/代码/日志/屏幕/标签”等 `needs_hd_photo_detail` 关键词时）高清 JPEG 直接附入首轮 Codex 消息。

---

## 4. `svc20` Airship 文件接收铁律

在 `core/media/AirshipReceiver.kt` 维护任何文件接收逻辑时，必须遵守：
- **强制 `type 7` Drop 终结**：无论是正常收完最后一个分块，还是中途主动拒收/跳过某个资产，接收方都**必须在 `svc20` 对应通道发送 `messageType = 7`（Drop）**；
- 一旦漏发 `type 7`，眼镜端 Airship 发送状态机会一直挂起等待确认，导致后续所有照片、视频乃至 BugReport 队列彻底卡死（只能重启眼镜恢复）。
