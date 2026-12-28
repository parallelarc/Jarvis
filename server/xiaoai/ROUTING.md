# 小爱音箱接入 Codex 调研报告

> **本文维护规则（Agent）**　本文比较音箱入口的分流与播报机制。分流、打断或引用的上游实现变化时，核对固定源码链接并重放相关用例。分开记录源码结论、模拟结果与音箱实测。产品目标以[场景 14](../../docs/SPEC.md#设备与连接)为准，配对与操作步骤见[音箱手册](README.md)。

## 结论

只喊「小爱同学」后，电脑任务和普通问答应由 Mac 上的 Codex 主对话回答，家居控制应继续由小爱独立完成。这里有两个分别需要验收的问题。

- **谁收到请求**　Jarvis 能决定是否把识别文字再发给 Mac。小爱原生服务始终运行。音箱端会过滤常见家控，但无法保证每条自定义指令都被识别出来。
- **谁发出声音**　音箱端可以取消自己发起的接收和播报。限制原生抢答还需在设备上干预当前交互。核对设备回执和实际听感时，分别记录原生开头漏声、完整抢答、重复播报和漏答。

Open 小爱及其相关项目提供了可借鉴的机制。它们的默认入口依靠点名、关键词或预先进入对话模式，均未直接解决「同一唤醒词下，自动区分任意家控和电脑任务，且只听到一次回答」。已在 ARM64 音箱上确认只旁读识别事件会出现小爱先答、Codex 随后回答的情况。

## 参考项目实际做了什么

### idootop/open-xiaoai

[MiGPT 示例](https://github.com/idootop/open-xiaoai/blob/bc3396c64e2a435f354eb5cb12a203981f1fe422/examples/migpt/migpt/xiaoai.ts#L44-L60)将最终识别结果交给引擎。[设备封装](https://github.com/idootop/open-xiaoai/blob/bc3396c64e2a435f354eb5cb12a203981f1fe422/examples/migpt/migpt/speaker.ts#L95-L154)提供取消唤醒和重启语音服务两条路径。取消唤醒使用设备当前交互，没有传入对话标识。[MiGPT Next 引擎](https://github.com/idootop/migpt-next/blob/c4766d205c02548b640646fdbd52a56397bd7a71/packages/engine/src/index.ts#L85-L91)会在匹配调用词后调用 `abortXiaoAI`。在 Open 小爱的音箱实现中这会重启语音服务，恢复期间原生语音可能不可用。原项目也有[打断与重复播报的实测讨论](https://github.com/idootop/open-xiaoai/issues/36)。保留原生家控需要继续使用小爱收音、识别和执行设备指令。


### coderzc/open-xiaoai-bridge

- **选助手**　[默认配置](https://github.com/coderzc/open-xiaoai-bridge/blob/89ce8bcb17444bb345ce560f4e80fec88952ed28/config.py#L71-L133)允许用独立唤醒词选择后端，也能在小爱识别后，用「召唤龙虾」进入连续会话，或用「让小黑」派发一次请求。普通小爱指令没有匹配这些入口时，默认不派发给外部模型。进入[原生识别连续会话](https://github.com/coderzc/open-xiaoai-bridge/blob/89ce8bcb17444bb345ce560f4e80fec88952ed28/core/external_conversation.py#L401-L439)后，正在等用户说话的后端可以接收下一句，不必逐句点名。
- **处理抢答**　部分点名命令调用 [`abort_xiaoai`](https://github.com/coderzc/open-xiaoai-bridge/blob/89ce8bcb17444bb345ce560f4e80fec88952ed28/core/services/speaker.py#L168-L176) 重启小爱语音服务，期间原生合成可能短暂不可用。另一条路径在外部会话接收原生识别结果或匹配到外部唤醒词时，按 [`dialog_id` 标记这一轮](https://github.com/coderzc/open-xiaoai-bridge/blob/89ce8bcb17444bb345ce560f4e80fec88952ed28/core/xiaoai.py#L164-L234)。后续同轮语言处理、合成或播放事件会触发[有间隔的停播尝试](https://github.com/coderzc/open-xiaoai-bridge/blob/89ce8bcb17444bb345ce560f4e80fec88952ed28/core/xiaoai.py#L71-L108)，收到 `Dialog.Finish` 后清除标记。
- **取舍**　值得复用的是用对话标识约束处理范围。实际停止播放器的动作可能影响其他声音，也无法撤销已执行的家控。按对话标识决定何时停播，并不等于播放器能只停这一轮。

### cxjava/open-xiaoai

- **选助手**　与 Jarvis 最接近的是 `apps/chat`。它在[最终识别结果到达后](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/chat/engine.go#L119-L152)，依次判断固定回复、AI 前缀、仅打断和忽略。[示例配置](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/chat/config.yaml#L43-L69)使用「豆包」「小度」，[代码默认值](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/chat/config.go#L105-L133)为「请」「你」。[显式清空调用词列表](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/chat/config.go#L155-L177)会匹配所有输入，家控也可能进入 AI。
- **处理抢答**　[聊天路径](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/chat/engine.go#L164-L198)取消上一轮 AI 请求并调用 `StopTTS`。客户端[仅在有自己管理的播放时](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/client/utils/shell.go#L182-L207)才额外发出系统停播指令。[播放器封装](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/chat/speaker.go#L22-L32)虽提供重启原生服务的函数，普通聊天处理走的是轻量打断。示例配置中的回答提示语只能帮助辨认声源。
- **取舍**　可以借鉴取消旧请求、停止后续分句的做法。它不能保证小爱对新问题保持静默。[Gemini 实时模式](https://github.com/cxjava/open-xiaoai/blob/52a2ac04b6490462d154294eff7e8796df07e8ca/apps/gemini/README.md#L5-L16)在模型说话时暂停转发麦克风输入，解决的是回声问题。

### 对当前设备的取舍

- 这台音箱上的原生语音服务必须保持运行。取消唤醒的两次调用虽都收到成功回执，之后同轮仍出现 `SpeechSynthesizer.Speak`，实际能听到两份回答。因此不依赖这条路径，也不通过重启服务、控制麦克风或杀掉系统播放器处理抢答。
- [Home Mate 的音箱适配](https://github.com/jiantongzh/home-mate-gateway-lx06/blob/cabcd0384d613028d09b274f92b3db96620aafb0/crates/gateway/src/firmware/mixer.rs)也区分了固件混音器与上层语音交互。该实现针对 LX06。Jarvis 使用本机已有的 `amixer` 和固件结束标记，适用性需另行验证。
- 在同一台音箱上，`Dialog.Finish` 先于原生音频播放完毕。设备可能在收到对话结束事件后继续播放数秒。Codex 合成也会产生额外的 `Speak` 事件，只按事件名拦截会影响自己的回答。

[试用模式](README.md#普通问答只听-codex)为每条候选问题临时调整软件混音通道。音箱照常收音并处理原生请求，Mac 可同时准备回答。检测到固件播放结束、后续家控、下一条指令或超时后，恢复音量再播报 Codex。该通道由其他应用共享，不能保证只影响小爱。候选问题被误判或家控动作迟到时仍可能影响原生反馈。超过保护时限的原生播报可能漏出尾音。

## Jarvis 在哪里作决定

[音箱程序](device/route.go)只读最终识别事件。它去掉可能携带的「小爱同学」，用本地正则匹配设备、场景、操作、电脑任务、问句和请求。优先保留原生控制，再判断是否属于电脑任务或一般提问。缺少明确指向的简短指令通常留给小爱。没有调用模型分类，也没有查询米家设备清单。

候选问题进入短暂等待期。如果能关联到同轮设备动作，就撤回尚未发送的问题。[小爱开放平台的智能家居示例](https://developers.xiaoai.mi.com/documents/Home?type=%2Fapi%2Fdoc%2Frender_markdown%2FVoiceserviceAccess%2FDevice%2Fdevelop%2FProtocolDocument%2FEndpoint)列出无屏设备可能只收到提示和语音合成指令。此类事件也可用于一般回答，因此看到 `SpeechSynthesizer.Speak` 只记录观察结果，不会自动取消 Codex。关联规则和例外见[桥接协议](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md#小爱音箱入口)。

[JavaScript 网关](gateway.mjs)负责配对校验、去重、并发限制和分句。[Mac 转接层](../jarvis/xiaoai_gateway.py)复用眼镜使用的主对话。[音箱播放器](device/main.go)接收返回的文字并调用本机语音服务。新指令打断本地播报时，已交给 Codex 的任务仍可能执行。

## 本地验证与反例

以下用例在直连模式下使用合成的最终识别事件。表中的「发往 Mac」表示音箱程序调用了发送函数。未发送只能证明 Jarvis 没有转交，无法证明小爱实际完成了动作。

| 小爱识别到的内容 | 发往 Mac | 说明 |
| --- | --- | --- |
| 关客厅灯 | 否 | 典型家控 |
| 检查昨天的构建 | 是 | 无需再说 Jarvis |
| 为什么天空是蓝色的 | 是 | 普通知识问答 |
| 解释一下空调的制冷原理 | 是 | 说明性问题，未要求操作设备 |
| 解释一下空调项目的测试报告 | 是 | 明确提到项目与测试报告 |
| 第二个、确认（分别测试） | 均否 | 能保留小爱选设备的流程，也会漏掉 Codex 的简短追问回答 |
| 再加六呢 | 是 | 问句可转交，能否免唤醒继续收音取决于设备 |

**事件到达顺序同样重要。** 以「检查昨天的构建」为固定输入，在读取最终文字后每 200 毫秒注入一批模拟事件，先处理当批事件，再检查是否可以发出。下表是人为安排的对照实验，时间不代表音箱固件的真实延迟。

| 额外注入的同轮事件 | 发送次数 | 结果 |
| --- | --- | --- |
| 第 200 毫秒出现 `SpeechSynthesizer.Speak` | 1 | 系统可能已经准备回答，Jarvis 仍提交 |
| 第 400 毫秒出现 `MiotController.Operate` | 0 | 在 600 毫秒等待期内撤回 |
| 第 800 毫秒出现 `MiotController.Operate` | 1 | 已提交，触发本地停止，不能收回电脑任务 |

[分流测试](device/route_test.go)覆盖同轮、跨轮、事件乱序和缺少标识。[设备测试](device/main_test.go)使用内存播放器核对打断。[回环联测](../jarvis/test_xiaoai.py)把模拟家控、算术题和另一条家控依次送入音箱程序，经过真实 JavaScript 网关，模拟 Codex 仅收到算术题。执行方法见[静默验证](README.md#静默验证)。

## 真机验证优先级

1. **先记录原生事件。** 用[观察模式](README.md#先观察分流)分别测试普通问答、控制单个家电、多个同名设备、自定义场景。核对哪些事件在提交前可见。缺少独立动作事件时，延长等待也不能确定意图。
2. **再核对每轮实际声音和动作。** 对照主对话新增输入、家电执行次数和实际听到的回答。分别记录小爱先答、同时说话、Codex 重复播报和漏答。断开 Mac 后复测原生家控。
3. **最后验证上下文归属。** 分别让小爱和 Codex 提供两个选项，再回答「第二个」。优先评估能否利用发问方与对话标识区分。若普通问答存在抢答，核对取消动作发生在哪一轮及是否晚于原生出声。全局停播和重启原生服务会影响其他交互，不宜作为默认方案。
