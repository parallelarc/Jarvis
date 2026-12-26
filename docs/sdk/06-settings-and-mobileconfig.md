# 06 · 眼镜设备设置（`svc31` / `svc33` RLDrive）与固件 MobileConfig 读写规范

> **本文维护规则（Agent）**　设置项变化时，对照读写实现和回读结果核对类型、保护条件、生效时机与恢复方式。注明适用固件，未验证持久化的设置不得写成已保存。（[项目总纲](../../AGENTS.md)）

设备设置由 [GlassesSettings.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/GlassesSettings.kt) 和 [RlDrive.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/RlDrive.kt) 管理。固件实验参数由 [GlassesConfig.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/GlassesConfig.kt) 读写。请求受理、回读一致和重启后生效是不同结果。

[场景 12](../SPEC.md#设备与连接)保留手机管理设备的能力。离开眼镜后能访问设置页面，不能据此断言离线写入已经作用于设备。固件实验参数和现有开关也不决定面向用户开放的功能。

---

## 1. 运行时设备设置（`svc31` 与 `svc33`）

### 1.1 读取与写入

连接就绪后，通过 `svc33` 同步设置命名空间。`SettingsState.readAt` 表示已有读取结果。`write` 根据目录信息选择 `svc31` 或 `writeDrive`，`writeQuietly` 只改变界面如何呈现写入结果，同样可能引发状态更新。

### 1.2 回读、重试与去重

1. `svc31` 提交后检查 `pending`。在 `greatwhite` 上观察到过 `0xc001` 或收到应答但值未变的情况。不能仅凭发送成功断定设备已应用。
2. 收到确认可触发回读。未收到确认时也会在 `SETTLE_MILLIS + 500` 毫秒后发起回读。超过等待窗口且回读不一致时，符合条件的键才经 `svc33` 重试。看 `retried` 和回读值确认结果。
3. 禁止在 `glassesSettings.state.collect` 中无去重地调用 `writeQuietly`。写入会反过来触发状态变化。[JarvisBridge.kt](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 先投影相关字段并用 `distinctUntilChanged()` 去重，`ensureGlassesWakeArmed` 还会检查设备、接管配置和录入状态组成的签名 `lastArmedWakeSig`。

### 1.3 受保护的设置

- 禁止关闭 `wakeword_enabled`。`ensureGlassesWakeArmed` 会尝试恢复该值，但通用写入路径的 `PROTECTED` 集合没有覆盖它。停用 Jarvis 接管时也应保留硬件唤醒能力。具体开关组合见[唤醒手册](03-voice-wake-and-audio.md)。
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
4. `config_set` 在请求回读时返回的 `confirmed` 说明是否取得新报告。`landed` 还要求报告值与请求值相符。两个字段均不代表用户授权。涉及 Codex 询问时另查[操作与确认](../SPEC.md#操作与确认)。
