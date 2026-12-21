# P9.2 · 在眼镜显示会话列表，用手机或手表导航

[需求与验收清单](https://github.com/parallelarc/Jarvis/issues/8) · [现有语音链路](../hey-meta-streaming.md)

不佩戴 Meta 手环，也可在眼镜上看到当前会话、翻页选择并发起语音追问。

## 两步验证显示

先用固定中文样例验证 Toolkit 授权、`show`、状态回执和关闭。记录固件、授权流程、能否正常显示中文，以及屏幕休眠后能否恢复。需要佩戴者确认实际画面。再将列表接到会话目录。

### 建议画面

```text
选择会话                  1 / 2
✓ 语音测试       Jarvis   2 分钟前
> 阅读计划       个人     1 小时前
  修复构建       示例     忙碌
上一页       确认       下一页
```

勾选代表当前绑定，箭头代表移动中的焦点。每次确认使用本页的稳定会话 ID。手机和手表给出上移、下移、翻页、确认和返回，保留独立于语音按钮的导航状态。

### 佩戴验收

全程不使用 Meta 手环。展示跨两页的同名条目，选择第二页，听到该会话的回答后再返回列表。模拟授权被拒、显示会话被固件结束及媒体播放争用。确保返回手机仍能选会话，退出时释放布局。若经 MCP 调用，分别报告请求受理和显示确认。

## 代码入口

[ToolkitSession.kt](../../app/src/main/kotlin/com/macedonga/visor/dat/ToolkitSession.kt) · [glasses_mcp.py](../../server/voice-lab/glasses_mcp.py) · [glasses_bridge.py](../../server/voice-lab/glasses_bridge.py)
