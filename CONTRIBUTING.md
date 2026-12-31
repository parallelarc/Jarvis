# Contributing to Jarvis · 参与贡献指南

感谢你对 Jarvis 的关注与贡献！Jarvis 将电脑上的 Codex 主对话延伸至 Meta Ray-Ban Display 眼镜，欢迎提交 Bug 报告、真机测试反馈、文档改进与代码 Pull Request。

## 架构与工程原则

在改动代码或设计新功能前，请先了解项目的四项核心原则（完整协作规范见 [AGENTS.md](AGENTS.md)）：

- **职责清晰**：语义理解、选图决策、权限审批与 Agent 调度全部由 Codex 负责；Jarvis 只负责做好设备感知、低延迟传输、镜片呈现与历史留档，不在桥接层造第二个 Agent 或硬编码对话策略。
- **YAGNI & KISS**：按确认的需求实现，避免过度抽象和未验证的开关；优先简单、可读、易测试的方案。
- **DRY & Fail Fast**：同一规则只维护一处；在错误源头给出明确反馈，对断网等可恢复故障保留用户进度并支持重试。
- **诚实记录边界**：只有可复现的实测证据才能在 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#当前实现与差距) 中关闭对应差距。

## 开发环境准备

1. **启用仓库 Git 钩子（必须）**

   ```sh
   git config core.hooksPath .githooks
   ```

   [`pre-commit`](.githooks/pre-commit) 会自动检查 `AGENTS.md` / `CLAUDE.md` 软链接、阻止误提交凭据/密钥/媒体/构建产物，并扫描新增代码中的疑似密钥；[`commit-msg`](.githooks/commit-msg) 会校验提交标题格式。

2. **Android 端**（JDK 21 + Android SDK 37）

   ```sh
   ./gradlew testDebugUnitTest :app:assembleDebug :app:assembleRelease
   ```

3. **Jarvis Connector（Python 3.12）**

   ```sh
   # 首次准备本机测试环境（不会启动服务）
   ./install.sh
   # 运行完整服务端单测与 MCP 契约检查
   server/jarvis/jarvis.sh test
   server/jarvis/jarvis.sh tools
   ```

4. **镜片全屏前端与测试工具**

   ```sh
   node --test app/src/webProbe/test_lens.mjs
   node --test app/src/webProbe/test_live_lens.mjs
   python3 -B -m unittest discover -s app/src/webProbe
   ```

5. **小爱音箱网关与设备侧程序（可选）**

   ```sh
   node --test server/xiaoai/gateway.test.mjs
   (cd server/xiaoai/device && go test ./...)
   ```

   更多静默验证与真机边界见 [server/xiaoai/README.md](server/xiaoai/README.md#静默验证)。

## 提交与 Pull Request 规范

- **提交消息格式**：使用 `<type>(<scope>): <subject>`（如 `feat(hud): ...`、`fix(bridge): ...`、`docs(docs): ...`）。破坏性变更请在类型后加 `!`，并在正文使用 `BREAKING CHANGE:` 说明影响和迁移办法。
- **单一意图**：每次提交聚焦一个明确目标，提交前请自检 `git diff --check` 与 `git diff --cached --check`。
- **同步文档**：修改产品能力、协议字段、MCP 工具或运行方式时，请按 [docs/sdk/README.md](docs/sdk/README.md) 同步更新对应文档，不留过时描述。
- **隐私与安全红线**：
  - 测试用例与文档中只使用 RFC 5737 / RFC 6598 示例地址（如 `192.0.2.x`、`100.64.0.x`、`example.org`、`*.invalid`）和通用路径（如 `/Users/example/...`），**不要写入本机用户名、真实 Tailscale/局域网 IP、个人主机位置或设备序列号**。
  - 严禁提交 `.p12` / `.keystore` / `.pass` / `.token` / `.pem` / `secrets/` 或个人录音与实拍照片。
- **PR 描述**：请按 [.github/PULL_REQUEST_TEMPLATE.md](.github/PULL_REQUEST_TEMPLATE.md) 如实填写改动目的、自动化测试结果、真机验证范围与已知限制。

## 开源许可

提交到本仓库的代码将遵循仓库统一的 **[GNU AGPL-3.0](LICENSE)** 许可证发布。
