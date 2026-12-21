# P7.3 · 通过私有 Mesh 在外网连接家中的 Mac

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/4) · [现有语音链路](../hey-meta-streaming.md)

手机离开家庭 Wi-Fi 后仍能与家中 Mac 建立控制和语音连接，不依赖 USB。

## 网络边界

当前 Android 只接受数字形式的 RFC 1918 地址，Mac 从 en0 取地址。新增显式选择的 Mesh 节点，单独解析和验证。只监听指定私网接口，保留服务端证书固定、双向质询及 USB 本地回环。配置由本机保存，示例不要带真实地址与密钥。

| 路径 | 测试动作 | 成功证据 |
| --- | --- | --- |
| USB 与家庭 Wi-Fi | 分别执行连接检查和一轮对话 | 旧入口仍可使用 |
| 手机蜂窝网络 → 私网 Mac | 关闭家庭 Wi-Fi 并拔掉 USB，发起一次新录音 | 控制回执、完整上传、佩戴者听到回答 |
| Wi-Fi 切蜂窝网络 | 在待机、收音、提交后分别切换 | 恢复后显示真实状态，不重放开麦或重复提交 |
| 撤销节点或使用错误证书 | 重新连接 | 返回可定位的错误，不降级为明文 |

## 可复现记录

写出两端加入、选址、路由检查、撤销和恢复局域网的步骤。记录建立连接、收到就绪回执、听到首帧各自耗时。手表是否可达需要单独测试，不能从 Android 的结果推断。

## 代码入口

[LabTransport.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LabTransport.kt) · [LabVoicePanel.kt](../../app/src/main/kotlin/com/macedonga/visor/settings/LabVoicePanel.kt) · [lan.py](../../server/voice-lab/lan.py) · [server.py](../../server/voice-lab/server.py)
