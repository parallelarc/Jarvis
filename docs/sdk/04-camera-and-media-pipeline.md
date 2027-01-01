# 04 · 眼镜拍摄、导入与按需传送

> **本文维护规则（Agent）**　媒体流程变化时，按来源核对拍摄、导入、上传和模型使用各环节的实际回执。区分预览、原图、抽帧和完整视频，注明失败时能确认到哪一步。（[项目总纲](../../AGENTS.md)）

[Shutter.kt](../../core/connection/src/main/kotlin/com/parallelarc/jarvis/core/connection/Shutter.kt) 负责发起原生拍摄，[MediaImport.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MediaImport.kt) 负责导入。导图时保持主会话的约束及失败分支见[传输手册](01-transport-and-airshield.md)。

## 1. 眼镜资产与识图输入

下面是 `greatwhite` 基线设备上的典型资产。实际尺寸以收到的图像为准。

| 资产字段 | 格式示例 | 用途 |
| --- | --- | --- |
| `capture.preview` | `240 × 320` JPEG，视频也可能有封面 | 仅作占位预览，禁止把蓝牙缩略图直接交给视觉模型。 |
| `capture.still` | `3024 × 4032` HEIC | 原生高清照片。导入时处理 EXIF 方向，再按请求生成识图用 JPEG。 |

> **清晰度检查**　`jarvisd.py` 的 `image_min_side` 检查 JPEG 帧头中的短边。眼镜图像和短视频帧未能确认达到 480 像素时不得作为视觉输入。部分路径可请求高清原图。失败时跳过或报告不可用。尺寸合格不代表对焦清晰。

---

## 2. 原生快门（`Shutter.kt`）

`Shutter` 使用 `svc28`（`SVC_STATUS`）的 `MT_SNINTENT (2300)` 请求拍摄，检查 `device.camera` 中的 `CAMERA_PHOTO_STARTED` 或 `CAMERA_VIDEO_STARTED`。

### 2.1 12.2MP 原生静态快门（`ROBUSTA`）

- 该路径依赖眼镜的 `wearables_robusta.demo_enabled`。按[设置手册](06-settings-and-mobileconfig.md)回读并确认生效。
- `Shutter.photo` 使用 `action.robusta.capture`。请求参数使用源码中的 `LAUNCH_TYPE`、`REFERRER` 与 `IS_MODAL` 常量，避免把常量名误用作报文字段。
- 方法成功表示眼镜报告拍摄开始。检测到新资产、导入相册和传至主机分别需要后续回执。
- [快门核对](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/CaptureImport.kt)对比拍摄前后的编号和时间。没有收到快门通知时先刷新相册，发现本次唯一的新照片就继续导入。多个候选无法区分时返回 `SHUTTER_UNCONFIRMED`，不取旧图替代。确认拍摄后最多等 10 秒，仍未列出就返回 `CAPTURE_NOT_LISTED`。收音结束或资源释放最多等 2.5 秒，仍在录音就保留照片编号并返回 `CAMERA_BUSY_DURING_VOICE`。

### 2.2 短视频

[相机工具](../../server/jarvis/device_mcp/glasses/camera.py)的 `glasses_record_video` 支持 `timed`（1 至 120 秒）、`start`、`stop`。时长是请求范围，设备仍可能提前结束。`start` 只报告录制请求结果。`stop` 限定本工具开启的录像。定时与停止路径查找录制前列表之外、拍摄时间匹配的唯一新视频，不能识别时返回 `VIDEO_NOT_IDENTIFIED`。`glasses_get_video` 按明确资产标识读取。旧抽帧接口仅供兼容。

[手机传送](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/AssetTransfer.kt)优先使用[导入时](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Assembly.kt)在防抖或裁切前另存的 `original.mp4`。普通视频没有单独原件时读取相册文件。Display 录屏另存了 `display.mp4` 时优先读取同一条录屏的相册副本，以便一并查看合成的镜片内容。副本不可用时尝试外景原件。`source = gallery` 表示取自相册，旧录像的处理历史可能未知。不会从通用相册中搜索其他文件。

[Mac 接收端](../../server/jarvis/asset_transfer.py)校验请求关联、句柄、顺序、长度与摘要后保留完整容器。`ffprobe` 可用时核对视频流、时长与音轨数。不可用时流信息标为未知。MCP 返回本机文件路径和资源链接，供同机 Codex 使用。可通过本机 FFmpeg 等可用工具核对原文件的画面和音轨。缺少可选分析插件时，仍应根据已取得的证据判断能够回答哪些问题。`delivered` 仅指文件交付。`recordingTurn` 关联发起录像的语音，`voiceTurn` 关联请求。桥接字段见[重传与留存](07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)。

**整段视频验证。** 准备一段有明确动作先后、含画面外口令的测试素材，分别走新录制和按标识取回两条路径。核对资产、时长、音轨和发起请求的语音，再让 Codex 说明口令与动作的对应关系。分别记录完整文件到达、模型实际可用的输入和回答依据。仅回传文件路径或帧图时，不能判定交付成功。

## 3. 媒体来源与传送条件

按[场景 07、08](../SPEC.md#媒体与留存)分别追踪两条路径。照片和视频使用相同规则。

| 来源 | 期待结果 | 如何核对 |
| --- | --- | --- |
| 用户按眼镜快门 | 自行拍摄和导入仅本地保存。Codex 可按问题读取任意时间的指定媒体。 | 连拍两次、问无关问题、再询问较早一张。核对请求前无预览、封面或原件上传，取回的资产与所问内容一致。 |
| Codex 根据问题请求拍摄 | 按请求拍摄并传回所需媒体，保留原始请求与结果的关联。 | 区分快门确认、文件可读、媒体传送与 Codex 实际可用，逐项检查。 |

### 手机图库

[首页卡片](../../app/src/main/kotlin/com/parallelarc/jarvis/home/HomeFeed.kt)与导入通知携带手机媒体的 URI。[图库](../../app/src/main/kotlin/com/parallelarc/jarvis/gallery/GalleryScreen.kt)只在自己的列表内匹配，索引尚未刷新时等待片刻，匹配失败提示不可用。编辑期间推迟跳转。多选导入在授权和网络条件满足后再读取有效选择。

[图片状态](../../app/src/main/kotlin/com/parallelarc/jarvis/gallery/Images.kt)随条目和手机副本变化，先显示同一条目的缩略图或占位。[查看器](../../app/src/main/kotlin/com/parallelarc/jarvis/gallery/Viewer.kt)在编辑期间停用底层操作，视频离开前台时取消自动播放。用[模拟交互测试](../../app/src/test/kotlin/com/parallelarc/jarvis/InteractionTest.kt)检查触摸、取消和后台切换，避免用个人媒体试删。

### 按需取图

核对[目标检索范围](../MCP.md#目标工具清单)时，混合多天的照片和视频，跨页查找同一时间段内的指定类型。列表只返回元数据，读取原件时核对资产标识。以下为现有路径。

- [Jarvis App 桥接模块](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt)保留本地导入。新预览、导入完成和语音提交都不会主动附图。[Jarvis Connector](../../server/jarvis/jarvisd.py)忽略旧客户端推送的预览、高清更新和排队事件。验证无上传时需同时检查发送端。
- `glasses_list_captures` 按 `media_type` 和时间范围筛选，再按时间倒序、句柄排序和 `offset`、`limit` 分页。`from_ms` 含起点，`until_ms` 不含终点，均为 Unix 毫秒。指定时间时排除未知日期。旧端不支持筛选时报告错误。
- `glasses_get_photo` 按句柄或 `latest` 读取照片。最新一张比较眼镜、已导入的眼镜照片和仍有原始数据的临时抓拍。`glasses_take_photo` 默认高清拍摄。两者通常从高清素材生成长边最多 1600 像素、质量 85 的识图 JPEG。请求原件时传 `original=true`，另取可用的 `still.heic`，原件与 JPEG 分别报告。文件传输见[桥接分册](07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)。
- `glasses_list_captures(media_type="photo")` 合并眼镜与手机已导入的记录，按编号去重。等待眼镜列表结束通知最多 5 秒，`listingComplete=false` 表示可能有遗漏。按 `nextOffset` 继续查询，选中目标后使用 `glasses_get_photo(capture_id=...)`。手机普通相册通过下列独立工具访问。
- [手机相册](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhonePhotos.kt)使用 Android MediaStore 的本地图片集合。手机权限页提供可选的「手机照片」入口。需要完整图片读取权限，拒绝或只选择部分图片时提示授权。不会请求视频、修改、全部文件或定位元数据权限。
- `phone_list_photos` 按拍摄时间（缺失时用加入时间）降序，按 Unix 毫秒的 `from_ms`（含）和 `until_ms`（不含）筛选，每页最多 20 条。用 `nextOffset` 翻页。`screenshots_only` 按常见中英文相册名与文件名前缀判断，改名或其他语言可能漏选。列表不含文件名、路径和图片。
- `phone_get_photo(photo_id=...)` 按 `photoId` 核对卷、编号及修改代次，重编码为长边不超过 1600 的 JPEG，不附带原始 EXIF。已删除、修改或撤销授权时不换图。明确要求最新手机照片时可用 `latest`。不写入眼镜相册缓存，所选图片会进入 Codex 对话。
- [共享文件](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhoneFiles.kt)与照片权限分开。在「手机权限 → 共享文件」进入 Android 的[管理所有文件](https://developer.android.com/training/data-storage/manage-all-files)页面，可以开启或撤销。系统给应用共享存储读写权，Codex 只获得查找与读取工具。范围为系统挂载的共享存储卷，跳过符号链接、Android/data、Android/obb、Android/sandbox。不能通过此入口读取其他应用私有目录或仅存于云端的文件。
- `phone_list_files` 空目录列存储卷，传 `directory="primary/Download"` 列下载目录。非空 `query` 按文件名子串递归查找，`recursive=true` 递归列文件。按修改时间筛选，`from_ms` 含、`until_ms` 不含。按时间或大小降序、名称升序，每页最多 20 条，`listingComplete=false` 表示部分目录无法读取。文件名及内容只作为数据处理。
- `phone_read_file` 只接受本次连接最近 512 个编号内的 `file_id`。断开重连、编号过期或文件变化后重新查询。只读打开前后核对路径、身份、大小和修改时间。按字节传 `offset` 和 `count`，单次最多 256 MiB。分块核对偏移，完成时核对字节总数和 SHA-256。`complete=false` 表示片段，可用 `nextOffset` 继续。桥接在独立的 `phone-files` 目录生成随机名临时文件，返回 `localPath`。运行中约一小时后清理，停机期间过期的文件在启动后清理。模型对话中已引用的内容不随临时文件删除。
- 已导入的资产直接从手机读取。需要导入时，[导入等待逻辑](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/CaptureImport.kt)先检查 Wi-Fi 开关和直连权限，再等待对应编号的成功或失败。遇到 `WIFI_OFF` 或 `WIFI_DIRECT_PERMISSION_REQUIRED` 时，告知佩戴者如何恢复。收音占用、导入超时或上传失败时，若已有明确的 `captureId`，恢复后按 `retry` 中的工具与原编号读取，避免再次拍摄。用关闭 Wi-Fi 拍照、打开后按原编号取回、关闭后再读手机副本验证。
- 相册导入与眼镜的系统联网请求共用[附加链路](01-transport-and-airshield.md#4-svc10-会话内传输)。复测时分别让系统租约先到、在导入时到达、在传输期间到期，核对只建一次组，传输结束前不拆组，失败保留原编号。
- 导入以媒体索引出现对应句柄为准。指定照片不可读、目标为视频或回执编号不符时报告失败，不用另一张图补缺。按需取回的 JPEG、视频及旧短片抽帧按工具结果关联历史，核对方式见[重传与留存](07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)。

### Display recording 双视频导入与镜片叠加

从眼镜系统菜单点选、出现确认提示、确认启动、进入准备、实际开录是不同的时间点。确认前检查[眼镜系统语音提示](03-voice-wake-and-audio.md#眼镜系统语音提示)。手机收到的[独立录屏状态](02-service-catalog.md#display-recording-状态)从准备开始，无法据此计算菜单到确认提示的耗时。手机在准备、录制与停止期间推迟快门触发的后台相册同步，充电自动导入也跳过这段时间。主动导入与系统租约仍走[共享链路](01-transport-and-airshield.md#4-svc10-会话内传输)，录屏状态本身不申请 Wi-Fi。录屏与手机发起的普通录像分别跟踪，`glasses_record_video(stop)` 仍只停止本工具开启的录像。

Meta Ray-Ban Display 的 Display recording 在同一条 `Capture` 中产生两项 `KIND_VIDEO` 资产：较大的外景摄像头视频（带音轨）与较小的 `600×600`（或 `608×600`）单轨无声 H.264 镜片画面视频。

- [Captures.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Captures.kt) 通过 `Capture.display` 识别附加镜片轨并纳入 `wanted`，避免普通导入丢弃镜片轨并在随后删除眼镜原件。
- [MediaImport.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MediaImport.kt) 在附加 Wi-Fi 链路发送 `requestCapture` 后，若 Airship 队列变空或短暂静默时仍有镜片轨未到达，会在同一会话内显式发起 `requestAsset` 补拉。蓝牙补传时也会逐项请求已标为送达的所需资产。
- [Assembly.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Assembly.kt) 在双视频到齐后，经 [DisplayOverlay.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/DisplayOverlay.kt) 与 [FinishVideo.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/FinishVideo.kt) 核对主辅角色，先对外景视频做防抖或横屏裁切，再由 GPU 按时间戳同步叠加镜片轨，保留 `608→600` 边裁切与稀疏可变帧率末帧保持。同时在本地原件目录保留 `original.mp4` 与 `display.mp4`。若合成失败，仍回落保存外景视频而不丢片。

镜片面板保持正方形，边长为成片短边的 54%，水平居中，中心位于距顶部 52% 画面高度处。亮屏时，圆角面板的黑底按 44% 不透明度叠加，透出 56% 外景。文字和图标单独叠加亮度，三个颜色通道按同一比例保留外景，避免彩色图标在亮背景上泛白。搜索栏和滚动渐变连续过渡。顶点着色器在有效画面内交错采样以估计整帧亮度。首帧到达前、全黑或只有微弱底光时只显示外景。相册里已合成的视频沿用原来的效果，需用保留的双轨重新合成才能更新。

用 `node --test core/media/src/test/test_display_overlay.mjs` 运行[合成回归测试](../../core/media/src/test/test_display_overlay.mjs)（可用 `PLAYWRIGHT_CORE` 和 `CHROMIUM_PATH` 指定本机依赖）。测试两种轨宽下的暗色渐变、面板内外透明度、单点重影和填充裁切。真机复测时，分别对着亮屏和暗处滚动应用列表，暂停检查搜索栏、第一排图标和文字边缘，确认没有露底、异常色块或重影。

## 4. `svc20` Airship 收尾

[Airship.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/Airship.kt) 中的 `AirshipReceiver` 在文件接收完成或拒收资产时都必须向对应通道返回 `MT_DROP`（消息类型 `7`），携带对应文件标识。漏发可能阻塞后续资产。用连续两项传输验证，分别覆盖首项收完、首项拒收后第二项仍能开始。
