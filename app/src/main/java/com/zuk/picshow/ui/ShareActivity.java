package com.zuk.picshow.ui;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.zuk.picshow.R;
import com.zuk.picshow.engine.BleAdvController;
import com.zuk.picshow.share.P2pHelper;
import com.zuk.picshow.share.ShareReceiver;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 照片分享页（发送端）：
 *  - 入口一：系统相册等 App 分享图片（ACTION_SEND / ACTION_SEND_MULTIPLE）时
 *    选择"电子相框"；
 *  - 入口二：本应用播放页长按 → "分享这张照片"（EXTRA_PATHS）。
 * 通过 BLE 扫描发现附近开启了分享的其他相框设备（主广播带 ip/port，
 * 扫描响应带对端 P2P 设备名），
 * 优先走局域网 TCP 直连，失败则用 WiFi P2P 兜底建立链路后传输。
 */
public class ShareActivity extends AppCompatActivity {

    public static final String TAG = "PicShow.ShareAct";
    /** 应用内入口：本地文件路径列表 */
    public static final String EXTRA_PATHS = "paths";

    private static final int LAN_TIMEOUT_MS = 3000;
    private static final int P2P_TIMEOUT_MS = 10000;
    private static final long DEVICE_STALE_MS = 12000;
    /** 扫描前等待自家广播停止的轮询上限（注册未完成时停止请求会被系统丢弃） */
    private static final long ADV_STOP_TIMEOUT_MS = 2000L;
    /** 广播停止状态轮询间隔 */
    private static final long ADV_POLL_MS = 100L;

    /** BLE 扫描发现的可接收设备 */
    private static class DeviceItem {
        String mac;
        String name;
        byte[] ip;
        int port;
        String p2pName; // 对端 P2P 设备名（扫描响应），按名匹配用，null 表示不支持 P2P
        int rssi;
        long seenAt;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final List<DeviceItem> devices = new ArrayList<>();
    private final List<File> files = new ArrayList<>();

    private TextView tvSummary, tvScanState, tvSendState;
    private ProgressBar pbSend;
    private Button btnAction;
    /** 明确的发送按钮：未选中设备时禁用 */
    private Button btnSend;
    private DeviceAdapter adapter;

    private BluetoothLeScanner scanner;
    /** 扫描进行中（UI 与重试判断用；失败/停止后置 false） */
    private boolean scanning = false;
    /**
     * 是否已调用 startScan（注册可能仍在进行中或已失败）。
     * 与 scanning 分开维护：注册失败后 scanning 已清，但系统侧可能仍持有
     * 扫描注册，停止时必须照常调用 stopScan 回收，避免 gatt_if 泄漏累积。
     */
    private boolean scanStarted = false;
    /** 是否已收到扫描结果回调（证明注册成功；收到首条结果时才清零失败计数） */
    private boolean scanRegistered = false;
    private boolean sending = false;
    /** P2P 广播权限提示只弹一次（避免每次重试都打扰） */
    private boolean permGuideShown = false;

    private P2pHelper p2p;
    private WifiManager.WifiLock wifiLock;
    private DeviceItem lastTarget;
    /** 当前选中的目标设备：点列表项选中，点发送按钮才真正开始发送 */
    private DeviceItem selected;

    /** 权限申请（必须在 onCreate 注册，授权后自动开始扫描） */
    private final androidx.activity.result.ActivityResultLauncher<String[]> permLauncher =
            registerForActivityResult(
                    new androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(),
                    r -> {
                        if (hasScanPerms()) {
                            // 授权回来同样等自家广播真正停止后再扫（与 onResume 一致）
                            startScanAfterAdvStop();
                        } else {
                            tvScanState.setText(R.string.share_need_perm);
                        }
                        // P2P 系统广播还要求"位置信息"权限（33+ 也一样，授予
                        // "附近设备"不会自动带上它）：缺失时给可操作提示，
                        // 不阻断 BLE 扫描（同局域网传输仍可用）
                        if (!com.zuk.picshow.share.P2pHelper
                                .hasP2pBroadcastPermission(this)) {
                            showP2pPermGuide();
                        }
                    });

    // ---------------- 生命周期 ----------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_share);
        // 任务被划掉时 FrameService 会 stopSelf（拆组并停掉接收服务）；
        // 从系统分享直接打开本页时进程可能仍存活，必须重新拉起服务，
        // 否则 ShareReceiver 不在，P2P 建组后没有端口可接受 READY。
        try {
            ContextCompat.startForegroundService(this,
                    new Intent(this, com.zuk.picshow.engine.FrameService.class));
        } catch (Exception ignored) {
        }

        tvSummary = findViewById(R.id.tv_photo_summary);
        tvScanState = findViewById(R.id.tv_scan_state);
        tvSendState = findViewById(R.id.tv_send_state);
        pbSend = findViewById(R.id.pb_send);
        btnAction = findViewById(R.id.btn_action);
        btnSend = findViewById(R.id.btn_send);
        btnSend.setEnabled(false);

        findViewById(R.id.btn_close).setOnClickListener(v -> finish());
        btnSend.setOnClickListener(v -> {
            // 点设备 = 选中，点按钮 = 发送；协议与 startSend 原流程完全一致
            if (selected != null && !sending) startSend(selected);
        });
        btnAction.setOnClickListener(v -> {
            // 仅失败态（按钮文字为"重试"）重新发起发送；成功后的"关闭"与
            // 其余情况一律退出页面。不能用 transferDone 区分——成功与
            // 重试共用它会把"关闭"变成"重发"
            if (lastTarget != null
                    && getString(R.string.share_retry).contentEquals(btnAction.getText())) {
                startSend(lastTarget);
            } else {
                finish();
            }
        });

        RecyclerView rv = findViewById(R.id.rv_devices);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new DeviceAdapter();
        rv.setAdapter(adapter);

        p2p = new P2pHelper(this);

        collectFromIntent(getIntent());
        requestPermsAndScan();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null) collectFromIntent(intent);
    }

    /** 分享页前台标志：FrameService 据此暂停常态扫描，让出 BLE 注册位给全速扫描 */
    public static volatile boolean sUiSharing = false;

    @Override
    protected void onResume() {
        super.onResume();
        sUiSharing = true;
        // P0 抢占：立即挂起分时调度器并关闭统一扫描窗口，扫描由本页独占
        com.zuk.picshow.engine.FrameService.setSharePageActive(true);
        // 暂停自家 BLE 广播：部分芯片上同 app 广播+扫描并存会注册失败（failed:2）。
        // 必须立即同步停掉在跑的广播（pauseNow），不能只置 paused 等
        // FrameService 下一 tick（≤15s）——实测期间扫描注册必撞 failed:2；
        // 再轮询确认广播确实停止（注册未完成时停止请求会被系统丢弃），
        // 确认后立即启动全速扫描，最多等 2 秒
        com.zuk.picshow.engine.BleAdvController.pauseNow();
        // 进页即预热 P2P discovery（不再等首条 BLE 扫描结果）：把系统发现
        // 冷启动的几秒隐藏到用户挑设备的时间里。内部已做活组/重复发现/
        // 5 秒节流/权限等守卫，这里只负责尽早触发；退出页面仍会 cancelPrewarm
        if (p2p != null) p2p.prewarmDiscover();
        startScanAfterAdvStop();
    }

    @Override
    protected void onPause() {
        super.onPause();
        sUiSharing = false;
        com.zuk.picshow.engine.BleAdvController.paused = false; // FrameService tick 恢复广播
        // 退出 P0 抢占：分时调度与统一扫描窗口按设置恢复
        com.zuk.picshow.engine.FrameService.setSharePageActive(false);
    }

    @Override
    protected void onDestroy() {
        stopScan();
        handler.removeCallbacksAndMessages(null);
        if (p2p != null) {
            // 用户未点选设备就退出：取消预热 discovery，避免 P2P 发现空转耗电
            p2p.cancelPrewarm();
            p2p.close();
        }
        releaseWifiLock();
        bg.shutdownNow();
        cleanInbox();
        com.zuk.picshow.share.P2pHelper.sP2pBusy = false; // 页面退出恢复建组
        com.zuk.picshow.share.ShareReceiver.sSenderHook = null;
        super.onDestroy();
    }

    // ---------------- 照片收集 ----------------

    /** 从分享 Intent 收集照片：本地路径直接用；content Uri 先落地到 cache */
    private void collectFromIntent(Intent intent) {
        files.clear();
        final ArrayList<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        ArrayList<String> paths = intent.getStringArrayListExtra(EXTRA_PATHS);
        if (paths != null) {
            for (String p : paths) {
                if (p != null && new File(p).isFile()) files.add(new File(p));
            }
        }
        if (!uris.isEmpty()) {
            File inbox = inboxDir();
            inbox.mkdirs();
            final File dir = inbox;
            bg.execute(new Runnable() {
                @Override
                public void run() {
                    for (int i = 0; i < uris.size(); i++) {
                        try {
                            File dst = new File(dir, uriFileName(uris.get(i), i));
                            copyUri(uris.get(i), dst);
                            synchronized (files) {
                                files.add(dst);
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "copy uri failed: " + e);
                        }
                    }
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            refreshSummary();
                        }
                    });
                }
            });
        }
        refreshSummary();
    }

    private File inboxDir() {
        return new File(getCacheDir(), "share_inbox");
    }

    /** 退出时清理 Uri 落地的临时文件 */
    private void cleanInbox() {
        File dir = inboxDir();
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) f.delete();
        }
        dir.delete();
    }

    private String uriFileName(Uri uri, int index) {
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                try {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0 && c.moveToFirst()) {
                        String n = c.getString(idx);
                        if (n != null && !n.isEmpty()) return n.replaceAll("[/\\\\:*?\"<>|]", "_");
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Exception ignored) {
        }
        // 取不到显示名时按 MIME 兜底：视频分享进来不能命名成 .jpg，
        // 否则接收端会按照片渲染，无法播放
        String mime = null;
        try {
            mime = getContentResolver().getType(uri);
        } catch (Exception ignored) {
        }
        boolean video = mime != null && mime.startsWith("video/");
        return (video ? "video_" : "photo_") + index + (video ? ".mp4" : ".jpg");
    }

    private void copyUri(Uri uri, File dst) throws Exception {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("openInputStream null");
        try {
            OutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    private void refreshSummary() {
        int n;
        synchronized (files) {
            n = files.size();
        }
        tvSummary.setText(getString(R.string.share_photo_summary, n));
        updateSendButton();
    }

    // ---------------- 权限与 BLE 扫描 ----------------

    private boolean hasScanPerms() {
        if (Build.VERSION.SDK_INT >= 33) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(this,
                            Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(this,
                            Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPermsAndScan() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
        }
        // WiFi P2P 兜底权限按 SDK 分流：33+ 需要"附近设备" + "位置信息"
        // （系统在 33+ 仍用定位限定 P2P 四类广播，缺定位时广播被静默 SKIPPED），
        // 32 及以下用定位（部分 ROM 的 P2P 系统广播也要求定位）
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this,
                    Manifest.permission.NEARBY_WIFI_DEVICES)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            }
            if (ContextCompat.checkSelfPermission(this,
                    Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            }
        } else if (ContextCompat.checkSelfPermission(this,
                Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (need.isEmpty()) {
            // 权限已齐：扫描统一由 onResume 的延迟任务启动（等本机广播让位）
            return;
        }
        permLauncher.launch(need.toArray(new String[0]));
    }

    /**
     * P2P 广播权限（位置信息）缺失提示：
     * 授权流程只保证"申请过"，用户连续拒绝后系统不再弹框——此时必须给出
     * 可操作入口（应用详情页），否则界面只会表现为"WiFi 直连莫名其妙连不上"。
     * 每页只弹一次，不阻断 BLE 扫描（同局域网传输仍可用）。
     */
    private void showP2pPermGuide() {
        if (permGuideShown || isFinishing() || isDestroyed()) return;
        permGuideShown = true;
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.share_need_location_perm)
                .setMessage(R.string.share_need_location_perm_desc)
                .setPositiveButton(R.string.photo_action_settings, (d, w) -> {
                    try {
                        startActivity(new android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * 等自家广播真正停止后再启动扫描（轮询确认，最多 2 秒）。
     * 固定延时不可靠：广播注册未完成时系统会丢弃停止请求，广播仍在播，
     * 此时启动扫描必然注册失败（failed:2）；超时则兜底直接扫描，避免卡死。
     */
    private void startScanAfterAdvStop() {
        waitAdvStopThenScan(0L);
    }

    private void waitAdvStopThenScan(final long waitedMs) {
        if (!sUiSharing || isFinishing()) return;
        if (!BleAdvController.isAdvBusy()) {
            startScan();
            return;
        }
        if (waitedMs >= ADV_STOP_TIMEOUT_MS) {
            Log.w(TAG, "adv stop timeout after " + waitedMs + "ms, scan anyway");
            startScan();
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                waitAdvStopThenScan(waitedMs + ADV_POLL_MS);
            }
        }, ADV_POLL_MS);
    }

    private synchronized void startScan() {
        if (scanning || scanStarted) return;
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm == null || bm.getAdapter() == null || !bm.getAdapter().isEnabled()) {
            tvScanState.setText(R.string.share_need_bt_on);
            return;
        }
        BluetoothLeScanner sc = bm.getAdapter().getBluetoothLeScanner();
        if (sc == null) return;
        long startAt = SystemClock.elapsedRealtime();
        try {
            List<ScanFilter> filters = new ArrayList<>();
            // 只按 company id 过滤（v2 主广播 payload 首字节为 cmd，内容可变）
            filters.add(new ScanFilter.Builder()
                    .setManufacturerData(BleAdvController.COMPANY_ID,
                            new byte[0], new byte[0])
                    .build());
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            sc.startScan(filters, settings, scanCallback);
            scanner = sc;
            scanning = true;
            scanStarted = true; // 已发起注册，停止时无论成败都要回收
            // 失败计数不在这里清零：只在收到首条扫描结果时清零，
            // 否则每次重试都归零会让退避上限永远达不到（无限重试）
            tvScanState.setText(R.string.share_searching);
            handler.postDelayed(staleSweep, 3000);
            Log.i(TAG, "startScan issued (attempt=" + (scanRetry + 1)
                    + ", cost=" + (SystemClock.elapsedRealtime() - startAt) + "ms)");
        } catch (Exception e) {
            Log.w(TAG, "startScan failed (attempt=" + (scanRetry + 1)
                    + ", cost=" + (SystemClock.elapsedRealtime() - startAt) + "ms): " + e);
            // 扫描注册失败（failed:2 = 栈状态异常/GATT 注册位被占，常见于
            // 反复启停扫描后；开关一次系统蓝牙即可恢复）：
            // 指数退避重试 10s → 30s → 60s，仍失败则提示用户开关蓝牙，
            // 并监听蓝牙状态变化自动重试
            if (scanRetry < 3) {
                long delay = scanRetry == 0 ? 10_000L : scanRetry == 1 ? 30_000L : 60_000L;
                scanRetry++;
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!scanning && !isFinishing()) startScan();
                    }
                }, delay);
            } else {
                tvScanState.setText(R.string.share_scan_blocked);
                registerBtRecovery();
            }
            if (scanRetry <= 1) {
                tvScanState.setText(R.string.share_need_perm);
            }
        }
    }

    /** 扫描启动失败重试计数 */
    private int scanRetry = 0;
    /** 蓝牙开关恢复监听（扫描被系统拒绝后，开关蓝牙自动重试） */
    private boolean btRecoveryRegistered = false;

    private void registerBtRecovery() {
        if (btRecoveryRegistered) return;
        btRecoveryRegistered = true;
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())
                            && intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                                    == BluetoothAdapter.STATE_ON
                            && sUiSharing && !scanning) {
                        scanRetry = 0;
                        Log.w(TAG, "bt restarted, retry scan");
                        handler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (!scanning && !isFinishing()) startScan();
                            }
                        }, 2000);
                    }
                }
            }, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        } catch (Exception ignored) {
        }
    }

    private synchronized void stopScan() {
        // 不能用 scanning 做守卫：注册失败时 scanning 已被清掉，但系统侧
        // 可能仍持有扫描注册，必须照常调用 stopScan 回收（防 gatt_if 泄漏）
        boolean needRelease = scanStarted || scanRegistered;
        scanning = false;
        scanStarted = false;
        scanRegistered = false;
        handler.removeCallbacks(staleSweep);
        if (!needRelease) return;
        try {
            if (scanner != null) scanner.stopScan(scanCallback);
        } catch (Exception e) {
            Log.w(TAG, "stopScan failed: " + e);
        }
    }

    private final Runnable staleSweep = new Runnable() {
        @Override
        public void run() {
            long now = System.currentTimeMillis();
            boolean changed = false;
            Iterator<DeviceItem> it = devices.iterator();
            while (it.hasNext()) {
                DeviceItem d = it.next();
                if (now - d.seenAt > DEVICE_STALE_MS) {
                    it.remove();
                    if (d == selected) selected = null; // 选中目标已离线，清空按钮态
                    changed = true;
                }
            }
            if (changed) {
                adapter.notifyDataSetChanged();
                updateSendButton();
            }
            refreshScanState();
            if (scanning) handler.postDelayed(this, 3000);
        }
    };

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            // 只有本次 startScan 已发起时才算首条结果：页面退出/失败重试
            // 期间 stopScan 之后仍可能收到注册在栈里的迟到回调，不能再用它
            // 触发首条日志、置 scanRegistered 或清零失败计数
            if (scanStarted && !scanRegistered) {
                // 首个结果回调 = 扫描注册成功；此时才清零失败计数
                scanRegistered = true;
                scanRetry = 0;
                Log.i(TAG, "scan first result: mac="
                        + (result != null && result.getDevice() != null
                                ? result.getDevice().getAddress() : "null")
                        + " rssi=" + (result != null ? result.getRssi() : 0)
                        + " at=" + System.currentTimeMillis());
            }
            if (result == null || result.getDevice() == null) return;
            if (result.getScanRecord() == null) return;
            byte[] data = result.getScanRecord()
                    .getManufacturerSpecificData(BleAdvController.COMPANY_ID);
            // 分享通告：cmd(0x80|状态) + ip[4] + port[2]
            if (data == null || data.length < 7
                    || (data[0] & BleAdvController.FLAG_SHARE) == 0) {
                return;
            }
            DeviceItem d = new DeviceItem();
            d.mac = result.getDevice().getAddress();
            d.ip = new byte[4];
            System.arraycopy(data, 1, d.ip, 0, 4);
            d.port = ((data[5] & 0xFF) << 8) | (data[6] & 0xFF);
            // 通告尾部携带对端 P2P 设备名（截断 17 字节），按名匹配用
            if (data.length > 7) {
                d.p2pName = new String(data, 7, data.length - 7,
                        java.nio.charset.StandardCharsets.UTF_8).trim();
            }
            d.rssi = result.getRssi();
            d.seenAt = System.currentTimeMillis();
            d.name = deviceName(result.getDevice());

            // 过滤本机通告：通告载荷里的 ip/port 与本机一致，说明这是自己发出的
            // 分享广播被回环扫到（Android 12+ 无法取本机蓝牙 MAC，用载荷判别）
            byte[] selfIp = com.zuk.picshow.share.ShareReceiver.lanIpBytes();
            if (selfIp != null && selfIp[0] == d.ip[0] && selfIp[1] == d.ip[1]
                    && selfIp[2] == d.ip[2] && selfIp[3] == d.ip[3]
                    && d.port == com.zuk.picshow.share.ShareReceiver.PORT) {
                return;
            }

            // P2P 发现预热：拿到对端 P2P 名后，用户往往还要挑设备/确认，
            // 此时提前发起 discovery，把 ~7 秒的冷启动发现隐藏在选择时间里。
            // 重复调用由 P2pHelper 内部去重；预热失败不影响正常发送流程。
            if (!sending && p2p != null && d.p2pName != null && !d.p2pName.isEmpty()) {
                p2p.prewarmDiscover();
            }

            DeviceItem exist = findDevice(d.mac);
            if (exist == null) {
                devices.add(d);
                adapter.notifyDataSetChanged();
            } else {
                exist.rssi = d.rssi;
                exist.seenAt = d.seenAt;
                exist.ip = d.ip;
                exist.port = d.port;
                // 保留已知的 P2P 名：个别扫描回调不带扫描响应（名字为空），
                // 不能用空值覆盖之前拿到的有效名字——它是持久组/慢路径定位
                // 目标的唯一依据（旧日志实测名字丢失后连接必超时）
                if (d.p2pName != null && !d.p2pName.isEmpty()) exist.p2pName = d.p2pName;
                exist.name = d.name;
                adapter.notifyDataSetChanged();
            }
            refreshScanState();
        }

        @Override
        public void onScanFailed(int errorCode) {
            Log.w(TAG, "share scan failed: " + errorCode + " (attempt=" + (scanRetry + 1)
                    + ", started=" + scanStarted + ", registered=" + scanRegistered + ")");
            // failed:2 多为广播注册/停止未完成占着注册位：再强制停一次广播
            // （内部会延时补刀），给下一次扫描让位
            com.zuk.picshow.engine.BleAdvController.pauseNow();
            // 先释放系统侧扫描注册，再安排重试：注册失败后若不回收，
            // 每次失败都会占用一个 gatt_if（累计到上限后所有扫描都失败）
            stopScan();
            scanRetry++;
            // 异步注册失败（2=APPLICATION_REGISTRATION_FAILED，多为广播
            // 让位不及时或栈状态劣化）：重试逻辑在 startScan 的同步 catch
            // 里覆盖不到这里，必须在此真实退避重试，否则页面永远停在"搜索中"
            if (sUiSharing && scanRetry <= 3 && !isFinishing()) {
                long delay = scanRetry == 1 ? 3_000L : scanRetry == 2 ? 8_000L : 15_000L;
                Log.w(TAG, "share scan retry in " + delay + "ms (failed=" + scanRetry + ")");
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!scanStarted && !scanning && sUiSharing && !isFinishing()) startScan();
                    }
                }, delay);
            } else if (sUiSharing && !isFinishing()) {
                Log.w(TAG, "share scan blocked after " + scanRetry + " failures");
                tvScanState.setText(R.string.share_scan_blocked);
                registerBtRecovery();
            }
        }
    };

    private String deviceName(BluetoothDevice dev) {
        try {
            if (Build.VERSION.SDK_INT >= 31
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                return null;
            }
            String n = dev.getName();
            if (n != null && !n.trim().isEmpty()) return n.trim();
        } catch (Exception ignored) {
        }
        String mac = dev.getAddress();
        return getString(R.string.share_device_default,
                mac != null && mac.length() >= 5 ? mac.substring(mac.length() - 5) : "");
    }

    private DeviceItem findDevice(String mac) {
        for (DeviceItem d : devices) {
            if (d.mac.equalsIgnoreCase(mac)) return d;
        }
        return null;
    }

    private static String ipString(byte[] ip) {
        if (ip == null || ip.length != 4) return "?";
        return (ip[0] & 0xFF) + "." + (ip[1] & 0xFF) + "."
                + (ip[2] & 0xFF) + "." + (ip[3] & 0xFF);
    }

    private void refreshScanState() {
        if (sending) return;
        if (devices.isEmpty()) {
            tvScanState.setText(R.string.share_searching);
            tvScanState.setVisibility(View.VISIBLE);
        } else {
            tvScanState.setVisibility(View.GONE);
        }
    }

    // ---------------- 发送 ----------------

    private void startSend(DeviceItem d) {
        if (sending || files.isEmpty()) return;
        // 发送前校验目标通告新鲜度：超过 15 秒没再收到通告，目标很可能已离线
        // （分享开关被关、应用退出等）。用过期条目发送必然连接超时。
        long age = System.currentTimeMillis() - d.seenAt;
        if (age > 15_000L) {
            Toast.makeText(this, getString(R.string.share_target_stale, nameOf(d)),
                    Toast.LENGTH_LONG).show();
            return;
        }
        Log.i(TAG, "start send -> target=" + nameOf(d)
                + " mac=" + d.mac + " p2pName=" + d.p2pName
                + " ip=" + ipString(d.ip) + ":" + d.port + " rssi=" + d.rssi);
        if (d.p2pName == null || d.p2pName.isEmpty()) {
            // 对端刚启动时 BLE 通告可能还没带 P2P 名：此时只能按蓝牙地址命中
            // 持久组缓存（P2pGroupStore.bleMac），否则慢路径按名匹配会超时
            Log.w(TAG, "target p2p name missing: 按蓝牙地址匹配持久组缓存");
        }
        lastTarget = d;
        sending = true;
        com.zuk.picshow.share.P2pHelper.sP2pBusy = true; // 发送会话中本机暂停抢建 P2P 组
        stopScan();
        acquireWifiLock();
        tvScanState.setVisibility(View.GONE);
        pbSend.setVisibility(View.VISIBLE);
        pbSend.setProgress(0);
        tvSendState.setText(getString(R.string.share_connecting, nameOf(d)));
        btnAction.setEnabled(false);
        updateSendButton();

        final DeviceItem target = d;
        // 开始发送时优先复用 GO 侧挂起的 READY 连接（15 秒窗口内），
        // 省掉再次 connect/协商；失效则由 take 内部回收并走正常流程
        Socket ready = com.zuk.picshow.share.ShareReceiver.takePendingReadySocket();
        if (ready != null) {
            Log.i(TAG, "start send: reuse pending READY socket");
            final Socket rs = ready;
            bg.execute(new Runnable() {
                @Override
                public void run() {
                    doTransfer(rs, target);
                }
            });
            return;
        }
        bg.execute(new Runnable() {
            @Override
            public void run() {
                // 与目标不同网段（/24）时局域网直连必然不通（AP 隔离/跨网段封锁），
                // 直接走 WiFi 直连兜底，省去 3 秒必败等待
                byte[] selfIp = com.zuk.picshow.share.ShareReceiver.lanIpBytes();
                if (selfIp == null
                        || !com.zuk.picshow.share.ShareReceiver.sameSubnet(selfIp, target.ip)) {
                    Log.i(TAG, "no local ip or different subnet, skip LAN, try P2P");
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            p2pFallback(target);
                        }
                    });
                    return;
                }
                Socket s = null;
                String err = null;
                try {
                    s = connectLan(target);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                if (s == null) {
                    Log.i(TAG, "LAN connect failed (" + err + "), try P2P");
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            p2pFallback(target);
                        }
                    });
                } else {
                    doTransfer(s, target);
                }
            }
        });
    }

    /** 局域网直连失败后的 WiFi P2P 兜底 */
    private void p2pFallback(DeviceItem d) {
        if (!sending) return;
        // v2 通告不携带 P2P MAC：connectTo(null, p2pName) 按对端 P2P 设备名
        // 在直连邻居列表中定位目标（名字来自扫描响应，与 peers 的 deviceName 同源）
        tvSendState.setText(getString(R.string.share_p2p_connecting, nameOf(d)));
        if (p2p == null) {
            sendFailed(getString(R.string.share_fail_reach));
            return;
        }
        final DeviceItem target = d;
        // 局域网失败后、真正发起 P2P 邀请前，若已有挂起的 READY 连接则直接复用
        Socket ready = com.zuk.picshow.share.ShareReceiver.takePendingReadySocket();
        if (ready != null) {
            Log.i(TAG, "p2p fallback: reuse pending READY socket");
            final Socket rs = ready;
            bg.execute(new Runnable() {
                @Override
                public void run() {
                    doTransfer(rs, target);
                }
            });
            return;
        }
        // 注册 GO 场景发送钩子：协商结果本机为 Group Owner 时，
        // 对端（client）会连入本机接收端口发 READY，由该钩子接管发送
        com.zuk.picshow.share.ShareReceiver.sSenderHook =
                new com.zuk.picshow.share.ShareReceiver.SenderHook() {
                    @Override
                    public void onClientReady(final Socket s) {
                        bg.execute(new Runnable() {
                            @Override
                            public void run() {
                                if (sending) {
                                    doTransfer(s, target);
                                } else {
                                    try {
                                        s.close();
                                    } catch (Exception ignored) {
                                    }
                                }
                            }
                        });
                    }
                };
        // 纯发送端（照片分享开关关）时本机接收服务已被 FrameService 停止；
        // 若协商结果本机为 GO，对端只能连入本机端口发 READY，因此发起邀请
        // 前必须确保接收端口在监听。先装钩子再 start：避免对端 READY 抢在
        // 钩子赋值前到达而被当成 IDLE 挂起（本次发送就收不到该连接）
        com.zuk.picshow.share.ShareReceiver.start(this);
        // 匹配链：通告 P2P 名 → BLE 地址（部分设备 P2P 地址==BLE 地址）→ 蓝牙名前缀
        p2p.connectTo(d.mac, d.p2pName != null ? d.p2pName : nameOf(d),
                new P2pHelper.SenderListener() {
            @Override
            public void onP2pConnected(final InetAddress groupOwnerAddress) {
                bg.execute(new Runnable() {
                    @Override
                    public void run() {
                        Socket s = null;
                        try {
                            s = new Socket();
                            // 连接前设置收发缓冲，让 TCP 窗口在握手时就按大缓冲协商
                            tuneSocket(s);
                            s.connect(new InetSocketAddress(groupOwnerAddress,
                                    ShareReceiver.PORT), P2P_TIMEOUT_MS);
                            s.setSoTimeout(30_000);
                        } catch (Exception e) {
                            Log.w(TAG, "p2p connect failed: " + e);
                        }
                        if (s == null) {
                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    sendFailed(getString(R.string.share_fail_reach));
                                }
                            });
                        } else {
                            doTransfer(s, target);
                        }
                    }
                });
            }

            @Override
            public void onP2pFailed(final String reason) {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        sendFailed(reason);
                    }
                });
            }
        });
    }

    private Socket connectLan(DeviceItem d) throws Exception {
        InetAddress addr = InetAddress.getByAddress(d.ip);
        Socket s = new Socket();
        try {
            // 连接前设置收发缓冲，让 TCP 窗口在握手时就按大缓冲协商
            tuneSocket(s);
            s.connect(new InetSocketAddress(addr, d.port), LAN_TIMEOUT_MS);
            s.setSoTimeout(30_000);
            return s;
        } catch (Exception e) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    /** 在后台线程执行协议传输，进度回调到主线程 */
    private void doTransfer(Socket socket, DeviceItem d) {
        boolean ok = false;
        String err = null;
        final long startAt = SystemClock.elapsedRealtime();
        long total = 0;      // 待发送总字节（结束日志用）
        long sentBytes = 0;  // 已发送字节
        int sentFiles = 0;   // 已处理文件数
        try {
            tuneSocket(socket);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            synchronized (files) {
                for (File f : files) total += f.length();
            }
            final long totalBytes = Math.max(1, total);
            byte[] buf = new byte[ioBufferSize(total)];

            // 握手
            out.write("PICSHOW/1\n".getBytes("UTF-8"));
            out.flush();
            if (!readAck(in)) throw new Exception("handshake rejected");

            List<File> sendList;
            synchronized (files) {
                sendList = new ArrayList<>(files);
            }
            for (File f : sendList) {
                sentFiles++;
                final int fileNo = sentFiles;
                final String fname = f.getName();
                byte[] nameBytes = fname.getBytes("UTF-8");
                if (nameBytes.length > 512) throw new Exception("name too long");
                String header = "FILE " + nameBytes.length + " " + f.length() + "\n";
                out.write(header.getBytes("UTF-8"));
                out.write(nameBytes);
                out.flush();
                FileInputStream fin = new FileInputStream(f);
                try {
                    int n;
                    int lastPct = -1;
                    long lastUiAt = 0;
                    while ((n = fin.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        sentBytes += n;
                        final int pct = (int) (sentBytes * 100 / totalBytes);
                        final long sb = sentBytes;
                        long now = SystemClock.elapsedRealtime();
                        // 进度降频：百分比变化 ≥1% 或距上次刷新 ≥100ms 才投递，
                        // 避免每个缓冲块都 post 一次主线程；最终 100% 由
                        // sendSucceeded 兜底刷新，handler 队列 FIFO 保证不回退
                        if (lastPct < 0 || pct - lastPct >= 1 || now - lastUiAt >= 100) {
                            lastPct = pct;
                            lastUiAt = now;
                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    pbSend.setProgress(pct);
                                    tvSendState.setText(getString(R.string.share_sending_fmt,
                                            fileNo, sendList.size(), pct, nameOf(lastTarget)));
                                }
                            });
                        }
                    }
                    out.flush();
                } finally {
                    fin.close();
                }
                if (!readAck(in)) throw new Exception("file rejected: " + fname);
            }
            out.write("BYE\n".getBytes("UTF-8"));
            out.flush();
            readAck(in);
            ok = true;
        } catch (Exception e) {
            err = e.getMessage();
            Log.w(TAG, "transfer failed: " + e);
        } finally {
            long cost = SystemClock.elapsedRealtime() - startAt;
            if (ok) {
                Log.i(TAG, "transfer done: ok=true bytes=" + sentBytes + "/" + total
                        + " files=" + sentFiles + " cost=" + cost + "ms");
            } else {
                Log.w(TAG, "transfer done: ok=false bytes=" + sentBytes + "/" + total
                        + " files=" + sentFiles + " cost=" + cost + "ms err=" + err);
            }
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
        final boolean fOk = ok;
        final String fErr = err;
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (fOk) sendSucceeded();
                else sendFailed(fErr);
            }
        });
    }

    /** 传输 socket 调优：关闭 Nagle、加大收发窗口，提升大文件吞吐 */
    private static void tuneSocket(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
        } catch (Exception ignored) {
        }
        try {
            socket.setSendBufferSize(256 * 1024);
            socket.setReceiveBufferSize(256 * 1024);
        } catch (Exception ignored) {
        }
    }

    /** 传输缓冲按总大小取值：大文件 256KB，小文件维持 64KB 不浪费内存 */
    private static int ioBufferSize(long totalBytes) {
        if (totalBytes >= 4L * 1024 * 1024) return 256 * 1024;
        if (totalBytes >= 256 * 1024) return 128 * 1024;
        return 64 * 1024;
    }

    private boolean readAck(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder(8);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
        }
        return "OK".contentEquals(sb);
    }

    private void sendSucceeded() {
        sending = false;
        com.zuk.picshow.share.P2pHelper.sP2pBusy = false;
        com.zuk.picshow.share.ShareReceiver.sSenderHook = null;
        if (p2p != null) p2p.cancelConnect(); // 清发送会话（90s 兜底超时等），防止成功后再报失败
        // 组不主动拆：分享开关为开时由 FrameService 按 5 分钟保活窗口复用；
        // 纯发送端（分享开关关）同样保留活组与接收端口 5 分钟，供连续发送
        // 秒连；到期或对端离开后由 FrameService 回收
        com.zuk.picshow.share.ShareReceiver.noteTransferEnd(); // 刷新保活窗口
        pbSend.setProgress(100);
        int n;
        synchronized (files) {
            n = files.size();
        }
        tvSendState.setText(getString(R.string.share_done, n,
                lastTarget == null ? "" : nameOf(lastTarget)));
        btnAction.setText(R.string.share_close);
        btnAction.setEnabled(true);
        // 成功即清空选中：避免按钮重新启用后误触重复发送
        selected = null;
        if (adapter != null) adapter.notifyDataSetChanged();
        updateSendButton();
        releaseWifiLock();
    }

    private void sendFailed(String reason) {
        android.util.Log.w("PicShow.ShareAct", "send failed: " + reason);
        com.zuk.picshow.share.P2pHelper.sP2pBusy = false;
        com.zuk.picshow.share.ShareReceiver.sSenderHook = null;
        if (p2p != null) p2p.cancelConnect(); // 清发送会话状态
        // 同样不主动拆组：分享开关为开时按保活窗口保留供重试秒连；
        // 纯发送端（分享开关关）也保留活组与端口，失败重试走活组复用
        com.zuk.picshow.share.ShareReceiver.noteTransferEnd(); // 对齐保活窗口
        sending = false;
        pbSend.setVisibility(View.GONE);
        tvSendState.setText(getString(R.string.share_fail_fmt,
                reason == null ? "" : reason));
        btnAction.setText(R.string.share_retry);
        btnAction.setEnabled(true);
        updateSendButton(); // 保留选中，便于点发送按钮直接重试
        releaseWifiLock();
    }

    private String nameOf(DeviceItem d) {
        return d == null ? "" : (d.name == null ? d.mac : d.name);
    }

    // ---------------- 列表显示名称（仅显示层，不改广播名/匹配/缓存） ----------------

    /**
     * 列表展示用名称：缩短蓝牙名（去 owner 前缀、型号括号后缀、P2P 随机尾巴），
     * 同基础名冲突时追加 MAC 后 4 位。
     * 发送、P2P 按名匹配、P2pGroupStore 缓存仍使用 nameOf(原始名)，不受影响。
     */
    private String displayName(DeviceItem d) {
        String base = cleanDisplayName(nameOf(d));
        if (base.isEmpty()) base = nameOf(d);
        for (DeviceItem o : devices) {
            if (o != d && base.equals(cleanDisplayName(nameOf(o)))) {
                String mac = d.mac == null ? "" : d.mac.replace(":", "");
                if (mac.length() >= 4) {
                    base = base + "(" + mac.substring(mac.length() - 4) + ")";
                }
                break;
            }
        }
        return base;
    }

    private static String cleanDisplayName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        // owner 前缀：`shuai777's ` / `shuai777的 `（要求后跟空白，避免误删中文名里的"的"）
        s = s.replaceFirst("^[^\\s]*(?:'s|的)\\s+", "");
        // P2P 随机尾巴：`_W9El`
        s = s.replaceFirst("_[A-Za-z0-9]{4,8}$", "");
        // 型号规格/序号括号：`(8.8", 3)`、`(8.8",5)`
        while (s.matches(".*\\([^()]*\\)\\s*$")) {
            s = s.replaceFirst("\\s*\\([^()]*\\)\\s*$", "");
        }
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 14) {
            int cut = s.lastIndexOf(' ', 14);
            s = cut >= 8 ? s.substring(0, cut) : s.substring(0, 14) + "…";
        }
        return s;
    }

    private void selectDevice(DeviceItem d) {
        if (sending || d == null) return;
        if (files.isEmpty()) {
            Toast.makeText(this, R.string.share_no_photo, Toast.LENGTH_SHORT).show();
            return;
        }
        selected = d;
        adapter.notifyDataSetChanged();
        updateSendButton();
    }

    private void updateSendButton() {
        if (btnSend == null) return;
        btnSend.setEnabled(selected != null && !sending);
    }

    // ---------------- WiFi Lock ----------------

    private void acquireWifiLock() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                        "picshow:share");
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) {
        }
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
    }

    // ---------------- 设备列表 ----------------

    private class DeviceAdapter extends RecyclerView.Adapter<DeviceHolder> {

        @NonNull
        @Override
        public DeviceHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_share_device, parent, false);
            return new DeviceHolder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull DeviceHolder h, int position) {
            final DeviceItem d = devices.get(position);
            h.tvName.setText(displayName(d));
            String ip = d.ip == null ? "" : (d.ip[0] & 0xFF) + "." + (d.ip[1] & 0xFF)
                    + "." + (d.ip[2] & 0xFF) + "." + (d.ip[3] & 0xFF);
            h.tvInfo.setText(getString(R.string.share_device_info, ip, d.rssi));
            final boolean isSelected = d == selected;
            h.tvTag.setVisibility(isSelected ? View.VISIBLE : View.INVISIBLE);
            h.tvName.setTextColor(isSelected
                    ? ContextCompat.getColor(ShareActivity.this, R.color.brand_primary)
                    : 0xDD333333);
            h.itemView.setSelected(isSelected);
            h.itemView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    // 点设备 = 选中；发送由底部"发送"按钮触发
                    selectDevice(d);
                }
            });
        }

        @Override
        public int getItemCount() {
            return devices.size();
        }
    }

    private static class DeviceHolder extends RecyclerView.ViewHolder {
        TextView tvName, tvInfo, tvTag;

        DeviceHolder(View v) {
            super(v);
            tvName = v.findViewById(R.id.tv_dev_name);
            tvInfo = v.findViewById(R.id.tv_dev_info);
            tvTag = v.findViewById(R.id.tv_dev_tag);
        }
    }
}
