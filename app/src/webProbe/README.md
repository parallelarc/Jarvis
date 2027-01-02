# 镜片全屏对话与校准实验

> **本文维护规则（Agent）**　分别维护真实对话与校准实验的构建、复现、证据和清理步骤。真实对话变更须核对[页面服务](../main/kotlin/com/parallelarc/jarvis/connection/LensServer.kt)和[前端](../main/assets/live/live.js)。变更时核对[实验接收器](kotlin/com/parallelarc/jarvis/connection/WebProbeReceiver.kt)、[手机状态](shared/com/parallelarc/jarvis/connection/WebLab.kt)、[转发服务](serve.py)、[测试页面](assets/lens.html)和实际构建产物。真机边界按设备反馈修订，产品验收见[场景 15](../../../docs/SPEC.md#设备与连接)。不记录个别设备、会话地址或运行日志。

## 真实对话试用

手动打开眼镜应用列表中的「Jarvis」，等蓝色光环和待机提示出现，照常说唤醒词。按[手动阅读与打断](../../../docs/sdk/05-display-hud-and-virtual-band.md#手动阅读)分别试收音时返回、思考时返回和朗读时单击或双击停读。停读后可单击前进、左右滑动翻页。开启连续追问，让 Jarvis 用三个选项提问。等问题读完，左右滑动核对高亮和编号，单击核对回答，再试直接说话及返回取消。网页没有独立的收音、发言或授权按钮。待机时若退出只出现 Resume 菜单，连续返回两次并核对手机 `live=false`。退出后说唤醒词，核对没有收音、播报或系统提词器。另做[熄屏恢复对照](../../../docs/sdk/05-display-hud-and-virtual-band.md#镜片休眠恢复)，留在 Jarvis 待机页，镜片自然熄屏一段时间后说一次唤醒词，等就绪音再提问。再次使用时手动打开即可。日常对话、追问和播报仍由 Jarvis App 与 Jarvis Connector 配合处理。

- 只测滑动和单击时，在待机光环页执行 `web_probe live-choice`。固定三选一卡片不收音，滑动切换、单击显示结果，返回或测试卡显示满一分钟未确认时退出。`live-status` 中的 `choice` 只记录测试状态或从一开始的选项编号。真实提问的原声、选项回传与主对话接收情况另行验证。
- 首次登记、导入凭据和读取验收计数使用同签名 `-PwebProbe=true` 的 Release 包。已登记的页面、配对连接服务和联网验证也随普通构建安装，普通包不包含诊断接收器。入口的 HTTPS 兼容凭据单独导入，不进仓库和 APK。安装前先保存原包、开发者开关和应用列表状态。
- [PairedLens](../main/kotlin/com/parallelarc/jarvis/connection/PairedLens.kt) 只在已配对的眼镜代理内接收指定虚拟目的地址和端口。由手机在本机终止 TLS，HTTP 引擎仅在回环运行，限本次代理连接、固定来源和随机路径。眼镜浏览器需能解析该虚拟地址。公开的开发证书仅用于浏览器 HTTPS 兼容，不能认证设备，不得将该服务绑定到局域网或用公网转发。独立网页实验不提供真实内容。
- 按[真机准备](#真机准备)安装工具包并定义 `web_probe`，随后执行 `live-prepare`。将与虚拟主机匹配、含完整证书链和单一密钥的空密码 PKCS12 开发证书暂存到手机应用外部文件目录的 `lens.p12`。执行 `live-add` 导入，清理暂存件。等眼镜完成设置写入后 `read` 回读并检查 `live-status` 的 `entry`、`dev`、`installed`。凭据到期前重新导入可保持同一入口。安装过程只添加自己的应用项，不替换其他应用。
- `live-status` 的 `tcp`、`loads`、`opens` 分别反映代理连接、HTML 请求、前台 WSS 就绪。`seen` 只显示最后一次绘制的状态、页码和修订号，不记录正文。实际效果按[显示验收](../../../docs/sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)核对。运行 `-PwebProbe=true :app:testDebugUnitTest` 时可指定环境变量 `JARVIS_LENS_TEST_STORE` 指向上述本机文件，额外测试 TLS、页面、来源校验、WSS 升级和缺帧恢复。也可使用主机名匹配的独立测试证书，测试客户端仅在本次测试中信任该证书，不能据此判断眼镜系统是否信任它。
- 如需移除，先退出网页，再 `live-remove`，等写入完成后 `read` 及 `live-status` 回读。按使用前的开发者设置和其他应用需要决定是否还原开关。校准入口的 `remove`、`restore` 操作不负责真实对话入口。

### 测量佩戴时的可见范围

在已登记的「Jarvis」入口运行，不需要另外添加应用。按[真机准备](#真机准备)安装工具包并定义 `web_probe`。保持待机，若是覆盖安装，先刷新或重开网页。命令只向已配对的眼镜发送[固定图案](shared/com/parallelarc/jarvis/connection/LensCalibration.kt)，不需要拍摄或说话。收到 `busy` 时等当前交互结束。

1. 执行 `web_probe live-calibrate --es pattern ruler`，核对 `live-status` 的 `seen=calibrate-…`。自然佩戴，记录四边中点和四角最外侧能看全方框的数字。零号框贴边，刻度从外向内每格 32 像素。
2. 若有裁切，用 `web_probe live-calibrate --es pattern fine --es margins 0,0,0,0` 细测四边。参数按左、上、右、下给出各方向起点，取上一步完整刻度的前一格所对应的像素数，最小取零。阶梯框每格向内 4 像素。四角另用完整边框检查。
3. 用 `web_probe live-calibrate --es pattern frame --es margins 0,0,0,0` 检查候选边距。确认连续外框、四角数字、顶部标题和底部页码，区分几何边界和日常文字所需留白。
4. 用 `web_probe live-calibrate --es pattern home` 和 `web_probe live-calibrate --es pattern read` 分别给待机和七行阅读页叠加外框与内侧虚线，核对 `seen=guide-home-…`、`seen=guide-read-…`。检查页眉、正文首尾和底栏，若只有网页被放大，按[视窗排查](../../../docs/sdk/08-pitfalls-and-troubleshooting.md)定位。
5. 执行 `web_probe live-calibrate --es pattern off`，核对回到待机。再单独验收[对话界面](../../../docs/sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)。校准期间仍可正常唤醒，工具不持久化校准值。

## 校准实验

佩戴者自己打开 Jarvis Lab 后，手机能否持续更新同一页的图文，并收到网页的绘制回执和翻页操作。未登录 Meta 的眼镜已能手动打开全屏校准页。手机独立托管和中继模式均已收到真机图文、翻页及重连回执。网页蓝牙扫描消息在模拟接口通过，真机上曾被浏览器拒绝，尚无扫描消息到达手机的证据。

- 手机保存青色圆形、黄色三角形和绿色方形三张测试卡的当前位置。网页只显示当前图文。退出、断线后重新打开时，由手机重发当前页。中继不保存或补发历史。
- 不启动系统应用、不模拟网页导航、不读取对话和媒体、不增加 MCP。仅下述联网验证实验会复用已有的手机与 Mac 桥接。普通安装包没有实验入口。语音、文稿、全屏图片和拍摄仍按日常路径工作。
- 使用者需自行打开、离开应用。实验只接收网页内的方向键和确认键。镜腿或手势是否会产生这些浏览器事件必须实测。

## 通信模式与独立检查

- **本地模式**　使用 `--local`。HTTPS 只加载静态页面，服务不注册消息路径，页面策略禁用网络连接。网页通过 [Web Bluetooth 扫描消息](../../../docs/sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用) 与手机通信。需要浏览器支持扫描，用户授权且眼镜报告包含该网页来源。授权范围是整个来源。使用独占并受控的地址，临时来源在释放前先撤销许可并回读。登记本地实验页期间，手机会拦截所有网页扫描入口，只有当前页面的实验消息能得到测试数据。此时其他网页的蓝牙扫描和工具请求不可用。未获授权时停止，不自动写入许可、扩大范围或切换中继。
- **中继对照**　不加 `--local`。手机和网页分别连接同一服务的 WebSocket，适合量化跨网往返耗时。翻页等待期间保留原图，超时后只请求当前状态，不重复发送操作。

### 手机独立托管与断线复测

这是用独立测试进程做的真机对照。校准入口不使用内置网页服务，`web_probe start` 也不会启动它。眼镜手动打开页面，手机提供图文状态，眼镜浏览器渲染。测试内容不经过公网中继，域名解析仍可能需要外网。

1. 在手机上单独提供受信任的 HTTPS 地址，路径与下方注册要求一致，使用 [lens.html](assets/lens.html) 的普通网页路径。限制来源和访问范围，勿用共享开发证书传递真实内容。用实验接收器添加入口并回读，无需网页蓝牙授权。
2. 手机在页面相对路径 `lens` 上接收同源 WSS。参考 [LabCards](shared/com/parallelarc/jarvis/connection/WebLab.kt) 的消息格式，每次建立连接立即发送当前 `state`。只接受当前会话和修订号的 `drawn` 与 `step`，收到 `sync` 时重发当前位置。每次恢复均核对卡片、修订号和视窗尺寸。
3. 保持同页观察多个周期。对齐手机端的代理启动事件、租约变化、WSS 关闭和首个新回执。网页记录可见性、图像节点是否仍在、当前修订号，区分主动离开、隧道重建、明确离线和无响应。分别尝试空闲、心跳、翻页以及退出。参见[镜片网络诊断](../../../docs/sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)。
4. 结束后按清理步骤移除入口，另行停止独立服务并删除临时证书、地址和程序。

### 通过已连接的 Mac 验证联网

「Jarvis」入口自动使用[镜片联网验证](../../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#镜片联网验证)。旧校准入口「Jarvis Lab」仍可单独执行 `web_probe portal` 与 `web_probe stop` 做对照。停止校准不关闭已登记的正式入口。两种模式都不改固件联网开关。

1. 使用[服务手册](../../../server/jarvis/README.md)的脱线启动命令。验证 Mac 健康和手机无线连接，确认 USB 正向、反向转发均为零。安装后用 `web_probe read` 回读，确认 `live-status` 中的 `entry`、`auto`、`capable` 都为真。不能靠执行 `web_probe portal` 代替自动启用验证。
2. 仅在验收时执行 `web_probe live-measure`，再打开页面或刷新。这个命令只开始记录后续连接的统计，不控制转发。检查 `originOk` 和 Mac 的 `[lens-portal] origin`。它们反映站点响应，不能直接代替眼镜的 `ValidationSucceeded` 日志或页面回执。
3. 手机保持 Wi-Fi，拔线并锁屏。每秒一次的网页心跳带回浏览器上次收到的手机应答编号。手机用单调时钟按连接单独累计有效回声，重复或无效编号不计入。计数在本机内存中，避免测试期间轮询唤醒手机。
4. 保持页面约十一分钟。退出并接线后执行 `web_probe live-status`，核对同一连接的 `id`、`echoes`、`maxGapMs`、`lockedMs` 和重新打开次数。`lockedMs` 是该连接在手机熄屏、锁定且未充电时连续收到有效回声的最长时段，超过 3.5 秒的空档、解锁或充电即分段。`best` 保留最长单段，不能累加。对照 Android 使用统计中的 `KEYGUARD_SHOWN`、`KEYGUARD_HIDDEN` 与 `SCREEN_INTERACTIVE`，区分锁屏状态和屏幕点亮。结合实际拔线和 Mac 桥接记录判断。结束时执行 `web_probe live-finish` 清除计数，日常入口继续可用。

## 本机验证

使用下方页面测试核对中英切换。真机在「我的 → 语言」依次选择简体中文、English 和跟随系统。检查当前镜片页面保持页码、选中项和图片，不新增唤醒音或重复提交。旧页面需要重新打开一次。正式对话页面的重连测试分别模拟手机到主机断线和镜片到手机断线，验证中断 1.8 秒与 12 秒时的两级提示、恢复后提示消失和无操作重放。详见[界面语言](../../../docs/sdk/05-display-hud-and-virtual-band.md#界面语言)。

在仓库根目录按[手机构建说明](../../../README.md#android-构建与部署)设置 JDK 和 Android SDK，Python 使用已安装 aiohttp 的环境。下列命令不连接设备。普通构建含镜片 Web App。添加实验开关的 Debug 单测还会编译校准实验的共享逻辑及测试。

```sh
node --test app/src/webProbe/test_lens.mjs
# 真实页面的离线浏览器回归。可通过 PLAYWRIGHT_CORE 和 CHROMIUM_PATH 指定本机依赖。
node --test app/src/webProbe/test_live_lens.mjs
python3 -B -m unittest discover -s app/src/webProbe
./gradlew --project-cache-dir .gradle/web-probe -PwebProbe=true \
  :app:testDebugUnitTest --tests '*.LabCardsTest' --tests '*.LocalCardsTest' --tests '*.LabPageTest' :app:assembleRelease
```

唤醒音验证时先重新打开眼镜应用。手机日志 `JarvisEarcon` 中 `lens audio=web` 表示新页面提供 Web Audio 接口，`missing` 表示缺少接口。只说一次唤醒词。对照 `hardware wake` 与 `coalesced hardware wake`，确认没有重新开麦。核对 `running` 与 `ended`，或 `blocked`、`failed`、`stalled`，另记实际听感。刷新、断线重开、退出时均不应重播。

浏览器用模拟回答检查富文本、图文、字段、折线、正负值柱形和旧版回退。真机升级后重新打开眼镜中的「Jarvis」。当前连接的心跳带上已绘制编号和页面支持的内容版本，手机匹配绘制回执后才报告 `device.lensContentVersion=1`，页面离开后清零。只收到手机的 `device.contentVersion=1` 不能证明眼镜页面已加载。按[内容协议](../../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#agent-内容展示协议-v1)对照同轮历史与佩戴时的实际画面，分别验证翻页、断线重开、图片迟到及恢复文字。

只在本机预览时，先执行 `work=$(mktemp -d)` 在仓库外创建临时目录，再运行 `python3 -B app/src/webProbe/serve.py --endpoint "$work/endpoint"`。在本机浏览器打开文件中的地址，可查看四角、视窗尺寸和等待连接状态。这个地址仅供本机，不能注册到眼镜。完整图文测试需要同时接入手机端逻辑。

## 真机准备

确认眼镜已配对，手机不在对话、录像或导入中。登记入口会尝试开启眼镜开发者模式。记录原开关、应用列表和配对状态，备份已安装的 APK 到仓库外。校准实验还需要未登录 Meta。

需要下列调试命令时，按[手机构建说明](../../../README.md#android-构建与部署)准备签名，执行 `app/deploy.sh --web-probe` 安装工具包。普通构建不包含这些命令。验证结束后按[清理步骤](#清理校准实验)恢复。

在仓库根目录另开终端，读取工具包构建产物的应用标识，再使用 ADB 执行。每次设置写入后等 `ready=true`，发出 `read`，读完再用 `status` 核对。不要仅凭写请求已发送判断成功。命令需要有 DUMP 权限。

```sh
probe_package=$(python3 -c 'import json; print(json.load(open("app/build/web-probe/outputs/apk/release/output-metadata.json"))["applicationId"])')
web_probe() {
    [ -n "$probe_package" ] || return 1
    adb shell am broadcast --receiver-foreground \
        -n "$probe_package/com.parallelarc.jarvis.connection.WebProbeReceiver" --es op "$@"
}
web_probe status
web_probe read
web_probe status
```

真实对话按[入口登记](#真实对话试用)继续，无需启动以下校准服务。仅在实验时添加「Jarvis Lab」。

### 仅供校准页使用的服务

校准页需要手机和眼镜都可访问的受信任私有 HTTPS 地址。中继对照另需转发同源 WebSocket。服务只监听 Mac 回环地址，不创建公网隧道，不更改 jarvisd。将已有转发的回环端口赋给 `port`，将不含路径和结尾斜杠的 HTTPS 来源赋给 `origin`。没有可达地址时只做本机测试。

用 `work=$(mktemp -d)` 新建临时目录，在独立终端中设置同一 `work` 路径后运行以下命令。端点文件须为新文件。不要把随机地址放入日志或仓库。

```sh
python3 -B app/src/webProbe/serve.py --local --port "$port" --origin "$origin" --endpoint "$work/endpoint"
```

确认 `link=READY`、`signedOut=true`、`ready=true`、`saved=false`、`voice=IDLE`，记下原有 `dev` 和 `count`。执行 `web_probe add --es url "$(cat "$work/endpoint")"`。回读确认 `registered=true`、`dev=true`，条目数只增加一项。本地模式需事先核对眼镜的网页蓝牙许可。用[配置回读](../../../docs/sdk/06-settings-and-mobileconfig.md)检查 `web_on_hn.webapp_ble_scan_allowed_origins`，保留原列表，手机界面的开关和发送回执都不能单独证明眼镜已生效。未得到用户对这一来源的授权时不写入。执行 `web_probe start`，用 `status` 确认 `mode=local running=true`，再由佩戴者从应用列表打开 Jarvis Lab。此时才会建立本地订阅。若浏览器要求手势，按网页提示用确认键重试。中继对照先等手机 `mode=relay connected=true` 再打开。手机端实验连接最多保持十分钟，停止后可重新启动。

## 独立 HTTP 页面检查

仅用于判断眼镜浏览器是否像简报图片那样，通过 [手机 HTTP 转发器](../main/kotlin/com/parallelarc/jarvis/connection/PhoneHttpRelay.kt)发出结构化请求。此项跳过 HTTPS 托管、网页蓝牙授权和中继服务。用以下命令替代通常的地址注册，其他安装、状态核对和清理步骤相同。

```sh
probe_url=$(python3 -c 'import secrets; print("https://jarvis-lab.invalid/lab/" + secrets.token_hex(12) + "/")')
web_probe add --es url "$probe_url"
# 等待 ready=true 后 read 并核对条目
web_probe start
web_probe status
```

由用户打开页面。只有该保留域名下本轮随机路径的 GET 及其子路径 `ack` 可以命中手机端的[测试页面](shared/com/parallelarc/jarvis/connection/LabPage.kt)。手机只返回测试图形和回执，十分钟后失效。核对 `mode=http` 下的 `loads`、`replies` 和实际画面。请求数为零只表明未命中该处理器，不能推断普通 HTTPS 网页不可用。该页不支持翻页。实机曾出现应用加载失败且 `loads=0`、`replies=0`。本机模拟回执通过不能代替镜片验收。

## 只读链路检查

在添加网页前，确认眼镜连接空闲、手机 Wi-Fi 开启、没有导入或录制。运行 `web_probe check-link` 后查询 `web_probe status`。该操作使用与图库导入相同的连接管理器，将 Wi-Fi 附加到已有会话，读一次设置并等待回执。只有回读成功、读时存在附加链路、结束后主会话对象不变，才会得到 `check=passed`。无其他租约时还应看到 `wifi=false`。检查不触发快门，不验证照片内容或网页权限。

重复检查租约交接时，用 `web_probe check-shared`。实验包在一次真实的附加 Wi-Fi 连接上模拟系统租约加入与到期，再通过同一个导入入口持有连接，跨过空闲回收时间后重新读取设置。核对 `check=shared-passed` 和 `wifi=false`。如另有实际租约，`still-leased` 时不可强拆。该检查无法替代实际拍照、浏览器联网与原件导入的并行验收。

## 分步验收

| 操作 | 可核对的证据 |
| --- | --- |
| 本地连接 | 先看 `page_requested` 和手机端 `connected=true`、`drawn=true`。加载后停止静态服务，保持页面打开，在两端分别翻页验证不依赖中继。重新加载前要恢复静态服务。 |
| 扫描被拒 | 若回读包含已授权来源但出现 `NotAllowedError`，同时 `requests=0`，则请求尚未到达手机。分别记录镜片权限弹窗和浏览器错误。位置弹窗与蓝牙扫描拒绝之间的因果关系尚未确认。返回前台时不自动重试。 |
| 中继连接 | 服务端依次区分 `page_requested`、`lens_connected`、`state_forwarded`、`drawn_forwarded`。只有页面请求时不能推断 WebSocket 已建立。`connected` 只表示手机连上中继。 |
| 执行 `web_probe next` | 用 `web_probe status` 核对 `card`、`revision` 和 `drawn`。对照镜片上的图形、中文标题、四角数字和页点。`viewport` 是网页视窗，`rttMs` 是手机发出图文到收到浏览器绘制回执的时间，不能证明像素可见或未被菜单遮挡。 |
| 在网页内尝试向左、向右或确认 | 每次有效输入只增加一次 `steps`。网页等待手机返回新卡片。重复、未绘制、旧会话和过期页的输入无效。无回传时记录实际输入，不向系统界面补发手势。 |
| 退出页面，执行两次 `next` 后重新打开 | 只显示最新卡片，不重放中间页。另测休眠、手机锁屏和网络中断。明确离线或隐藏时清除旧图。网页蓝牙模式若失去回执，先等待同步，失败后在网页内按确认重连。 |
| 前台 WSS 异常断开或服务重启 | 短暂保留当前卡片，暂停翻页。首次重试稍等隧道就绪，失败后退避。超过 2 秒提示重连，超过 12 秒清图。恢复时只呈现最新状态，不补发按键。退出后不再重试。 |
| 使用原有语音与拍摄功能 | 分别核对唤醒、回答播报、追问、相机及 Wi-Fi 导入。记录页面是否被切走、能否手动重开及是否仍有回执。网页没有真实对话，不能据此判定 Codex 图文已接通。 |

需要核对实际可见性时，记录佩戴者反馈。仅凭网页回执无法发现系统遮挡。

## 清理校准实验

手动退出网页，执行 `web_probe stop`。如本轮由用户临时授予了网页蓝牙权限，先撤销本轮新增授权，对照实验前备份回读原有列表，保留其他来源和原有权限。等交互空闲，回读设置后执行 `web_probe remove`，仅移除名称和保存地址都匹配的条目。再次回读，确认条目数已回到原值且 `registered=false`，再执行 `web_probe restore`。若返回 `restore requested`，等写入并回读后再执行一次 `restore` 清除备份。确认 `dev` 还原、`saved=false`、`running=false`。如遇条目不符或连接中断，保留备份，核对后再继续。

停止测试服务，删除本轮端点文件。用 `app/deploy.sh` 覆盖安装已验证的普通包，核对配对与主连接。用户要求保留实验包时，确认没有仍在运行的实验。
