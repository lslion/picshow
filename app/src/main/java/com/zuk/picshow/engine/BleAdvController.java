package com.zuk.picshow.engine;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.Arrays;

/**
 * BLE 广播控制器（v2 协议，单广播）。
 *
 * 主广播（Manufacturer Specific Data，company 0x0105）：
 *   [0]      cmd：bit7=FLAG_SHARE（本机可接收照片分享），低 7 位=播放状态
 *            （0x01 播放中 / 0x00 已停止）
 *   [1..4]   ip[4]   仅 share 时携带
 *   [5..6]   port[2] 仅 share 时携带
 *   [7..23]  P2P 设备名 UTF-8 截断 17 字节，仅 share 时携带
 *            （发送端据此在 WiFi P2P 邻居列表按名匹配目标并取得其 P2P MAC）
 *
 * 字节账：Flags 3 + MSD 头 4 + payload ≤24 = 31，正好用满 legacy 广播。
 *
 * Company ID 用冷门私有值而非 0xFFFF（SIG 测试公共 ID），
 * 命名空间天然隔离，无需魔数前缀。
 */
public class BleAdvController {

    public static final String TAG = "PicShow.BleAdv";

    /**
     * 主广播 company id。用 SIG 已分配的值（0x0105），而不是未分配的
     * 0xFFFD / 测试 ID 0xFFFF：controller 的批量扫描（APCF）实现会丢弃
     * 未分配 company ID 的过滤规则，导致灭屏后一条包都收不到。
     * 广播端与扫描端共用此常量，必须同时生效。
     */
    public static final int COMPANY_ID = 0x0105;

    /**
     * 遥控广播的 Service UUID（固定值，广播端与扫描端共用）。
     *
     * 用 128 位自定义 UUID 而不是 16 位 SIG UUID，避免与真实产品撞车；
     * 选择 Service UUID 做过滤的原因：实测两台不同厂商设备的 controller
     * 在批量扫描（APCF）下对 manufacturer-data 过滤始终 0 匹配，而
     * Service UUID 过滤在 controller 侧的实现最成熟、兼容性最好。
     */
    public static final java.util.UUID SERVICE_UUID =
            java.util.UUID.fromString("6f2a1c00-8d3b-4e57-9a10-5c4b8f2d7e61");

    public static final byte CMD_PLAY = 0x01;
    public static final byte CMD_STOP = 0x00;
    /** cmd 字节最高位：本机可接收照片分享（后接 ip+port+p2pName） */
    public static final byte FLAG_SHARE = (byte) 0x80;

    /** legacy 广播 31 字节 - Flags 3 - MSD 头 4 - cmd/ip/port 7 = 17 字节给名字 */
    public static final int MAX_NAME_BYTES = 17;

    /** 广播是否成功启动（供设置页展示状态） */
    public static volatile boolean sAdvActive = false;

    private final Context ctx;
    private BluetoothLeAdvertiser advertiser;
    private volatile boolean advertising = false;
    /** 当前广播的完整厂商数据（用于幂等比较，内容变化时重广播） */
    private volatile byte[] payload;
    /**
     * 注册未完成期间收到的停止请求：此时调用 stopAdvertising 会被框架
     * 丢弃（advertiser not finished registration yet），先暂存，
     * 等 onStartSuccess 回调后立即补发停止。
     */
    private volatile boolean pendingStop = false;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 广播启动代次：强制停止的补刀只针对发起时的那一代，避免误杀新广播 */
    private long startGen = 0;
    private long stopRequestGen = -1;
    /** 最近一次强制停止时间（elapsedRealtime）：给蓝牙栈留释放注册位的缓冲 */
    private static volatile long sForceStopAt = 0;

    public BleAdvController(Context context) {
        this.ctx = context.getApplicationContext();
        sInstance = this;
    }

    /** 单例引用（FrameService 持有）：供分享页立即让位时拿到实例 */
    private static BleAdvController sInstance;

    /** 广播暂停标志（分享页扫描期间置位，退出后清除；FrameService tick 自动恢复广播） */
    public static volatile boolean paused = false;

    /**
     * 屏幕门控（与 paused 平级）：灭屏/伪灭屏时置 false，所有 start() 调用
     * 自动遵守，不需要逐处判断。只停本机 BLE 广播——BLE 遥控接收扫描
     * 灭屏期间必须照常运行，不受此开关影响。
     */
    public static volatile boolean screenAllowed = true;

    /**
     * 分时窗口门控（步骤 3，实验特性）：扫描相位内禁止广播，与 screenAllowed
     * 同级。灰度关闭时恒为 true，行为等价于旧版"广播常开"。
     */
    public static volatile boolean advSlotAllowed = true;

    /**
     * 常态广播模式：灰度开启分时复用后使用 ADVERTISE_MODE_BALANCED；
     * 关闭时保持旧版 LOW_LATENCY，行为等价于现状。
     */
    private static volatile boolean advBalanced = false;
    /** 当前注册所使用的广播模式（模式变化需要重注册才生效） */
    private boolean payloadBalanced = false;

    public static void setAdvBalanced(boolean balanced) {
        advBalanced = balanced;
    }

    /**
     * 扫描让位（立即版）：置位暂停标记并同步停掉在跑的广播。
     * 只置 paused 不够——它仅在下一次 start() 时生效（最迟要等
     * FrameService 下一 tick，≤15 秒），期间广播与扫描并存仍会触发
     * 扫描注册 failed:2（实测 v1.4.10：页面打开后 18 秒广播才停）。
     */
    public static void pauseNow() {
        paused = true;
        BleAdvController c = sInstance;
        if (c != null) c.stop();
    }

    /**
     * 屏幕门变化（FrameService 主线程调用）：置位，灭屏时立即收敛在播广播。
     */
    public static void setScreenAllowed(boolean allowed) {
        screenAllowed = allowed;
        BleAdvController c = sInstance;
        if (c != null && !allowed && c.advertising) c.stop();
    }

    /**
     * 分时窗口变化：扫描相位内禁止广播并立即收敛在播广播。
     */
    public static void setAdvSlotAllowed(boolean allowed) {
        advSlotAllowed = allowed;
        BleAdvController c = sInstance;
        if (c != null && !allowed && c.advertising) c.stop();
    }

    private BluetoothLeAdvertiser advertiser() {
        if (!hasPermission()) return null;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter a = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
        if (a == null || !a.isEnabled()) return null;
        return a.getBluetoothLeAdvertiser();
    }

    /** 旧接口：仅遥控状态 */
    public synchronized boolean start(byte cmd) {
        return start(cmd, false, null, 0, null);
    }

    /**
     * 启动/更新广播内容（幂等：同内容重复调用无副作用，内容变化自动重广播）。
     *
     * @param cmd     CMD_PLAY 或 CMD_STOP（遥控状态位）
     * @param share   是否附带"可接收分享"通告
     * @param ip      本机局域网 IPv4（4 字节）
     * @param port    接收服务端口
     * @param p2pName 本机 WiFi P2P 设备名（截断进广播，可为 null）
     * @return true = 广播已启动
     */
    public synchronized boolean start(byte cmd, boolean share, byte[] ip, int port, String p2pName) {
        // 扫描让位：部分芯片/ROM 上同一 app 的 BLE 广播与扫描不能并存
        // （扫描注册返回 failed:2 APPLICATION_REGISTRATION_FAILED）。
        // 分享页前台时暂停广播，把适配器资源让给全速扫描，退出后自动恢复。
        if (paused || !screenAllowed || !advSlotAllowed) {
            if (advertising) stop();
            return false;
        }
        byte[] data;
        if (share && ip != null && ip.length == 4 && port > 0 && port <= 0xFFFF) {
            byte[] nameBytes = truncateName(p2pName);
            data = new byte[7 + (nameBytes != null ? nameBytes.length : 0)];
            data[0] = (byte) (cmd | FLAG_SHARE);
            System.arraycopy(ip, 0, data, 1, 4);
            data[5] = (byte) (port >> 8);
            data[6] = (byte) port;
            if (nameBytes != null) {
                System.arraycopy(nameBytes, 0, data, 7, nameBytes.length);
            }
        } else {
            data = new byte[]{cmd};
        }
        // 新的启动请求覆盖此前暂存的停止（如分享页退出后 FrameService 恢复广播）
        pendingStop = false;
        boolean balanced = advBalanced;
        if (advertising && Arrays.equals(payload, data) && payloadBalanced == balanced) {
            return true;
        }
        return startRaw(data);
    }

    /** 底层启动/换内容（不检查 paused） */
    private synchronized boolean startRaw(byte[] data) {
        BluetoothLeAdvertiser a = advertiser();
        if (a == null) {
            Log.w(TAG, "startAdvertising: advertiser unavailable (bt off / no perm / unsupported)");
            return false;
        }
        if (advertising) stopInternal();
        try {
            AdvertiseSettings s = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(advBalanced
                            ? AdvertiseSettings.ADVERTISE_MODE_BALANCED
                            : AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(false)
                    .build();
            AdvertiseData d = new AdvertiseData.Builder()
                    .addServiceUuid(new android.os.ParcelUuid(SERVICE_UUID))
                    .addManufacturerData(COMPANY_ID, data)
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .build();
            startGen++;
            sForceStopAt = 0;
            a.startAdvertising(s, d, callback);
            advertiser = a;
            advertising = true;
            sAdvActive = false; // 注册进行中，等 onStartSuccess 回调确认
            payload = data;
            payloadBalanced = advBalanced;
            Log.i(TAG, "advertising started, cmd=" + data[0]
                    + " share=" + ((data[0] & FLAG_SHARE) != 0)
                    + " bytes=" + data.length
                    + " uuid=" + SERVICE_UUID);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "startAdvertising failed: " + e);
            advertising = false;
            payload = null;
            payloadBalanced = false;
            return false;
        }
    }

    /** P2P 名按 UTF-8 截断到广播容量内（丢弃残缺的多字节字符尾部） */
    private static byte[] truncateName(String n) {
        if (n == null) return null;
        String t = n.trim();
        if (t.isEmpty()) return null;
        byte[] bytes = t.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= MAX_NAME_BYTES) return bytes;
        int cut = MAX_NAME_BYTES;
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) cut--;
        byte[] out = new byte[cut];
        System.arraycopy(bytes, 0, out, 0, cut);
        return out;
    }

    public synchronized void stop() {
        // 已停止时不要把 pendingStop 清掉：强制停止后若注册回调迟到，
        // 仍需由 onStartSuccess 补发一次停止，否则广告会留在系统里
        if (!advertising) return;
        // 注册尚未完成（已调用 startAdvertising 但还没收到 onStartSuccess）：
        // stopAdvertising 可能被框架丢弃。旧实现只暂存停止请求、无限等回调，
        // 但实测部分 ROM 在广播+扫描冲突后 onStartSuccess/onStartFailure
        // 都不再回调，广播状态永远清不掉 → 发送页每次 startScan 都 failed:2。
        // 这里改为「先强制释放内部状态 + 延时补刀」，保证扫描能拿到注册位。
        if (!sAdvActive) {
            pendingStop = true;
            Log.i(TAG, "advertising stop pending (registration not finished), force stop");
            forceStop();
            return;
        }
        stopInternal();
        Log.i(TAG, "advertising stopped");
    }

    /**
     * 不等注册回调的强制停止：立刻请求 stopAdvertising 并清掉内部状态，
     * 再在 300ms/1.5s 各补一次（注册完成后补发的停止才真正生效）。
     * pendingStop 故意保留：迟到的 onStartSuccess 仍会再补发一次停止。
     */
    private void forceStop() {
        stopRequestGen = startGen;
        try {
            if (advertiser != null && callback != null) {
                advertiser.stopAdvertising(callback);
            }
        } catch (Exception ignored) {
        }
        advertising = false;
        payload = null;
        sAdvActive = false;
        sForceStopAt = SystemClock.elapsedRealtime();
        main.removeCallbacks(forceStopRetry);
        main.postDelayed(forceStopRetry, 300);
        main.postDelayed(forceStopRetry, 1500);
    }

    private final Runnable forceStopRetry = new Runnable() {
        @Override
        public void run() {
            BleAdvController c = sInstance;
            if (c != null) c.retryForceStop();
        }
    };

    private synchronized void retryForceStop() {
        // 已有新广播接管（代次变化）时不能再停，否则会误杀正常广播
        if (startGen != stopRequestGen) return;
        try {
            if (advertiser != null && callback != null) {
                advertiser.stopAdvertising(callback);
            }
        } catch (Exception ignored) {
        }
        Log.i(TAG, "advertising force stop retry");
    }

    private void stopInternal() {
        pendingStop = false;
        main.removeCallbacks(forceStopRetry);
        sForceStopAt = 0;
        try {
            if (advertiser != null && callback != null) {
                advertiser.stopAdvertising(callback);
            }
        } catch (Exception ignored) {
        }
        advertising = false;
        payload = null;
        payloadBalanced = false;
        sAdvActive = false;
    }

    public boolean isAdvertising() {
        return advertising;
    }

    /**
     * 广播是否仍处于注册中/播放中（分享页扫描前据此轮询确认已停止）。
     * pendingStop 期间 advertising 保持 true，直到 onStartSuccess 补发停止为止。
     */
    public static boolean isAdvBusy() {
        BleAdvController c = sInstance;
        if (c == null) return false;
        if (c.advertising) return true;
        // 强制停止后给蓝牙栈 500ms 释放注册位，避免紧接着 startScan 仍 failed:2
        return sForceStopAt != 0
                && SystemClock.elapsedRealtime() - sForceStopAt < 500L;
    }

    /** 真实注册成功（onStartSuccess 已回调，广播确实在播） */
    public static boolean isRegistered() {
        BleAdvController c = sInstance;
        return c != null && c.advertising && sAdvActive;
    }

    /** 已发起 startAdvertising 但注册回调尚未到达（启动中，不能当"正在发送"） */
    public static boolean isStarting() {
        BleAdvController c = sInstance;
        return c != null && c.advertising && !sAdvActive;
    }

    /** 当前广播是否为"可接收分享"通告（供停止策略判断：分享通告无需先播 5 秒停止指令） */
    public synchronized boolean isShareAnnounce() {
        byte[] p = payload;
        return advertising && p != null && p.length >= 1 && (p[0] & FLAG_SHARE) != 0;
    }

    private final AdvertiseCallback callback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            if (pendingStop) {
                // 注册完成前收到过停止请求（当时的 stopAdvertising 被丢弃）：
                // 现在补发停止，确保广播真正关闭
                pendingStop = false;
                stopInternal();
                Log.i(TAG, "pending stop executed after start success");
                return;
            }
            // 已被主动停止或已有新广播接管：忽略这条过期的启动回调
            if (!advertising) return;
            sAdvActive = true;
        }

        @Override
        public void onStartFailure(int errorCode) {
            Log.w(TAG, "advertise failure: " + errorCode);
            if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) {
                // 两种成因：
                // 1) 换内容时 stopInternal()+startAdvertising 是异步-立即组合，
                //    协议栈还没释放旧实例，新 start 被拒——此时空口播的仍是旧
                //    payload，必须延迟重试把新内容换上去；
                // 2) 系统里这条广播仍在跑且内容已一致——重试会被 start() 的幂等
                //    比较拦下，无副作用。
                // 不能清 advertising/payload：清了之后下一 tick 幂等比较必然失败，
                // 又发一次 startAdvertising，再次收到 ALREADY_STARTED，形成死循环。
                sAdvActive = true;
                final byte[] retry = payload;
                if (retry != null) {
                    startGen++;
                    final long gen = startGen;
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != startGen) return; // 期间有新的启动/停止请求，过期重试丢弃
                            synchronized (BleAdvController.this) {
                                if (!advertising || !Arrays.equals(payload, retry)) return;
                            }
                            Log.i(TAG, "retry start after ALREADY_STARTED");
                            startRaw(retry);
                        }
                    }, 300);
                }
                return;
            }
            pendingStop = false;
            sAdvActive = false;
            advertising = false;
            payload = null;
        }
    };

    private boolean hasPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return ContextCompat.checkSelfPermission(ctx,
                    android.Manifest.permission.BLUETOOTH_ADVERTISE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }
}
