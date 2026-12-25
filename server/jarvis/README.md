# Jarvis Mac 常驻中枢 (`server/jarvis`)

单端口（默认 `18768`）统一承载 Android 眼镜硬件外设桥持久 WebSocket（`/ws/bridge`）、手机「对话」Tab 历史流与手动触发接口、Apple Watch 双指互点 REST 接口、本地流式/分段中文语音识别、零句间间隔双引擎神经语音合成、镜片多页 HUD 时间轴同步翻页，以及接入本机共享 Codex 守护进程的**三大常驻 MCP 服务（共 46 项工具）**。

> 完整双向协议帧字段与全部 46 项 MCP 工具签名详见 [../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md](../../docs/sdk/07-jarvisd-bridge-and-mcp-api.md)。

---

## 1. 服务管理命令

```sh
./jarvis.sh start      # 热注册三大 MCP + 确保「Jarvis · 眼镜主控」会话就绪 + 启动 launchd 后台服务
./jarvis.sh status     # 查看运行 PID、局域网/USB/Tailscale 地址、Token 与最近日志
./jarvis.sh restart    # 修改 server/jarvis/*.py 后必须执行重启使新代码生效！
./jarvis.sh stop       # 停止后台服务并清理 USB 端口转发
./jarvis.sh logs       # 实时跟踪 jarvisd.log 与 jarvisd-error.log
```

---

## 2. 核心源码文件职责

| 文件 | 说明 |
| --- | --- |
| `jarvisd.py` | Starlette 单端口核心状态机：语音轮次生命周期、硬件口令零延迟快路、高清实拍预抓取、多句合并 TTS 预取协程、多页 HUD 音频时钟同步翻页 |
| `speech_engine.py` | 语音处理引擎：`Sherpa-ONNX Zipformer` 实时流式字幕、`SenseVoice` 离线高精度分段定稿、唤醒前缀剥离、全双工反回声校验、`paginate_for_hud` 光波导分页排版器 |
| `neural_voice.py` | 在线流式高拟真神经语音（`晓晓 / 晓伊 / 云希 / 云健`）：常驻纯 IPv4 `TCPConnector` 连接池、直连优先与失效代理自动熔断、`speech.config + ssml` 原子连发、响度母带软限幅 |
| `qwen_voice.py` | Apple Silicon 本机离线 `Qwen3-TTS-12Hz-1.7B-CustomVoice-8bit`（`0.34s` 低延迟流式步长，断网自动无缝接管） |
| `codex_hub.py` | 通过 `ws+unix://` 直连 `~/.codex/app-server-control/app-server-control.sock`，管理 `Jarvis · 眼镜主控` 会话、历史读取、热注入图片（`steer`）与跨会话调度 |
| `mcp_glasses.py` | `jarvis_glasses` 常驻 MCP 服务（27 项眼镜感知、相机、多页 HUD、导航、计时器与虚拟手环工具） |
| `mcp_phone.py` | `jarvis_phone` 常驻 MCP 服务（14 项随身手机 GPS、天气、日历、媒体、通知快捷回复、电话与短信工具） |
| `mcp_orchestrator.py` | `codex_orchestrator` 常驻 MCP 服务（5 项全电脑 Codex 会话列表、检查、派发/热注入、新建与中止工具） |
| `register_mcp.py` | 将三大 MCP 服务与免审批策略写入本机 Codex 守护进程并热重载 |
| `test_jarvis.py` | 覆盖语音分段、唤醒零死麦窗、高清图门禁、多句合并 TTS、多页语音同步 HUD、全双工反回声打断与三大 MCP 的完整单测与集成测试套件 |

---

## 3. 运行测试套件

```sh
"$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -m unittest -v test_jarvis.py
```
