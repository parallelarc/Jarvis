# Jarvis Mac 常驻中枢 (`server/jarvis`)

单端口（默认 `18768`）统一承载 Android 眼镜硬件桥持久 WebSocket、Apple Watch 双指互点 REST 接口、本地流式/分段中文语音管线，以及接入本机共享 Codex 守护进程的两大常驻 MCP 服务。

## 常用命令

```sh
./jarvis.sh start      # 注册双 MCP + 确保「Jarvis · 眼镜主控」会话就绪 + 启动后台服务
./jarvis.sh status     # 查看运行 PID、局域网/USB/Tailscale 地址、Token 与最近日志
./jarvis.sh restart    # 重启后台服务
./jarvis.sh stop       # 停止后台服务并移除 USB 端口转发
./jarvis.sh logs       # 实时跟踪日志
```

## HTTP 与 WebSocket 接口

所有 `/api/v1/*`（除 `/api/v1/health`）与 `/ws/bridge` 均通过 `Authorization: Bearer <token>` 或 `?token=<token>` 鉴权：

- `GET /api/v1/health`：存活检查
- `GET /api/v1/status`：返回手机/眼镜在线状态、电量、当前阶段（`idle | starting | recording | thinking | speaking`）、录音秒数、实时转写、上轮摘要及当前绑定的主控会话信息
- `POST /api/v1/talk/toggle`：**Apple Watch 双指互点核心接口**
  - 空闲时：通知手机开启眼镜麦克风，**等待眼镜首帧有效音频确认后**才返回 `phase=recording`
  - 收音中：停止收音、完成 `SenseVoice` 高精度定稿并异步送入「Jarvis · 眼镜主控」会话
  - 思考/播报中：立即打断当前播报与轮次，并开启新一轮收音
- `POST /api/v1/talk/start` / `stop` / `cancel` / `interrupt`：显式幂等控制接口
- `GET / POST /api/v1/master-thread`：查看或切换绑定的主控 Codex 会话（传 `{"threadId": "..."}`）
- `GET / POST /api/v1/voice`：查看或动态切换贾维斯默认播报音色与引擎模式（支持 `xiaoxiao` 晓晓女声 / `xiaoyi` 晓伊女声 / `yunxi` 云希男声 / `yunjian` 云健男声，以及 `auto` 96kbps 流式神经音色+8-bit MLX 离线兜底 / `local` 纯本机离线模式）
- `WS /ws/bridge`：Android `JarvisBridge` 唯一持久双向多路复用连接

## 两大常驻 MCP 工具集

由 `register_mcp.py` 自动写入并热加载到本机 Codex 守护进程（`~/.codex/app-server-control/app-server-control.sock`）：

1. **`visor_glasses`**（随时从眼镜语音或电脑键盘调用）：
   - `glasses_status`：查看眼镜连接、电量、固件与语音状态
   - `glasses_hud_show` / `glasses_hud_close`：在眼镜 28sp 提词器 HUD 上显示或关闭中文卡片
   - `glasses_speak`：通过当前高拟真贾维斯音色（支持男女声热切换）向眼镜播报语音通知
   - `glasses_take_photo`：纯后台无感触发眼镜异步实拍并返回预览图与 `captureId`
   - `glasses_capture_video_clip`：纯后台无感录制眼镜短视频并抽取多帧时间线关键帧
   - `glasses_get_hd_photo`：按 `captureId`（或 `latest`）通过 Airship 拉取全分辨率高清原图
   - `glasses_list_captures`：列出眼镜最近拍摄的媒体记录
2. **`codex_orchestrator`**（供「Jarvis · 眼镜主控」调度全电脑工作）：
   - `codex_list_sessions`：列出本机活跃/最近的 Codex 会话
   - `codex_inspect_session`：查看指定会话的工作目录、状态与最近几轮进展
   - `codex_send_to_session`：向指定会话派发新指令或向运行中的轮次无缝追加指令（`turn/steer`）
   - `codex_create_session`：在指定项目目录新建命名 Codex 会话并启动任务
   - `codex_interrupt_session`：中止指定会话正在执行的任务

## 运行单元测试

```sh
"$HOME/Library/Caches/visor-build/p1/venv/bin/python" -m unittest discover -v
```
