# Jarvis 开发指南

> **本文维护规则（Agent）**　验收、构建、测试、提交流程或版本派生变化时，对照产品规格、构建脚本、持续集成和实际钩子更新步骤与示例。可由代码查询的完整清单保留在对应实现中。（[项目总纲](AGENTS.md)）

以下命令从仓库根目录执行。先核对已有改动，按[产品体验规格](docs/SPEC.md)确定验收场景，组件名称沿用[项目术语](docs/SPEC.md#项目术语)。涉及系统边界时查[架构说明](docs/ARCHITECTURE.md)，修改设备和桥接代码前按 [SDK 索引](docs/sdk/README.md) 阅读分册。

## 选择验证范围

- 修改用户体验时，记录场景编号、复现步骤、实际表现和未验证项。跨端问题分别说明眼镜呈现、手机采集、Codex 输入或设备回执，以本次改动所涉及的环节为限。
- 对照[实现差距](docs/ARCHITECTURE.md#当前实现与差距)选择反例。例如修改媒体导入时，也要验证手动拍照后问无关问题，检查预览和原图是否留在本地，以及语音请求是否夹带照片。
- 现有测试可能只复现旧行为。实现变化更新受影响的测试、分册和差距记录。只有用户确认的需求变化才更新 SPEC。
- 仅改文档无需部署。按下文检查文档，并核对首页、总纲、架构和分册中指向同一场景的结论。

## 1. 启用仓库钩子

```sh
git config core.hooksPath .githooks
git config --get core.hooksPath
```

[提交前检查](.githooks/pre-commit)核对总纲软链接、暂存文件、敏感内容、空白与冲突标记。[提交消息检查](.githooks/commit-msg)校验标题、署名和破坏性变更说明。手动审阅暂存内容仍要排除无关改动。

## 2. 构建与测试

Android 使用 JDK 21、Android SDK 和仓库的 Gradle Wrapper。以下为本机已有环境的路径，构建任务与 [Android 工作流](.github/workflows/build.yml) 对照维护。

```sh
export JAVA_HOME="$HOME/Library/Caches/jarvis-build/jdk21/Contents/Home"
./gradlew :core:assistant:testDebugUnitTest :core:settings:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

**手机语音合成**　要在 arm64 手机上使用 NeuTTS，首次构建前准备含子模块的 [NeuTTS 源码](https://github.com/neuphonic/neutts) 和 [Mini 1 模型](https://huggingface.co/neuphonic/neutts-mini-1)，遵守随附许可。将两个目录分别设为 `NEUTTS_SRC` 和 `NEUTTS_MODELS`。模型目录保留 `neutts-backbone-q8_0.gguf`、`neutts-decoder-q8_0.gguf`、`LICENSE`、`THIRD_PARTY_NOTICES.md` 和 `licenses/`。配置 `ANDROID_HOME`、`ANDROID_NDK`（r28 以上），确保 JDK、CMake 和 Python 3 可用。

```sh
NEUTTS_TELEMETRY_DEFAULT=0 NEUTTS_TELEMETRY_URL="" "$NEUTTS_SRC/runtime/scripts/build_android.sh"
bash app/prepare-neutts.sh "$NEUTTS_SRC" "$NEUTTS_MODELS"
./gradlew :app:assembleRelease
```

[准备脚本](app/prepare-neutts.sh)校验两个权重的 SHA-256，把原生库、模型、Mei 音色和许可放到本地 `.gradle/neutts`。改动 JNI、更换运行库或从多音色包升级时重新运行准备脚本。权重与生成物不入库。内置模型的构建固定使用本地 Mei 离线播报，升级时自动迁移旧音色选择；未准备模型的开发构建回落到小爱，需要手机已安装小爱语音引擎及离线中文音色。详见[合成、播放与翻页](docs/sdk/03-voice-wake-and-audio.md#合成播放与翻页)。

[NeuTTS 测试](app/src/test/kotlin/com/parallelarc/jarvis/jarvis/NeuTtsTest.kt)覆盖固定 Mei 音色解析与迁移、时间与缩写读法、长句切分和失败或取消时不切换引擎。[小爱合成测试](app/src/test/kotlin/com/parallelarc/jarvis/jarvis/XiaoAiTtsTest.kt)覆盖服务和音色筛选、音频完整性。真机验证时，先用固定合成文本静默核对分句首尾，再在真实问答中核对眼镜播报完整度。旧的[语音合成测试](app/src/test/kotlin/com/parallelarc/jarvis/jarvis/PhoneNeuralTtsTest.kt)包含在线服务连通性检查，不能证明所选音色或眼镜的实测表现。

改动镜片全屏显示时，分别用[桌面原型](prototypes/lens/README.md)检查布局，按[镜片测试说明](app/src/webProbe/README.md#本机验证)运行页面测试和工具包构建。真机验收时分开核对[前台显示交接](docs/sdk/05-display-hud-and-virtual-band.md#手动打开全屏应用)、[长连接](app/src/webProbe/README.md#通过已连接的-mac-验证联网)和 Codex 的实际回答。

Jarvis Connector 测试在独立进程中运行。首次准备环境或依赖变更时执行第一行，会[注册当前用户的命令](server/jarvis/README.md#命令和-python-环境)。日常回归只需第二行，从仓库运行可确保测试当前检出的代码。常驻服务加载新代码的方法见[服务手册](server/jarvis/README.md)。

```sh
./install.sh
server/jarvis/jarvis.sh test
```

更新 Mac 依赖时核对直接导入与[直接依赖](server/jarvis/requirements.in)，在 macOS 上进入 `server/jarvis`，使用 `uv pip compile --python 3.12 --no-header --no-annotate --no-emit-index-url requirements.in -o requirements.txt` 刷新[锁定清单](server/jarvis/requirements.txt)。回到仓库根目录验证全新环境的安装与完整测试。

仅改文档时，检查维护规则、相对链接、命令和源码引用。以下命令可核对软链接和 Git 已跟踪的变更，新文件另行检查。

```sh
test -f AGENTS.md && test ! -L AGENTS.md
test -L CLAUDE.md && test "$(readlink CLAUDE.md)" = AGENTS.md
git diff --check
git diff --cached --check
```

## 3. 覆盖安装到已有配对的手机

仅在任务包含真机安装时执行。保持 [Android 构建配置](app/build.gradle.kts) 的 `applicationId` 和已安装应用的签名身份。配对私钥与虚拟手环身份依赖应用数据。构建成功不一定已有签名，未配置签名时的 Release 包不能直接覆盖安装。

本机实验室使用 PKCS12。以下命令继承上节的 `JAVA_HOME`，从本机文件加载口令并动态解析私钥别名。在子 shell 中执行，不回显凭据。

```sh
(
  set -e
  set +x
  export JARVIS_KEYSTORE="$HOME/.android/jarvis-lab/lab.p12"
  JARVIS_KEYSTORE_PASSWORD="$(tr -d '\r\n' < "$HOME/.android/jarvis-lab/lab.pass")"
  export JARVIS_KEYSTORE_PASSWORD
  JARVIS_KEY_ALIAS="$("$JAVA_HOME/bin/keytool" -J-Duser.language=en -list \
    -keystore "$JARVIS_KEYSTORE" -storetype PKCS12 \
    -storepass:env JARVIS_KEYSTORE_PASSWORD | awk -F, '/PrivateKeyEntry/ {print $1; exit}')"
  test -n "$JARVIS_KEY_ALIAS"
  export JARVIS_KEY_ALIAS
  ./gradlew :app:assembleRelease
  "$HOME/Library/Android/sdk/platform-tools/adb" install -r app/build/outputs/apk/release/app-release.apk
)
```

安装失败时先查目标设备、版本和签名。安装成功后再核对应用数据、配对和重连。

## 4. 提交规范

首行格式为 `<type>(<scope>)[!]: <subject>`。冒号后恰好一个空格，首行至多 72 个字符，描述至少 4 个字符，结尾不加中英文句号。有正文时空出第二行。每次提交只表达一个意图，不附加 AI 署名、联署尾注、机器人邮箱或生成工具水印。

类型与模块允许值分别见 [commit-msg](.githooks/commit-msg) 的 `ALLOWED_TYPES` 和 `ALLOWED_SCOPES`。选择受影响的具体模块，例如唤醒用 `wake`、播放用 `audio`、跨端消息用 `bridge`。不要使用整个应用或仓库名称作为模块。

```text
docs(docs): 说明设备设置的回读条件
```

通信协议不兼容、持久化配置迁移或外部接口破坏性变更，标题必须带 `!`，正文或页脚必须同时包含 `BREAKING CHANGE:` 以及影响和迁移办法。两项标记必须配对。

```text
refactor(bridge)!: 调整设备能力字段

BREAKING CHANGE: 旧客户端无法识别新字段。升级客户端后再启用新格式。
```

## 5. 版本与发布

- Tag 操作遵循[总纲的授权要求](AGENTS.md)。命名格式为 `vYY.MMDD.HHMM`，使用上海时区（UTC+8）。同一分钟内有多个 Tag 时追加 `.N` 序号。
- [Android 版本派生](app/build.gradle.kts) 默认读取 `git describe --tags --always` 和提交时间。`JARVIS_VERSION_NAME` 与 `JARVIS_VERSION_CODE` 可分别覆盖。核对同分钟序号时注意 `deriveVersionCode` 将序号限制在 0 至 9，超出范围可能产生重复版本码。
- [Mac 版本派生](server/jarvis/codex_hub.py) 优先读取 `JARVIS_VERSION_NAME`，未指定时尝试从 Git 派生。版本计算以各端代码为准，发布时核对最终产物。
