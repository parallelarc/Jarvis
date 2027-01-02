# 06 · 眼镜设备设置（`svc31` / `svc33` RLDrive）与固件 MobileConfig 读写规范

> **本文维护规则（Agent）**　设置项变化时，对照读写实现和回读结果核对类型、保护条件、生效时机与恢复方式。注明适用固件，未验证持久化的设置不得写成已保存。（[项目总纲](../../AGENTS.md)）

设备设置由 [GlassesSettings.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/GlassesSettings.kt) 和 [RlDrive.kt](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/RlDrive.kt) 管理。固件实验参数由 [GlassesConfig.kt](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/GlassesConfig.kt) 读写。请求受理、回读一致和重启后生效是不同结果。

[场景 12](../SPEC.md#设备与连接)保留手机管理设备的能力。离开眼镜后能访问设置页面，不能据此断言离线写入已经作用于设备。固件实验参数和现有开关也不决定面向用户开放的功能。

## 设置入口

- [「我的」页面](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/SettingsScreen.kt)采用极简固定入口，移除搜索框、快捷磁贴、独立提词器及[设备设置目录](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/Topics.kt)中的全部原生固件分类，只保留 Mac 连接、思考强度、唤醒词、眼镜、Wi-Fi 网络（仅带屏设备）、手机权限、配对备份与恢复、语言、诊断与日志和关于。其中「思考强度」提供轻度（`low`）、均衡（`medium`，默认）、深度（`high`）、极深（`xhigh`）四档，修改后即时持久化并同步给已连接的 Mac。旧的固定项和设置数据保留在底层，固件返回的新键不会出现在界面中。
- [语言](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/AppLanguage.kt)提供「跟随系统」「简体中文」和「English」。Android 13 及以上与系统应用语言同步，旧版使用应用本地偏好。升级时优先保留已有系统选择，跟随系统会清除应用覆盖。[镜片语言](05-display-hud-and-virtual-band.md#界面语言)独立于眼镜固件的区域、唤醒词和语音模型。
- 核心行为（启用 Jarvis、Tailscale 自动跟随、语音唤醒、按眼镜页面状态同步原生唤醒音、连续追问、镜片显示与翻页、关闭播报中插话、本地 Mei 离线播报、关闭手机通知转发、充电时自动导入、导入后清理眼镜、按机型自动防抖）在底层锁定为固定默认，不允许用户更改，升级时自动归一化。
- 正式版只从[本地缓存](../../app/src/main/kotlin/com/parallelarc/jarvis/pairs/Looks.kt)只读展示镜框和镜片资料，缺失时省略，不提供手动换镜片颜色，也不会为了显示外观向 Meta 提交设备序列号。正式版也不弹出社交账号绑定提示。
- [Mac 连接页](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/AssistantSettings.kt)显示当前 Mac 和连接测试。「高级网络设置」管理连接方式、直连地址和访问令牌。已配对云端主机可选「自动」「仅 IPv6」「仅 Tailscale」。原先启用的 IPv6 优先开关升级为「自动」，「仅 IPv6」在没有有效地址或令牌时也不回退。[唤醒词页](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/WakeWord.kt)自动完成硬件唤醒与音素引擎准备，不再暴露关闭或手动切换按钮。[手机权限](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/PhoneAccess.kt)和眼镜设置向导共用 4 项基础权限（附近设备、麦克风、通知、附近 Wi-Fi），不再请求通知使用权。向导合并申请附近设备和 Wi-Fi 权限。
- [Jarvis App 开发者模式](../../app/src/main/kotlin/com/parallelarc/jarvis/outside/DeveloperMode.kt)控制手机端外部调用、实时帧和调试接口。正式版启动或恢复备份时关闭该模式，调试版保留底层开关。眼镜端的 `developer_mode` 由[网页应用登记](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/WebApps.kt)单独处理。关闭手机端模式不改写此项，也不移除已登记的应用。可用[镜片检查工具](../../app/src/webProbe/README.md#真机准备)在设置回读完成后核对 `live-status` 的 `dev` 和 `entry`。
- [诊断与日志](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/AdvancedScreen.kt)提供设备诊断、事件日志和眼镜问题报告。调试版额外提供固件分组、实验开关、请求日志以及带屏设备的虚拟手环调试。
- [手机权限](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/PhoneAccess.kt)忽略空的授权结果。系统不再提供请求窗口时先询问用户，再打开应用设置。
- [底部弹窗](../../app/src/main/kotlin/com/parallelarc/jarvis/settings/Kit.kt)在返回手势完成后关闭。备份解锁和 Wi-Fi 保存期间同时限制返回、遮罩点击和下拉，保持处理结果可见。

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
4. 原生唤醒音单独按页面和佩戴状态管理。基线 Display 上，`wakeword_sound_enabled` 经 `svc31` 写入后回读仍为关闭，经 `svc33` 重试后才回读开启，全程约 5 秒。因此此键直接调用 `writeDrive`，比较目标值、在途值和回读值，退出时可撤回尚未确认的开启请求。基线设备改用直写后，实测从进入允许唤醒状态到回读开启约 1.4 秒，重连时页面未连接到回读关闭约 2.1 秒。回读不证明耳边已发声。

### 1.3 受保护的设置

- `canWriteSetting` 阻止通过通用设置写入关闭 `wakeword_enabled` 的值。停用 Jarvis 接管时也应保留硬件唤醒能力。具体开关组合见[唤醒手册](03-voice-wake-and-audio.md)。
- [可选后台功能清单](../../core/settings/src/main/kotlin/com/parallelarc/jarvis/core/settings/MetaBackground.kt)中的布尔键只允许写入 `false`。设置页只读，备份导出与恢复跳过这些键，原始对象写入也受限。含 Muse（`hatch_enabled`）、Meta 原生追问、被动采集、额外数据共享、位置和 Wi-Fi 众包、Meta 语音留存及通讯录与通话记录同步。手机端不再监听通讯录变化或重连后自动同步。已有联系人和 Jarvis 留档保留。
- 复用已有的设置读取和眼镜主动同步。只处理当前配对的回报，增量未提到的键不推断为已开启。完成 Display 全量读取后才处理未写入且目录默认开启的项目。跳过等待回读和本次连接中已拒绝的键，避免反复写入耗电。设备未提供可读设置时不能确认关闭。
- 硬件唤醒、Jarvis 连续追问、按需取景、录制指示、温控和系统更新独立保留。原生追问与 Jarvis 的 [startLocalFollowUpTurn](../../app/src/main/kotlin/com/parallelarc/jarvis/jarvis/JarvisBridge.kt) 分开控制。相机路径仍需 [CameraSync](../../app/src/main/kotlin/com/parallelarc/jarvis/connection/CameraSync.kt) 管理的两个开关。录屏时延和自定义唤醒的实测范围见[眼镜系统语音提示](03-voice-wake-and-audio.md#眼镜系统语音提示)。
- `sg_disable_thermal_shutdown` 在 `PROTECTED` 中，保持只读，禁止写入。

---

## 2. 固件实验参数（`MobileConfig`）

`wearables_robusta.demo_enabled` 等固件开关使用 `MobileConfig` 的 `mctables` 参数表。读写时先确认设置来源，避免误走 RLDrive。

### 2.1 读取参数表（`config_read`）

1. 不同设备和固件的 `slot` 索引可能不同。写入前必须先针对该副眼镜读取最新参数表。缓存按设备隔离，禁止跨设备混用。
2. 基线设备上出现过轻量报告被拒的情况。可通过 `glassesConfig.readOverWifi(live)` 拉取诊断包，核对 `params` 和报告中的 `reported`。

### 2.2 覆写参数表与生效周期（`config_set`）

[可选预取与遥测参数](../../core/media/src/main/kotlin/com/parallelarc/jarvis/core/media/MetaBackgroundConfig.kt)按精确键名和布尔类型匹配。写表和恢复基线时关掉其中开启的项目，不创建不存在的参数。不会为此在每次重连时拉取报告。重置或升级固件后重新读取核对。开关状态只证明配置，实际后台活动与续航变化需另行测量。

1. `GlassesConfig.tables` 按 `McParam.type` 检查传入值。类型 `1` 接受 `Boolean`，`2` 接受 `Long` 或 `Int`，`3` 接受 `String`，`4` 接受 `Number`。底层构表时跳过未知键和类型不符的值。桥接入口还会在发送前检查，可能返回 `UNKNOWN_PARAMS` 或 `TYPE_MISMATCH`。
2. **打包推送**　`glassesConfig.send(changes)` 基于刚读出的基线表生成一对覆写 `mctables`，打包为 ZIP 后通过 `svc20` Airship 的 `"mobileconfig"` 通道发给眼镜。
3. **生效验证**　写入后 `values[key]` 的变化仅说明期望值已更新。某些开关（如 `ROBUSTA`）可能需要眼镜重启才能生效，须用新报告中的 `reported[key]` 和对应功能核对。
4. `config_set` 在请求回读时返回的 `confirmed` 说明是否取得新报告。`landed` 还要求报告值与请求值相符。两个字段均不代表用户授权。这些是设备设置接口。[目标工具](../MCP.md#目标工具清单)仅查询相关运行状态，不提供通用设置写入。
