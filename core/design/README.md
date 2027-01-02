# 手机客户端设计系统

> **本文维护规则（Agent）**　手机界面职责或共享样式变化时，对照产品规格、模块导出项、随包资源和许可文件更新用法与分发要求。单个页面的视觉调整留在对应模块。（[项目总纲](../../AGENTS.md)）

## 应用标志

沿用镜片标题左侧的[五条青色声波线](../../docs/logo/jarvis-wave.svg)，保留原有的高低、间距、圆头和颜色 `#43E3FB`。系统单色图标保留轮廓，由系统着色。

## 主题与颜色

手机界面使用极夜黑背景和电光青强调色。通过 [JarvisTheme](src/main/kotlin/com/parallelarc/jarvis/core/design/Theme.kt) 访问 `Jarvis.colors` 和 `Jarvis.type`。具体色值在 [Color.kt](src/main/kotlin/com/parallelarc/jarvis/core/design/Color.kt) 维护，业务页面不要另写一套固定色值。

| 用途 | 主题属性 |
| --- | --- |
| 页面背景、表面与抬高的内容 | `canvas`、`surface`、`raised` |
| 控件、细分隔线 | `control`、`hairline` |
| 选中状态与主要操作 | `accent`、`accentDim` |
| 录音与告警信号 | `signal` |
| 主要文字、次要说明与辅助信息 | `textPrimary`、`textSecondary`、`textTertiary` |

## 字体与设备边界

标题、正文、标签和数字读数选择 [Type.kt](src/main/kotlin/com/parallelarc/jarvis/core/design/Type.kt) 中对应的语义样式。Inter 可变字体随 [字体资源](src/main/res/font/inter.ttf) 分发，保留随包的 [OFL 许可证](src/main/assets/licenses/inter-ofl.txt)。

- 按[场景 06](../../docs/SPEC.md#媒体与留存)设计手机历史中的阅读与回听。分清历史记录、眼镜连接与当前收音状态，回看内容不应触发新一轮问答。
- 按[场景 12、15](../../docs/SPEC.md#设备与连接)确定 3D 眼镜舞台的展示范围，区分设备设置、调试入口和面向佩戴者的操作。现有手机输入控件不作为新增交互的范例。
- 手机预览和实际镜片的显示条件不同。镜片尺寸、换行和分页见[显示手册](../../docs/sdk/05-display-hud-and-virtual-band.md)。
