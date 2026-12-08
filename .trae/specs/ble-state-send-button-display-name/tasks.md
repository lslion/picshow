# 任务清单：蓝牙开关联动 / 发送按钮 / 相框名显示简化

## 阶段 A：蓝牙开关即时联动
- [x] A1. `BTManager.java`：新增 `btPowered` 字段与 `setBtPowered(boolean)`；`refreshScanDemand()` 条件加入 `btPowered`。
- [x] A2. `FrameService.java`：`import android.bluetooth.BluetoothAdapter;`，新增 `btStateReceiver`。
- [x] A3. `FrameService.onCreate`：`screenReceiver` 注册后注册 `ACTION_STATE_CHANGED`（`RECEIVER_EXPORTED`）。
- [x] A4. `FrameService.onDestroy`：反注册 `btStateReceiver`（try/catch）。
- [x] A5. `btStateReceiver`：`STATE_ON` → `setBtPowered(true)` + `updateSlot` + `syncAdvertising`；`TURNING_OFF/OFF` → `setBtPowered(false)` + `updateSlot` + `adv.stop()`；日志 `bt state changed: ON/OFF -> scan=..., adv=...`。

## 阶段 B：发送按钮
- [x] B1. `activity_share.xml`：底部面板新增 `btn_send`（默认 `enabled=false`，文案 `@string/share_send_to`）。
- [x] B2. `item_share_device.xml`：尾部"发送"改为 `tv_dev_tag`（默认 invisible，文案 `@string/share_selected`）。
- [x] B3. `strings.xml`：新增 `share_selected`；更新 `share_photo_summary` 文案。
- [x] B4. `ShareActivity`：新增 `btnSend` / `selected` 字段，`onCreate` 绑定并设置点击。
- [x] B5. `ShareActivity`：新增 `selectDevice` / `updateSendButton`；item 点击改为选中；`refreshSummary`、`staleSweep`、`startSend`、`sendSucceeded`、`sendFailed` 同步按钮态。
- [x] B6. `DeviceAdapter`：`onBind` 按选中态显示 `tv_dev_tag` 与名称高亮；`sending` 期间按钮禁用。

## 阶段 C：相框名显示简化
- [x] C1. `ShareActivity`：新增 `displayName(DeviceItem)`（去 owner 前缀、括号后缀、`_XXXX` 尾巴、限长 14、重名追加 MAC 后 4 位）。
- [x] C2. `DeviceAdapter.onBind` 的 `tvName` 改用 `displayName(d)`；`nameOf` 保持不变。

## 阶段 D：编译与交付
- [x] D1. `.\gradlew.bat assembleDebug --offline` 编译通过。
- [x] D2. 记录 APK 绝对路径 / 大小 / 生成时间 / SHA256，确认存在。
- [x] D3. 抽查 dex/资源（新增字符串与新 id 存在）。
- [x] D4. 输出中文交付报告：改动清单（文件+行号）、关键 diff、名称链路结论、上机验证清单、未验证点与兼容风险。
