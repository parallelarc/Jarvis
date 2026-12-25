# 06 · 眼镜设备设置（`svc31` / `svc33` RLDrive）与固件 MobileConfig 读写规范

本文档说明 Meta 眼镜两套完全不同的配置存储体系：**运行时设备设置（Settings / RLDrive，立即生效）** 与 **固件级实验开关表（MobileConfig，通常重启眼镜后生效）**。

对应源码：`core/settings/GlassesSettings.kt`、`core/settings/RlDrive.kt`、`core/media/GlassesConfig.kt`。

---

## 1. 运行时设备设置：`svc31` 与 `svc33`（RLDrive）双通道机制

### 1.1 读取机制（4 大命名空间全量同步）

连接就绪（`LinkState.READY`）后，`GlassesSettings` 通过 `svc33`（`SVC_RLDRIVE`）一次性读取 4 个命名空间的全部键值对象（在 `greatwhite` `v131` 上共约 114 个设置对象，默认落入 `<deviceUuid>@individual_device_settings`），完成后更新 `SettingsState.readAt`。

### 1.2 `v131` 固件写入回退时序（为什么严禁在 `collect` 中无节流写设置！）

在 `greatwhite` `v131` 固件上调用 `glassesSettings.write(key, value)` 或 `writeQuietly(key, value)` 时，内部会发生以下两阶段时序：
1. 若该键在旧版 schema 中有 `svc31` 字段号，先向 `svc31` 发送变更；但 `v131` 固件对许多键会在 `svc31` 返回错误码 `0xc001`（或表面 ACK 实际丢弃），此时 `SettingsState.pending` 会立即变化触发 `state` 流更新；
2. 等待约 `3.5s`（`SETTLE_MILLIS`）回读校验发现眼镜仍保留旧值后，`GlassesSettings` 自动将该键标记为走 **RLDrive 直写（`svc33` `Writing <key> = <val> into <uuid>@individual_device_settings`）**，此时才真正落盘成功并打印 `<key> is now <val>`。

> **防死循环铁律**：如果在 `glassesSettings.state.collect { ... }` 中直接根据当前值调用 `writeQuietly`，每次 `pending` 映射变动都会再次触发 `collect`，导致在 `3.5s` 窗口内以 **20Hz 狂发 `svc31 0xc001`**！
> - **标准写法**（见 `JarvisBridge.ensureGlassesWakeArmed`）：对收集流使用 `.map { (it.readAt != null) to (it.stored["target_key"] ?: "") }.distinctUntilChanged()`，并在函数入口维护签名门控 `lastArmedWakeSig`，同一连接周期只执行一次校准。

### 1.3 安全保护键

- **`sg_disable_thermal_shutdown`** 在 `GlassesSettings.kt` 中被硬编码列入 `PROTECTED` 只读保护集，任何代码均禁止写入该键，确保眼镜皮肤温度过热保护永远有效。

---

## 2. 固件级实验开关表：`MobileConfig`（`GlassesConfig.kt`）

像 `wearables_robusta.demo_enabled`（原生 12.2MP 远程实体快门）或 `assistant_on_sn.mmai_onframe_killswitch` 这类底层固件特性开关**不在 RLDrive 中**，而是存储在眼镜的 `MobileConfig`（`mctables`）二进制参数表里。

### 2.1 读取参数表（`config_read`）

1. 由于不同固件构建号的 `slot` 索引完全不同，**写入任何 `MobileConfig` 前必须先针对该副眼镜读取一次最新参数表**（按眼镜序列号隔离缓存在 `files/mobileconfig/<serial>/` 下，严禁跨眼镜混用！）；
2. 在 AirShield 16（`v131`）固件上，轻量报告被拒，需通过 `glassesConfig.readOverWifi(live)` 临时挂载 Wi-Fi Direct 拉取诊断包（约 15 秒，纯蓝牙回退约 2~3 分钟），解析出完整的 `params: Map<String, McParam>` 与当前生效值 `reported`。

### 2.2 覆写参数表与生效周期（`config_set`）

1. **严格类型匹配**：`McParam.type` 仅接受对应类型，类型不符会被静默丢弃：
   - `1`：`Boolean`
   - `2`：`Long`（64-bit 整数）
   - `3`：`String`
   - `4`：`Double`
2. **打包推送**：`glassesConfig.send(changes)` 基于刚读出的基线表生成一对覆写 `mctables`，打包为 ZIP 后通过 `svc20` Airship 的 `"mobileconfig"` 通道发给眼镜。
3. **重启生效验证**：绝大多数固件开关（含 `ROBUSTA`）在写入后 `values[key]` 立即变为新值，但需**物理重启一次眼镜**（合上镜腿放入充电盒或电源开关重启）后，新一次报告中的 `reported[key]` 才会变为新值并正式生效。
