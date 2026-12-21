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

## 比较方法

每轮开头、约 55 秒、65 秒和结束前说不同编号，短轮跳过超出时长的点。为避免发送不完整内容，模拟停流要单测「发送已有部分」和「取消」。单独测服务端能接收的最大音频和模型输入上限。

若评估通话路由，单独记录实际输入设备、路由建立时长、音质、耗电和挂断后媒体恢复。不允许测试失败时每秒重新争抢蓝牙通道。未验证的路线不替换现有默认值。

## 代码入口

[CustomWakeWord.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/CustomWakeWord.kt) · [LabAudio.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabAudio.kt) · [LabVoice.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabVoice.kt) · [server.py](../../server/voice-lab/server.py)
