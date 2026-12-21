---
name: visor-device
description: 佩戴者询问 Meta 眼镜电量、音量、剩余空间或希望控制眼镜显示、播放和导航等设备功能时使用。
---

# 眼镜设备与操作

visor_glasses 的 `get_status` 读取手机最近收到的电池、充电盒、音量、相机和存储数据。缺少某项表示设备未上报它。

`list_device_tools` 读取当前固件在眼镜会话中实际提供的 MCP 名称与参数。用 `call_device_tool` 传入完整名称和 arguments 对象。不同固件的名称和单位可能不同。操作后可利用返回值或状态回读核对结果。未收到回执时，操作有可能已经生效。
