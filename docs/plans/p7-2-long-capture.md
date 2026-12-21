# P7.2 · 复现约一分钟停流并验证长时间眼镜收音

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/3) · [现有语音链路](../hey-meta-streaming.md)

长段口述时能知道眼镜是否仍在录音，避免把截断内容当作整段提交。

## 如何定位停流

曾在 59.72 秒观察到停流，这个数值只代表一次观测。为每轮记录相对时间和计数，依次对照眼镜最后一个包、解码后的样本数、手机发送字节数、Mac 收包字节数和终止事件。不要保存原始录音。16 kHz 单声道 PCM16 每秒对应 32,000 字节，不含容器头和传输开销。

| 计划时长 | 前台有效秒数 | 锁屏有效秒数 | 末尾口令 | 提示音次数 |
| --- | --- | --- | --- | --- |
| 30 秒 | 待测 | 待测 | 待测 | 待测 |
| 75 秒 | 待测 | 待测 | 待测 | 待测 |
| 180 秒 | 待测 | 待测 | 待测 | 待测 |

## 已实现的计量和故障处理

手机按轮次记录 `VisorButton`。计时采用单调时钟，每上传 15 秒音频输出一次，释放和收到 Mac 确认时再输出。日志只使用随机短标识和相对计数，不记录内容、序列号或个人会话。两台设备各自从本轮开始计时，跨设备比较字节数和阶段，不能直接相减推断网络延迟。

| 观测量 | 排查方式 |
| --- | --- |
| firstPacketMs、lastPacketMs、longestGapMs、queueLagMs | 蓝牙包到达和排队。连续两秒没有有效包会停止，重复头消息不能延续收音 |
| opusMs、dropped、samples、lastDecodeMs | 比较编码时长、解码器丢包和 PCM 样本。仍有包却连续两秒没有解码输出时报告 DECODE_STALLED |
| sentBytes、audioMs、lastUploadMs | 只计入已交给 WebSocket 的 PCM，发送结束时检查未对齐尾帧 |
| button_progress、button_aborted、button_submit | Mac 端首尾时刻、最大间隔、累计字节。只有显式结束且大小一致时才回传 input.ack |

开流头之后、首个音频包之前可能收到空的 6101 标记。忽略该标记但保留原始 3.5 秒首包期限。只有收到过音频包才把后续结束视为已有录音的停流。`MIC_ENDED` 表示眼镜发来了结束事件，`MIC_STALLED` 表示等待数据超时，`MIC_OVERRUN` 表示接收队列溢出。提示停流后由佩戴者决定是否发送已有部分。服务端不为静音或一分钟计时自动提交。单轮在内存中组装 WAV，手机和 Mac 对 PCM 使用相同的 32 MiB 资源上限，约 1049 秒，超过时手机停流并要求确认。模型自身的输入上限需要另外实测。

## 可重复的模拟

`CaptureTraceTest` 与 `test_long_capture.py` 使用构造的 PCM 和单调时钟，未连接真实麦克风。30、59.72、75、180 秒分别为 960,000、1,911,040、2,400,000、5,760,000 字节，逐字节比对模型调用前的 WAV，首尾信号及经过 55、65 秒的标记全部保留。另测丢失最后两字节、关闭套接字、丢包计数、解码停顿与内存边界。模拟输入没有通过真实 Opus 解码器、无线链路、模型推理或锁屏系统。表中实测栏仍待填写。

## 比较方法

每轮开头、约 55 秒、65 秒和结束前说不同编号，短轮跳过超出时长的点。为避免发送不完整内容，模拟停流要单测「发送已有部分」和「取消」。单独测服务端能接收的最大音频和模型输入上限。

若评估通话路由，单独记录实际输入设备、路由建立时长、音质、耗电和挂断后媒体恢复。不允许测试失败时每秒重新争抢蓝牙通道。未验证的路线不替换现有默认值。

## 代码入口

[CustomWakeWord.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/CustomWakeWord.kt) · [LabAudio.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabAudio.kt) · [LabVoice.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabVoice.kt) · [server.py](../../server/voice-lab/server.py)
