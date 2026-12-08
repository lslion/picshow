# 规格：蓝牙开关即时联动 / 分享页发送按钮 / 相框名显示简化

## 1. 背景与现状（已读代码确认）

### 1.1 蓝牙开关
- `BTManager`（[BTManager.java](file:///d:/zuk/trae/picShow/app/src/main/java/com/zuk/picshow/engine/BTManager.java)）只有 `running` 门 + `refreshScanDemand()`，需求条件为
  `running && remoteReceiveEnabled() && hasPermissions() && adapter.isEnabled()`（L64-75）。
- `FrameService` 只在 15s tick 与设置变化时重算需求（tick L141-152、prefListener L213-227），
  蓝牙关闭/打开最迟要等 15s 才收敛；期间可能残留 `BleScanHub` 扫描注册。
- `BleAdvController.stop()`（L248-265）已具备 `pendingStop` + `forceStop()` 兜底，
  广播停止可直接复用，无需新机制。

### 1.2 分享页发送触发点
- 当前没有发送按钮：`DeviceAdapter` 的 item 点击直接调用 `startSend(d)`
  （[ShareActivity.java](file:///d:/zuk/trae/picShow/app/src/main/java/com/zuk/picshow/ui/ShareActivity.java) L1135-1146）；
  item 布局尾部的"发送"只是 `TextView`（[item_share_device.xml](file:///d:/zuk/trae/picShow/app/src/main/res/layout/item_share_device.xml) L46-51），不可点击。
- 底部面板只有 `pb_send` / `tv_send_state` / `btn_action`（关闭/重试），见
  [activity_share.xml](file:///d:/zuk/trae/picShow/app/src/main/res/layout/activity_share.xml) 底部 LinearLayout。

### 1.3 相框名（结论）
- **界面名**：`ShareActivity.deviceName()`（L689-703）取 `BluetoothDevice.getName()`（需 `BLUETOOTH_CONNECT`），
  为空时回退 `share_device_default` = `"相框 %s"`（MAC 后 5 位）。
  该值是蓝牙设备名（可能形如 `shuai777's Lenovo Legion Tab (8.8", 3)`），**不是**广播里的 `p2pName`。
- **广播名**：`FrameService.syncAdvertising` L533 取 `p2p.selfName()`，
  `P2pHelper.selfName()` L620-623 返回系统 P2P 名（THIS_DEVICE_CHANGED 写入 `thisDeviceName`，
  L1548-1562），经 `BleAdvController.MAX_NAME_BYTES = 17` 截断（L241-246）。
- **消费方**：
  - P2P 匹配：MAC 精确 → 名称全等/前缀（≥8 字符）→ 核心名前 16 字符包含（`P2pHelper` L1207-1260）；
  - 持久缓存：`P2pGroupStore.find(ctx, mac, name)` 以 `peerMac` 为主，`bleMac` / `peerName` 兜底（L55-70），
    名称变化不影响 MAC/bleMac 命中；
  - `connectTo(...)` 与日志使用 `nameOf(d)`（L1089-1091，返回 `d.name`，空则 `d.mac`）。
- **结论**：界面名与广播名本就是两个不同字符串；只改界面显示（`displayName`）不影响匹配、
  不影响 `P2pGroupStore` 缓存、不影响 `connectTo` 入参。广播名保持不变（改广播名会直接改变
  按名匹配与旧缓存兜底语义，本轮不做）。

## 2. 变更方案

### 2.1 蓝牙开关即时监听（BTManager + FrameService）
1. `BTManager` 新增 `private boolean btPowered = true;` 与
   `public synchronized void setBtPowered(boolean on)`：赋值后调用 `refreshScanDemand()`。
   `refreshScanDemand()` 条件改为 `running && p.remoteReceiveEnabled() && btPowered && btAvailable`，
   其中 `btAvailable = hasPermissions() && adapter != null && adapter.isEnabled()`（保留 SecurityException 捕获）。
   目的：`STATE_TURNING_OFF` 阶段 `isEnabled()` 可能仍为 true，必须靠 `btPowered=false` 立即撤销需求。
2. `FrameService` 新增 `import android.bluetooth.BluetoothAdapter;` 与字段
   `private final BroadcastReceiver btStateReceiver`。
3. `onCreate`：在 `screenReceiver` 注册（L221-224）之后，用
   `ContextCompat.registerReceiver(this, btStateReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)` 注册。
4. `onDestroy`：与 `unregisterReceiver(screenReceiver)`（L271-274）并列，try/catch 反注册。
5. `btStateReceiver.onReceive`（主线程）：
   - 只处理 `ACTION_STATE_CHANGED`，读 `EXTRA_STATE`；
   - `STATE_ON`：`bt.setBtPowered(true)`（内部重算需求）→ `updateSlot(p)` → `syncAdvertising(p)`；
   - `STATE_TURNING_OFF` / `STATE_OFF`：`bt.setBtPowered(false)`（需求立即撤销，`BleScanHub` 无需求即 `stopScan`）→ `updateSlot(p)` → `adv.stop()`（复用 `pendingStop/forceStop`，不用 `syncAdvertising`，避免蓝牙关闭期间再次尝试启动广播）；
   - `STATE_TURNING_ON` 等其余状态直接忽略；
   - 日志：`bt state changed: ON/OFF -> scan=<hasDemand>, adv=<sAdvActive>`。
6. tick 兜底保留（`evaluate()` L312 仍调用 `refreshScanDemand()`）。
7. 与 `remote_receive_enabled` 关系：`setBtPowered` 只影响"蓝牙可用"这一项，遥控开关仍为 AND 条件；
   蓝牙重开且开关仍开时，`STATE_ON` 路径立即恢复扫描，不等 tick。

### 2.2 发送按钮（布局 + ShareActivity）
1. `activity_share.xml` 底部面板：在 `tv_send_state` 之后、`btn_action` 之前新增
   `<Button android:id="@+id/btn_send" ... android:text="@string/share_send_to" android:enabled="false" />`
   （match_parent 宽、wrap 高、marginTop 8dp，沿用主题默认 Button）。
2. `item_share_device.xml`：尾部 TextView 改为 `@+id/tv_dev_tag`，`text="@string/share_selected"`，
   `textColor="@color/brand_primary"`，默认 `visibility="invisible"`。
3. `strings.xml`：新增 `share_selected` = `"已选择"`；`share_photo_summary` 文案改为
   `"已选 %d 张照片，选择设备后点击发送"`。
4. `ShareActivity`：
   - 字段新增 `private Button btnSend;`、`private DeviceItem selected;`；
   - `onCreate` L160 后 `btnSend = findViewById(R.id.btn_send)`，初始 `setEnabled(false)`，
     点击时 `if (selected != null && !sending) startSend(selected);`；
   - 新增 `selectDevice(DeviceItem d)`（选中并刷新列表/按钮）与
     `updateSendButton()`（`btnSend.setEnabled(selected != null && !sending)`）；
   - `DeviceAdapter` item 点击由 `startSend(d)` 改为 `selectDevice(d)`；`onBind` 按 `selected == d`
     显示 `tv_dev_tag`、名称高亮；
   - `refreshSummary`、`staleSweep`（移除项等于 selected 时清空 selected）、`startSend`（`sending=true` 后）、
     `sendSucceeded` / `sendFailed` 均调用 `updateSendButton()`；
   - `startSend` 协议与流程不改：
     新鲜度校验 → `sending/sP2pBusy` → `stopScan()` → LAN 优先 → P2P 兜底，`btnAction` 现有逻辑保留；
     成功回调 `sending=false` 时清空 `selected` 并刷新列表，避免重复发送；
   - 与 `sUiSharing` / `onPause` / `onDestroy` / 扫描生命周期无新增交互：发送时仍走原 `startSend`
     的 `stopScan`，退出页面仍由 `onPause` 清 `sUiSharing`、`onDestroy` 停扫描。

### 2.3 相框名显示层简化（只改 UI）
1. `ShareActivity` 新增 `private String displayName(DeviceItem d)`，仅供列表/标签显示：
   - 以 `d.name`（现有 `deviceName()` 结果）为基础；为空回退 `nameOf(d)`；
   - 去 owner 前缀：`xxx's ` / `xxx的 `；
   - 去尾部括号规格/序号：` (8.8", 3)`、`(...)`；
   - 去 P2P 后缀：`_W9El` 这类 `_` + 4~8 位字母数字尾巴；
   - 压空白后截断到 14 字符（超出加 `…`）；
   - 基础名与列表中其他设备重复时，追加 `(MAC 后 4 位)` 以便区分。
2. `DeviceAdapter.onBind` 的 `tvName` 改用 `displayName(d)`；`tvInfo` 不变（IP · 信号）。
3. `nameOf(d)` 不改，继续用于 `startSend` 日志与 `connectTo` 兜底；`p2pName`、广播载荷、
   `P2pHelper` 匹配、`P2pGroupStore` 全部不动。
4. 示例：
   - `shuai777's Lenovo Legion Tab (8.8", 3)` → `Lenovo Legion Tab`
   - `Lenovo Legion Tab (8.8",5)_W9El` → `Lenovo Legion Tab`
   - 两台同名 → `Lenovo Legion Tab(A1B2)` / `Lenovo Legion Tab(C3D4)`

## 3. 验收与验证
- 编译：`.\gradlew.bat assembleDebug --offline` 通过。
- 产物：APK 绝对路径、大小、生成时间、SHA256，确认文件存在。
- 上机清单：
  1. 蓝牙关 → 开：遥控扫描/广播在数秒内恢复（日志 `bt state changed: ON`）；
  2. 蓝牙关时无残留扫描注册（日志/`BleScanHub` 停止）；重开且遥控开关为开 → 自动恢复；
  3. 遥控开关关 + 蓝牙开 → 不扫描；开关开 + 蓝牙关 → 不扫描；
  4. 分享页：未选中发送按钮禁用；选中启用；点击发送走原流程；发送中禁用；
     成功后禁用并清空选中；失败可重试；
  5. 名称显示缩短且两台同型号可区分；按名匹配/P2P 连接/历史组缓存仍正常。
- 未验证/风险：
  - 个别 ROM `ACTION_STATE_CHANGED` 时序（`TURNING_OFF` 可能先于/晚于 `STATE_OFF`）只按最终态兜底；
  - 显示层去后缀可能把用户自定义名字中的括号内容一并去掉（仅显示层，不影响发送）；
  - 蓝牙关闭期间 `adv.stop()` 的补刀回调可能不返回，依赖重开后 `syncAdvertising` 重建。
