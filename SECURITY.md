# 敏感数据与隐私隔离规范

本仓库仅保存 Jarvis 源码、协议 SDK 文档以及不依赖个人真实数据的自动化测试。

## 1. 严禁入库的本机机密材料

- **认证与签名材料**：`secrets/jarvis.token`、`~/.android/jarvis-lab/lab.p12`、`lab.pass`、眼镜配对加密备份、Meta 账号令牌、本机 Codex 登录凭据及任何第三方 API 密钥必须严格保留在本机，绝不可写入源码、日志或 Git 历史。
- **构建与运行产物**：个人编译的 APK（可能包含局域网种子地址与令牌）、Debug `files/wire.log` 原始报文日志、临时照片缓存（`/tmp/jarvis-photos`）与语音缓存严禁分发或提交。

## 2. 语音与视觉数据流向说明

- **语音识别在 Mac 本机离线完成**：眼镜或手机采集的 `16kHz PCM` 语音流经局域网 / USB / Tailscale 私网传至本机 `jarvisd`，由本地 `Sherpa-ONNX`（`Zipformer` + `SenseVoice`）离线完成中文转写，**原始录音不会上传至外部云端**；仅转写后的文本指令送入本机 `Jarvis · 眼镜主控` Codex 会话。
- **第一视角图像按需本地中转**：仅当佩戴者明确发出视觉问答、主动点击附加抓拍或异步入队画面时，高清实拍图才会缓存在本机临时目录并作为本地文件路径附给 Codex 主控会话。
- **语音合成**：在 `auto` 模式下，待播报的纯文本会发往 Edge ReadAloud 合成流式音频（断网或切换至 `local` 模式时完全由本机 Apple Silicon `8-bit MLX Qwen3-TTS` 离线合成，零外网请求）。
- **实验室归档 `Live AI`**：默认停用并折叠收起；仅当用户自行填入 Gemini / OpenAI 密钥并在眼镜端主动开启 *Live AI* 时，才会向所选实时多模态接口串流音视频。

## 3. 诊断脱敏与凭据轮换

- 粘贴或记录任何排障日志前，必须剔除眼镜序列号、设备 UUID、蓝牙 MAC 地址、公网/内网 IP、Bearer Token 及个人对话文本；
- 一旦怀疑 `secrets/jarvis.token` 泄露，立即删除该文件并执行 `server/jarvis/jarvis.sh restart` 重新生成高强度随机令牌，随后在手机端更新令牌即可。
