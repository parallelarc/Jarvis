# Jarvis 开发检查

从 [README](README.md) 完成本机初始化。与上游 Visor 的兼容性记录见 [CLAUDE.md](CLAUDE.md)。原有代码及其修改使用仓库内的 [AGPL-3.0](LICENSE) 许可证。

## 提交前验证

```sh
./gradlew :core:assistant:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
(cd server/voice-lab && "$HOME/Library/Caches/visor-build/p1/venv/bin/python" -m unittest discover)
git diff --check
git diff --cached --check
```

修改音频链路时分别验证手动提交、取消、停流与 Hey Meta 追问。请在变更说明中区分单元测试、模拟手机和佩戴者确认的结果。改动相机时区分快门回执和实际收到的图片。真机测试前由佩戴者决定何时开麦、何时拍摄。

## 提交范围

保持每次提交目的明确。保留应用 ID 和本机服务路径的兼容性。构建输出、密钥、个人录音、照片及未清理的设备日志留在 Git 之外。详见[敏感数据处理](SECURITY.md)。
