package com.zuk.picshow.share;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.zuk.picshow.R;
import com.zuk.picshow.data.Prefs;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * B 端照片接收服务：监听固定 TCP 端口，接收局域网（或 WiFi P2P 链路）上
 * 其他电子相框设备分享来的照片。由 FrameService 持有生命周期，
 * 就绪状态（sReady）供 BLE 分享通告判断。
 * 传输协议（文本行头 + 二进制流，参考主流快传工具的简化设计）：
 *   发送端 → "PICSHOW/1\n"                     接收端 → "OK\n"
 *   发送端 → "FILE <名字字节数> <文件大小>\n"
 *            + 名字原始字节 + 文件内容          接收端落盘后回 "OK\n"
 *   发送端 → "BYE\n"                           接收端 → "OK\n" 并关闭连接
 * P2P 场景扩展（本机为 client 角色、对端为 Group Owner 时）：
 *   client 侧主动连入 GO 的本端口并发送 "READY\n"，GO 侧若存在激活的
 *   发送会话（sSenderHook）则用该连接开始推送照片，否则回 "ERR\n" 关闭。
 *   传输完成后组在保活窗口（P2pHelper.LIVE_GROUP_KEEP_MS，5 分钟，
 *   覆盖"连续互发几张"）内保持存活：client 侧轮询 GO 发 READY 探测
 *   （自适应 2s→10s），GO 有发送会话即触发推送（窗口内连发 <2 秒）；
 *   窗口到期停轮询，组由两端超时逻辑拆除，空闲功耗归零。
 * 收到的照片保存到 照片目录/Received（未设置照片目录时保存到
 * /sdcard/PicShow/Received），并触发媒体扫描入库。
 */
public class ShareReceiver {

    public static final String TAG = "PicShow.Share";
    /** 接收服务固定端口 */
    public static final int PORT = 28611;
    private static final String CHANNEL_ID = "share_recv";
    private static final int NOTIF_ID = 2001;

    /** GO 端收到 "READY" 时回调（发送页注册；把该连接交给发送流程） */
    public interface SenderHook {
        void onClientReady(Socket s);
    }

    /** 收到照片回调（播放页注册）：paths 为本次成功落盘的照片，按接收顺序 */
    public interface ReceivedListener {
        void onReceived(List<String> paths);
    }

    /** 播放页设置（扫描线程回调，实现方自行切 UI 线程）；置 null 即注销。
     *  服务 stop() 不清理——由页面自管生命周期 */
    public static volatile ReceivedListener sReceivedListener;

    /** 发送会话激活时由 ShareActivity 设置，结束/销毁时置 null */
    public static volatile SenderHook sSenderHook;

    private static final Object LOCK = new Object();
    private static volatile boolean running = false;
    /** 接收服务代次：start/stop 递增，旧 accept 线程退出时不得清掉新实例的 socket */
    private static int recvGen = 0;
    /** 接收服务是否就绪（供广播通告与设置页展示） */
    public static volatile boolean sReady = false;
    /** 有连接正在传输（供 P2P 空闲组回收判断，传输中不得拆组） */
    private static volatile boolean sTransferring = false;
    /** 最近一次传输结束时间（elapsedRealtime，0=无）：活组保活窗口锚点，
     *  本端发完（ShareActivity）/收完（receiveSession）都刷新 */
    public static volatile long sLastTransferEndAt = 0;
    /** 最近一次接收成功时间（elapsedRealtime，0=无）：成功后 client 轮询
     *  降频，避免已经拿到照片仍每 2 秒空连 GO（旧日志实测成功后空转 9 次） */
    public static volatile long sLastReceiveOkAt = 0;
    private static volatile ServerSocket serverSocket;
    /** 应用上下文（事件驱动探测在非主线程发起连接需要） */
    private static volatile Context sApp;
    /** client 连接单飞锁：事件驱动探测与轮询兜底互斥，避免并发 socket */
    private static final ReentrantLock JOIN_LOCK = new ReentrantLock();
    /** 事件驱动探测进行中标记（避免重复起线程） */
    private static final AtomicBoolean PROBE_IN_FLIGHT = new AtomicBoolean(false);
    /** 上次事件驱动探测时间（elapsedRealtime）：广播帧密集时节流 */
    private static volatile long sLastProbeAt = 0;
    /** GO 侧挂起等待复用的 READY 连接（A 端暂无发送会话时保留） */
    private static volatile Socket sPendingReadySocket;
    private static volatile long sPendingReadyAt = 0;
    /** READY 连接挂起复用窗口：开始发送时优先复用该 socket */
    private static final long READY_HOLD_MS = 15_000L;

    public static boolean isReady() {
        return sReady;
    }

    /** 是否有连接正在传输 */
    public static boolean isTransferring() {
        return sTransferring;
    }

    /** 传输完成：刷新活组保活窗口锚点（发送端/接收端共用） */
    public static void noteTransferEnd() {
        sLastTransferEndAt = SystemClock.elapsedRealtime();
    }

    public static int port() {
        return PORT;
    }

    /** 启动接收服务（幂等） */
    public static void start(Context ctx) {
        final int gen;
        synchronized (LOCK) {
            if (running) return;
            running = true;
            gen = ++recvGen;
        }
        final Context app = ctx.getApplicationContext();
        sApp = app;
        // 注册 P2P client 挂机回调：本机以 client 身份进组后自动连入 GO 等数据
        P2pHelper.sClientJoin = new P2pHelper.ClientJoinListener() {
            @Override
            public void onJoinedAsClient(final InetAddress groupOwnerAddress) {
                // 发送会话进行中：本机是发送端，不能切到"接收端 client 挂机"
                // （startSend 会启动本服务以保证 GO 侧 READY 监听，此守卫防止
                // 协商成本机为 client 时被误切角色）
                if (P2pHelper.sP2pBusy) {
                    Log.i(TAG, "sender session active, skip client join");
                    return;
                }
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        joinAsClient(app, groupOwnerAddress);
                        // 传输完成后组保持存活（发送端下次发送秒连复用）：
                        // 本机作为 client 周期性连入 GO 发 READY 探测，GO 侧
                        // 有发送会话即开始推送，无则回 ERR 继续轮询等待
                        runClientPollLoop(app, groupOwnerAddress);
                    }
                }, "share-join");
                t.start();
            }
        };
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runAcceptLoop(app, gen);
            }
        }, "share-recv");
        t.start();
    }

    /** 停止接收服务（幂等） */
    public static void stop() {
        final ServerSocket ss;
        synchronized (LOCK) {
            running = false;
            recvGen++; // 使旧 accept 线程的 finally 失效，避免清掉下一次 start 的 socket
            sReady = false;
            sApp = null;
            ss = serverSocket;
            serverSocket = null;
        }
        P2pHelper.sClientJoin = null;
        closePendingReady("receiver stopped");
        try {
            if (ss != null) ss.close();
        } catch (Exception ignored) {
        }
    }

    /**
     * 事件驱动探测（B 端听到 A 的分享广播时立即调用）：
     * 本机已是 P2P client 且有活组 GO 地址时，立刻连入 GO 发一次 READY，
     * 不必再等 2 秒轮询周期——A 点选后若组已存在可提前触发传输。
     * 单飞 + 防并发：已有探测/传输在跑时直接返回；失败静默，
     * 原有轮询继续兜底。调用方（FrameService 主线程）不阻塞。
     */
    public static void probeNow() {
        final Context app = sApp;
        if (!running || app == null) return;
        if (!P2pHelper.sGroupFormed || P2pHelper.sGroupOwner) return;
        final InetAddress go = P2pHelper.groupOwnerAddress();
        if (go == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - sLastProbeAt < 2_000L) return; // 广播帧密集，2 秒节流
        if (isTransferring()) return; // 正在传输，勿并发 socket
        if (!PROBE_IN_FLIGHT.compareAndSet(false, true)) return;
        sLastProbeAt = now;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!JOIN_LOCK.tryLock()) return; // 轮询兜底正在连接
                    try {
                        if (!running || isTransferring()) return;
                        Log.i(TAG, "probe now (event driven), GO=" + go.getHostAddress());
                        joinAsClient(app, go);
                    } finally {
                        JOIN_LOCK.unlock();
                    }
                } finally {
                    PROBE_IN_FLIGHT.set(false);
                }
            }
        }, "share-probe");
        t.setDaemon(true);
        t.start();
    }

    /** 回收挂起的 READY 连接（服务停止/新连接替换时调用） */
    private static void closePendingReady(String why) {
        Socket s = sPendingReadySocket;
        sPendingReadySocket = null;
        sPendingReadyAt = 0;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            Log.i(TAG, "pending READY socket closed: " + why);
        }
    }

    /**
     * GO 侧收到 READY 但当前没有发送会话：回 "IDLE" 并保留该 socket，
     * 等待本机开始发送时复用（窗口 READY_HOLD_MS，超时自动回收）。
     * 旧版本 B 端读到 IDLE 会按未知指令关闭连接，不影响其重连重试。
     */
    private static void holdReadySocket(Socket s) {
        if (!running) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            return;
        }
        // 同一时刻只保留一条挂起连接：旧连接先回收，避免 fd 泄漏
        Socket old = sPendingReadySocket;
        if (old != null && old != s) {
            try {
                old.close();
            } catch (Exception ignored) {
            }
        }
        try {
            s.getOutputStream().write("IDLE\n".getBytes("UTF-8"));
            s.getOutputStream().flush();
        } catch (Exception e) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            return;
        }
        sPendingReadySocket = s;
        sPendingReadyAt = SystemClock.elapsedRealtime();
        Log.i(TAG, "client READY without sender, hold socket " + READY_HOLD_MS + "ms");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(READY_HOLD_MS + 2_000L);
                } catch (InterruptedException ignored) {
                }
                // 只回收自己持有且未被发送流程取走的那条
                if (sPendingReadySocket == s) {
                    sPendingReadySocket = null;
                    sPendingReadyAt = 0;
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                    Log.i(TAG, "pending READY socket expired, closed");
                }
            }
        }, "share-ready-hold");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 取走挂起的 READY 连接（发送开始时调用）：
     * 有效则直接复用（发送流程负责写 PICSHOW/1 并关闭）；
     * 已过期/已关闭则回收并返回 null，退回正常的 connect 流程。
     */
    public static Socket takePendingReadySocket() {
        Socket s = sPendingReadySocket;
        if (s == null) return null;
        sPendingReadySocket = null;
        long age = SystemClock.elapsedRealtime() - sPendingReadyAt;
        sPendingReadyAt = 0;
        if (s.isClosed() || age > READY_HOLD_MS) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            Log.i(TAG, "pending READY socket stale (age=" + age + "ms), dropped");
            return null;
        }
        Log.i(TAG, "reuse pending READY socket (age=" + age + "ms)");
        return s;
    }

    /**
     * 本机以 P2P client 身份进组（对端是 GO）：主动连入 GO 的接收端口，
     * 发送 READY 告知"可以推送"，随后挂机等待发送端的 PICSHOW/1 握手
     * （有发送会话）或 ERR（无会话，轮询场景）。
     *
     * @return true=连接已建立并完成一次握手（数据或 ERR），false=连不上
     */
    private static boolean joinAsClient(Context app, InetAddress go) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(go, PORT), 5000);
            s.setSoTimeout(60_000); // 挂机等待发送端发起，放宽超时
            OutputStream out = s.getOutputStream();
            out.write("READY\n".getBytes("UTF-8"));
            out.flush();
            Log.i(TAG, "joined GO " + go.getHostAddress() + ", waiting for push");
            handleIncoming(app, s);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "join as client failed: " + e);
            try {
                s.close();
            } catch (Exception ignored) {
            }
            return false;
        }
    }

    /**
     * client 轮询保活：保活窗口内（P2pHelper.LIVE_GROUP_KEEP_MS，自
     * 窗口起点或最近一次传输起算）连入 GO 发 READY 探测——GO 有发送
     * 会话 → 立即开始接收；无 → 回 ERR 继续等。频率自适应：窗口前
     * 1 分钟每 2 秒（覆盖连发场景），之后每 10 秒（降低唤醒功耗）。
     * 退出条件：窗口到期（组随后由两端超时逻辑拆除，功耗归零）、
     * 连续 3 次连不上（组已解散/对端离开）、本机转为 GO。
     */
    private static void runClientPollLoop(Context app, InetAddress go) {
        int fails = 0;
        final long startedAt = SystemClock.elapsedRealtime();
        while (running) {
            long now = SystemClock.elapsedRealtime();
            long anchor = Math.max(startedAt, sLastTransferEndAt);
            if (now - anchor >= P2pHelper.LIVE_GROUP_KEEP_MS) {
                Log.i(TAG, "live group keep window expired, stop polling");
                return;
            }
            try {
                long receiveOkAt = sLastReceiveOkAt;
                long sleep;
                if (receiveOkAt > 0 && now - receiveOkAt < 60_000) {
                    // 最近 1 分钟内已成功收到照片：组是健康的、对端短期内
                    // 大概率还会再发，2 秒一轮的探测降频到 5 秒，避免成功
                    // 之后仍每 2 秒空连 GO 空转 20 秒以上
                    sleep = 5_000;
                } else {
                    sleep = now - anchor < 60_000 ? 2_000 : 10_000;
                }
                Thread.sleep(sleep);
            } catch (InterruptedException e) {
                return;
            }
            if (!running) return;
            if (isTransferring()) continue; // 正在接收，勿并发连入
            if (P2pHelper.sGroupFormed && P2pHelper.sGroupOwner) {
                Log.i(TAG, "poll loop exit: now group owner");
                return;
            }
            boolean ok;
            JOIN_LOCK.lock();
            try {
                ok = joinAsClient(app, go);
            } finally {
                JOIN_LOCK.unlock();
            }
            fails = ok ? 0 : fails + 1;
            if (fails >= 3) {
                Log.i(TAG, "poll loop exit: GO unreachable");
                return;
            }
        }
    }

    private static void runAcceptLoop(Context app, int gen) {
        ServerSocket ss = null;
        try {
            ss = new ServerSocket(PORT);
            // 监听 socket 先放大接收缓冲：TCP 窗口缩放系数在握手时确定，
            // accept 后再设置对已建立连接收益有限
            try {
                ss.setReceiveBufferSize(256 * 1024);
            } catch (Exception ignored) {
            }
            synchronized (LOCK) {
                // 本代已被 stop()/新 start() 取代：不发布过期 socket
                if (gen != recvGen || !running) return;
                serverSocket = ss;
                sReady = true;
            }
            Log.i(TAG, "receiver listening on port " + PORT);
            while (running && gen == recvGen) {
                Socket s;
                try {
                    s = ss.accept();
                } catch (Exception e) {
                    break; // socket 已关闭或中断
                }
                sTransferring = true;
                try {
                    handleIncoming(app, s);
                } finally {
                    sTransferring = false;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "receiver exit: " + e);
        } finally {
            synchronized (LOCK) {
                // 只有当前代负责清理静态状态：旧代退出不能关掉新代的端口
                if (gen == recvGen) {
                    sReady = false;
                    running = false; // bind 失败/意外退出后允许下次 start 重试
                    if (serverSocket == ss) serverSocket = null;
                }
            }
            try {
                if (ss != null) ss.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 处理一条已建立的连接：按首行握手分流。
     * "PICSHOW/1" → 对端开始推送，进入接收流程；
     * "READY"     → 对端以 client 连入本机（本机是 GO），交给发送会话。
     */
    private static void handleIncoming(final Context app, Socket s) {
        String peer = s.getInetAddress() != null
                ? s.getInetAddress().getHostAddress() : "?";
        Log.i(TAG, "share connection from " + peer);
        // 对端 TCP 活动：GO 侧据此区分"有活 client"与"只剩残留链路"，
        // 客户端应用被杀后不再刷新，30s 后由 GO 主动回收空组
        P2pHelper.notePeerActivity();
        try {
            s.setSoTimeout(30_000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String line = readLine(in);
            if ("READY".equals(line)) {
                SenderHook hook = sSenderHook;
                if (hook != null) {
                    Log.i(TAG, "client READY, hand over to sender");
                    hook.onClientReady(s); // 发送流程负责关闭该 socket
                } else {
                    // 本端暂无发送会话：回 IDLE 并挂起该连接，开始发送时
                    // 优先复用（15 秒窗口，超时/异常自动回收）
                    holdReadySocket(s);
                }
                return;
            }
            if ("IDLE".equals(line)) {
                // GO 端暂无发送会话但保留了连接：继续等待其 PICSHOW/1，
                // 开始发送后 GO 会直接复用该 socket 推送照片
                Log.i(TAG, "GO idle, keep socket waiting for push");
                s.setSoTimeout((int) READY_HOLD_MS + 5_000);
                line = readLine(in);
                if (line == null) {
                    s.close();
                    return;
                }
            }
            if (!"PICSHOW/1".equals(line)) {
                out.write("ERR\n".getBytes("UTF-8"));
                out.flush();
                s.close();
                return;
            }
            receiveSession(app, s, in, out);
        } catch (Exception e) {
            Log.w(TAG, "connection error from " + peer + ": " + e);
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 接收流程（握手已完成）：逐张接收文件直到 BYE 或断开 */
    private static void receiveSession(final Context app, Socket s,
                                       InputStream in, OutputStream out) {
        int ok = 0, fail = 0;
        List<String> received = new ArrayList<>();
        try {
            tuneSocket(s);
            out.write("OK\n".getBytes("UTF-8"));
            out.flush();
            while (running) {
                String line = readLine(in);
                if (line == null || "BYE".equals(line)) break;
                if (!line.startsWith("FILE ")) {
                    out.write("ERR\n".getBytes("UTF-8"));
                    break;
                }
                String[] parts = line.split(" ");
                if (parts.length < 3) {
                    out.write("ERR\n".getBytes("UTF-8"));
                    break;
                }
                int nameLen = Integer.parseInt(parts[1]);
                long size = Long.parseLong(parts[2]);
                if (nameLen <= 0 || nameLen > 512 || size < 0) {
                    out.write("ERR\n".getBytes("UTF-8"));
                    break;
                }
                byte[] nameBytes = readFully(in, nameLen);
                String name = sanitize(new String(nameBytes, "UTF-8"));
                File dst = uniqueDest(destDir(app), name);
                boolean success = false;
                long pumpStart = SystemClock.elapsedRealtime();
                try {
                    pumpToFile(in, dst, size);
                    success = true;
                } catch (Exception e) {
                    Log.w(TAG, "receive file failed: " + name + " " + e);
                    dst.delete();
                }
                if (success) {
                    ok++;
                    received.add(dst.getAbsolutePath());
                    sLastReceiveOkAt = SystemClock.elapsedRealtime();
                    Log.i(TAG, "received file: " + name + " size=" + size
                            + " cost=" + (SystemClock.elapsedRealtime() - pumpStart)
                            + "ms -> " + dst.getAbsolutePath());
                    out.write("OK\n".getBytes("UTF-8"));
                    MediaScannerConnection.scanFile(app,
                            new String[]{dst.getAbsolutePath()}, null, null);
                } else {
                    fail++;
                    out.write("ERR\n".getBytes("UTF-8"));
                }
                out.flush();
                notifyProgress(app, ok, fail, name, success);
            }
        } catch (Exception e) {
            Log.w(TAG, "receive session error: " + e);
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            noteTransferEnd(); // 刷新保活窗口（刚完成一次接收）
        }
        Log.i(TAG, "share done: ok=" + ok + " fail=" + fail);
        // 通知播放页：把收到的照片插入优先播放队列（先播收到的，播完
        // 回到原播放列表）；回调在扫描线程，实现方自行切 UI 线程
        if (ok > 0 && !received.isEmpty() && sReceivedListener != null) {
            sReceivedListener.onReceived(received);
        }
        if (ok > 0 || fail > 0) notifyDone(app, ok, fail);
    }

    // ---------------- 保存位置 ----------------

    private static File destDir(Context app) {
        String dir = Prefs.get(app).photoDir();
        File base = TextUtils.isEmpty(dir)
                ? new File(Environment.getExternalStorageDirectory(), "PicShow/Received")
                : new File(dir, "Received");
        if (!base.exists()) base.mkdirs();
        return base;
    }

    /** 去掉路径分隔符等不安全字符 */
    private static String sanitize(String name) {
        if (TextUtils.isEmpty(name)) return "photo.jpg";
        String n = name.replaceAll("[/\\\\:*?\"<>|]", "_").trim();
        return n.isEmpty() ? "photo.jpg" : n;
    }

    /** 同名文件自动加序号 */
    private static File uniqueDest(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, base + "_" + i + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    // ---------------- IO 工具 ----------------

    /** 读一行（以 \n 结尾，不含行尾），超时由 soTimeout 保护 */
    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(32);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 256) throw new IOException("line too long");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new IOException("eof in name");
            off += n;
        }
        return buf;
    }

    /** 传输 socket 调优：关闭 Nagle、加大收发窗口，提升大文件吞吐 */
    private static void tuneSocket(Socket s) {
        try {
            s.setTcpNoDelay(true);
        } catch (Exception ignored) {
        }
        try {
            s.setSendBufferSize(256 * 1024);
            s.setReceiveBufferSize(256 * 1024);
        } catch (Exception ignored) {
        }
    }

    /** 接收缓冲按文件大小取值：大文件 256KB，小文件维持 64KB 不浪费内存 */
    private static int ioBufferSize(long size) {
        if (size >= 4L * 1024 * 1024) return 256 * 1024;
        if (size >= 256 * 1024) return 128 * 1024;
        return 64 * 1024;
    }

    /** 精确读取 size 字节写入文件（多读一个字节视为协议错误） */
    private static void pumpToFile(InputStream in, File dst, long size) throws IOException {
        File tmp = new File(dst.getAbsolutePath() + ".part");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            byte[] buf = new byte[ioBufferSize(size)];
            long remain = size;
            while (remain > 0) {
                int want = (int) Math.min(buf.length, remain);
                int n = in.read(buf, 0, want);
                if (n < 0) throw new IOException("eof in body");
                out.write(buf, 0, n);
                remain -= n;
            }
            // 注意：这里不能做"文件体后不许多余数据"的探针读取——
            // 发送端发完正好 size 字节后会阻塞等待本端回 "OK\n"，
            // 此处若再阻塞读一个字节就形成双向等待死锁（发送端读回执
            // 超时报错、接收端 30 秒后才醒）。文件边界由精确 size
            // 读取保证，下一条命令由 readLine 区分
            out.flush();
        } finally {
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
        if (!tmp.renameTo(dst)) {
            tmp.delete();
            throw new IOException("rename failed");
        }
    }

    // ---------------- 通知 ----------------

    private static NotificationManager nm(Context app) {
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    app.getString(R.string.share_notif_channel),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        return nm;
    }

    private static void notifyProgress(Context app, int ok, int fail, String name, boolean success) {
        try {
            Notification n = new NotificationCompat.Builder(app, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(app.getString(R.string.share_receiving))
                    .setContentText(app.getString(R.string.share_recv_progress, ok + fail,
                            name) + (success ? "" : "（失败）"))
                    .setOngoing(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build();
            NotificationManager manager = nm(app);
            if (manager != null) manager.notify(NOTIF_ID, n);
        } catch (Exception ignored) {
        }
    }

    private static void notifyDone(Context app, int ok, int fail) {
        try {
            Notification n = new NotificationCompat.Builder(app, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(app.getString(R.string.share_recv_done_title))
                    .setContentText(app.getString(R.string.share_recv_done_fmt, ok, fail))
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build();
            NotificationManager manager = nm(app);
            if (manager != null) manager.notify(NOTIF_ID + 1, n);
        } catch (Exception ignored) {
        }
    }

    // ---------------- 本机局域网地址 ----------------

    /** 枚举网卡取本机局域网 IPv4（优先 wlan 开头的 STA 接口），失败返回 null */
    public static InetAddress lanIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            InetAddress fallback = null;
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                        if (name.startsWith("wlan") || name.startsWith("swlan")) return a;
                        if (fallback == null) fallback = a;
                    }
                } catch (Exception ignored) {
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    /** 本机局域网 IPv4 的 4 字节形式（供 BLE 通告），失败返回 null */
    public static byte[] lanIpBytes() {
        InetAddress a = lanIp();
        return a == null ? null : a.getAddress();
    }

    /** 判断两个 IPv4 是否同一网段（简化：同 /24） */
    public static boolean sameSubnet(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != 4 || b.length != 4) return false;
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }
}
