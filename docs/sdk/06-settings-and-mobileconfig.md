# 06 · 眼镜设备设置（`svc31` / `svc33` RLDrive）与固件 MobileConfig 读写规范

> **本文维护规则（Agent）**　设置项变化时，对照读写实现和回读结果核对类型、保护条件、生效时机与恢复方式。注明适用固件，未验证持久化的设置不得写成已保存。（[项目总纲](../../AGENTS.md)）

设备设置由 [GlassesSettings.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/GlassesSettings.kt) 和 [RlDrive.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/RlDrive.kt) 管理。固件实验参数由 [GlassesConfig.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/GlassesConfig.kt) 读写。请求受理、回读一致和重启后生效是不同结果。

[场景 12](../SPEC.md#设备与连接)保留手机管理设备的能力。离开眼镜后能访问设置页面，不能据此断言离线写入已经作用于设备。固件实验参数和现有开关也不决定面向用户开放的功能。

## 设置入口

- [设备设置目录](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/Topics.kt)限定「我的」里可见的设备设置。列表、搜索与已固定的快捷方式都按机型筛选。旧的固定项只隐藏，仍保存在本机。固件返回的新键不会自动出现在搜索中。
- 正式版只从[本地缓存](../../app/src/main/kotlin/com/parallelarc/jarvis/pairs/Looks.kt)读取镜框和镜片资料，缺失时省略，不会为了显示外观向 Meta 提交设备序列号。正式版也不弹出社交账号绑定提示。
- [语音助手页](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/AssistantSettings.kt)只加载 Jarvis 的连接和语音配置。[手机权限](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/PhoneAccess.kt)和眼镜设置向导共用权限清单，开启通知转发时才列出通知使用权。向导合并申请附近设备和 Wi-Fi 权限，照片位置由用户在导入设置中单独开启。
- [Jarvis App 开发者模式](../../app/src/main/kotlin/com/parallelarc/jarvis/outside/DeveloperMode.kt)控制手机端外部调用、实时帧和调试接口。正式版启动或恢复备份时关闭该模式，调试版保留底层开关。眼镜端的 `developer_mode` 由[网页应用登记](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/WebApps.kt)单独处理。关闭手机端模式不改写此项，也不移除已登记的应用。可用[镜片检查工具](../../app/src/webProbe/README.md#真机准备)在设置回读完成后核对 `live-status` 的 `dev` 和 `entry`。
- [诊断与日志](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/AdvancedScreen.kt)提供设备诊断、事件日志和眼镜问题报告。调试版额外提供固件分组、实验开关、请求日志以及带屏设备的虚拟手环调试。

## 眼镜配对与恢复

- **新眼镜**　[设置向导](../../app/src/main/kotlin/com/parallelarc/jarvis/setup/Onboarding.kt)使用 Meta 机主授权，用户选择一副已由 Android 配对或在附近发现的眼镜。蓝牙配对只负责建立连接。[建立配对](../../app/src/main/kotlin/com/parallelarc/jarvis/setup/Provisioner.kt)还需 Meta 签发配对凭据并由眼镜接受。写入后先标为待验证，验收时需确认真实连接和再次启动后均可用。
- **应用配置**　与 [Visor 的构建说明](https://github.com/macedonga/visor#build-from-source)相同，仓库不附带 Meta 应用配置。可由[构建环境](../../core/identity/build.gradle.kts)提供，或在向导中选择自有、获授权的专用 `.properties` 文件。[配置读取器](../../app/src/main/kotlin/com/parallelarc/jarvis/login/PairingClients.kt)只接收一套完整的 `JARVIS_META_HW_TOKEN`、`JARVIS_META_AR_TOKEN`、`JARVIS_META_FRL_TOKEN`，也兼容同一组旧前缀 `VISOR_`。文件最多 8 KiB，不能混入其他配置。导入值只在本次向导中使用。配置齐全仅表示可以发起授权，不能代替 Meta 的验证。
- **已有眼镜**　临时停用选「断开连接」。「忽略这副眼镜」会删除手机保存的配对密钥。提前在「备份与恢复」单独导出加密配对备份并妥善保存密码。普通设置备份不包含密钥。密钥被拒绝时，先检查是否有同一副眼镜的有效备份，避免再次换绑。
- **配对恢复**　[配对专用恢复](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/PairRecovery.kt)只从加密备份中读取单副眼镜的身份，不导入登录会话或其他设置。无本地记录时，文件需包含唯一一副眼镜或明确的当前设备。已有记录时只允许在断开状态确认同一副眼镜的密钥更新。换机后可能还需要在 Android 中完成蓝牙配对。眼镜已重置或更换机主时，旧备份可能失效。

---

## 1. 运行时设备设置（`svc31` 与 `svc33`）

### 1.1 读取与写入

连接就绪后，通过 `svc33` 同步设置命名空间。`SettingsState.readAt` 表示已有读取结果。`write` 根据目录信息选择 `svc31` 或 `writeDrive`，`writeQuietly` 只改变界面如何呈现写入结果，同样可能引发状态更新。

### 1.2 回读、重试与去重

1. `svc31` 提交后检查 `pending`。在 `greatwhite` 上观察到过 `0xc001` 或收到应答但值未变的情况。不能仅凭发送成功断定设备已应用。
2. 收到确认可触发回读。未收到确认时也会在 `SETTLE_MILLIS + 500` 毫秒后发起回读。超过等待窗口且回读不一致时，符合条件的键才经 `svc33` 重试。看 `retried` 和回读值确认结果。
3. 禁止在 `glassesSettings.state.collect` 中无去重地调用 `writeQuietly`。写入会反过来触发状态变化。[JarvisBridge.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 先投影相关字段并用 `distinctUntilChanged()` 去重，`ensureGlassesWakeArmed` 还会检查设备、接管配置和录入状态组成的签名 `lastArmedWakeSig`。

### 1.3 受保护的设置

- `canWriteSetting` 阻止通过通用设置写入关闭 `wakeword_enabled` 的值。停用 Jarvis 接管时也应保留硬件唤醒能力。具体开关组合见[唤醒手册](03-voice-wake-and-audio.md)。
- `sg_disable_thermal_shutdown` 在 `PROTECTED` 中，保持只读，禁止写入。

---

## 2. 固件实验参数（`MobileConfig`）

`wearables_robusta.demo_enabled` 等固件开关使用 `MobileConfig` 的 `mctables` 参数表。读写时先确认设置来源，避免误走 RLDrive。

### 2.1 读取参数表（`config_read`）

1. 不同设备和固件的 `slot` 索引可能不同。写入前必须先针对该副眼镜读取最新参数表。缓存按设备隔离，禁止跨设备混用。
2. 基线设备上出现过轻量报告被拒的情况。可通过 `glassesConfig.readOverWifi(live)` 拉取诊断包，核对 `params` 和报告中的 `reported`。

### 2.2 覆写参数表与生效周期（`config_set`）

1. `GlassesConfig.tables` 按 `McParam.type` 检查传入值。类型 `1` 接受 `Boolean`，`2` 接受 `Long` 或 `Int`，`3` 接受 `String`，`4` 接受 `Number`。底层构表时跳过未知键和类型不符的值。桥接入口还会在发送前检查，可能返回 `UNKNOWN_PARAMS` 或 `TYPE_MISMATCH`。
2. **打包推送**　`glassesConfig.send(changes)` 基于刚读出的基线表生成一对覆写 `mctables`，打包为 ZIP 后通过 `svc20` Airship 的 `"mobileconfig"` 通道发给眼镜。
3. **生效验证**　写入后 `values[key]` 的变化仅说明期望值已更新。某些开关（如 `ROBUSTA`）可能需要眼镜重启才能生效，须用新报告中的 `reported[key]` 和对应功能核对。
4. `config_set` 在请求回读时返回的 `confirmed` 说明是否取得新报告。`landed` 还要求报告值与请求值相符。两个字段均不代表用户授权。这些是设备设置接口。[目标工具](../MCP.md#目标工具清单)仅查询相关运行状态，不提供通用设置写入。
