# Jarvis 系统架构

> **本文维护规则（Agent）**　系统分工、兼容条件或场景实现变化时，对照相关模块源码和集成测试更新相关路径及差距。接口字段与排障细节链接到分册。只有可复现的证据才能关闭对应差距。目标变更以[产品规格](SPEC.md)为准，文档分工见[项目总纲](../AGENTS.md)。

## 系统边界

下图按[项目术语](SPEC.md#项目术语)展示设备、Jarvis App 和 Jarvis Connector 如何配合。眼镜通过 Android 手机接入主机，小爱音箱也可直接连接主机网关，两个入口共用同一个 Codex 主对话。眼镜工具的能力边界见 [MCP 工具契约](MCP.md)，实际注册范围见[源码与目标的差异](MCP.md#源码与目标的差异)。

```mermaid
flowchart LR
    G["设备 · 眼镜<br/>佩戴者的输入和输出"]
    P["Jarvis App · Android 手机<br/>设备连接、媒体、历史和设置"]
    H["Jarvis Connector · Linux 或 Mac<br/>交互转发和记录关联"]
    C["Codex 主对话<br/>理解、授权与电脑任务执行"]
    G <-->|蓝牙及按需 Wi-Fi| P
    P <-->|同一主机的桥接连接| H
    S["小爱音箱"] <-->|问题文字、分句回答| J["Mac 的 JavaScript 网关"]
    S -->|原有家控链路| N["小爱原生服务"]
    J <-->|本机进程管道| H
    H <-->|输入与上下文、追问、任务要求和结果| C
    C <-->|设备调用与回执| M["jarvis_glasses<br/>设备 MCP"]
    M <--> H
```

| 边界 | 负责 | 实现入口 |
| --- | --- | --- |
| 眼镜与 Jarvis App | 接管唤醒、收音、镜片显示、眼镜播放、设备设置和媒体导入。区分蓝牙连接、佩戴状态、输入就绪和实际音频输出设备。 | [SDK 索引](sdk/README.md)、[JarvisBridge](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) |
| Jarvis App 与 Jarvis Connector | 关联轮次、传输与补交，区分采集完成、请求送达和结果返回。手机保留设备与历史界面，不能成为第二个 Codex 入口。 | [Android 界面](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisUi.kt)、[jarvisd](../server/jarvis/jarvisd.py) |
| 小爱音箱与 Jarvis Connector | 音箱旁读最终识别结果，按本地规则及同轮设备指令筛选待转交的问题。JavaScript 只转接问答，音箱逐句播报。家控沿用小爱原有服务，不经主机。 | [音箱程序](../server/xiaoai/device/)、[网关](../server/xiaoai/gateway.mjs)、[主对话转接](../server/jarvis/xiaoai_gateway.py) |
| Jarvis Connector 与 Codex | 绑定主对话，传入眼镜原声或音箱识别文字和对应的设备上下文，传递工具请求、询问与回应，按需提供媒体。Codex 内部的会话组织、权限判定和 Agent 调度均由 Codex 管理。 | [Codex 会话适配](../server/jarvis/codex_hub.py)、[工具注册](../server/jarvis/register_mcp.py) |

[Mac 命令](../server/jarvis/jarvis.sh)和 [Linux 命令](../server/jarvis/linux_cli.py)共用[运行环境安装程序](../server/jarvis/runtime_setup.py)。安装、启动和更新会检查 Python 3.12、锁定的依赖、Codex CLI 和配套执行器。[启动检查](../server/jarvis/mcp_check.py)在隔离目录执行一次 `functions.exec`，上线后通过绑定的主对话核对工具并调用 `glasses_status`，分别报告 MCP 调用和手机响应。离线更新保持离线，详见[安装与验收](../server/jarvis/README.md#运行条件)。

## 交互如何衔接

### 从开口到继续听

眼镜端产生唤醒事件。手机根据前台页面和可恢复的熄屏状态同步眼镜原生唤醒音，收到真实声音后才提示就绪，保留佩戴者开口时的输入。传输分段可以取决于设备和网络，不能据此决定用户已经说完。Jarvis Connector 把语音交给 Codex，留档转写不阻塞回答。

Codex 需要知道这是一轮眼镜语音交互，包括当前设备状态、先前输出进度、插话和待答问题。它应能选择继续听、暂不回答或给出回答。Jarvis 负责采集和传回下一段输入，避免用关键词表或本地对话策略代替判断。现有接口与缺口见[桥接手册](sdk/07-jarvisd-bridge-and-mcp-api.md)。

手机在判停后冻结整段 PCM，由 [OwnerVoice](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/OwnerVoice.kt) 完成[人声检测与可选的声纹验证](sdk/03-voice-wake-and-audio.md#本人声纹)。用户明确选择仅检测人声后不再加载说话人模型，其他配对保持各自的设置。检查通过后才进入思考、上传或离线排队。此前已验证三句录入。删除本机声纹后，佩戴者确认仅检测人声时首问和追问均正常，手机记录到 442 毫秒人声通过。启用声纹后，手机按语音时长综合判断，并检查相邻窗口和长段两端是否换人。置信不足的长句可以在镜片上单击确认，未确认不提交。新模板要通过第四句独立试读。手机离线测试中，81 条同音色长句（人声至少 1.2 秒）有 57 条自动通过、24 条需确认。8 条短答中 5 条被拒。45 条非本人样本全部拒绝，126 条混合输入中 80 条被拒、46 条待确认。样本以合成语音为主，另含公开测试录音，不能推算实际误识率。旁人拒识、锁屏、退出、重录、短答、多人交替和重叠语音需要佩戴实测。硬件唤醒先于本机验证，仍可能点亮页面并出现收音提示。

### 语音、显示和拍摄

语音是主对话的基本输入和输出。显示和拍摄由设备能力决定。眼镜通过前台全屏应用收音和追问。自然熄屏后，[唤醒词可恢复原页](sdk/05-display-hud-and-virtual-band.md#镜片休眠恢复)，原页确认绘制后才启动问答。页面生命周期不控制 Codex 会话或任务。镜片和摄像头路径适用于 Display。[手机本地图片](sdk/04-camera-and-media-pipeline.md)通过单独的 Android 图片读取授权和两项只读工具按需访问，不使用眼镜导入历史查找手机图片。[手机共享文件](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/PhoneFiles.kt)使用独立的可选系统管理权限，按连接发放只读编号，桥接使用独立临时目录按需接收，未提供远程写文件工具。[小爱音箱](../server/xiaoai/README.md)单独验收识别事件和设备播报。

- **[同一份回答](sdk/07-jarvisd-bridge-and-mcp-api.md#agent-内容展示协议-v1)**　Mac 协商手机能力并关联本轮附件。手机统一解析回答，生成可交互的历史卡片、带原文位置的镜片页及其纯文字版本。全屏网页只接收当前页。
- **未打开全屏页面**　暂停唤醒、追问和投图，不启动提词器或系统简报。现有固件能上报唤醒事件，[自动打开全屏网页的真机测试](sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)未通过。采集和调取媒体走[相机与媒体路径](sdk/04-camera-and-media-pipeline.md)。
- **[全屏对话试用](../app/src/webProbe/README.md#真实对话试用)**　用户手动打开「Jarvis」后，[页面](../app/src/main/assets/live/live.js)呈现手机现有的语音轮次、回答正文、翻页进度和图片。[手机](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/LiveLens.kt)只保留当前视图，退出或失去心跳后等待页面重新连接。网页不能新建对话、授权操作或直接访问 Mac。已配置的入口随普通构建保留，[联网验证](sdk/07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)随手机与 Mac 连接自动就绪。
- **对照实验**　「Jarvis Lab」保留测试图文、网页蓝牙与中继实验。独立托管实验的临时服务只提供校准内容，和全屏对话的配对内通道分开。
- **验证边界**　先在真机核对网页能否收发消息、输入是否可用、切出后能否重新进入。再单独验证手机锁屏、回答播报、连续追问及相机导入期间的页面行为。退出全屏应用后应保持安静，重新打开且连接就绪后才能再次唤醒。网页回执、镜片录屏和佩戴者看到的画面分别记录。

### 语音与现场信息

[开口时的上下文](SPEC.md#开口时的上下文)有两个时间点。手机在用户开口时保留当时的页面、播报位置和交互状态，再更新收音提示。原声提交时带上实际起止时间和时区，断线补交沿用原记录。Codex 随后按需查询的是设备当前状态，不能用查询时的页面代替先前所指的内容。现有字段与缺口见[语音上下文](sdk/07-jarvisd-bridge-and-mcp-api.md#语音上下文)。

### 长任务仍在执行时

普通问题、对具体询问的答复、正在执行时的补充要求都进入同一主对话。桥接负责把输入送到正确的对话和轮次，Codex 判断这是改口、补充、查进度还是停止任务。旧询问的迟到答复不能变成新命令。Jarvis 不维护第二份任务状态，也不按关键词终止电脑进程。

[会话适配](../server/jarvis/codex_hub.py)把新到的前台语音追加到正在执行的语音轮次，核对回执后再切换回答的接收方。[针对询问的回话](../server/jarvis/voice_questions.py)另按问题标识匹配。两条路径的适用条件见[长任务期间的输入](sdk/07-jarvisd-bridge-and-mcp-api.md#长任务期间的输入)。

### 停止输出的情形

| 触发 | 设备侧应立即做什么 | 主对话如何衔接 |
| --- | --- | --- |
| 收音时返回 | 关闭麦克风，丢弃本段。 | 取消本段录音，不替用户回答询问。 |
| 思考时返回 | 退出等待，不再呈现本轮后续内容。 | 当前沿用停止呈现，电脑任务可以继续。 |
| 只要求停止朗读 | 停止播报，保留阅读和后续交互。 | 不撤销任务。 |
| Codex 判断用户已结束交谈 | 停止本轮播报和自动续听，收起本轮镜片文稿并回到待机。 | 保留主对话、历史和后台任务。下次唤醒继续使用原有追问偏好。 |
| 佩戴者开口 | 停止旧播报，保留插话开头和后续音频。 | 将完整输入和打断时的上下文交给 Codex。 |
| 佩戴者手动翻页 | 停止播报和自动跟页，保留所选页，后续内容不抢占。 | 继续接收并留存回答，不把翻页当作取消任务。 |
| 摘下或断开眼镜 | 停止面向佩戴者的 Codex 交互，禁止改用手机外放或在重连后续播旧回答。 | 区分已送达的任务与未送达的问题，设备重连不触发旧内容重放。 |

用户明确要求停止电脑任务时，还需由 Codex 识别目标、按其原生能力处理并返回实际结果。上表中的设备事件都不能证明任务已停止。

仅手机到 Mac 的网络中断时，保留待送达输入，恢复后沿用原标识补交。断网期间不在本地理解或执行用户意图。若佩戴状态也发生变化，补交与播放分别判断，重连不能替代用户确认。

### 设备调用、确认与留档

- Codex 通过 MCP 选择续听、询问、结束交谈、读取状态、获取媒体或展示结果。桥接层提供设备能力和当前状态，传递必要参数和真实回执。系统权限、Codex 授权与设备执行结果分别核对。Codex 发问时，用户的语音应与原问题关联，不能由桥接层构造同意或擅自重试有副作用的操作。
- 手动拍摄先保存在本地。Codex 选择要读取或拍摄的资产后，按请求传送，并将媒体与对应语音、处理结果和回答关联。照片或视频的导入事件本身不应触发服务器上传。
- 留存原始输入、输出及处理结果需要可回查的关联。临时缓存、手机当前加载的历史条数、模型当前能看到的上下文是三个不同范围。历史回看不应新建 Codex 轮次。存储方案须满足 [06–08](SPEC.md#媒体与留存)，不涉及个人记忆或数据管理产品。

### 手机页面与返回

[手机导航](../app/src/main/kotlin/com/parallelarc/jarvis/JarvisNav.kt)只在确认返回后切页，拖动期间不加载上一页。[弹窗](../app/src/main/kotlin/com/parallelarc/jarvis/settings/Kit.kt)、编辑器、图库多选和历史搜索优先处理返回。已离开的页面不能再触发返回，主界面根页交给系统处理。导航层保留对话搜索和各标签页的列表位置。[媒体浏览](sdk/04-camera-and-media-pipeline.md#手机图库)按媒体标识隔离预览与编辑。

按[手机交互验收](SPEC.md#手机交互验收)在真机复查系统权限、侧滑、后台播放和录入中断。

## 补齐能力的建议顺序

以下顺序依据用户影响和实现依赖，验收目标见 [SPEC](SPEC.md)。优先级用于安排工程工作，不代表已经交付。

| 优先级 | 要补齐的能力 | 对应场景 |
| --- | --- | --- |
| P0 | 实测长任务中途追加、改口与停止，核对原声时间、翻页指代、提问选项、原生审批限制和执行回执。 | 02–05、09–11、13 |
| P1 | 对照 [MCP 契约](MCP.md)验收升级后的可见工具、状态、媒体筛选和结果图上镜。 | 03、07–09、12、14、15 |
| P2 | 用新录和历史视频核对原件、音轨与实际分析。复测长任务跨断线、重戴和多次澄清。 | 06–08、10、11、13 |

## 当前实现与差距

以下按源码可见行为整理。每行对应 [SPEC](SPEC.md) 的验收场景，未提供真机结果的条目不能视为已通过。

| 场景 | 已有依据 | 仍需核对或修正 |
| --- | --- | --- |
| 01 | [唤醒流程](sdk/03-voice-wake-and-audio.md)支持自定义录入、硬件接管和眼镜收音。[设置同步](sdk/06-settings-and-mobileconfig.md#13-受保护的设置)保持 Muse 和可选后台采集关闭。打开眼镜全屏应用时，手机在[高带宽请求](sdk/01-transport-and-airshield.md#主路径)未指定传输类型且页面及时就绪的情况下沿用蓝牙，避免为网页单独建立 Wi-Fi Direct。手机合并短时间重复唤醒，镜片页面在唤醒时尝试通过 Web Audio 播放一次短音。手机在首帧后和进入思考时分别播放上扬、下行提示音。首问与追问另用独立的本地 Silero 检测器，在首次检测到人声时轻响一次。 | 接管期间原生音频可能被忽略。验证固件实际发声、退出后静默、锁屏连说的首字、镜腿入口，以及蓝牙刚启动和同时收音时各提示音的听感、延迟与回声。 |
| 02 | 手机按音量、静音和时长分段。Codex 可通过[续听工具](../server/jarvis/device_mcp/glasses/voice.py)请求下一段。 | 核对人声起止估计、时区和开口前的页面。验证停顿或改口后 Codex 能否继续听并结合多段输入作答。 |
| 03 | [手机播报](sdk/03-voice-wake-and-audio.md#合成播放与翻页)按播放进度收尾。[手动翻页](sdk/05-display-hud-and-virtual-band.md#手动阅读)停止本轮播报和自动跟页，保留页面，Mac 继续接收和记录回答。 | 代码块仍可能被替换。不看屏幕时需核对首尾和迟到分句，另验开口前页面和播报位置。复测[新文稿与无页翻页](sdk/05-display-hud-and-virtual-band.md#文稿与翻页的已知差距)。 |
| 04 | [全屏对话](sdk/05-display-hud-and-virtual-band.md#手动阅读)支持返回打断收音或等待、点按停读。[播报中插话](sdk/03-voice-wake-and-audio.md#播报中插话与播完追问)锁定关闭以保证播报稳定，播完后连续追问锁定开启，均不暴露开关。 | 镜腿按键映射待实测，需佩戴核对切换应用时的行为。 |
| 05 | 开启连续追问时，普通追问与 Codex 请求续听使用不同的等待时间。问题回话通过专用录音标识关联。Codex 可[主动结束本次交谈](sdk/07-jarvisd-bridge-and-mcp-api.md#结束本次眼镜交谈)。 | 核对只听声音能否理解选项、重新开麦空窗、无人接话时的文稿保留、真实告别与引用的区别，以及下次唤醒。 |
| 06 | [录音留档](../server/jarvis/voice_archive.py)按轮次保存原声、成功的转写和回答。[手机历史](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisChatScreen.kt)按轮展示真实时间、关联图片与视频信息。可按[关键词和类型](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/HistorySearch.kt)筛选，点开结果回到原文。图片只按附图记录筛选，工具调用不等同已收到照片。[原声回听](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/HistoryPlayback.kt)支持暂停、定位和倍速。离开页面后停止播放，本次使用中可手动继续最近一段。 | 转写依赖识别环境。手机只缓存已同步的历史和已下载的录音。需验证多次追问与媒体的归属。 |
| 07 | [媒体路径](sdk/04-camera-and-media-pipeline.md)按请求列出资产、读取照片。Display recording 在眼镜录制，手机单独跟踪录屏状态，导入后合成双视频轨。取消快门推图、关键词选图和按时间自动附图。 | 更换固件后需复测[录屏前的本地语音提示](sdk/03-voice-wake-and-audio.md#眼镜系统语音提示)。连拍、较早资产、Display recording 真机合成效果、导入失败和跨设备版本组合待测。旧手机仍可能发送预览。 |
| 08 | [设备工具](../server/jarvis/device_mcp/glasses/camera.py)按需取回识图 JPEG、照片原件或完整视频。新手机和 Mac 用[独立 HTTP 连接](sdk/07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)传送媒体，语音与设备控制沿用 WebSocket。 | 弱网并发收音、播放和原件传送仍需真机核对。两条连接共享实际网络带宽。 |
| 09 | [主对话](../server/jarvis/codex_hub.py)接收原声，回传回答和部分工具活动。 | 用真实可读报告和不可读报告分别验证结论、依据、继续追问和无意外写入。核对[工具迁移差异](MCP.md#源码与目标的差异)，设备端无需提供电脑任务工具。 |
| 10 | [眼镜提问](sdk/07-jarvisd-bridge-and-mcp-api.md#codex-询问与执行)可展示有序选项和说明，将原声或[全屏选择](sdk/05-display-hud-and-virtual-band.md#手动阅读)送回原轮次。部分原生请求仍被拒绝或返回空答案。 | 已用三选一测试卡在眼镜上验证滑动切换和单击确认，真实提问的回传仍待实测。原生审批未打通，需区分回复与实际执行。用模拟操作验证自由回答、同意、改口、拒绝、无答复、迟到与结果未知。 |
| 11 | [执行中追加原声](#长任务仍在执行时)已有模拟验证。[停止呈现](../server/jarvis/jarvisd.py)保留主对话任务。 | 在原轮次结束前验证追加要求确已送达。分别验证停止播报、结束交谈、真正停止目标任务及重戴后主动查询进度。不能以眼镜静音或桥接收到文件作为成功依据。 |
| 12 | 手机对话页可搜索近期提问、回答、视频说明和操作，查看同步状态、复制或回听。用户可确认清空上下文。桥接锁定当前主对话，核对空闲状态和新对话无历史后原子替换绑定。旧对话编号和当时的轮次数只用于历史回看。手机同步切换后清除上一轮镜片页、播报进度和追问状态。阅读、结果和原文各自保留滚动位置。主界面保留眼镜状态、Jarvis 连接状态卡、待导入与近期媒体及图库，移除「实时画面」与手机端镜片翻页条。主界面状态卡和「我的」均打开精简后的[Mac 连接](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisUi.kt)。[设备条件](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/GlassesInteraction.kt)检查连接、摘下及镜腿合拢。[「我的」页面](../app/src/main/kotlin/com/parallelarc/jarvis/settings/SettingsScreen.kt)移除搜索框、快捷磁贴、独立提词器、「Jarvis 语音助手」多开关页和全部原生固件分类，只保留 Mac 连接、思考强度（控制 Codex 推理深度并实时同步到 Mac）、唤醒词、眼镜、Wi-Fi 网络（带屏设备）、手机权限、配对备份与恢复、[语言](../app/src/main/kotlin/com/parallelarc/jarvis/settings/AppLanguage.kt)、诊断与日志和关于。[应用语言](../app/src/main/kotlin/com/parallelarc/jarvis/AppLanguage.kt)提供三项选择，[镜片](sdk/05-display-hud-and-virtual-band.md#界面语言)通过当前连接跟随手机。[重连提示](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/LinkNotice.kt)分别记录主机失联和前台镜片页面意外中断，按持续时间升级提示。旧导航栈恢复时跳过已退役页面。[设置入口](sdk/06-settings-and-mobileconfig.md#设置入口)与[默认配置锁定](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt)强制收敛核心体验与升级偏好。[眼镜页](../app/src/main/kotlin/com/parallelarc/jarvis/settings/GlassesPage.kt)保留只读设备资料、重命名、连接状态与配对操作。旧版[独立助手界面](../app/src/debug/kotlin/com/parallelarc/jarvis/metaai/MetaAiScreen.kt)仅随调试版构建。正式版「诊断与日志」保留设备排障入口。3D 舞台仅在「我的」展示，[渲染器](../app/src/main/kotlin/com/parallelarc/jarvis/stage/Stage.kt)随模型视图释放。 | 佩戴状态未知时仍允许已连接的眼镜。实测状态上报、设备切换以及断开后的历史和设置。验证切换语言时保持对话、选项和页码，以及重开应用后恢复语言。核对冷启动和离开「我的」后首页的渲染负载。 |
| 13 | [手机桥接](sdk/07-jarvisd-bridge-and-mcp-api.md#连接就绪与熄屏)在中继短时延迟时保留原连接，断线后重试上次主机并核对其他候选。Mac 发送新连接的欢迎消息无需等旧连接关闭。[手机待发队列](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/VoiceOutbox.kt)保留已编码的输入。Mac 按文件去重，过期轮次补交不接管新一轮。 | [文件接收与执行](sdk/07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)之间仍有异常退出窗口。补交沿用原时间和当时页面，核对换网、音频路由丢失及重戴不续播。 |
| 14 | [音箱入口](../server/xiaoai/README.md)已实测最终识别文字进入同一主对话，音箱能够播放 Codex 回答；设备侧分流与原生抢答抑制的适用条件见[分流与播报](../server/xiaoai/ROUTING.md)。[眼镜配对](sdk/06-settings-and-mobileconfig.md#眼镜配对与恢复)分为首次机主授权和加密备份恢复。初次授权依赖 Meta 应用配置。[手机桥接](sdk/07-jarvisd-bridge-and-mcp-api.md#连接就绪与熄屏)断开后默认通过 [Tailscale 设备路由](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/TailnetDiscovery.kt)查找在线 Mac，收到地址匹配的就绪消息后才连接和补交该机的录音。[Linux 桥接](../server/jarvis/linux_bridge.py)通过已核验的 Tailscale 手机连接下发 IPv6 地址、证书和手机专用令牌。[Android 优先 IPv6 直连](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/Ipv6Route.kt)，通过[独立的 HTTPS 和 WSS 入口](../server/jarvis/ipv6_listener.py)访问同一主对话。自动模式下失败时只回退已配对的 Tailscale 主机，空闲且 IPv6 可达后切回。仅 IPv6 模式下禁用隧道发现和手动备选地址，状态、媒体和语音请求只沿用已确认的直连。手动配置的 Mac 保留原有选项。[当前 Mac](sdk/07-jarvisd-bridge-and-mcp-api.md#1-鉴权与网络接入点)的名称取自已确认连接的欢迎消息，地址取自实际连接。断开时一并清除。[高级网络设置](../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/NetworkSettings.kt)保留直连配置，清理格式无效和重复自动发现的旧地址及其凭据。[安装脚本](../install.sh)按平台准备环境并注册管理命令。Mac 上的[维护命令](../server/jarvis/maintenance.py)预先验证代码与依赖。[更新流程](../server/jarvis/README.md#更新与卸载)只在原进程仍在线且任务空闲时重启，核对新进程实际加载的提交，卸载时区分程序和数据。[终端界面](../server/jarvis/terminal.py)按终端能力显示交互菜单或逐行提示。[服务管理](../server/jarvis/manage.py)首次启动自动登记。`jarvis status` 通过[只读健康检查](sdk/07-jarvisd-bridge-and-mcp-api.md#34-重传与留存)列出同一账号下可确认在线的 Mac。[自动接管](../server/jarvis/handoff.py)在同一 Tailscale 账号的可达本人 Mac 间确认旧机已停止接收指令，随后启动端报告结果和手机地址。[主机登记](../server/jarvis/hosts.py)保留本机身份、上线期限和已有 SSH 登记。[主对话绑定](../server/jarvis/codex_hub.py)只保存在本机，[备份](../server/jarvis/migration.py)只转移语音偏好和媒体归档。 | 已在手机保留原配置的情况下验证自动连接另一台在线 Mac。小爱音箱仍需核对自定义场景、跨入口追问和固件差异。已在东京主机和配对手机上通过 IPv6 直连验证相册分页与指定照片读取，网络回退仍需真机验证。仍需在具备授权配置的独立测试设备上验证首次配对及重连。另需双机验证 Tailscale 在线接管和手机连续跟随、已有 SSH 登记、切回各自的主对话、断网交接、登录后保持下线和本机历史回听。核对统一设备查询能否区分状态未知、能力不可用和数据过期。 |
| 15 | [全屏对话](sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)由用户打开，已实测追问、长答跟页、手动停播和快门拍照后恢复阅读。锁屏拔线时已验证双向通信。图文仅在应用内呈现。已核对退出后不响应唤醒，重新打开后恢复收音。[首次配置](../app/src/main/kotlin/com/parallelarc/jarvis/setup/Onboarding.kt)跳过实体手环，虚拟手环继续参与内部控制，手动调试入口只在调试版显示。 | 手机与 Mac 仍可能断开。需在佩戴时核对富文本、图注、卡片与图表的可读性，以及全屏连续换图、返回文字、以及录像和高清导入期间的页面恢复。 |

## 现有传输约束

日常语音路径中，手机与 Mac 之间的上行和下行均不得传输实时 PCM。上行传信令和整段语音文件，下行传文本分句。此约束用于减少移动网络抖动对连续播放和收音的影响，不限制眼镜与手机的本地采集与播放。

回答播报使用[手机端固定音色](sdk/03-voice-wake-and-audio.md#合成播放与翻页)，经蓝牙媒体输出到眼镜。内置模型的手机端锁定使用 NeuTTS 的 Mei 离线合成，不再开放音色切换或试听。未内置模型的开发构建回落到小爱语音引擎。合成失败时，Jarvis 不调用其他引擎，也不请求 Mac 代为合成。取得新的回答仍需连接 Codex。

输入与合成的兼容能力按方向独立判断。缺少对应能力的旧桥仍可能使用 Mac 识别或合成。网络故障不能触发切换到实时 PCM。兼容分支、已有实验模式和历史工具不构成新功能承诺。具体字段见[桥接手册](sdk/07-jarvisd-bridge-and-mcp-api.md)，运行条件见[服务手册](../server/jarvis/README.md)。
