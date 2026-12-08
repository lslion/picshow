package com.zuk.picshow.share;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.MacAddress;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.net.InetAddress;
import java.util.Collection;

/**
 * WiFi P2P 兜底连接：两台设备不在同一局域网时，借助 WiFi 直连建立
 * 点对点链路完成传输（参考主流快传工具的 P2P 兜底方案）。
 *  - 接收端（B）：不预建自主 GO 组（空挂的自主 Group Owner 无法被
 *    发送端 discovery 发现），保持无组 + 可发现状态；发送端 connect
 *    协商中本机作为被动方成为 GO，client（发送端）直连本机接收端口。
 *    selfName() 返回本机 P2P 设备名供 BLE 扫描响应通告。
 *  - 发送端（A）：connectTo(mac, name)：
 *    快路径（业界主流方案，Persistent Group 重连）：对端连接过时，
 *    按缓存的对端地址直接发起 connect，两端 supplicant 仍存有上次
 *    连接的持久组凭证时系统自动走持久组邀请/重连（reinvoke），
 *    跳过应用层 discovery 与 WPS 配网，1~3 秒建链，对端通常免弹窗；
 *    12 秒未建组自动回退全流程（对端重装/凭证失效的场景）。
 *    慢路径（首次连接）：P2P 发现设备（优先按通告 MAC 匹配，
 *    v2 协议通告不再携带 MAC，按扫描响应通告的 P2P 设备名匹配）→ 发起连接
 *    → 回调给出 GroupOwnerAddress（协商中被动方成为 GO，A 作为 client 直连其地址）。
 *  - 组建立成功后两端各自调用 requestGroupInfo 保存持久组凭证
 *    （P2pGroupStore），供下次快速重连。
 * 权限：CHANGE_WIFI_STATE / ACCESS_WIFI_STATE（清单），
 * 发现设备运行时还需 NEARBY_WIFI_DEVICES（33+）或定位（31 以下）。
 */
@SuppressLint("MissingPermission")
public class P2pHelper {

    public static final String TAG = "PicShow.P2p";

    /** 发送端连接结果回调（主线程） */
    public interface SenderListener {
        /** 已连接且本机为 client，groupOwnerAddress 即接收端（GO）地址 */
        void onP2pConnected(InetAddress groupOwnerAddress);

        void onP2pFailed(String reason);
    }

    private final Context ctx;
    private final WifiP2pManager mgr;
    private final WifiP2pManager.Channel channel;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean registered = false;

    // ---- 活组状态（传输后不拆组，供下次发送秒连复用）----
    // 全部 static（app 级）：P2pHelper 随分享页每次打开重建，而本 ROM 对
    // 已建组不再向新注册的接收者补发 CONNECTION_CHANGED（v1.4.9 实测：
    // 新实例全程收不到组事件，组明明活着却被当残组拆掉，退回 discovery）。
    // 活组状态必须挂 app 级：FrameService 的常驻实例持续接收广播维护，
    // 页面实例怎么重建都不丢。
    /** 组是否在（供 ShareReceiver 访问） */
    public static volatile boolean sGroupFormed = false;
    /** 本机是否为当前组的 Group Owner（供 ShareReceiver 轮询守卫） */
    public static volatile boolean sGroupOwner = false;
    /** GO 侧最近一次 requestGroupInfo 拿到的 client 数量（-1=未知，遥测用） */
    public static volatile int sGroupClientCount = -1;
    /** GO 侧最近一次收到对端 TCP 活动的时间（elapsedRealtime，0=无） */
    private static volatile long sLastPeerActivityAt = 0;
    /** GO 空组探测节流：无 TCP 活动超过该时长才去查 clientList */
    private static final long EMPTY_GROUP_IDLE_MS = 30_000L;
    /** clientList 非空但超过该时长没有任何 TCP 活动：判定为客户端应用已死 */
    private static final long STALE_CLIENT_MS = 60_000L;
    private static volatile long sLastClientProbeAt = 0;
    private static volatile boolean groupFormed = false;
    /** 本机是否为当前组的 Group Owner */
    private static volatile boolean groupIsOwner = false;
    /** 活组对端地址/名（GO 侧=client，client 侧=GO），无组时为 null */
    private static volatile String groupPeerMac;
    private static volatile String groupPeerName;
    /** 本机为 client 时的 GO 地址（活组复用直接发送用） */
    private static volatile InetAddress groupOwnerIp;

    /** 活组 GO 地址（供接收端事件驱动 READY 探测使用，无组时为 null） */
    public static InetAddress groupOwnerAddress() {
        return groupOwnerIp;
    }
    /** 活组保活窗口：最后一次传输/建组后组保留多久，到期自动拆除
     *  （空闲功耗归零；窗口内复用秒连，覆盖"连续互发几张"场景） */
    public static final long LIVE_GROUP_KEEP_MS = 5 * 60_000L;

    // ---- 发送端（A）状态 ----
    private String targetMac;
    /** MAC 不可用时按设备名匹配（BLE 扫描拿到的目标蓝牙名与 P2P 设备名一致） */
    private String targetName;
    /** 已发出 connect 请求的目标地址（邀请可能在对端弹窗等待确认，会话内不再重复发起） */
    private volatile String connectingMac;
    private SenderListener listener;

    // ---- 持久组快路径（Persistent Group reinvoke）状态 ----
    /** 快路径进行中（组建立前）；回退全流程或建组后置 false */
    private volatile boolean fastAttempt = false;
    /** 本会话组是否已建立（首次 formed 事件置位，阻止快路径超时误杀已建链会话） */
    private volatile boolean groupEstablished = false;
    /** 快路径回退是否已启动（防重复回退） */
    private boolean fallbackStarted = false;
    /** 快路径持久组 reinvoke 失败后是否已尝试普通直连（每条会话只兜底一次） */
    private volatile boolean directTried = false;
    /** 本次快路径使用的持久组凭证 */
    private P2pGroupStore.Entry fastEntry;
    /** 快路径失败后保留的持久组对端地址：发现阶段命中该地址时再试一次
     *  持久组 connect，仍失败才删除缓存（reason=ERROR(0) 多为框架拒绝，
     *  并不代表凭证失效，不能盲目删缓存） */
    private volatile String retryPersistentMac;
    /** 快路径建组超时：超时仍未建组则回退全流程 */
    private static final long FAST_CONNECT_TIMEOUT_MS = 12_000L;
    private final Runnable timeout = new Runnable() {
        @Override
        public void run() {
            main.removeCallbacks(discoverKeepAlive);
            if (fastAttempt && !groupEstablished) {
                // 快路径迟迟未建组：回退全流程（正常由 fastTimeout 先触发，
                // 此处是兜底），不再占用失败回调
                fastFallback(null);
                return;
            }
            if (!peersSeen) {
                // 搜索期间目标从未出现在直连列表：接收端八成没开分享/不可发现
                fail("搜索不到接收端（直连列表里始终没有目标设备）：请确认接收端"
                        + "已打开本应用并将\"照片分享\"开关开启");
            } else if (sGroupOwner) {
                // 本机是 GO：失败点在"本机端口是否监听"或"对端是否连入"，
                // 不能再笼统归因于对端分享开关
                fail(ShareReceiver.isReady()
                        ? "连接超时（本机已建直连组，但接收端未连入本机端口："
                        + "请确认接收端应用未被系统限制，且两台设备距离在直连范围内）"
                        : "连接超时（本机接收端口未监听：发送会话未能启动本地接收服务，"
                        + "请重试；若反复失败请检查附近设备权限）");
            } else {
                fail("连接超时（对端 WiFi 直连未就绪：请确认对端分享开关已开启、"
                        + "已授予\"附近设备\"权限，且两台设备距离在直连范围内）");
            }
        }
    };

    /** 发送会话进行中（ShareActivity 置位）：FrameService 暂停 P2P 维护动作 */
    public static volatile boolean sP2pBusy = false;

    /** P2P 组以 client 身份建立时回调（接收设备据此自动连入 GO 的接收端口挂机等数据） */
    public interface ClientJoinListener {
        void onJoinedAsClient(InetAddress groupOwnerAddress);
    }

    /** 由 ShareReceiver 注册；null 表示本机当前不需要 client 挂机行为 */
    public static volatile ClientJoinListener sClientJoin;

    /** 本机 P2P 名首次就绪回调（FrameService 据此立即重播 BLE 分享通告）：
     *  名字若晚于广播启动才拿到，旧逻辑要等下一个 15 秒 tick 才带上名字，
     *  发送端在这段窗口内扫描到的是"无名目标"，持久组快路径与按名匹配全失效 */
    public static volatile Runnable sOnSelfNameReady;

    public P2pHelper(Context context) {
        this.ctx = context.getApplicationContext();
        WifiP2pManager m = (WifiP2pManager) ctx.getSystemService(Context.WIFI_P2P_SERVICE);
        this.mgr = m;
        this.channel = m == null ? null : m.initialize(ctx, Looper.getMainLooper(), null);
        register();
    }

    private void register() {
        if (registered || mgr == null || channel == null) return;
        IntentFilter f = new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        try {
            ctx.registerReceiver(receiver, f);
            registered = true;
            // 启动后立即跑一轮 discovery：系统会随之推送 THIS_DEVICE_CHANGED
            // （携带本机 P2P 设备名），BLE 分享通告才能尽早带上名字——
            // 否则通告无名，发送端只能按蓝牙名匹配、极易失配
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (registered) {
                        // 主动查询本机 P2P 名（THIS_DEVICE_CHANGED 广播在缺
                        // 定位权限的 ROM 上会被拒收，不能只等广播）
                        fetchSelfInfo();
                        // 预热/近期 discovery 仍在跑时不得重复 discover：
                        // 旧日志实测本回调（页面构造后 800ms）会在预热刚
                        // 启动后再次 discoverPeers，把预热成果冲掉。判定与
                        // 计数都在 keepDiscoverableForce 内部完成。
                        keepDiscoverableForce();
                    }
                }
            }, 800);
        } catch (Exception e) {
            Log.w(TAG, "register receiver failed: " + e);
        }
    }

    /** 不节流的一次 discovery（启动时触发设备名广播用） */
    private void keepDiscoverableForce() {
        if (mgr == null || channel == null || groupFormed) return;
        long now = SystemClock.elapsedRealtime();
        // 预热刚成功启动：直接复用，不要再 discoverPeers（重复发起会重置
        // 系统扫描周期，预热收益归零）
        if (prewarmFresh()) {
            Log.i(TAG, "initial discovery skipped: prewarm fresh (age="
                    + (now - prewarmStartedAt) + "ms)");
            return;
        }
        // 距上次发现起始不足 5 秒：同样视为发现仍在稳定期，跳过
        if (lastDiscoverStartAt != 0
                && now - lastDiscoverStartAt < DISCOVER_REUSE_WINDOW_MS) {
            Log.i(TAG, "initial discovery skipped: recent discovery (age="
                    + (now - lastDiscoverStartAt) + "ms)");
            return;
        }
        if (p2pIssue() != null) return;
        lastDiscoverStartAt = now;
        try {
            mgr.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    Log.i(TAG, "initial discovery started");
                }

                @Override
                public void onFailure(int reason) {
                    Log.i(TAG, "initial discovery fail reason=" + reason);
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** 释放资源（发送端页面销毁 / 服务销毁时调用） */
    public void close() {
        try {
            if (registered) {
                ctx.unregisterReceiver(receiver);
                registered = false;
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------- 接收端（B）：保持可发现 ----------------

    /** 上次预检不通过的原因（避免每 tick 刷日志） */
    private String lastIssue;
    /** 上次预检告警时间（限频周期日志用） */
    private long lastIssueLogAt;
    /** 最近一次收到 CONNECTION_CHANGED 信息的时间（保留诊断用途） */
    private volatile long lastInfoAt;
    /** 预检告警限频周期 */
    private static final long ISSUE_LOG_INTERVAL_MS = 60_000L;

    /**
     * 保持本机"可被 P2P 发现"：
     * 已建 GO 组时 beacon 持续广播天然可发现，无需处理；
     * 无组时需要主动发起 peer 发现——discoverPeers 期间系统在
     * listen/search 间轮询，从而响应发送端的探测请求。
     *
     * @param shareMode true=分享开关开启（接收方主场景）：邻居设备的
     *   discovery 探测会让 PEERS_CHANGED 持续刷新，"活性检测"会永久
     *   误判 discovery 在跑而本机实际处于 idle listen（占空比极低，
     *   发送端 60 秒都撞不上）——此模式必须无条件周期性强制 discovery；
     *   false=遥控场景：保留活性检测（30 秒无事件才重启），省电优先。
     */
    public void keepDiscoverable(boolean shareMode) {
        if (mgr == null || channel == null || groupFormed) return;
        long now = SystemClock.elapsedRealtime();
        if (shareMode) {
            // 分享模式：45 秒强制一轮 discovery，保证发送窗口内必然覆盖
            // 本机的 listen/search 轮询期（这是发送页能稳定发现接收端的兜底）
            if (now - lastDiscoverStartAt < SHARE_DISCOVER_PERIOD_MS) return;
        } else {
            // discovery 活性检测：PEERS_CHANGED 是系统 discovery 运行期间
            // 持续回调的信号，30 秒内有事件说明轮询仍在进行，不要重启——
            // 反复 startDiscovery 会重置扫描周期，两端 listen/search 错位，
            // 反而互相发现不了。无事件（超时停止/未启动）则立即重启。
            if (now - lastPeerEventAt < DISCOVER_ALIVE_MS) {
                lastDiscoverStartAt = now;
                return;
            }
            // 固定节流兜底（PEERS_CHANGED 尚未产生过时避免高频重试）
            if (lastPeerEventAt == 0 && now - lastDiscoverStartAt < DISCOVER_RESTART_MS) {
                return;
            }
        }
        String issue = p2pIssue();
        if (issue != null) {
            long t = SystemClock.elapsedRealtime();
            if (!issue.equals(lastIssue) || t - lastIssueLogAt > ISSUE_LOG_INTERVAL_MS) {
                lastIssue = issue;
                lastIssueLogAt = t;
                Log.w(TAG, "P2P discoverable skipped: " + issue);
            }
            return;
        }
        lastIssue = null;
        lastDiscoverStartAt = now;
        try {
            mgr.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    discovering = true;
                    Log.i(TAG, "discovery started (discoverable)");
                }

                @Override
                public void onFailure(int reason) {
                    discovering = false;
                    Log.i(TAG, "discovery fail reason=" + reason);
                }
            });
        } catch (Exception e) {
            discovering = false;
            Log.w(TAG, "discovery exception: " + e);
        }
    }

    /** 本机 discovery 是否处于运行态（诊断遥测用） */
    public boolean isDiscovering() {
        return discovering;
    }

    private volatile boolean discovering;

    /** 最近一次 PEERS_CHANGED 时间（discovery 存活信号，0=尚未收到） */
    private volatile long lastPeerEventAt = 0;
    /** discovery 视为存活的窗口（系统 discovery 运行期间 PEERS_CHANGED 秒级到达） */
    private static final long DISCOVER_ALIVE_MS = 30_000L;
    /** 分享模式下强制 discovery 的周期：保证发送窗口（90 秒）内覆盖本机轮询期 */
    private static final long SHARE_DISCOVER_PERIOD_MS = 45_000L;
    /** 上次 startDiscovery 时间（节流用）。
     *  static：分享页实例与 FrameService 常驻实例共享节流——页面打开时
     *  构造的 P2pHelper 不能因为自己的 lastDiscoverStartAt=0 就重复
     *  discover，把服务端刚进入稳定期的发现重置回冷启动。 */
    private static volatile long lastDiscoverStartAt;
    /** discovery 重启节流间隔（PEERS_CHANGED 尚未产生过时的兜底） */
    private static final long DISCOVER_RESTART_MS = 15_000L;
    /** 近期 discovery 复用窗口：距上次 startDiscovery 不足该值时不再重复发起 */
    private static final long DISCOVER_REUSE_WINDOW_MS = 5_000L;

    // ---- 发现预热（BLE 扫描到对端后、用户点选前提前 discovery）----
    /** 预热 discovery 是否已发起（失败也算已发起，避免反复空跑） */
    private volatile boolean prewarmed = false;
    /** 预热 discovery 是否已成功启动（仅成功时才允许正式流程复用） */
    private volatile boolean prewarmOk = false;
    /** 预热发起时间（elapsedRealtime），正式流程据此判断可否复用 */
    private volatile long prewarmStartedAt = 0;
    /** 预热有效窗口：窗口内正式流程直接复用，不再重复 discover */
    private static final long PREWARM_VALID_MS = 30_000L;

    /**
     * 当前 SDK 下 WiFi P2P 所需运行时权限是否已授予：
     * 33+ 需要 NEARBY_WIFI_DEVICES + ACCESS_FINE_LOCATION（系统在 33+ 仍用
     * "定位"限定 P2P 四类广播，只有附近设备权限时框架回调可用、广播收不到）；
     * 32 及以下需要 ACCESS_FINE_LOCATION。
     * 供设置页开启分享前校验、服务遥测使用。
     */
    public static boolean hasP2pPermission(Context c) {
        if (!hasP2pBroadcastPermission(c)) return false;
        if (Build.VERSION.SDK_INT >= 33) {
            return ContextCompat.checkSelfPermission(c,
                    Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    /**
     * P2P 系统广播（PEERS_CHANGED / CONNECTION_STATE_CHANGE / THIS_DEVICE_CHANGED）
     * 的接收权限：所有版本都要求 ACCESS_FINE_LOCATION——33+ 也不会被
     * NEARBY_WIFI_DEVICES 取代，缺权时 BroadcastQueue 直接 SKIPPED，
     * 表现为"框架回调正常、但组状态/邻居事件全收不到"。
     */
    public static boolean hasP2pBroadcastPermission(Context c) {
        return ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * P2P 可用性预检：不满足前置条件时返回原因，满足返回 null。
     * WiFi P2P 依赖：WiFi 射频开启 + 相应运行时权限（33+ 附近设备，
     * 33- 定位权限且系统定位服务开启）
     */
    public String p2pIssue() {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) return "本机 WiFi 未开启";
            if (Build.VERSION.SDK_INT >= 33) {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES)
                        != PackageManager.PERMISSION_GRANTED) return "缺少\"附近设备\"权限";
            } else {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) return "缺少定位权限";
                LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
                if (lm != null && !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                        && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    return "请开启系统定位服务";
                }
            }
        } catch (Exception e) {
            return null; // 预检异常不阻断，交给系统回调反馈
        }
        return null;
    }

    /** P2P 框架失败码转可读名称（日志诊断用） */
    private static String p2pReasonName(int reason) {
        switch (reason) {
            case WifiP2pManager.ERROR:
                return "ERROR(框架内部错误,0)";
            case WifiP2pManager.P2P_UNSUPPORTED:
                return "P2P_UNSUPPORTED(不支持,1)";
            case WifiP2pManager.BUSY:
                return "BUSY(框架忙,2)";
            case 3:
                // API 29+ 的 NO_SERVICE_REQUESTS；用字面量避免旧编译版本缺常量
                return "NO_SERVICE_REQUESTS(无服务请求,3)";
            default:
                return "UNKNOWN(" + reason + ")";
        }
    }

    /**
     * P2P 发现预热：BLE 扫描拿到对端 P2P 名后、用户尚未点选设备前就提前
     * 发起 discovery，把冷启动发现的 ~7 秒（旧日志实测 discoverPeers 到
     * 目标命中）隐藏到用户选择设备的时间里。
     * 预热只是加速手段：失败不重试、不影响正常发送流程（正式流程会再发
     * 起 discovery）；建组中/预检不通过时静默跳过。
     */
    public void prewarmDiscover() {
        if (mgr == null || channel == null || groupFormed) return;
        if (p2pIssue() != null) return;
        if (prewarmed) return; // 同一页面周期只预热一次
        prewarmed = true;
        prewarmOk = false;
        prewarmStartedAt = SystemClock.elapsedRealtime();
        try {
            mgr.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    if (!prewarmed) return; // 页面已退出取消预热，忽略迟到回调
                    prewarmOk = true;
                    prewarmStartedAt = SystemClock.elapsedRealtime();
                    lastDiscoverStartAt = SystemClock.elapsedRealtime();
                    Log.i(TAG, "prewarm discovery started");
                }

                @Override
                public void onFailure(int reason) {
                    Log.i(TAG, "prewarm discovery fail reason=" + p2pReasonName(reason));
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "prewarm discovery exception: " + e);
        }
    }

    /**
     * 取消发现预热（用户未点选就退出分享页时调用）：
     * 主动 stopPeerDiscovery，避免页面退出后 P2P 发现继续空转耗电。
     * 已进入正式发送会话（用户已点选）或组已建立时不动——此时 discovery
     * 由正式流程负责，停掉会破坏正常连接。
     */
    public void cancelPrewarm() {
        boolean started = prewarmOk; // 仅成功启动的 discovery 才需要主动停止
        prewarmed = false;
        prewarmOk = false;
        prewarmStartedAt = 0;
        if (!started || mgr == null || channel == null) return;
        if (listener != null || targetMac != null || targetName != null
                || groupFormed || sP2pBusy || ShareReceiver.isTransferring()) {
            return; // 已进入正式会话，发现由正式流程持有
        }
        try {
            mgr.stopPeerDiscovery(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    Log.i(TAG, "prewarm discovery cancelled");
                }

                @Override
                public void onFailure(int reason) {
                    Log.i(TAG, "cancel prewarm fail reason=" + p2pReasonName(reason));
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** 预热是否仍在有效窗口（正式流程可直接复用，不再重复 discover） */
    private boolean prewarmFresh() {
        if (!prewarmOk || groupFormed) return false;
        long elapsed = SystemClock.elapsedRealtime() - prewarmStartedAt;
        return elapsed >= 0 && elapsed < PREWARM_VALID_MS;
    }

    /** 拆组请求代次：只允许最后一次请求的延时补刀生效，避免误拆刚建好的新组 */
    private static volatile long sRemoveGroupGen = 0;
    /** removeGroup 首次失败后的补刀延时（框架 busy 时立即重试仍会失败） */
    private static final long REMOVE_GROUP_RETRY_MS = 300L;

    /** 解散 P2P Group（关闭分享 / 任务被划掉 / 服务销毁时调用） */
    public void destroyGroup() {
        destroyGroup(false);
    }

    /**
     * @param retry 失败后是否补刀一次。周期维护（分享开关关闭的 tick）不必
     *              补刀——下一次 tick 还会再发；退出流程（任务被划掉 /
     *              服务销毁）必须补刀，否则一次失败就意味着组一直残留。
     */
    public void destroyGroup(boolean retry) {
        sRemoveGroupGen++;
        // 无论静态状态是否认为"有组"都发一次 removeGroup：进程重启后
        // 静态状态会丢，但系统里的组仍可能存在（这就是杀进程后组残留的形态）
        removeGroupOnce(0, sRemoveGroupGen, retry);
        // 清空 app 级活组状态：避免拆组后仍按"有组"跳过 discovery/通告
        groupFormed = false;
        groupIsOwner = false;
        groupPeerMac = null;
        groupPeerName = null;
        groupOwnerIp = null;
        groupFormedAt = 0;
        sGroupFormed = false;
        sGroupOwner = false;
        sGroupClientCount = -1;
        lastDiscoverStartAt = 0;
    }

    /**
     * @param attempt 0=首次请求，1=失败后的延时补刀
     * @param gen     发出请求时的拆组代次，代次变化说明已有新请求，放弃补刀
     */
    private void removeGroupOnce(final int attempt, final long gen, final boolean retry) {
        if (mgr == null || channel == null) {
            Log.i(TAG, "removeGroup skipped: p2p manager/channel unavailable");
            return;
        }
        try {
            mgr.removeGroup(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    if (gen != sRemoveGroupGen) return; // 过期请求的结果不打日志
                    Log.i(TAG, "removeGroup ok (attempt=" + attempt + ")");
                }

                @Override
                public void onFailure(int reason) {
                    if (gen != sRemoveGroupGen) return;
                    Log.i(TAG, "removeGroup fail reason=" + p2pReasonName(reason)
                            + " (attempt=" + attempt + ")");
                    // 退出流程里没有下一次 tick 兜底，首次失败补刀一次
                    if (retry && attempt == 0) {
                        main.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (gen == sRemoveGroupGen) removeGroupOnce(1, gen, true);
                            }
                        }, REMOVE_GROUP_RETRY_MS);
                    }
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "removeGroup exception: " + e);
        }
    }

    /**
     * 用户从最近任务划掉应用时调用（FrameService.onTaskRemoved）：
     * 停止发现预热、取消挂起连接、停止 discovery 并拆组，避免 P2P 组
     * 残留在系统（进程死亡后应用内 5 分钟保活定时器已不存在）。
     *
     * 注意这里**不再**因为"传输中/发送会话活跃"提前返回：旧的
     * {@code isTransferring() || sP2pBusy} 判定在退出时会持续为真
     * （sP2pBusy 只在 ShareActivity.onDestroy 复位，而划掉任务时
     * Activity 销毁与服务回调顺序并不保证；挂起 READY socket 也会让
     * 接收侧看起来一直在传输），结果就是整个退出流程被跳过、组残留。
     * 划掉任务本身已经代表会话结束，这里先清标志再无条件拆组。
     *
     * 边界：am force-stop、低内存强杀不会执行任何应用代码，无法覆盖，
     * 这类场景依赖系统回收或下次启动后的状态清理。
     */
    public void releaseOnTaskRemoved() {
        prewarmed = false;
        prewarmOk = false;
        prewarmStartedAt = 0;
        // 退出即结束会话：清掉活跃标志，保证不会被误判为"传输中"而跳过拆组
        sP2pBusy = false;
        cancelConnect();
        try {
            if (mgr != null && channel != null) {
                mgr.stopPeerDiscovery(channel, null);
            }
        } catch (Exception ignored) {
        }
        destroyGroup(true);
        Log.i(TAG, "task removed, p2p group released");
    }

    /** MAC 是否有效（非空、非全 0、非系统占位） */
    public static boolean validMac(String m) {
        return m != null && m.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
                && !m.equalsIgnoreCase("00:00:00:00:00:00")
                && !m.equalsIgnoreCase("02:00:00:00:00:00");
    }

    /** 本机 P2P 设备名（THIS_DEVICE_CHANGED 广播携带，真实值不受 MAC 匿名化影响） */
    public String selfName() {
        return thisDeviceName;
    }

    private volatile String thisDeviceName;

    /** 本机组建立时间（elapsedRealtime，无组为 0）——空闲组回收用；
     *  static 理由同上：活组状态挂 app 级，页面重建不丢 */
    private static volatile long groupFormedAt = 0;

    /**
     * 回收超出保活窗口的 P2P 组：传输后组不再主动拆除（保持存活供
     * 下次发送秒连复用），但窗口到期（最后一次传输/建组起算）无条件
     * 解散，空闲功耗归零；之后的发送走持久组重连 + discovery 全流程。
     * 两端各有对称窗口（client 轮询到期自退、各自超时拆组），不依赖
     * 对端配合。由 FrameService 周期调用。
     *
     * @return true=仍在保活窗口内（组应继续保留，调用方需同时保持接收端口）；
     *         false=无组或窗口已到期并已请求拆组（调用方可停端口）。
     *         会话进行中（发送/连接/传输）一律返回 true，内部守卫与调用方
     *         的 isBusy 判断构成双保险，任何一条路径都不会拆掉会话中的组。
     */
    public boolean releaseIdleGroup(long idleMs) {
        if (mgr == null || channel == null) return false;
        if (sP2pBusy || connecting()) return true;
        if (!groupFormed) return false;
        long now = SystemClock.elapsedRealtime();
        // GO 侧空组提前回收：client 端应用被杀（尤其 am force-stop）后，
        // 它的 TCP 轮询/传输会立刻停止，但 P2P 组可能仍留在本机框架里。
        // 超过 30s 没有任何对端 TCP 活动就查一次 clientList：
        //  - 列表为空 → 组已无 client，立即拆；
        //  - 列表非空但 60s 无 TCP 活动 → client 是残留链路（应用已死），拆。
        // 有正常 client 时它每 7~10s 会 READY 轮询，活动始终新鲜，不会误拆，
        // 5 分钟秒连窗口对存活对端保持不变。
        long peerAct = Math.max(sLastPeerActivityAt, ShareReceiver.sLastTransferEndAt);
        long idleAnchor = Math.max(peerAct, groupFormedAt);
        if (groupIsOwner && !ShareReceiver.isTransferring()
                && now - idleAnchor > EMPTY_GROUP_IDLE_MS
                && now - sLastClientProbeAt > EMPTY_GROUP_IDLE_MS) {
            probeOwnerClients(now);
        }
        long lastAct = Math.max(groupFormedAt, ShareReceiver.sLastTransferEndAt);
        if (lastAct == 0
                || now - lastAct < idleMs) return true;
        if (ShareReceiver.isTransferring()) return true; // 正在通过该组传输
        Log.i(TAG, "live group keep window expired, release, back to discoverable");
        try {
            mgr.removeGroup(channel, null);
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * GO 侧查询组内 client 列表：client 消失后框架不再给本机补发连接事件，
     * 只能主动查询才能发现"组还在但已没有对端"。查询失败仅打日志，
     * 下一 tick 再试，不阻塞 5 分钟保活逻辑。
     */
    private void probeOwnerClients(final long now) {
        sLastClientProbeAt = now;
        try {
            mgr.requestGroupInfo(channel, group -> {
                if (!groupIsOwner) return;
                int clients = group == null || group.getClientList() == null
                        ? 0 : group.getClientList().size();
                sGroupClientCount = clients;
                if (clients == 0) {
                    Log.i(TAG, "go group has no client, release early");
                    destroyGroup(true);
                    return;
                }
                long peerAct = Math.max(sLastPeerActivityAt, ShareReceiver.sLastTransferEndAt);
                if (peerAct != 0
                        && SystemClock.elapsedRealtime() - peerAct > STALE_CLIENT_MS) {
                    Log.i(TAG, "go group clients=" + clients + " but peer silent "
                            + STALE_CLIENT_MS + "ms, release stale group");
                    destroyGroup(true);
                    return;
                }
                Log.i(TAG, "go group clients=" + clients + ", keep");
            });
        } catch (Exception e) {
            Log.w(TAG, "requestGroupInfo failed: " + e);
        }
    }

    /** 对端 TCP 活动（READY 轮询/传输）：刷新 GO 空组回收锚点 */
    public static void notePeerActivity() {
        sLastPeerActivityAt = SystemClock.elapsedRealtime();
    }

    // ---------------- 发送端（A）：发现并连接 ----------------

    /** 发起 P2P 连接：优先按通告的 P2P MAC 匹配，MAC 无效时按设备名匹配 */
    public void connectTo(final String mac, final String targetName, SenderListener l) {
        if (mgr == null || channel == null) {
            l.onP2pFailed("设备不支持 WiFi 直连");
            return;
        }
        String issue = p2pIssue();
        if (issue != null) {
            l.onP2pFailed(issue);
            return;
        }
        // 占位 MAC（Android 12+ 权限限制下广播的是 02:00...）无法用于匹配，
        // 置空后改走设备名/唯一性匹配
        targetMac = validMac(mac) ? mac : null;
        this.targetName = targetName == null ? null : targetName.trim();
        listener = l;
        connectingMac = null; // 新会话重置连接挂起状态
        peersSeen = false; // 自身组建好的通知在搜索到目标前一律忽略
        lastPeerCount = -1;
        fastAttempt = false;
        groupEstablished = false;
        fallbackStarted = false;
        directTried = false;
        fastEntry = null;
        // ---- 最快路径：活组复用（零发现、零协商、零重连）----
        // 上次传输后的组还活着（保活窗口内）且对端就是目标时直接复用：
        //  - 本机是 client：GO 就是目标，直接走既有 client 发送路径；
        //  - 本机是 GO：对端（client）窗口内周期 poll 连入发 READY
        //    （前 1 分钟每 2 秒、之后每 10 秒），等它连入即推数据。
        // 这是连续互发的常态路径（实测拥挤环境下 discovery 互相
        // 撞上要 27~48 秒，活组复用 <2 秒）；窗口到期组自动拆除。
        if (groupFormed && liveGroupMatches(targetMac, this.targetName)) {
            if (!groupIsOwner && groupOwnerIp != null) {
                Log.i(TAG, "reuse live group as client, GO=" + groupOwnerIp);
                main.removeCallbacks(timeout);
                SenderListener ll = listener;
                listener = null;
                targetMac = null;
                this.targetName = null;
                ll.onP2pConnected(groupOwnerIp);
                return;
            }
            if (groupIsOwner) {
                Log.i(TAG, "reuse live group as GO, wait for client poll");
                groupEstablished = true;
                peersSeen = true;
                fastAttempt = false;
                // 挂起守卫：等待期间屏蔽 peers 匹配器，防止 PEERS_CHANGED
                // 触发对活组 client 重复 connect（实测会发生在复用等待 1 秒后）
                connectingMac = groupPeerMac;
                main.removeCallbacks(timeout);
                main.postDelayed(timeout, 90_000); // 会话兜底（对端窗口内 ≤10 秒 poll 连入）
                main.removeCallbacks(liveGroupWait);
                main.postDelayed(liveGroupWait, LIVE_GROUP_WAIT_MS);
                return;
            }
        }
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, 90_000); // 双端发现+协商+挂机留足时间
        // ---- 快路径：持久组重连 ----
        // 按缓存的对端地址直接 connect，跳过应用层 discovery；
        // supplicant 命中两端保存的持久组凭证即自动 reinvoke。
        // 注意：不能因"通告 MAC 与缓存不一致"而作废缓存——BLE 地址
        // 与对端 P2P 设备地址本来就是两个地址（实测同一设备不一致），
        // 缓存里存的是上次连接时 peers/groupInfo 里的真实 P2P 地址，
        // 才是 connect 需要的。缓存失效只能由重连失败触发（自愈）。
        P2pGroupStore.Entry e = P2pGroupStore.find(
                ctx, validMac(mac) ? mac : null, this.targetName);
        if (e != null && validMac(e.peerMac)) {
            fastEntry = e;
            fastAttempt = true;
            Log.i(TAG, "persistent fast path: peer=" + e.peerMac
                    + " ownerMe=" + e.ownerMe);
            main.removeCallbacks(fastTimeout);
            main.postDelayed(fastTimeout, FAST_CONNECT_TIMEOUT_MS);
            prepareAndReinvoke();
            return;
        }
        legacyStart();
    }

    /** GO 侧活组等待对端 poll 的超时：超时回退全流程（对端应用可能已退出） */
    private static final long LIVE_GROUP_WAIT_MS = 15_000L;
    private final Runnable liveGroupWait = new Runnable() {
        @Override
        public void run() {
            if (listener == null) return; // 会话已结束（发送成功/取消）
            if (ShareReceiver.isTransferring()) return; // 对端已连入，传输进行中
            Log.w(TAG, "live group wait timeout, fallback to full flow");
            connectingMac = null; // 解除复用挂起守卫，legacy 流程匹配需要
            legacyStart();
        }
    };

    /** 持久组快路径连接超时：未建组自动回退全流程 */
    private final Runnable fastTimeout = new Runnable() {
        @Override
        public void run() {
            if (listener == null || !fastAttempt || groupEstablished) return;
            Log.w(TAG, "persistent fast connect timeout, fallback to full flow");
            try {
                mgr.cancelConnect(channel, null); // 撤销挂起的重连邀请
            } catch (Exception ignored) {
            }
            fastFallback(null);
        }
    };

    /** 活组对端是否就是目标（MAC 或 P2P 设备名匹配，规则与 peers 匹配一致） */
    private boolean liveGroupMatches(String mac, String name) {
        String pm = groupPeerMac;
        String pn = groupPeerName;
        if (pm == null && pn == null) return false;
        if (mac != null && pm != null && mac.equalsIgnoreCase(pm)) return true;
        if (name != null && !name.isEmpty() && pn != null) {
            // peer 设备名广播时被截断，长名做前缀匹配（与 peers 匹配规则一致）
            if (pn.equalsIgnoreCase(name)) return true;
            if (pn.length() >= 8 && name.regionMatches(true, 0, pn, 0, pn.length())) {
                return true;
            }
        }
        return false;
    }

    /** 快路径前置：本机挂着组（上次会话残留）时先拆组再重连 */
    private void prepareAndReinvoke() {
        if (mgr == null || channel == null || !fastAttempt) return;
        try {
            mgr.requestGroupInfo(channel, group -> {
                if (!fastAttempt) return;
                if (group != null) {
                    Log.i(TAG, "fast path: tearing down current group first");
                    try {
                        mgr.removeGroup(channel, null);
                    } catch (Exception ignored) {
                    }
                    main.postDelayed(this::reinvokePersistent, 1200);
                } else {
                    reinvokePersistent();
                }
            });
        } catch (Exception e) {
            reinvokePersistent();
        }
    }

    /**
     * 持久组快速重连：按缓存的對端地址直接发起 connect（跳过应用层
     * discovery 等待）。两端 supplicant 均存有上次连接的持久组凭证时，
     * 系统自动走持久组邀请/重连（reinvoke），跳过 GO Negotiation 的
     * WPS 配网环节，对端通常免确认弹窗，1~3 秒建链。
     * - API 33+：必须显式 enablePersistentMode(true)（33+ 默认非持久）；
     * - API 33-：组默认持久，supplicant 命中凭证即自动重连。
     * 重连方向（本机重建 GO 组或加入对端组）由 supplicant 依据凭证
     * 自动处理；onConnectionChanged 中 peersSeen 已置位，组建好即按
     * 既有 GO/Client 分支完成发送回调。
     */
    private void reinvokePersistent() {
        if (mgr == null || channel == null || !fastAttempt) return;
        final String peer = fastEntry.peerMac;
        try {
            connectingMac = peer; // 挂起守卫同步生效
            peersSeen = true;     // 持久重连不走 discovery，直接允许 formed 判定
            mgr.connect(channel, buildPersistentConfig(peer),
                    new WifiP2pManager.ActionListener() {
                        @Override
                        public void onSuccess() {
                            main.removeCallbacks(discoverKeepAlive);
                            Log.i(TAG, "persistent reinvoke requested: " + peer);
                        }

                        @Override
                        public void onFailure(int reason) {
                            if (reason == WifiP2pManager.BUSY && fastAttempt) {
                                // 拆组未完成等瞬时占用：2 秒后重试一次
                                Log.i(TAG, "persistent reinvoke busy("
                                        + p2pReasonName(reason) + "), retry in 2s");
                                main.postDelayed(() -> {
                                    if (fastAttempt) reinvokePersistent();
                                }, 2000);
                                return;
                            }
                            // reinvoke 被拒（旧日志实测 reason=0/ERROR）：部分 ROM
                            // 对 enablePersistentMode(true) 路径支持不完整，先按缓存
                            // MAC 试一次普通直连（仍可能命中 supplicant 既有凭证），
                            // 再失败才回退全流程
                            if (!directTried) {
                                directTried = true;
                                Log.w(TAG, "reinvoke failed reason="
                                        + p2pReasonName(reason) + ", try direct connect");
                                directConnectCached(peer);
                                return;
                            }
                            fastFallback("reinvoke failed reason=" + p2pReasonName(reason));
                        }
                    });
        } catch (Exception e) {
            fastFallback("reinvoke exception: " + e.getMessage());
        }
    }

    /**
     * 构造启用持久组的连接配置：
     * - API 33+：Builder + enablePersistentMode(true)（33+ 默认非持久，
     *   不开启则每次连接都是全量 GO 协商 + WPS）；
     * - API 33-：默认组即持久，普通配置即可（supplicant 自动重连）。
     */
    private static WifiP2pConfig buildPersistentConfig(String peerMac) {
        if (Build.VERSION.SDK_INT >= 33) {
            return new WifiP2pConfig.Builder()
                    .setDeviceAddress(MacAddress.fromString(peerMac))
                    .enablePersistentMode(true)
                    .build();
        }
        WifiP2pConfig cfg = new WifiP2pConfig();
        cfg.deviceAddress = peerMac;
        return cfg;
    }

    /**
     * 持久组普通直连兜底（reinvoke 失败后调用）：
     * 按缓存 MAC 再发起一次不带持久组标记的普通 connect。部分 ROM 上
     * 显式 persistentMode 的 reinvoke 会被框架直接拒绝（reason=ERROR），
     * 但普通 connect 仍可能命中 supplicant 里的既有凭证完成建链；
     * 仍失败才回退 discovery 全流程。fastAttempt 保持 true，快路径
     * 超时/建组事件逻辑与 reinvoke 路径完全一致。
     */
    private void directConnectCached(final String peer) {
        if (mgr == null || channel == null || !fastAttempt) return;
        try {
            connectingMac = peer;
            peersSeen = true;
            WifiP2pConfig cfg;
            if (Build.VERSION.SDK_INT >= 33) {
                cfg = new WifiP2pConfig.Builder()
                        .setDeviceAddress(MacAddress.fromString(peer))
                        .build();
            } else {
                cfg = new WifiP2pConfig();
                cfg.deviceAddress = peer;
            }
            mgr.connect(channel, cfg, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    main.removeCallbacks(discoverKeepAlive);
                    Log.i(TAG, "direct connect requested: " + peer);
                }

                @Override
                public void onFailure(int reason) {
                    fastFallback("direct connect failed " + p2pReasonName(reason));
                }
            });
        } catch (Exception e) {
            fastFallback("direct connect exception: " + e.getMessage());
        }
    }

    /** 快路径失败/超时：保留凭证留待发现阶段重试，自动回退全流程 */
    private void fastFallback(String reason) {
        if (fallbackStarted || listener == null) return;
        fallbackStarted = true;
        fastAttempt = false;
        main.removeCallbacks(fastTimeout);
        if (fastEntry != null) {
            // 不删除持久组缓存：旧日志实测 reinvoke/直连同步失败多为
            // ERROR(0)（框架拒绝），凭证本身往往有效。发现到目标后
            // 再用该 MAC 发一次持久组 connect，仍失败才删除并普通 connect
            retryPersistentMac = fastEntry.peerMac;
            Log.i(TAG, "fast path fallback: keep persistent entry "
                    + fastEntry.peerMac + " for post-discovery retry");
            fastEntry = null;
        }
        connectingMac = null;
        peersSeen = false;
        if (reason != null) Log.w(TAG, "fast path fallback: " + reason);
        legacyStart();
    }

    /**
     * 慢路径（首次连接全流程）启动：discovery 保活 + 按需拆组。
     * 仅当本机确实挂着组时才拆组并等待解散，无组立即搜索，
     * 省去原先固定的 1.2 秒等待。
     */
    private void legacyStart() {
        main.removeCallbacks(timeout);
        main.removeCallbacks(liveGroupWait);
        main.postDelayed(timeout, 90_000); // 重新给全流程完整的 90 秒窗口
        // 发现保活：系统 discovery 可能被其它应用中断且不回调，导致
        // 搜索窗口内 peers 不再刷新（实测 60 秒窗口只刷了前 2 秒）。
        // 每 15 秒检查 PEERS_CHANGED 活性，停了立即强制重启
        main.removeCallbacks(discoverKeepAlive);
        main.postDelayed(discoverKeepAlive, 15_000);
        // 本机若挂着 GO 组（接收端预建组未解散），必须先退出才能加入对端组，
        // 否则两端都是 Group Owner 无法互联；无组时直接搜索
        try {
            mgr.requestGroupInfo(channel, group -> {
                long delay = 0;
                if (group != null) {
                    Log.i(TAG, "legacy: tearing down current group first");
                    try {
                        mgr.removeGroup(channel, null);
                    } catch (Exception ignored) {
                    }
                    delay = 1200; // 解散是异步的，稍作等待再搜索
                }
                main.postDelayed(() -> {
                    // 预热命中：BLE 扫描后已提前启动 discovery 且仍在有效
                    // 窗口内，直接复用，省掉系统 discoverPeers 冷启动
                    // （旧日志实测首轮从 discover 到命中目标约 7.18s）。
                    // 仅本机无组时才可复用：有组需先拆组再重新搜索。
                    if (group == null && prewarmFresh()) {
                        Log.i(TAG, "reuse prewarm discovery (age="
                                + (SystemClock.elapsedRealtime() - prewarmStartedAt) + "ms)");
                        lastDiscoverStartAt = SystemClock.elapsedRealtime();
                    } else {
                        startDiscoverWithRetry(1);
                    }
                }, delay);
            });
        } catch (Exception e) {
            try {
                mgr.removeGroup(channel, null);
            } catch (Exception ignored) {
            }
            main.postDelayed(() -> startDiscoverWithRetry(1), 1200);
        }
    }

    /** 发送窗口内的 discovery 保活任务 */
    private final Runnable discoverKeepAlive = new Runnable() {
        @Override
        public void run() {
            boolean sending = targetMac != null || (targetName != null && !targetName.isEmpty());
            if (!sending) return; // 会话已结束，自然退出
            if (connectingMac != null) {
                // connect 请求已发出：对端可能正在邀请/弹窗确认，此时重启
                // discovery 会与本机 connect 抢框架（BUSY/邀请中断），
                // 只保留节拍，不做 forceDiscover；失败/回退路径会重新调度
                Log.i(TAG, "discovery keepalive paused: connect pending "
                        + connectingMac);
                main.postDelayed(this, 10_000);
                return;
            }
            if (SystemClock.elapsedRealtime() - lastPeerEventAt > 20_000L) {
                // 实测拥挤环境（10+ 邻居）下系统 find 会在 peers 不再刷新后
                // 长时间空转：第 2 次发送空转 29 秒才发现目标。发送窗口内
                // 收紧到空闲 20 秒即强制重启（快路径正常时不走这里）
                Log.i(TAG, "discovery idle >20s during send, force restart");
                forceDiscover();
            }
            main.postDelayed(this, 10_000);
        }
    };

    /** 强制重启 discovery（绕过活性/节流判定，用于事件驱动与保活） */
    public void forceDiscover() {
        if (mgr == null || channel == null || groupFormed) return;
        if (p2pIssue() != null) return;
        lastPeerEventAt = 0;
        lastDiscoverStartAt = SystemClock.elapsedRealtime();
        try {
            mgr.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    Log.i(TAG, "discovery started (forced)");
                }

                @Override
                public void onFailure(int reason) {
                    Log.i(TAG, "force discovery fail reason=" + reason);
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** 启动发现；BUSY（解散/协商未完成占住框架）时 2 秒后重试一次 */
    private void startDiscoverWithRetry(final int remain) {
        try {
            mgr.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    lastDiscoverStartAt = SystemClock.elapsedRealtime();
                    Log.i(TAG, "discoverPeers ok");
                }

                @Override
                public void onFailure(int reason) {
                    if (remain > 0 && (reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR)) {
                        Log.i(TAG, "discoverPeers busy(" + reason + "), retry in 2s");
                        main.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                startDiscoverWithRetry(remain - 1);
                            }
                        }, 2000);
                    } else {
                        fail("P2P 搜索失败(" + reason + ")");
                    }
                }
            });
        } catch (Exception e) {
            fail("P2P 搜索异常: " + e.getMessage());
        }
    }

    /**
     * 解散本机 P2P 组并重启可发现（发送会话结束后调用）：
     * 尽快回到可发现状态，支持两端连续互发。
     */
    public void releaseGroup() {
        if (mgr == null || channel == null) return;
        try {
            mgr.removeGroup(channel, null);
        } catch (Exception ignored) {
        }
        lastDiscoverStartAt = 0; // 解散后立即恢复可发现轮询
    }

    /** 取消等待（页面销毁时调用） */
    public void cancelConnect() {
        main.removeCallbacks(timeout);
        main.removeCallbacks(fastTimeout);
        main.removeCallbacks(liveGroupWait);
        targetMac = null;
        targetName = null;
        connectingMac = null;
        listener = null;
        fastAttempt = false;
        fastEntry = null;
        retryPersistentMac = null;
        directTried = false;
    }

    private void onPeers() {
        // 名字未就绪时顺带补一次主动查询（广播可能被 ROM 拒收，见 fetchSelfInfo）
        if (thisDeviceName == null) fetchSelfInfo();
        if (mgr == null || channel == null) return;
        if (targetMac == null && targetName == null) return;
        try {
            mgr.requestPeers(channel, peerListListener);
        } catch (Exception ignored) {
        }
    }

    /**
     * 主动查询本机 P2P 设备信息（API 28+），不依赖系统广播：
     * 部分 ROM 对 P2P 广播（PEERS_CHANGED / THIS_DEVICE_CHANGED）强制要求
     * 接收方持有 ACCESS_FINE_LOCATION，缺权时广播被 BroadcastQueue 静默
     * 拒收，selfName() 永远为空 → BLE 通告无名 → 发送端按名匹配必败。
     */
    private void fetchSelfInfo() {
        if (mgr == null || channel == null || Build.VERSION.SDK_INT < 28) return;
        try {
            mgr.requestDeviceInfo(channel, device -> {
                if (device != null && device.deviceName != null
                        && !device.deviceName.trim().isEmpty()) {
                    String n = device.deviceName.trim();
                    if (!n.equals(thisDeviceName)) {
                        boolean firstTime = thisDeviceName == null || thisDeviceName.isEmpty();
                        thisDeviceName = n;
                        Log.i(TAG, "self p2p name (query): " + n);
                        // 首次拿到名字：通知常驻服务立刻刷新分享通告，
                        // 不能等 15 秒 tick（发送端可能正好在这段窗口内扫描）
                        if (firstTime) {
                            Runnable r = sOnSelfNameReady;
                            if (r != null) main.post(r);
                        }
                    }
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "requestDeviceInfo failed: " + e);
        }
    }

    /** 是否已在系统发现的 peers 中定位到目标（此后 CONNECTION_CHANGED 才视为对端连接） */
    private boolean peersSeen = false;
    /** 上次 peers 数量（日志去重） */
    private int lastPeerCount = -1;

    private final WifiP2pManager.PeerListListener peerListListener =
            new WifiP2pManager.PeerListListener() {
                @Override
                public void onPeersAvailable(WifiP2pDeviceList peerList) {
                    if (fastAttempt) return; // 持久重连不走 discovery，忽略邻居列表事件
                    if (targetMac == null && targetName == null && !connecting()) return;
                    if (peerList == null) return;
                    Collection<WifiP2pDevice> list = peerList.getDeviceList();
                    // 名单全量打点（限频：仅数量变化时），区分"没发现"与"没匹配"
                    if (list.size() != lastPeerCount) {
                        StringBuilder sb = new StringBuilder();
                        for (WifiP2pDevice d : list) {
                            sb.append(" [").append(d.deviceName).append("|")
                                    .append(d.deviceAddress).append("]");
                        }
                        Log.i(TAG, "peers(" + list.size() + "):" + sb);
                    }
                    WifiP2pDevice hit = null;
                    if (targetMac != null) {
                        // 匹配 1：通告携带的 MAC（对端 P2P 地址==BLE 地址的设备直接命中）
                        for (WifiP2pDevice d : list) {
                            if (targetMac.equalsIgnoreCase(d.deviceAddress)) {
                                hit = d;
                                break;
                            }
                        }
                    }
                    if (hit == null && targetName != null && !targetName.isEmpty()) {
                        // 匹配 2：按设备名匹配。
                        // P2P 设备名广播时被截断到 32 字节，长设备名只能做
                        // 前缀匹配（peer 名是目标名的前缀），过短的名字不参与
                        for (WifiP2pDevice d : list) {
                            String pn = d.deviceName;
                            if (pn == null) continue;
                            // 完全相等不限长度：短名字（如用户随手设的
                            // "777888"）也要能精确命中，长度门槛只用于
                            // 前缀模糊匹配防误撞
                            if (targetName.equalsIgnoreCase(pn)) {
                                hit = d;
                                break;
                            }
                            if (pn.length() < 8) continue;
                            if (targetName.regionMatches(
                                    true, 0, pn, 0, pn.length())
                                    || pn.regionMatches(true, 0, targetName, 0,
                                            Math.min(targetName.length(), pn.length()))) {
                                hit = d;
                                break;
                            }
                        }
                        if (hit != null) {
                            Log.i(TAG, "target matched by name: " + hit.deviceName
                                    + " " + hit.deviceAddress);
                        } else if (targetName.length() >= 16) {
                            // 匹配 3：核心名兜底。系统为 P2P 生成的默认设备名
                            // （如 "Lenovo Legion Tab (8.8",5)_W9El"）与 BLE 缓存
                            // 蓝牙名（"shuai777's Lenovo Legion Tab (8.8", 3)"）
                            // 共享机型核心但首尾不同——用 peer 名前 16 字符在
                            // 目标名中查找（同型号撞名概率低，且是最后兜底）
                            for (WifiP2pDevice d : list) {
                                String pn = d.deviceName;
                                if (pn == null || pn.length() < 16
                                        || pn.startsWith("DIRECT-")) continue;
                                if (targetName.contains(pn.substring(0, 16))) {
                                    hit = d;
                                    Log.i(TAG, "target matched by core name: " + pn
                                            + " " + d.deviceAddress);
                                    break;
                                }
                            }
                        }
                    }
                    if (hit == null && targetMac == null
                            && (targetName == null || targetName.isEmpty())) {
                        if (list.size() == 1) {
                            // BLE 通告未带 P2P MAC 的容错：附近仅一台 P2P 设备时直接连它
                            hit = list.iterator().next();
                            Log.i(TAG, "mac unknown, fallback to only peer: " + hit.deviceAddress);
                        } else if (!list.isEmpty()) {
                            fail("附近有多台直连设备，无法定位目标，请稍后重试");
                            return;
                        }
                    }
                    if (hit == null) {
                        // PEERS_CHANGED 回调频繁，仅在数量变化时打日志
                        if (list.size() != lastPeerCount) {
                            lastPeerCount = list.size();
                            Log.i(TAG, "target not in peers yet (" + list.size() + " seen)");
                        }
                        return; // 等待下一轮 PEERS_CHANGED
                    }
                    peersSeen = true;
                    if (connectingMac != null) {
                        // 连接请求已发出（对端很可能正显示"接受/拒绝"弹窗）：
                        // 绝不能重复 connect——第二次调用会被框架以 BUSY(2)
                        // 拒绝，此前这会把整个发送会话立即判死，用户在对端
                        // 点"接受"时已无人接收
                        if (!connectingMac.equalsIgnoreCase(hit.deviceAddress)) {
                            Log.i(TAG, "connect pending to " + connectingMac
                                    + ", skip new target " + hit.deviceAddress);
                        }
                        return;
                    }
                    // 发现命中快路径保留下来的持久组对端：先用持久组配置
                    // connect（可能命中 supplicant 既有凭证），失败才删缓存
                    String retry = retryPersistentMac;
                    if (retry != null && retry.equalsIgnoreCase(hit.deviceAddress)) {
                        retryPersistentMac = null;
                        Log.i(TAG, "target matched retained persistent entry, "
                                + "retry persistent connect: " + hit.deviceAddress);
                        connectingMac = hit.deviceAddress;
                        connectRetainedPersistent(hit.deviceAddress);
                        return;
                    }
                    Log.i(TAG, "target found, connecting: " + hit.deviceAddress);
                    connectingMac = hit.deviceAddress; // 挂起守卫从现在起生效
                    connectPeer(hit.deviceAddress, 3);
                }
            };

    /**
     * 发现阶段命中持久组缓存目标后的重试：
     * 与快路径相同的持久组配置再 connect 一次，成功则等待建组回调；
     * 失败（通常是凭证确实失效）才删除缓存并退回普通 connect。
     */
    private void connectRetainedPersistent(final String mac) {
        if (mgr == null || channel == null || listener == null) return;
        try {
            mgr.connect(channel, buildPersistentConfig(mac),
                    new WifiP2pManager.ActionListener() {
                        @Override
                        public void onSuccess() {
                            main.removeCallbacks(discoverKeepAlive);
                            Log.i(TAG, "persistent connect requested after discovery: "
                                    + mac);
                        }

                        @Override
                        public void onFailure(int reason) {
                            Log.w(TAG, "persistent connect failed "
                                    + p2pReasonName(reason)
                                    + ", drop cache and retry normal connect");
                            P2pGroupStore.remove(ctx, mac);
                            connectingMac = null;
                            if (listener != null) connectPeer(mac, 3);
                        }
                    });
        } catch (Exception e) {
            Log.w(TAG, "persistent connect exception: " + e);
            P2pGroupStore.remove(ctx, mac);
            connectingMac = null;
            if (listener != null) connectPeer(mac, 3);
        }
    }

    /**
     * 发起 P2P 连接（BUSY 时延迟重试）。
     * BUSY 通常意味着框架忙于解散旧组/上一次邀请仍在排队——不清除
     * connectingMac，重试同一地址；用户在对端拒绝弹窗后，重试会重新
     * 发出邀请（对端弹窗会再次出现），直到 90 秒会话超时。
     *
     * @param remain BUSY 重试剩余次数（每次间隔 3 秒）
     */
    private void connectPeer(final String mac, final int remain) {
        try {
            // API 33+ 默认组非持久，必须显式开启持久组：首次连接即
            // 保存凭证，之后 supplicant 自动走持久组重连（免 WPS/弹窗）
            WifiP2pConfig cfg = buildPersistentConfig(mac);
            mgr.connect(channel, cfg, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    // connect 已受理：等待协商期间停掉 discovery 保活，
                    // 避免保活任务再次 discoverPeers 打断邀请
                    main.removeCallbacks(discoverKeepAlive);
                    Log.i(TAG, "connect requested: " + mac);
                }

                @Override
                public void onFailure(int reason) {
                    if (reason == WifiP2pManager.BUSY && remain > 0) {
                        Log.i(TAG, "connect busy, retry in 3s (" + remain + " left): " + mac);
                        main.postDelayed(() -> {
                            if (mac.equalsIgnoreCase(connectingMac) && listener != null) {
                                connectPeer(mac, remain - 1);
                            }
                        }, 3000);
                        return;
                    }
                    connectingMac = null;
                    fail("P2P 连接失败(" + reason + ")");
                }
            });
        } catch (Exception e) {
            connectingMac = null;
            fail("P2P 连接异常: " + e.getMessage());
        }
    }

    private boolean connecting() {
        return listener != null;
    }

    /** client 挂机已触发标记（同一组建立只触发一次） */
    private boolean clientJoinFired = false;

    private void onConnectionChanged() {
        if (mgr == null || channel == null) return;
        try {
            mgr.requestConnectionInfo(channel, new WifiP2pManager.ConnectionInfoListener() {
                @Override
                public void onConnectionInfoAvailable(WifiP2pInfo info) {
                    if (info == null) return;
                    lastInfoAt = SystemClock.elapsedRealtime();
                    groupFormed = info.groupFormed;
                    sGroupFormed = info.groupFormed;
                    if (info.groupFormed) {
                        groupFormedAt = SystemClock.elapsedRealtime();
                        groupIsOwner = info.isGroupOwner;
                        sGroupOwner = info.isGroupOwner;
                        groupOwnerIp = (!info.isGroupOwner
                                && info.groupOwnerAddress != null)
                                ? info.groupOwnerAddress : null;
                        if (!groupEstablished) {
                            // 首次建组：快路径使命完成（防超时误杀已建链会话），
                            // 并保存持久组凭证供下次秒连
                            groupEstablished = true;
                            fastAttempt = false;
                            main.removeCallbacks(fastTimeout);
                            capturePersistentGroup();
                        }
                    } else {
                        groupFormedAt = 0;
                        groupIsOwner = false;
                        sGroupOwner = false;
                        groupOwnerIp = null;
                        groupPeerMac = null;
                        groupPeerName = null;
                    }
                    Log.i(TAG, "p2p info: formed=" + info.groupFormed
                            + " owner=" + info.isGroupOwner
                            + " addr=" + info.groupOwnerAddress);
                    if (!info.groupFormed) {
                        clientJoinFired = false;
                        // 无组状态由 keepDiscoverable() 维持可发现，
                        // 不再自动重建自主 GO 组（空挂的自主 GO 无法被
                        // 发送端 discovery 发现，是"搜索不到接收端"的根因）
                        if (!sP2pBusy && !connecting()) keepDiscoverable(true);
                        return;
                    }
                    // ---- 发送端：在 peers 中定位到目标之后的组建立才是对端连接 ----
                    // 此前的 formed=true（自身组重建）必须忽略，否则会误判"对端未成为 GO"
                    if (connecting() && peersSeen) {
                        if (!info.isGroupOwner && info.groupOwnerAddress != null) {
                            // 本机是 client：直连 GO（对端）的接收端口发送
                            main.removeCallbacks(timeout);
                            SenderListener l = listener;
                            listener = null;
                            l.onP2pConnected(info.groupOwnerAddress);
                        }
                        // 本机是 GO：等待对端（client）连入接收端口后由
                        // ShareReceiver 的 READY 握手触发发送，不在此处回调；
                        // 30 秒超时由 connectTo 的 timeout 兜底
                        return;
                    }
                    // ---- 接收端：以 client 身份进组时，主动连入 GO 挂机等数据 ----
                    if (!connecting() && !info.isGroupOwner
                            && info.groupOwnerAddress != null && !clientJoinFired
                            && sClientJoin != null) {
                        clientJoinFired = true;
                        Log.i(TAG, "joined group as client, will hook to GO: "
                                + info.groupOwnerAddress);
                        sClientJoin.onJoinedAsClient(info.groupOwnerAddress);
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** GO 侧组信息捕获重试标记（组建组瞬间 clientList 可能尚未填充） */
    private boolean captureRetried = false;

    /**
     * 保存持久组对端信息（组建成功时调用，两端各自保存本机视角）：
     * 记录对端地址/名 + 本机 GO/Client 角色，供下次 connectTo 命中
     * 持久组重连快路径（跳过应用层 discovery，系统自动免 WPS 重连）。
     */
    private void capturePersistentGroup() {
        if (mgr == null || channel == null) return;
        try {
            mgr.requestGroupInfo(channel, group -> {
                if (group == null) return;
                P2pGroupStore.Entry e = new P2pGroupStore.Entry();
                e.savedAt = System.currentTimeMillis();
                if (group.isGroupOwner()) {
                    // 本机 GO：记录连入的 client；重连时本机重建组并邀请对方
                    WifiP2pDevice c = null;
                    if (group.getClientList() != null && !group.getClientList().isEmpty()) {
                        c = group.getClientList().iterator().next();
                    }
                    if (c == null || !validMac(c.deviceAddress)) {
                        // 组建组瞬间 clientList 可能尚未就绪：延迟重取一次
                        if (!captureRetried) {
                            captureRetried = true;
                            main.postDelayed(this::capturePersistentGroup, 1500);
                        }
                        return;
                    }
                    e.peerMac = c.deviceAddress;
                    e.peerName = c.deviceName;
                    e.ownerMe = true;
                } else {
                    WifiP2pDevice o = group.getOwner();
                    if (o == null || !validMac(o.deviceAddress)) return;
                    e.peerMac = o.deviceAddress;
                    e.peerName = o.deviceName;
                    e.ownerMe = false;
                }
                captureRetried = false;
                groupPeerMac = e.peerMac;   // 供活组复用判定
                groupPeerName = e.peerName;
                // 记住本次目标设备的蓝牙地址：下次对端 P2P 名晚到/缺失时，
                // find 仍能按蓝牙地址命中本条缓存，持久组快路径照常可用
                e.bleMac = validMac(targetMac) ? targetMac : null;
                P2pGroupStore.put(ctx, e);
            });
        } catch (Exception ignored) {
        }
    }

    private void fail(String reason) {
        Log.w(TAG, "p2p failed: " + reason);
        main.removeCallbacks(timeout);
        main.removeCallbacks(fastTimeout);
        main.removeCallbacks(liveGroupWait);
        main.removeCallbacks(discoverKeepAlive);
        SenderListener l = listener;
        listener = null;
        targetMac = null;
        connectingMac = null;
        fastAttempt = false;
        fastEntry = null;
        retryPersistentMac = null;
        if (l != null) l.onP2pFailed(reason);
    }

    // ---------------- 广播 ----------------

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(action)) {
                // PEERS_CHANGED 持续到达 = 本机 discovery 仍在运行的活性信号
                lastPeerEventAt = SystemClock.elapsedRealtime();
                onPeers();
            } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
                onConnectionChanged();
            } else if (WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION.equals(action)) {
                WifiP2pDevice d = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE);
                if (d != null) {
                    // 设备名是真实值（系统只匿名化 deviceAddress），供扫描响应通告
                    if (d.deviceName != null && !d.deviceName.trim().isEmpty()) {
                        String n = d.deviceName.trim();
                        boolean firstTime = thisDeviceName == null
                                || thisDeviceName.isEmpty();
                        thisDeviceName = n;
                        // 广播路径同样是"名字首次就绪"：必须立刻通知常驻服务
                        // 重播分享通告，否则要等 15 秒 tick，这期间发送端扫到
                        // 的目标 p2pName=null（旧日志里首次发送因此超时失败）
                        if (firstTime) {
                            Runnable r = sOnSelfNameReady;
                            if (r != null) main.post(r);
                        }
                    }
                }
            }
        }
    };

    // ---------------- 工具 ----------------
}
