# 验证清单：蓝牙开关联动 / 发送按钮 / 相框名显示简化

## 静态与编译
- [x] `BTManager.setBtPowered` 已实现，`refreshScanDemand` 条件含 `btPowered`。
- [x] `FrameService` 注册/反注册 `ACTION_STATE_CHANGED`，ON/OFF 分支与日志齐全。
- [x] `btn_send` 新增，默认禁用；item 点击改为选中；发送仍走 `startSend` 原流程。
- [x] `displayName` 仅用于列表显示，`nameOf` 未改动。
- [x] `.\gradlew.bat assembleDebug --offline` BUILD SUCCESSFUL（50s）。
- [x] APK 存在：`D:\zuk\trae\picShow\app\build\outputs\apk\debug\app-debug.apk`
- [x] 大小 7,325,659 字节；2026-11-06 13:54:26；SHA256 `BD91110E080D150F73A503F8EE94223B62C5148FC94C9F692A17B3671A8770CD`。
- [x] resources.arsc 含 `share_selected` / `已选择` / `选择设备后点击发送`；classes9.dex 含 `bt state changed`。

## 待上机验证
- [ ] 蓝牙关→开：扫描/广播数秒内恢复，日志 `bt state changed: ON`。
- [ ] 蓝牙关：无残留扫描注册；遥控开关开+蓝牙重开自动恢复。
- [ ] 遥控开关关+蓝牙开：不扫描。
- [ ] 按钮未选中禁用、选中启用、发送中禁用、成功后禁用并清空选中、失败可重试。
- [ ] 列表名称缩短且同型号可区分；按名匹配、P2P 连接、历史组缓存正常。
