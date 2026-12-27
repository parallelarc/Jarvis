# 镜片网页独立实验

> **本文维护规则（Agent）**　仅维护本实验的构建开关、可复现实验方法、观测边界和清理步骤。改动时核对实验接收器、测试页、实际构建产物与真机反馈。一次性运行记录和地址不写入本文，正式产品要求见[产品规格](../../../docs/SPEC.md)。

## 隔离与准备

- 普通构建没有实验接收器。按[开发指南](../../../CONTRIBUTING.md)使用原签名并备份手机上当前安装的 APK。实验时让 `JARVIS_VERSION_CODE` 与原包一致，使用 `./gradlew -PwebProbe=true :app:assembleRelease`。只覆盖安装，勿卸载或清空数据。等待眼镜和手机恢复连接。
- 在 Mac 上运行 `python3 app/src/webProbe/serve.py`。第一行给出本机回环端口和随机路径。测试页只提供固定画布和匿名尺寸回执。经同意后只将此端口用临时 HTTPS 隧道转发，把包含完整随机路径和结尾斜杠的地址赋给 `LAB_URL`。允许的临时域名见[实验接收器](kotlin/com/parallelarc/jarvis/connection/WebProbeReceiver.kt)中的 `LAB_URL`。先用手机核对网页字节，记录预检时间，分开统计后续来自眼镜的请求。
- 仅在配对、未登录 Meta 且语音和文稿空闲时操作。提前确认允许临时添加入口和启用开发者模式。命令只由有 DUMP 权限的测试端显式发出，不注册到日常 MCP。

## 观测

```sh
web_probe() {
    "$HOME/Library/Android/sdk/platform-tools/adb" shell am broadcast --receiver-foreground \
        -n com.macedonga.visor.lab/com.parallelarc.jarvis.connection.WebProbeReceiver --es op "$@"
}
web_probe status
web_probe add --es url "$LAB_URL"
```

1. 保留初始应用数量和开发者开关值。待两项写入完成，用 `read` 请求重新读取设置，再查 `status`。等待读取完成和待写项清空，再核对数量及条目。`listRejected` 表示设置层曾记录原始值不匹配，后续回读成功时可能仍保留。`labIndex` 表示按名称和地址匹配到的位置。列表有条目不保证镜片上可以启动。
2. 分别在手动首次打开前和退出页面后测试 `open` 和 `url`，一次一个。前者向眼镜浏览器请求打开已登记的应用，后者请求设备工具打开该网址。记录启动前的页面、服务答复和网页请求。观察窗口内不要手动操作。
3. 单独测试应用列表入口 `apps`。如需控制焦点，按佩戴者反馈逐步使用 `left`、`right`、`up`、`down` 或 `back`。只有确认当前选中实验应用后，才发送 `select --ez focusConfirmed true`。手动进入、借助手势和按标识直接调起分别记录。
4. 页面请求只表示取得内容。页面在可见时经过两次动画帧回调上报 CSS 宽高、画布宽高、像素比乘一百、屏幕宽高与图案编号。佩戴者再确认四角数字、外圈白线、内圈青框和标题遮挡。不要把回执当作光学可见性证明。

## 清理

退出网页，调用 `remove`，等读回确认条目消失。调用 `restore` 恢复开发者开关，若返回已请求写入，待回读后再次调用直到收到 restored。核对应用数量和开关值与初始记录一致。关闭隧道和测试服务，覆盖装回备份，检查配对、连接及原有语音偏好。
