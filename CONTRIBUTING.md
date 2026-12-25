# Jarvis 开发与提交规范

项目架构红线、十大硬件协议禁区、环境工具链路径及 Agent 行为准则请参阅仓库唯一规范主文件 **[AGENTS.md](AGENTS.md)**（`CLAUDE.md` 为指向 `AGENTS.md` 的相对路径软链接）。底层 Meta 眼镜通信协议与接口手册位于 **[docs/sdk/README.md](docs/sdk/README.md)**。

仓库代码遵循 [GNU AGPL-3.0](LICENSE) 许可证。

---

## 1. 启用仓库级 Git Hooks（首次克隆必开）

仓库内置 `.githooks/pre-commit`（自动校验 `CLAUDE.md -> AGENTS.md` 软链、拦截机密/证书/APK 入库与尾随空白）与 `.githooks/commit-msg`（强制校验 Commit 消息规范）：

```sh
git config core.hooksPath .githooks
```

> 运行 `./gradlew` 或 `server/jarvis/jarvis.sh` 时也会自动幂等配置 `core.hooksPath = .githooks`。

---

## 2. Commit 消息规范

1. **格式**：`<type>(<scope>)[!]: <subject>`（描述语言中英文皆可，冒号后空 1 格，**首行总长 `<= 72` 字符**，末尾不加句号；若有正文则第 2 行必须留空）。
2. **`<type>` 白名单**：`feat` · `fix` · `refactor` · `perf` · `docs` · `test` · `build` · `ci` · `style` · `chore` · `revert`。
3. **`<scope>` 模块白名单（必填，严禁写笼统的 `jarvis` / `visor` / `app` / `core`）**：

| Scope | 覆盖模块 |
| --- | --- |
| `protocol` | DataX 帧、AirShield 加密握手、L2CAP/RFCOMM/Wi-Fi 传输与 `svc36/79` 信任 |
| `wake` | 高通唤醒词 DSP 门控、自定义唤醒词录入、`svc15` 浮层抑制与会话锁清理 |
| `audio` | 连续麦克风收音、ASR（`Zipformer`/`SenseVoice`）、流式 TTS 与全双工打断 |
| `camera` | `ROBUSTA` 12.2MP 快门、`svc18/20` Airship、`svc10` 无感导图与短视频关键帧 |
| `hud` | `600×600` 光波导 `svc28` 提词器排版分页、音频时间轴同步翻页、Display 工具与 `svc72` 字幕 |
| `band` | 子流 1 `VirtualBand`（`svc150` + `svc52822`）与手势注入 |
| `settings` | `svc31/33` RLDrive 设置读写节流与 `svc7006` MobileConfig 参数表 |
| `phone` | 手机伴侣能力（通知监听回复、定位、天气、日程、媒体、电话短信、手表遥控） |
| `bridge` | Android `JarvisBridge` 与 `/ws/bridge` 双向状态机 |
| `hub` | Mac `jarvisd` 核心守护进程、`codex_hub` 与 `jarvis.sh` 运维脚本 |
| `mcp` | `jarvis_glasses`、`jarvis_phone`、`codex_orchestrator` 常驻 MCP 与热注册 |
| `ui` | Android Compose 界面、`core/design` 极夜黑+电光青设计系统与 3D 舞台 |
| `docs` | `AGENTS.md`、`README.md`、`ROADMAP.md`、`CONTRIBUTING.md` 与 `docs/sdk/*` |
| `build` | Gradle、`build-logic`、依赖目录、`.githooks` 与 CI 工作流 |
| `test` | 跨模块单元测试与集成测试套件 |

4. **原子提交与洁净署名**：
   - 每个 Commit 仅包含单一内聚改动，禁止将多个不相关修改打包提交；
   - **禁止**在提交消息中包含 `Co-authored-by:` 或任何 AI 生成水印；
   - 破坏性变更必须同时在首行标注 `!`（如 `refactor(bridge)!: ...`）并在正文中注明 `BREAKING CHANGE: <说明>`。

---

## 3. 提交前构建与测试门禁

```sh
# 1. Android 单元测试与双变体编译
export JAVA_HOME="$HOME/Library/Caches/jarvis-build/jdk21/Contents/Home"
./gradlew :core:assistant:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease

# 2. Mac 端 jarvisd 全量单元与集成测试
(cd server/jarvis && "$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -m unittest -v test_jarvis.py)
```
