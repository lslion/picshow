# 任务清单

## A. 日志分析（只读，不改代码）

- [x] A1 读取 a.txt / b.txt，确认 A=发送端、B=接收端，三次发送边界
- [x] A2 对齐 A/B 时钟（READY 握手 + 传输结束两处交叉验证，B≈A+1.7s）
- [x] A3 产出三次逐段时间线表（开页→扫描首条→选中→按钮→LAN→快路径/发现→建组→READY→传输）
- [x] A4 定位第 2、3 次慢因：持久组 reinvoke 失败 → discovery 等待 B 的周期性可发现窗口（30–45s）
- [x] A5 核查本轮改动（start 时机、recvGen、sessionActive、onJoinedAsClient），确认均未引入新时序问题
- [x] A6 列异常项/排除项，并给出“已证实/推测”分级修复建议（待确认后再改）

## B. 播放版式实现（仅 SlideshowView.java）

- [x] B1 `scoreCandidate` 改为按 `fittedArea` 计算屏幕真实覆盖率；删除 `keptFraction`
- [x] B2 新增 `addAssigned`，n≤3 时枚举格位↔照片全排列，`Candidate.rects` 按片序存放
- [x] B3 新增 `threeHeroColumn(heroAspect, heroLeft)`，主列宽按照片比例并夹在 0.30W–0.72W
- [x] B4 n=3 候选加入每张照片、左右两种主列几何；n=2 仍为并排/叠放；n=1 保持全屏
- [x] B5 近似最优阈值 0.06→0.03；保持 FIT_CENTER/Glide override/磨砂背景/Ken Burns/切页/长按 tag 不变
- [x] B6 自查：任何 rect 不越界、无负宽高；无新增每帧分配

## C. 编译与产物

- [x] C1 `.\gradlew.bat assembleDebug --offline` 成功
- [x] C2 记录 APK 路径、字节数、修改时间、SHA256
- [x] C3 dex 抽查新方法名/字符串

## D. 交付

- [x] D1 中文报告：改动清单（文件+行号）、关键 diff、编译结果、APK 信息
- [x] D2 上机验证清单（横图、竖图、混排、2/3 张、EXIF 竖拍、快速连播）
- [x] D3 未验证点与已知最坏情况（无“零空白”承诺）

## 审批

- [x] 用户确认 spec.md / tasks.md 后开始 B–D
