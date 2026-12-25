# Jarvis 开发与提交检查规范

项目架构红线、十大硬件协议禁区、环境工具链路径及 Agent 行为准则请直接参阅仓库唯一规范主文件 **[AGENTS.md](AGENTS.md)**（`CLAUDE.md` 为指向 `AGENTS.md` 的相对路径软链接）。底层 Meta 眼镜通信协议与接口手册位于 **[docs/sdk/README.md](docs/sdk/README.md)**。

仓库代码遵循 [GNU AGPL-3.0](LICENSE) 许可证。

## 提交前必跑门禁

```sh
# 1. 校验软链接完好且无空白格式问题
test -L CLAUDE.md && test "$(readlink CLAUDE.md)" = "AGENTS.md"
git diff --check

# 2. Android 单元测试与双变体编译
export JAVA_HOME="$HOME/Library/Caches/jarvis-build/jdk21/Contents/Home"
./gradlew :core:assistant:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease

# 3. Mac 端 jarvisd 全量单元与集成测试
(cd server/jarvis && "$HOME/Library/Caches/jarvis-build/p1/venv/bin/python" -m unittest -v test_jarvis.py)
```

## 提交准则

- 保持单一提交职责清晰；
- **严禁更改 `com.macedonga.visor.lab` 应用包名**，保障真机无缝覆盖升级与配对密钥兼容；
- 构建产物、`secrets/`、签名证书、个人音频与实拍图像严禁入库，详见 [SECURITY.md](SECURITY.md)。
