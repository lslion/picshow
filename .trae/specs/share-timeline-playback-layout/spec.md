# 分享三次发送耗时分析 + 相册播放版式自适应

## 0. 范围

本次只做两件事：
1. 基于 a.txt（发送端 A）/ b.txt（接收端 B）分析三次发送第 2、3 次变慢的事实原因，并核查上一轮接收端口修复是否引入新时序问题。**分析结论不改代码**，修复建议分级供确认。
2. 改造 `SlideshowView` 的页内分格版式：等比完整显示、不裁剪、不拉伸、不越界，用更贴近照片方向的排布减少磨砂底色面积。

## 1. 日志分析（只列事实，证据不足标“推测”）

### 1.1 A/B 时钟对齐依据

- A 端 `client READY` 14:29:32.783 与 B 端 `joined GO ... waiting for push` 14:29:34.498 是同一握手的两侧日志，推得 **B 时钟 ≈ A + 1.7s**。
- A 端 `transfer done` 14:29:34.095 与 B 端 `received file ... cost=1168ms` 结束 14:29:35.763 相差 1.668s，与上述偏移一致。
- 下文时间线除非注明，均用 **A 端时钟**；B 端时间已按 −1.7s 标注对齐值。

### 1.2 三次逐段时间线

| 阶段 | 第 1 次 | 第 2 次 | 第 3 次 |
|---|---|---|---|
| 开页后发起扫描 | 14:27:41.658（attempt=1，cost 2002ms，含等广播停 2s；首次 `failed:2`） | 14:27:57.680（cost 5ms） | 14:28:54.445（cost 417ms） |
| 扫描首条结果 | 14:27:47.431 | 14:27:59.101 | 14:28:55.362 |
| 首条 → 点发送（含选中） | 2.374s | 1.973s | 1.706s |
| 按钮触发 `startSend` | 14:27:49.805 | 14:28:01.074 | 14:28:57.068 |
| LAN 判定（不同子网跳过） | +13ms | +13ms | +11ms |
| 本机接收端口监听 | 14:27:49.834 | 14:28:01.090 | 14:28:57.085 |
| P2P 快路径（持久组） | 命中，reinvoke 14:27:49.857 | 失败 `reason=ERROR` 14:28:01.102 → 直连也失败 | 失败 `reason=ERROR` 14:28:57.103 → 直连也失败 |
| 发现目标耗时 | —（快路径） | 14:28:02.366 首轮 peers(8) 无目标；14:28:44.700 peers(9) 出现 777888（**43.626s**） | 14:29:30.702 peers(9) 出现 777888（**33.634s**） |
| 目标命中 → 组建立 | 14:27:50.930（快路径 1.073s） | 14:28:46.401（命中后 1.701s） | 14:29:32.452（命中后 1.750s） |
| 组建立 → READY | 0.379s | 0.592s | 0.331s |
| 传输耗时 | 0.818s | 0.943s | 1.310s |
| 按钮触发 → 完成 | **2.322s** | **46.862s** | **37.027s** |

### 1.3 第 2、3 次慢在哪里

- **已证实**：慢在“发现 B”这一段。第 2 次 43.626s、第 3 次 33.634s；组建立后 READY 与传输都 <1.4s，正常。
- **已证实**：两次都不是持久组快路径可用状态。A 的 `reinvoke failed reason=ERROR(框架内部错误,0)` 后才回落 discovery；第 1 次快路径成功，所以只用 2.3s。
- **已证实（B 系统日志）**：B 的 P2P discovery 是**短促突发**，不是持续开启。B 的 `PEERS_CHANGED` 广播集中在 14:27:47–58、14:28:34–36、14:28:48、14:28:56、14:29:19…，中间约 36s 无事件；第 3 次 A 在 14:29:30.702 看到目标，B 的 wpa 在 14:29:31.683（B 时钟，对齐后 ≈14:29:29.98）`Timeout(state=SEARCH)` / `Starting search`，二者时间吻合。
- **根因（已证实骨架 + 推测细节）**：B 作为接收端只在周期性 discovery 突发窗口内可被发现；A 在两次突发之间开始 discovery，只能等下一次 B 突发，于是出现 30–45s 等待。推测具体触发周期来自 `P2pHelper.keepDiscoverable(share=true)` 的 45s 重发间隔 + 系统 discovery 自身超时后停止。
- **已排除**：B 端轮询/挂起 socket 未命中。三次 READY 都在组建立后 0.33–0.59s 到达；第 3 次 B 的 `joined GO` 距组建立仅 84ms（B 时钟）。
- **已排除**：discovery 本身启动失败。A 每次都有 `discovery started` 与 `peers(...)` 日志；`discovery idle >20s during send, force restart` 是既有保活逻辑，不是异常。

### 1.4 本轮改动核查

| 改动 | 事实 | 结论 |
|---|---|---|
| `ShareReceiver.start()` 放在 `connectTo` 前 | 第 2/3 次均先出现 `receiver listening`（14:28:01.090 / 14:28:57.085），只有一次监听日志；各只有一次 `client READY` | 未造成 pending socket 被覆盖；`takePendingReadySocket()` 在 start 之前执行，若命中则不重启端口，未命中时 start 只创建监听，不触碰挂起 socket |
| `recvGen` 代次 | 无 `bind` 异常、无重复 accept、无旧线程清理新 socket 的日志 | 未失效本次 accept 线程 |
| `sessionActive` 守卫 | 传输结束后组仍被拆（第 2 次后 B 于 14:28:54.479 收到 `P2P-GROUP-REMOVED`；第 3 次后 B 于 14:29:41.381 `GO_ENDING_SESSION`） | 没有“会话结束迟迟不拆组”影响下一次 |
| `onJoinedAsClient` 的 skip | 第 3 次 B 的 `joined GO` 正常发生；A 是 GO，B 是 client，不走该分支 | 未影响 B |
| 第 2/3 次间隔内的 `pending READY socket closed: receiver stopped`（14:28:54.479） | B 在 14:28:52.940 连入并挂起，页面退出后端口被停，挂起 socket 关闭 | 预期行为；下一次发送 B 在组建立后重新连入，READY <0.6s |

### 1.5 异常项与排除项

存在但非本次慢因：
- `share scan failed: 2`：仅第 1 次 14:27:41.718，重试成功；第 1 次反而最快。
- `removeGroup fail reason=BUSY`、`attempt to remove nonexisting gatt_if`：拆组/扫描回收时序噪声，wpa 日志显示组实际已移除；三次 gatt_if 分配/回收成对（13/17/18/19），无持续增长。
- B 端 `join as client failed: EHOSTUNREACH`（14:29:46.323）：传输完成、组已拆除后的轮询尾部，不影响结果。
- 第 2 次后 `removeGroup fail BUSY` 出现在 wpa 已 `GROUP-REMOVED` 之后，属迟到回调，不影响功能。

未出现：应用层 90s 超时、`p2p failed`、`share scan blocked`、`advertising stop pending`、READY 未到达、组残留到下一次发送。

### 1.6 修复建议（分级，待确认，不在本次改动内）

- **已证实（高优先）**：接收端分享模式下的可发现性占空比过低。可把 `keepDiscoverable(share=true)` 的重发间隔从 45s 降到 10–15s，或在 discovery 停止回调后立即重发。代价是接收端功耗略增。
- **已证实（中优先）**：持久组 reinvoke 失败后，当前“直连也失败→等 discovery”链路过长。可在失败时把已缓存的 `P2pGroupStore` 目标（B 的 P2P MAC）交给 `connect` 重试一次，或直接缩短 discovery 首次重发间隔。
- **推测（低优先）**：A 在发送中每 20s 强制重启 discovery 会重置 B 突发窗口的对齐；可改为“只在 20s 内 peers 数量无变化才重启”，避免打断已有可能命中的扫描轮次。

## 2. 播放版式改造

### 2.1 当前实现（改前）

- 分格候选与评分：`app/src/main/java/com/zuk/picshow/slideshow/SlideshowView.java` [pickLayout L369-L394](file:///d:/zuk/trae/picShow/app/src/main/java/com/zuk/picshow/slideshow/SlideshowView.java#L369-L394)，几何函数 [L396-L454](file:///d:/zuk/trae/picShow/app/src/main/java/com/zuk/picshow/slideshow/SlideshowView.java#L396-L454)。
- 格子创建：`buildLayer` [L456-L494](file:///d:/zuk/trae/picShow/app/src/main/java/com/zuk/picshow/slideshow/SlideshowView.java#L456-L494)，`ImageView` 用 `FIT_CENTER`（L477），Glide `override(r.w,r.h).fitCenter()`（L482-L485）。
- Ken Burns：`applyKenBurns` [L497-L519](file:///d:/zuk/trae/picShow/app/src/main/java/com/zuk/picshow/slideshow/SlideshowView.java#L497-L519)，缩放范围 0.96–1.0，不会放大裁剪。
- 宽高比：`aspectOf/requestAspect` [L303-L341](file:///d:/zuk/trae/picShow/app/src/main/java/com/zuk/picshow/slideshow/SlideshowView.java#L303-L341)，已处理 EXIF orientation 5/6/7/8。

问题：
- 评分用“每格 keptFraction 的算术平均”，与屏幕实际被照片覆盖的面积不完全一致，遇到大小格差异大的候选会选错。
- 候选只有固定网格，且照片与格位按顺序绑定；横竖混排时可能把竖图塞进小格位，留下大面积底色。

### 2.2 改动方案（精确到函数）

文件：仅 `SlideshowView.java`。

1. **评分改为真实可见面积**
   - 删除 `keptFraction`，新增 `fittedArea(cellW, cellH, aspect)`：`w = min(cellW, cellH*aspect)`，面积 `w*(w/aspect)`。
   - `scoreCandidate` 改为 `sum(fittedArea)/（W*H）`，即照片实际覆盖屏幕的比例，直接对应“空白多少”。
   - 近似最优阈值从 `0.06` 降到 `0.03`，减少为多样性牺牲覆盖率的概率。

2. **照片与格位允许换位**
   - 新增 `addAssigned(cands, group, geometry)`：对 n≤3 生成全部 `n!` 种“格位→照片”分配，`Candidate.rects` 最终按片序存放（`rects[i]` 对应 `group[i]`），传输与长按命中逻辑不变。
   - 好处：横竖混排时自动把竖图放进竖格位、横图放进横格位。

3. **新增“主图整列 + 两张叠放”几何**
   - `threeHeroColumn(W,H,gap,heroAspect,heroLeft)`：主列宽取 `H*heroAspect`，限制在 `0.30W–0.72W`；另一列上下两张，中间留 gap。
   - 对 n=3 的每张照片比例、左右两个方向各生成一次，交给统一评分/换位挑选。
   - 这补齐了当前“2 横 + 1 竖”等混排的最优解（示例：左列竖图满高 + 右列两张横图叠放，覆盖率约 88%，当前 bigLeft 约 80%）。

4. 单张（n=1）保持全屏 `FIT_CENTER`：单图已是在不裁剪前提下的最大显示，无法再通过排布减少空白；竖图在横屏上的左右底色属于几何必然。

5. 保持不变：`FIT_CENTER`、Glide `override`、磨砂背景、Ken Burns 0.96–1.0、切页动画、长按 tag。

### 2.3 适用条件与最坏情况（在 2560×1600 横屏下估算）

| 场景 | 版式 | 覆盖率 | 剩余底色 |
|---|---|---|---|
| 1 张 4:3 横图 | 全屏居中 | 83% | 左右各约 8% |
| 1 张 3:4 竖图 | 全屏居中 | 47% | 左右各约 27%（几何必然，不能靠排布消除） |
| 1 张 21:9 | 全屏居中 | 69% | 上下约 15.5% |
| 2 张竖图 | 并排 | 94% | 约 6% |
| 2 张 4:3 横图 | 并排 | 60% | 约 40%（不裁剪前提下的上限） |
| 3 张 4:3 横图 | 主列 + 两张叠放 | 约 81% | 约 19% |
| 3 张竖图 | 三列 | 约 70% | 上下约 30% |
| 1 竖 + 2 横 | 主列 + 两张叠放 | 约 88% | 约 12% |

不承诺零空白；上表为理论估算，实际受 gap 与取整影响 ±1%。

### 2.4 验收

- 编译：`.\gradlew.bat assembleDebug --offline` 成功。
- 抽查 APK dex 含新布局辅助方法（如 `threeHeroColumn`/`fittedArea`）。
- 上机：横图单张、竖图单张、2/3 张同向、横竖混排、EXIF 竖拍、快速连播；确认无裁剪/拉伸/越界、无 OOM/明显卡顿、Ken Burns 不裁边、长按仍能命中正确照片。
