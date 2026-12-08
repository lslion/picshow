package com.zuk.picshow.engine;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.zuk.picshow.data.Prefs;

/**
 * BLE 遥控指令接收。
 *
 * 接近感应（MAC 过滤 / RSSI 滞回 / 经典蓝牙发现）已整条删除，
 * 本类只保留遥控指令解析与扫描需求的设置：
 *  - 需求条件：服务运行中 + 遥控接收开关打开 + 蓝牙可用 + 有扫描权限；
 *  - 过滤器：按 Service UUID（BleAdvController.SERVICE_UUID）过滤，由 BleScanHub
 *    统一注册；命令字节仍从 company 0x0105 厂商数据里解析；
 *  - 解析：忽略带 FLAG_SHARE 的分享通告帧，只处理 CMD_PLAY / CMD_STOP。
 */
public class BTManager {

    public static final String TAG = "PicShow.BT";

    public interface Callback {
        /**
         * 收到其他相框设备发来的 BLE 遥控指令（厂商数据 company 0x0105）。
         * play=true 表示对方要求亮屏播放；false 表示要求停止并灭屏。
         * 在蓝牙线程回调，实现方需自行切换线程。
         */
        void onRemoteCommand(boolean play);
    }

    private final Context ctx;
    private final Callback callback;
    private final BluetoothAdapter adapter;

    private boolean running = false;
    /**
     * 蓝牙开关状态（由 FrameService 的 ACTION_STATE_CHANGED 即时更新）。
     * STATE_TURNING_OFF 阶段 adapter.isEnabled() 可能仍返回 true，
     * 必须靠该标志立即撤销扫描需求，避免关闭过程中残留扫描注册。
     */
    private boolean btPowered = true;

    // BLE 扫描统一注册中心（遥控接收为常态唯一需求）
    private BleScanHub hub;

    // 指令去重：最近一次收到的 cmd 与时间（elapsedRealtime，蓝牙线程访问）
    private boolean lastCmdPlay = false;
    private long lastCmdAt = 0L;

    public BTManager(Context context, Callback callback) {
        this.ctx = context.getApplicationContext();
        this.callback = callback;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
    }

    /** 绑定统一扫描中心（FrameService 创建后立即调用） */
    public void setScanHub(BleScanHub h) {
        hub = h;
        refreshScanDemand();
    }

    /**
     * 按设置开关收敛扫描需求：
     * 服务运行中 + 遥控接收开关打开 + 蓝牙可用 + 有扫描权限。
     * 与服务 tick 同频调用，蓝牙开关/权限变化最迟 15 秒内收敛。
     */
    public synchronized void refreshScanDemand() {
        if (hub == null) return;
        Prefs p = Prefs.get(ctx);
        boolean btAvailable = false;
        if (hasPermissions() && adapter != null) {
            try {
                btAvailable = adapter.isEnabled();
            } catch (SecurityException ignored) {
            }
        }
        hub.setRemoteWanted(running && p.remoteReceiveEnabled() && btPowered && btAvailable);
    }

    /**
     * 蓝牙开关变化（FrameService 收到 ACTION_STATE_CHANGED 后立即调用）。
     * 关闭时先落标志再重算需求，确保 TURNING_OFF 阶段立即撤销扫描需求。
     */
    public synchronized void setBtPowered(boolean on) {
        btPowered = on;
        refreshScanDemand();
    }

    /** 统一扫描中心回调：只解析 BLE 遥控指令 */
    public void handleBleScanResult(ScanResult result) {
        if (result == null || result.getDevice() == null) return;
        if (result.getScanRecord() == null) return;
        byte[] data = result.getScanRecord()
                .getManufacturerSpecificData(BleAdvController.COMPANY_ID);
        if (data == null || data.length < 1) return;
        // 类型字节最高位 0x80 为"照片分享通告"标志，不属于遥控指令，必须忽略
        if ((data[0] & BleAdvController.FLAG_SHARE) != 0) return;
        if (data[0] != BleAdvController.CMD_PLAY && data[0] != BleAdvController.CMD_STOP) return;
        boolean play = data[0] == BleAdvController.CMD_PLAY;
        // controller 批量扫描可能把同一条广播缓存后分两批上报（第二批可超出
        // A 端广播窗口数秒），导致 play/stop 指令重复到达；同 cmd 3 秒内去重。
        long now = SystemClock.elapsedRealtime();
        if (play == lastCmdPlay && now - lastCmdAt < 3000) {
            Log.i(TAG, "duplicate remote command ignored: play=" + play);
            return;
        }
        lastCmdPlay = play;
        lastCmdAt = now;
        Log.i(TAG, "remote command: play=" + play + " from=" + result.getDevice().getAddress());
        if (callback != null) callback.onRemoteCommand(play);
    }

    /** 服务启动：允许遥控接收（真正扫描与否由设置开关决定） */
    public synchronized void start() {
        if (running) return;
        running = true;
        refreshScanDemand();
    }

    /** 服务销毁：释放扫描需求 */
    public synchronized void stop() {
        if (!running) return;
        running = false;
        refreshScanDemand();
    }

    public boolean isRunning() {
        return running;
    }

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            // 注：定位权限在 12+ 非官方必需，但部分协议栈（如此设备）投递 BLE
            // 扫描结果时按 "location deny list" 丢弃无定位权限客户端的结果
            return ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }
}
