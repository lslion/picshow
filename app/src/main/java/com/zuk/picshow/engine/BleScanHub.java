package com.zuk.picshow.engine;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

/**
 * BLE 扫描统一注册中心：常态下只有一种需求——BLE 遥控指令接收。
 *
 * 设计要点：
 *  1. 常态扫描全应用同一时刻最多 0 或 1 个 BluetoothLeScanner 注册；
 *     分享页的全速扫描由 ShareActivity 独占，不经过本类；
 *  2. 需求收敛：遥控接收开关打开才扫描，关闭立即回收注册；
 *  3. 分时复用通过 {@link #setSlotOpen} 控制扫描窗口（广播相位内关闭）；
 *  4. 扫描按 128 位 Service UUID 过滤（与广播端同一 UUID），灭屏常驻形态
 *     同样带过滤走 controller 侧 APCF，结果为批量上报（reportDelay）；
 *  5. 注册失败必须回收（scanStarted 语义）；连续失败 3 次进入降级，
 *     改为每 60 秒重试一次，连续 3 个窗口有结果后恢复。
 *     只有一种扫描需求，故不再保留"纯广播不再扫描"的最高降级级：
 *     那会让遥控接收永久失效，只剩"慢重试"一级。
 *  6. 只有"分时窗口态"才在启动 2 秒无任何回调时判定静默失败并回收；
 *     调度器挂起（无广播需求/灭屏等）后扫描回到常驻形态，不武装看门狗；
 *     静默回收后 5 秒补一次重扫，连续两次静默才放弃（不会无限重试）。
 */
public class BleScanHub {

    public static final String TAG = "PicShow.ScanHub";

    /** 扫描结果分发（遥控指令解析在 BTManager 完成） */
    public interface Listener {
        void onBleScanResult(ScanResult result);
    }

    /** 扫描窗口结束统计（接入分时调度的分钟级汇总） */
    public interface ScanStats {
        void onScanWindowEnd(long firstMs, int reports);
    }

    private static final long SILENT_FAIL_MS = 2000L;
    /** 灭屏常驻扫描的批量上报周期（仅设备支持 offload batching 时启用） */
    private static final long SCREEN_OFF_REPORT_DELAY_MS = 1500L;
    /** 静默回收后补一次延时重扫（仅一次，连续两次静默即放弃） */
    private static final long SILENT_RETRY_MS = 5000L;
    private static final int SILENT_GIVEUP = 2;
    private static final long DEGRADE_RETRY_MS = 60000L;
    private static final int FAIL_TO_DEGRADE = 3;
    private static final int OK_TO_RECOVER = 3;

    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Listener listener;
    private ScanStats stats;

    /** 遥控接收需求 */
    private boolean remoteWanted = false;
    /** 分时扫描窗口是否开放（未启用分时调度时恒为 true） */
    private boolean slotOpen = true;
    /** 是否处于分时调度模式（只影响静默失败看门狗） */
    private boolean scheduled = false;
    /** 调度器挂起中：扫描回到常驻形态，2s 静默看门狗不适用 */
    private boolean slotSuspended = false;
    /** 连续"启动后 2s 无结果"的静默次数（有结果/需求重开/改设置时清零） */
    private int silentStreak = 0;
    /** 静默重扫回调期望的代次（-1=无待执行） */
    private long silentRetryGen = -1L;

    private BluetoothLeScanner scanner;
    private boolean scanStarted = false;
    private String filterSig = "";
    private long gen = 0;

    private long scanStartedAt = 0L;
    private int reportCount = 0;
    private long firstResultAt = 0L;

    // 降级状态：0=正常，1=慢重试（每 60 秒一次）
    private int consecutiveFail = 0;
    private int consecutiveOk = 0;
    private int degradeLevel = 0;
    private long lastDegradeScanAt = 0L;

    private Runnable restart;

    public BleScanHub(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void setScanStats(ScanStats s) {
        this.stats = s;
    }

    /** 遥控接收扫描需求（唯一入口：BTManager.refreshScanDemand） */
    public synchronized void setRemoteWanted(boolean want) {
        if (remoteWanted == want) return;
        remoteWanted = want;
        if (want) silentStreak = 0; // 需求重新打开：静默计数重新开始
        converge("remote=" + want);
    }

    /** 分时扫描窗口开关（调度器进入/退出扫描相位时切换） */
    public synchronized void setSlotOpen(boolean open) {
        slotOpen = open;
        if (!open) {
            // 关闭窗口立即回收，并作废在途的延时重扫（避免保护间隔内又注册）
            gen++;
            handler.removeCallbacks(restart);
            silentRetryGen = -1L;
            handler.removeCallbacks(silentRetry);
            if (scanStarted) stopScan("slot close");
        } else {
            converge("slot open");
        }
    }

    /** 灰度开关：分时模式下才启用静默失败看门狗 */
    public synchronized void setScheduled(boolean on) {
        scheduled = on;
        if (!on) {
            handler.removeCallbacks(silentWatchdog);
            silentRetryGen = -1L;
            handler.removeCallbacks(silentRetry);
        }
    }

    /**
     * 调度器形态联动：挂起期间扫描是"常驻"而非"2 秒窗口"，
     * 此时不能武装静默看门狗（否则附近没设备会被误判并永久回收）。
     */
    public synchronized void setSlotSuspended(boolean suspended) {
        if (slotSuspended == suspended) return;
        slotSuspended = suspended;
        if (suspended) {
            silentRetryGen = -1L;
            handler.removeCallbacks(silentRetry);
            handler.removeCallbacks(silentWatchdog);
        }
        Log.i(TAG, "slot scan form: " + (suspended ? "continuous(suspended)" : "windowed")
                + " scheduled=" + scheduled);
        // 形态切换会改变 needScan() 的判据：转入常驻要立刻起扫（灭屏当下就要
        // 能收遥控，不能等 15 秒 tick），转回分时则按窗口判定自然收敛
        converge("slot suspended=" + suspended);
    }

    public synchronized boolean isScanning() {
        return scanStarted;
    }

    /**
     * 屏幕状态变化：只触发一次收敛，保证灭屏转入常驻形态时能立即起扫。
     * 扫描参数与屏幕无关（始终 BALANCED + 批量上报），省电只由 batching 承担。
     */
    public synchronized void setScreenOn(boolean on) {
        converge("screen=" + on);
    }

    /**
     * 开关变更后重新开始计数（"开关重开"视为人工恢复，清空降级）。
     */
    public synchronized void resetDegrade() {
        consecutiveFail = 0;
        consecutiveOk = 0;
        lastDegradeScanAt = 0L;
        silentStreak = 0;
        silentRetryGen = -1L;
        handler.removeCallbacks(silentRetry);
        if (degradeLevel != 0) {
            degradeLevel = 0;
            Log.i(TAG, "slot degrade: level=0 (reset by settings)");
        }
        converge("settings reset");
    }

    /** 服务销毁：回收注册与所有回调 */
    public synchronized void shutdown() {
        gen++;
        handler.removeCallbacksAndMessages(null);
        stopScan("shutdown");
    }

    // ---------------- 需求收敛 ----------------

    /** 是否存在扫描需求（供分时调度判断"是否需要安排 SCAN 窗口"） */
    public synchronized boolean hasDemand() {
        return remoteWanted;
    }

    private boolean needScan() {
        if (!remoteWanted) return false;
        // 分时形态：只有 SCAN 相位窗口内才允许扫描；常驻形态（调度器挂起，
        // 例如灭屏后广播门全停）没有窗口概念，必须一直扫描，否则 slotOpen
        // 停在 false 就再也不会有任何包进来
        if (!slotSuspended && !slotOpen) return false;
        if (degradeLevel == 1) {
            return SystemClock.elapsedRealtime() - lastDegradeScanAt >= DEGRADE_RETRY_MS;
        }
        return true;
    }

    private synchronized void converge(String cause) {
        boolean need = needScan();
        if (!need) {
            handler.removeCallbacks(restart);
            silentRetryGen = -1L;
            handler.removeCallbacks(silentRetry);
            if (scanStarted) stopScan("gate off: " + cause);
            return;
        }
        List<ScanFilter> filters = buildFilters();
        String sig = filters.toString();
        if (scanStarted && sig.equals(filterSig)) return;
        boolean wasScanning = scanStarted;
        if (wasScanning) stopScan("reconfigure");
        final long g = ++gen;
        restart = new Runnable() {
            @Override
            public void run() {
                if (g != gen) return; // 过期回调丢弃
                startScan(cause);
            }
        };
        // stop/start 串行：旧注册回收后留 250ms 缓冲，避免同 tick 撞注册位
        handler.postDelayed(restart, wasScanning ? 250L : 0L);
    }

    /**
     * 扫描参数（参照 InstantHotspotScanner）：
     *  - 始终 BALANCED：LOW_POWER 的窗口太稀，两台设备射频错开时整分钟收不到包；
     *  - CALLBACK_TYPE_ALL_MATCHES + MATCH_MODE_AGGRESSIVE：每条匹配都回 host，
     *    由应用层去重判断，不依赖固件 FIRST_MATCH/MATCH_LOST 状态机；
     *  - 设备支持批量上报时叠加 reportDelay，让 controller 攒批，减少 host 唤醒。
     */
    private ScanSettings buildSettings() {
        ScanSettings.Builder b = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE);
        if (supportsBatch()) {
            b.setReportDelay(SCREEN_OFF_REPORT_DELAY_MS);
        }
        return b.build();
    }

    /** 设备/协议栈是否支持 offload 扫描批量上报 */
    private boolean supportsBatch() {
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
            return ad != null && ad.isOffloadedScanBatchingSupported();
        } catch (Exception e) {
            return false;
        }
    }

    private List<ScanFilter> buildFilters() {
        // 广播端 BleAdvController 发出 128 位 Service UUID，这里按同一 UUID 过滤。
        // 实测 controller 侧 APCF 能正确匹配（dumpsys 为 Filter N results），
        // 灭屏常驻形态同样适用，无需为了兼容而退回"无过滤全收"。
        // 命令（play/stop）不在过滤层区分，由应用层 BTManager 解析 cmd 字节。
        List<ScanFilter> filters = new ArrayList<>();
        try {
            filters.add(new ScanFilter.Builder()
                    .setServiceUuid(new android.os.ParcelUuid(BleAdvController.SERVICE_UUID))
                    .build());
        } catch (Exception ignored) {
        }
        return filters;
    }

    private synchronized void startScan(String cause) {
        if (!needScan()) return;
        BluetoothLeScanner sc = scanner();
        if (sc == null) {
            Log.i(TAG, "slot scan skip: no permission / bt off / unsupported");
            return;
        }
        List<ScanFilter> filters = buildFilters();
        ScanSettings settings = buildSettings();
        try {
            sc.startScan(filters, settings, callback);
            scanner = sc;
            scanStarted = true;
            filterSig = filters.toString();
            scanStartedAt = SystemClock.elapsedRealtime();
            if (degradeLevel == 1) lastDegradeScanAt = scanStartedAt;
            reportCount = 0;
            firstResultAt = 0;
            silentRetryGen = -1L;
            handler.removeCallbacks(silentRetry);
            handler.removeCallbacks(silentWatchdog);
            // 只有"分时窗口态"才需要 2s 静默判定；调度器挂起时常驻扫描不武装
            if (scheduled && !slotSuspended) {
                handler.postDelayed(silentWatchdog, SILENT_FAIL_MS);
            }
            Log.i(TAG, "slot enter: phase=SCAN cause=" + cause
                    + " filters=" + filters.size() + " gen=" + gen
                    + " degrade=" + degradeLevel);
        } catch (Exception e) {
            Log.w(TAG, "slot scan fail: start exception " + e + " consecutive=" + (consecutiveFail + 1));
            scanStarted = false;
            scanner = null;
            onFail();
        }
    }

    private synchronized void stopScan(String reason) {
        handler.removeCallbacks(silentWatchdog);
        if (scanner != null) {
            try {
                scanner.stopScan(callback);
            } catch (Exception ignored) {
            }
        }
        boolean wasStarted = scanStarted;
        scanner = null;
        scanStarted = false;
        if (!wasStarted) return;
        long firstMs = reportCount > 0 ? firstResultAt - scanStartedAt : -1L;
        ScanStats st = stats;
        if (st != null) st.onScanWindowEnd(firstMs, reportCount);
        if (reportCount > 0) {
            // 本窗口有结果：静默计数与待重扫一起清零
            silentStreak = 0;
            silentRetryGen = -1L;
            handler.removeCallbacks(silentRetry);
            Log.i(TAG, "slot scan ok: first=" + (firstResultAt - scanStartedAt)
                    + "ms reports=" + reportCount);
            consecutiveFail = 0;
            consecutiveOk++;
            if (degradeLevel > 0 && consecutiveOk >= OK_TO_RECOVER) {
                degradeLevel = 0;
                consecutiveOk = 0;
                Log.i(TAG, "slot degrade: level=0 (recovered)");
            }
        } else {
            consecutiveOk = 0;
        }
        Log.i(TAG, "slot scan stopped: " + reason);
    }

    private void onFail() {
        consecutiveFail++;
        consecutiveOk = 0;
        if (consecutiveFail >= FAIL_TO_DEGRADE && degradeLevel == 0) {
            degradeLevel = 1;
            // 进入降级即开始 60 秒冷却：之后每 60 秒才试一次
            lastDegradeScanAt = SystemClock.elapsedRealtime();
            Log.w(TAG, "slot degrade: level=1"
                    + " (consecutive scan failures=" + consecutiveFail + ")");
        }
        scheduleRetry();
    }

    /** 失败后自动重试：正常每 1s、降级后等 60s 冷却 */
    private synchronized void scheduleRetry() {
        handler.removeCallbacks(retryScan);
        if (!needScan()) return;
        long delay;
        if (degradeLevel == 1) {
            delay = Math.max(1000L, DEGRADE_RETRY_MS
                    - (SystemClock.elapsedRealtime() - lastDegradeScanAt));
        } else {
            delay = 1000L;
        }
        handler.postDelayed(retryScan, delay);
    }

    private final Runnable retryScan = new Runnable() {
        @Override
        public void run() {
            converge("retry");
        }
    };

    private final Runnable silentWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!scanStarted || reportCount > 0) return;
            if (slotSuspended) return; // 常驻形态：双保险，不判定也不回收
            // 调度模式下窗口只有 2 秒：无结果也无失败回调视为注册静默失效，
            // 主动回收本窗口（下个窗口重新注册），不计入失败计数
            silentStreak++;
            Log.w(TAG, "slot scan fail: silent attempt=" + silentStreak
                    + " (no result/failure in " + SILENT_FAIL_MS + "ms)");
            stopScan("silent");
            if (silentStreak >= SILENT_GIVEUP || !needScan()) {
                if (silentStreak >= SILENT_GIVEUP) {
                    Log.w(TAG, "slot scan silent: give up after " + silentStreak + " attempts");
                }
                return;
            }
            // 只补一次延时重扫；带代次校验，窗口关闭/需求消失/重新收敛后自动作废
            silentRetryGen = gen;
            handler.removeCallbacks(silentRetry);
            handler.postDelayed(silentRetry, SILENT_RETRY_MS);
            Log.i(TAG, "slot scan retry: silent attempt=" + silentStreak
                    + " scheduled in " + SILENT_RETRY_MS + "ms");
        }
    };

    private final Runnable silentRetry = new Runnable() {
        @Override
        public void run() {
            if (silentRetryGen != gen) return; // 代次已变：窗口关闭或已重新收敛
            silentRetryGen = -1L;
            if (slotSuspended || !needScan()) return;
            Log.i(TAG, "slot scan retry: start cause=silent attempt=" + silentStreak);
            converge("silent retry");
        }
    };

    private void deliver(ScanResult result) {
        if (result == null || result.getDevice() == null) return;
        if (!scanStarted) return;
        reportCount++;
        if (firstResultAt == 0) {
            firstResultAt = SystemClock.elapsedRealtime();
        }
        Listener l = listener;
        if (l != null) l.onBleScanResult(result);
    }

    private final ScanCallback callback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            deliver(result);
        }

        /**
         * reportDelay > 0 时系统走批上报，只回调 onBatchScanResults；
         * 若不实现该回调，批量扫描模式下永远收不到任何结果。
         */
        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) return;
            for (ScanResult r : results) deliver(r);
        }

        @Override
        public void onScanFailed(int errorCode) {
            Log.w(TAG, "slot scan fail: code=" + errorCode
                    + " consecutive=" + (consecutiveFail + 1));
            handler.removeCallbacks(silentWatchdog);
            // 注册失败：先清标志（防止失败标志导致后续 return 而泄漏），
            // 再对可能残留的系统侧注册补一次 stopScan
            BluetoothLeScanner sc = scanner;
            scanStarted = false;
            scanner = null;
            onFail();
            if (sc != null) {
                try {
                    sc.stopScan(callback);
                } catch (Exception ignored) {
                }
            }
        }
    };

    private BluetoothLeScanner scanner() {
        if (!hasPermission()) return null;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter a = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
        if (a == null || !a.isEnabled()) return null;
        return a.getBluetoothLeScanner();
    }

    private boolean hasPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }
}
