# Jarvis 开发检查

与上游 Visor 的协议兼容性说明见 [CLAUDE.md](CLAUDE.md)。原有代码及其修改遵循仓库内的 [AGPL-3.0](LICENSE) 许可证。

## 提交前验证

```sh
export JAVA_HOME="$HOME/Library/Caches/visor-build/jdk21/Contents/Home"
./gradlew :core:assistant:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
(cd server/jarvis && "$HOME/Library/Caches/visor-build/p1/venv/bin/python" -m unittest discover -v)
git diff --check
```

## 提交范围

保持提交目的明确。保留 `com.macedonga.visor.lab` 应用 ID 兼容性。构建产物、`secrets/`、签名密钥、个人录音与照片均留在 Git 之外，详见 [SECURITY.md](SECURITY.md)。
