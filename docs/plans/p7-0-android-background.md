# P7.0 · 锁屏后继续收音，在通知栏发送或取消

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/1) · [现有语音链路](../hey-meta-streaming.md)

把手机放进口袋后，已经开始的眼镜录音仍可提交，回答仍从眼镜播放。

## 生命周期

现有首页在 `ON_STOP` 和 `onDispose` 调用取消。应将会话所有权交给连接服务，页面重建仅重新订阅。由同一处消费结束事件，通知和首页都需带上本轮标识。先区分蓝牙眼镜送入的 Opus 数据和手机本机录音的权限路径。

| 情境 | 预期处理 |
| --- | --- |
| 等待声音时锁屏 | 保留本轮，收到有效音频后更新通知，失败则释放设备 |
| 正在收音时离开首页 | 通知显示收音来源、时长、发送和取消，回到首页恢复同一状态 |
| 停流且有缓存 | 标明停流，只可发送已有部分或取消 |
| 已结束却点到旧通知 | 忽略过期操作，不结束新一轮 |
| 主动停服务或进程丢失 | 尽力释放资源，不自动补发或重新开麦 |

## 真机复现

用眼镜在首页开始。说「开始，三」，锁屏后再说「加四」，从通知提交。确认听到七，核对服务端只有一次提交。第二轮改为取消并检查服务端。分别在连接中、收音中和播放中切换页面。记录小米系统版本、通知可见性和省电设置，单列系统不允许的操作。

## 代码入口

[LabTalkButton.kt](../../app/src/main/kotlin/com/macedonga/visor/home/LabTalkButton.kt) · [GlassesService.kt](../../app/src/main/kotlin/com/macedonga/visor/connection/GlassesService.kt) · [Assistant.kt](../../core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Assistant.kt)
