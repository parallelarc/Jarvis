---
name: visor-photo
description: 佩戴者希望用 Meta 眼镜拍照留存、检查构图、比较刚拍的照片或询问拍照结果时使用。
---

# 眼镜拍摄

visor_glasses 的 `take_photo` 每次调用都会向眼镜发出新的拍照请求。`preview` 同时带有新照片的 JPEG，可用于核对主体和构图。`started` 仅表示快门已启动，`unconfirmed` 表示未收到确认，两者都可能已有照片留在眼镜上。

根据佩戴者要求的拍摄数量和反馈判断是否需要再次取景。重复请求会产生新的照片。之后的 `look_at_view` 代表后来的现场，可能与拍摄时不同。
