package com.zuk.picshow;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.zuk.picshow.data.PhotoLoader;
import com.zuk.picshow.data.Prefs;
import com.zuk.picshow.data.VideoLoader;
import com.zuk.picshow.engine.FrameService;
import com.zuk.picshow.screen.ScreenController;
import com.zuk.picshow.slideshow.SlideshowView;
import com.zuk.picshow.ui.SettingsActivity;
import com.zuk.picshow.ui.ShareActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import android.widget.Toast;

/**
 * 全屏相册播放页。点按=下一页，双击=停止并灭屏，长按=照片操作菜单（删除/设置）。
 * 服务要求停止时只暂停轮播并隐藏"锁屏可见"属性，页面保留在任务栈中；
 * 下次服务要求播放时通过广播即可恢复，避免后台启动 Activity 被 BAL 拦截。
 */
public class MainActivity extends AppCompatActivity {

    public static final String EXTRA_FROM_SERVICE = FrameService.EXTRA_FROM_SERVICE;

    /** 播放页是否处于前台（服务据此决定 BT 靠近是否拉起播放） */
    public static volatile boolean sForeground = false;

    /**
     * 分享/遥控所需 BLE 与 WiFi 直连权限：遥控广播与分享通告依赖
     * BLUETOOTH_ADVERTISE，P2P 兜底依赖 NEARBY_WIFI_DEVICES(33+) 与
     * 定位权限（所有版本都要，P2P 系统广播由它限定）。播放页启动时自动
     * 申请（B 端设备可能从不打开设置页，必须在主界面兜底申请，否则 BLE
     * 通告发不出去、P2P 组状态广播收不到）
     */
    private final androidx.activity.result.ActivityResultLauncher<String[]> advPermLauncher =
            registerForActivityResult(
                    new androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(),
                    granted -> {
                        android.util.Log.i("PicShow.Main", "ble/p2p permissions: " + granted);
                        // 用户拒绝定位：分享开启时给可操作入口，避免 P2P 广播
                        // 被 BroadcastQueue 静默拒收（建组成功却收不到组状态）
                        if (Prefs.get(this).shareEnabled()
                                && !com.zuk.picshow.share.P2pHelper
                                .hasP2pBroadcastPermission(this)) {
                            showPermGuide();
                        }
                    });

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();

    private SlideshowView slideshow;
    private TextView tvEmpty;
    private View vFakeOff;
    private GestureDetector gestures;
    /** 伪灭屏覆盖层的独立手势：只识别双击恢复 */
    private GestureDetector fakeGestures;
    private BroadcastReceiver stopReceiver;
    private boolean fromService = false;
    private boolean running = false;
    /** 权限已申请过仍缺失时的引导弹窗（每次启动只弹一次，避免反复打扰） */
    private boolean permGuideShown = false;
    /** 当前处于伪灭屏（纯黑覆盖层）状态 */
    private boolean fakeOff = false;
    /** 用户双击"暂停"中（区别于灭屏/遥控停止的硬停止，恢复时续播当前项） */
    private boolean userPaused = false;
    /** 下一次自动翻页的预定时刻（uptimeMillis），暂停时用它算出照片剩余停留时间 */
    private long nextAdvanceAt = 0L;
    /** 暂停瞬间保存的照片页剩余停留时间（恢复时接着走，不立即翻页） */
    private long pausedRemainMs = 0L;
    /** 暂停瞬间是否正在播视频：恢复时据此决定续播视频还是继续照片计时 */
    private boolean prePauseVideoActive = false;

    private final Runnable advancer = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            slideshow.configure(Prefs.get(MainActivity.this));
            slideshow.advance();
            long interval = Prefs.get(MainActivity.this).intervalSec() * 1000L;
            nextAdvanceAt = SystemClock.uptimeMillis() + interval;
            handler.postDelayed(this, interval);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        // 任务被划掉时 FrameService 会 stopSelf 断开分享链路；再次打开应用时
        // 进程可能还活着（App.onCreate 不会重跑），必须在这里重新拉起服务，
        // 否则定时/蓝牙/接收分享会一直处于停止状态。
        try {
            ContextCompat.startForegroundService(this, new Intent(this, FrameService.class));
        } catch (Exception ignored) {
        }

        fromService = getIntent().getBooleanExtra(EXTRA_FROM_SERVICE, false);

        slideshow = findViewById(R.id.slideshow);
        tvEmpty = findViewById(R.id.tv_empty);
        vFakeOff = findViewById(R.id.v_fake_off);
        slideshow.configure(Prefs.get(this));
        // 视频占用/释放音频：视频期间停 BGM，回到照片再按既有设置恢复
        slideshow.setVideoListener(new SlideshowView.VideoStateListener() {
            @Override
            public void onVideoActiveChanged(boolean active) {
                if (active) {
                    FrameService.setVideoActive(true);
                } else if (running) {
                    // 视频→照片切换：按既有设置恢复 BGM
                    FrameService.setVideoActive(false);
                } else {
                    // 遥控/双击停止、灭屏、切后台：只解除抑制，不恢复 BGM
                    FrameService.clearVideoActive();
                }
            }
        });

        // 伪灭屏覆盖层手势：与主手势共用同一个双击开关逻辑（停止 ↔ 恢复）
        fakeGestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                togglePlayPause();
                return true;
            }

            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }
        });
        vFakeOff.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return fakeGestures.onTouchEvent(event);
            }
        });

        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                // 暂停中单击不切条：用户想恢复就双击，单击在这里只会造成"恢复即跳条"
                if (userPaused) return true;
                // 视频页 advance() 只做超时守护，必须走 userNext() 才会切下一条
                slideshow.userNext();
                restartLoop();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                // 双击：停止/继续 开关（伪灭屏或平板上由状态判断，不再无条件停止）
                togglePlayPause();
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                showPhotoActions(e.getX(), e.getY());
            }

            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }
        });
        slideshow.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return gestures.onTouchEvent(event);
            }
        });

        stopReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (FrameService.ACTION_START_PLAYER.equals(action)) {
                    // 用户双击暂停的会话：续播完全由页面自己负责（resumeUserPlayback
                    // 已把画面接上），服务这次 START 广播一律忽略——否则它会再
                    // restartLoop()，advancer 提前跑一次 advance()，表现为"恢复即跳下一条"
                    if (userPaused) return;
                    exitFakeOff();
                    lockableUi(true);
                    if (!running) {
                        restartLoop(); // 本地已恢复（running=true）时不要再提前翻页
                    }
                } else if (FrameService.ACTION_STOP_PLAYER.equals(action)) {
                    // 服务要求停止：暂停轮播、交还锁屏，但不 finish，
                    // 保留页面以便下次免 BAL 直接恢复。
                    // 注意：不能用 exitFakeOff()——用户双击暂停后仍可能处于伪灭屏，
                    // 若在此撤掉覆盖层，覆盖层就收不到"双击恢复"。
                    fromService = false;
                    lockableUi(false);
                    if (!userPaused) pauseLoop(); // 用户暂停的画面要保留，不能被硬停止回收
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(FrameService.ACTION_STOP_PLAYER);
        f.addAction(FrameService.ACTION_START_PLAYER);
        ContextCompat.registerReceiver(this, stopReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED);

        // 分享收到照片：插入优先播放队列（先播收到的，播完回到原列表）
        com.zuk.picshow.share.ShareReceiver.sReceivedListener =
                new com.zuk.picshow.share.ShareReceiver.ReceivedListener() {
                    @Override
                    public void onReceived(java.util.List<String> paths) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                // 播放页可见但轮播被服务暂停（如会话结束后的
                                // 冻结画面）：先恢复轮播，收到的照片才能逐页
                                // 播完并继续原列表。用户双击暂停的画面不受影响
                                if (sForeground && !running && !userPaused) restartLoop();
                                slideshow.enqueuePriorityPhotos(paths);
                            }
                        });
                    }
                };
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && intent.getBooleanExtra(EXTRA_FROM_SERVICE, false)) {
            fromService = true;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        sForeground = true;
        ensureAdvPerm();
        slideshow.configure(Prefs.get(this));
        // 用户暂停期间回到前台不要重复 setTurnScreenOn/setShowWhenLocked：
        // 会让窗口 relayout，部分 ROM 上连带一次 onPause，刚续播的播放器被释放
        if (!userPaused) lockableUi(true);
        keepScreenOn(true);
        cacheLaunchPi();
        loadPhotosAsync();
        if (userPaused) resumeUserPlayback(); // 服务唤醒/页面回到前台：续播暂停的当前项
        else restartLoop();
        hideHintLater();
        // 前台手动播放也驱动音乐跟随（状态机 want 只覆盖自动唤醒源）
        FrameService.notifyPlayerUiActive(true);
        // 播放页回到前台：立即恢复分享通告广播（只在播放页可见时发）
        FrameService.pokeAdvertisingSync();
    }

    @Override
    protected void onPause() {
        sForeground = false;
        FrameService.notifyPlayerUiActive(false);
        // 播放页离开前台（设置页覆盖/切后台/灭屏）：立即停分享通告广播，
        // 避免与设置页内的扫描冲突
        FrameService.pokeAdvertisingSync();
        boolean wasFakeOff = fakeOff;
        exitFakeOff(); // 系统真灭屏/切后台时移除黑覆盖，避免唤醒后残留
        if (userPaused) {
            // 用户双击暂停后页面被短暂暂停（部分 ROM 上 setTurnScreenOn/window relayout
            // 会引起一次 pause/resume）：画面与播放器必须保留，回到前台还能续播。
            // 只有伪灭屏黑覆盖层本身不在了，才需要按"未暂停"的普通流程处理。
            android.util.Log.i("PicShow.Main", "onPause during userPaused (fakeOff="
                    + wasFakeOff + "), keep paused frame");
        } else {
            // 切后台/灭屏：立刻释放视频播放器与音频焦点，不留后台播放（不做续播）
            pauseLoop();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        sForeground = false;
        running = false;
        handler.removeCallbacks(advancer);
        // 页面销毁时伪灭屏覆盖层必然已不存在：清掉上报标记，避免进程存活
        // （服务未死）时广播门永远卡在关闭态
        FrameService.setPseudoOff(false);
        try {
            unregisterReceiver(stopReceiver);
        } catch (Exception ignored) {
        }
        com.zuk.picshow.share.ShareReceiver.sReceivedListener = null;
        if (slideshow != null) slideshow.stop(); // 释放视频播放器与音频焦点
        super.onDestroy();
    }

    private void restartLoop() {
        handler.removeCallbacks(advancer);
        running = true;
        userPaused = false;
        pausedRemainMs = 0L;
        prePauseVideoActive = false;
        nextAdvanceAt = SystemClock.uptimeMillis() + 300L;
        handler.postDelayed(advancer, 300);
    }

    /** 硬停止（遥控停止/灭屏/切后台/会话结束）：释放播放器与音频焦点，不做"续播" */
    private void pauseLoop() {
        running = false;
        userPaused = false;
        pausedRemainMs = 0L;
        prePauseVideoActive = false;
        nextAdvanceAt = 0L;
        handler.removeCallbacks(advancer);
        if (slideshow != null) slideshow.stopVideo();
    }

    /**
     * 双击屏幕：运行中 → 暂停；已暂停 → 从暂停位置继续；
     * 伪灭屏（设置项）→ 撤掉黑覆盖层，并把该设置一并关掉，
     * 否则再次双击又会立刻黑屏（用户直觉上就是"恢复"）。
     */
    private void togglePlayPause() {
        if (userPaused) {
            resumeUserPlayback();
        } else if (fakeOff) {
            if (Prefs.get(this).fakeScreenOff()) {
                Prefs.get(this).setFakeScreenOff(false);
            }
            exitFakeOff();
            lockableUi(true);
            restartLoop();
        } else if (running) {
            pauseForUser();
        } else {
            resumeUserPlayback();
        }
    }

    /**
     * 双击暂停：画面定格（视频保留播放器与最后一帧，不释放 SurfaceView），
     * 停 BGM、让出音频焦点；只有显式开启"伪灭屏"设置时才加黑覆盖层（此时画面不可见）。
     */
    private void pauseForUser() {
        long now = SystemClock.uptimeMillis();
        pausedRemainMs = nextAdvanceAt > 0 ? Math.max(0L, nextAdvanceAt - now) : 0L;
        // 以"播放器是否还在"为准，而不是只看 videoActive：prepare 期间双击也能续播
        prePauseVideoActive = slideshow != null
                && (slideshow.isVideoActive() || slideshow.currentVideoPath() != null);
        running = false;
        userPaused = true;
        nextAdvanceAt = 0L;
        handler.removeCallbacks(advancer);
        if (slideshow != null) slideshow.suspendVideo();
        android.util.Log.i("PicShow.Main", "pauseForUser: video=" + prePauseVideoActive
                + " remainMs=" + pausedRemainMs + " keepOn=" + (slideshow != null && slideshow.keepScreenOn()));
        // 暂停画面要用户看得见：继续保持常亮，避免系统超时在暂停/恢复瞬间灭屏
        if (!Prefs.get(this).fakeScreenOff()) keepScreenOn(true);
        Intent i = new Intent(this, FrameService.class);
        i.setAction(FrameService.ACTION_USER_PAUSE);
        try {
            startService(i);
        } catch (Exception ignored) {
        }
        if (Prefs.get(this).fakeScreenOff()) enterFakeOff();
        Toast.makeText(this, R.string.play_paused, Toast.LENGTH_SHORT).show();
    }

    /**
     * 统一守屏：Window flags 与 View 级 setKeepScreenOn 双保险。
     * View 级由 ViewRootImpl 直接上报 setKeepScreenOn，不依赖窗口 relayout，
     * 在部分 ROM 上比 FLAG_KEEP_SCREEN_ON 更可靠（暂停/恢复后常被系统漏掉）。
     */
    private void keepScreenOn(boolean on) {
        if (slideshow != null) slideshow.setKeepScreenOn(on);
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /**
     * 双击恢复：撤掉伪灭屏、恢复守屏，从暂停位置续播当前视频；
     * 照片页则按保存的剩余停留时间继续当前这张，不立即翻页。
     */
    private void resumeUserPlayback() {
        boolean hadFakeOff = fakeOff;
        if (hadFakeOff) exitFakeOff(); // 只有确实在伪灭屏才动窗口属性
        // 守屏必须无条件补回：暂停/伪灭屏/系统窗口变化任一路径清掉后，
        // 若这里不重新加上，恢复播放约 1~2 秒后就会按系统屏幕超时灭屏
        keepScreenOn(true);
        // 只在真正退出伪灭屏时才改 showWhenLocked/turnScreenOn：
        // 对已在前台的窗口重复 setTurnScreenOn(true) 会触发一次窗口 relayout，
        // 部分 ROM 上会连带一次 onPause，把刚续播的播放器释放掉
        if (hadFakeOff) lockableUi(true);
        running = true;
        userPaused = false;
        handler.removeCallbacks(advancer);
        // 暂停前播的是视频，且播放器仍在 → 续播这一条（advancer 只做超时看门狗，
        // 播完由 OnCompletion 推进）；否则照片继续走完剩余停留时间
        boolean videoResumed = prePauseVideoActive && slideshow != null
                && slideshow.resumePlayback();
        prePauseVideoActive = false;
        android.util.Log.i("PicShow.Main", "resumeUserPlayback: videoResumed=" + videoResumed
                + " remainMs=" + pausedRemainMs);
        long delay;
        if (videoResumed) {
            // 视频续播后 advancer 只做看门狗；首次 tick 给足时间让 start() 真正生效，
            // 避免刚恢复就被当成"超时/未在播放"推进
            delay = 3000L;
        } else if (pausedRemainMs > 0) {
            delay = pausedRemainMs;
        } else {
            delay = 300L;
        }
        pausedRemainMs = 0L;
        nextAdvanceAt = SystemClock.uptimeMillis() + delay;
        handler.postDelayed(advancer, delay);
        Intent i = new Intent(this, FrameService.class);
        i.setAction(FrameService.ACTION_USER_WAKE);
        try {
            startService(i);
        } catch (Exception ignored) {
        }
        Toast.makeText(this, R.string.play_resumed, Toast.LENGTH_SHORT).show();
    }

    /** Android 12+ 需要运行时授权 BLE 广播/WiFi 直连；分享开启时缺权必须补申请或引导 */
    private void ensureAdvPerm() {
        if (Build.VERSION.SDK_INT < 31) return;
        boolean share = Prefs.get(this).shareEnabled();
        java.util.List<String> need = new java.util.ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_ADVERTISE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.BLUETOOTH_ADVERTISE);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this,
                    android.Manifest.permission.NEARBY_WIFI_DEVICES)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                need.add(android.Manifest.permission.NEARBY_WIFI_DEVICES);
            }
        }
        // 定位权限与 SDK 无关：P2P 四类系统广播仍由它限定（33+ 授予"附近设备"
        // 也不会自动包含定位）。分享开关常开、用户又不进设置页时，这里是唯一
        // 的申请入口——缺权时 PEERS_CHANGED / CONNECTION_STATE_CHANGE 会被
        // BroadcastQueue 静默 SKIPPED，表现为"建组成功但两端收不到组状态"
        if (share && !com.zuk.picshow.share.P2pHelper.hasP2pBroadcastPermission(this)) {
            need.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (need.isEmpty()) return;
        if (Prefs.get(this).advPermAsked()) {
            // 已经申请过一次仍缺失：系统不会再弹申请框，只能引导去应用详情页
            if (share && !com.zuk.picshow.share.P2pHelper.hasP2pBroadcastPermission(this)) {
                showPermGuide();
            }
            return;
        }
        Prefs.get(this).setAdvPermAsked(true);
        advPermLauncher.launch(need.toArray(new String[0]));
    }

    /**
     * P2P 广播权限（位置信息）缺失引导：授权流程只保证"申请过"，用户连续
     * 拒绝后系统不再弹框——此时必须给出可操作入口（应用详情页），否则界面
     * 只会表现为"WiFi 直连莫名其妙连不上"。每次启动只弹一次。
     */
    private void showPermGuide() {
        if (permGuideShown || isFinishing()) return;
        permGuideShown = true;
        android.util.Log.w("PicShow.Main",
                "p2p broadcast permission missing, guide to app settings");
        new AlertDialog.Builder(this)
                .setTitle(R.string.share_need_location_perm)
                .setMessage(R.string.share_need_location_perm_desc)
                .setPositiveButton(R.string.photo_action_settings, (d, w) -> {
                    try {
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * 在前台时缓存一个允许后台启动的自启动 PendingIntent，
     * 供服务在本页面被系统杀死后从后台合法拉起（BAL 豁免）。
     */
    private void cacheLaunchPi() {
        try {
            Intent piIntent = new Intent(this, MainActivity.class);
            piIntent.putExtra(EXTRA_FROM_SERVICE, true);
            android.app.ActivityOptions opts = null;
            if (Build.VERSION.SDK_INT >= 34) {
                // setPendingIntentBackgroundActivityStartMode 为 Android 14 (API 34) 新增，
                // 低版本调用会抛 NoSuchMethodError，必须加版本守卫
                opts = android.app.ActivityOptions.makeBasic();
                opts.setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            }
            PendingIntent pi = PendingIntent.getActivity(this, 2001, piIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE,
                    opts == null ? null : opts.toBundle());
            ScreenController.setPlayerLaunchPi(pi);
        } catch (Exception ignored) {
        }
    }

    // ---------------- 伪灭屏（双击停止后的纯黑覆盖层） ----------------

    /**
     * 进入伪灭屏：纯黑覆盖 + 最低亮度，暂停轮播；
     * 移除保活标志后系统屏幕超时会自然真灭屏，期间双击可恢复播放。
     */
    private void enterFakeOff() {
        fakeOff = true;
        // 伪灭屏等同灭屏：上报服务关闭本机 BLE 广播（offload 扫描照常运行）
        FrameService.setPseudoOff(true);
        // 注意：这里不能 pauseLoop()——暂停已由 pauseForUser() 以"保留画面"的方式完成，
        // 若在此硬停会释放 VideoView/SurfaceView，恢复时只能从下一条重新起播
        lockableUi(false);
        vFakeOff.setVisibility(View.VISIBLE);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0f; // 最低亮度，配合纯黑覆盖近乎关屏
        getWindow().setAttributes(lp);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /** 退出伪灭屏：恢复亮度与保活标志，隐藏覆盖层 */
    private void exitFakeOff() {
        if (!fakeOff) return;
        fakeOff = false;
        // 退出伪灭屏：恢复广播门（真实灭屏由屏幕广播/服务 tick 复核）
        FrameService.setPseudoOff(false);
        vFakeOff.setVisibility(View.GONE);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /**
     * 控制"锁屏时显示 / 亮屏"属性：暂停期间关闭，避免遮挡系统锁屏
     */
    private void lockableUi(boolean allow) {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(allow);
            setTurnScreenOn(allow);
        } else {
            int flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;
            if (allow) {
                getWindow().addFlags(flags);
            } else {
                getWindow().clearFlags(flags);
            }
        }
    }

    private void loadPhotosAsync() {
        final String dir = Prefs.get(this).photoDir();
        loader.execute(new Runnable() {
            @Override
            public void run() {
                final List<String> photos = PhotoLoader.listPhotos(dir);
                final List<String> videos = VideoLoader.listVideos(dir);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        slideshow.setMedia(photos == null ? new ArrayList<String>() : photos,
                                videos == null ? new ArrayList<String>() : videos);
                        tvEmpty.setVisibility(slideshow.hasPhotos() ? View.GONE : View.VISIBLE);
                    }
                });
            }
        });
    }

    private void hideHintLater() {
        final TextView hint = findViewById(R.id.tv_hint);
        hint.setAlpha(0.6f);
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                hint.animate().alpha(0f).setDuration(800).start();
            }
        }, 5000);
    }

    // ---------------- 长按：当前照片操作菜单 ----------------

    /** 长按照片弹出操作面板：删除这张照片 / 打开设置 */
    private void showPhotoActions(float x, float y) {
        String path = slideshow.photoAt(x, y);
        if (path == null) path = slideshow.currentFirstPath();
        if (path == null) {
            // 没有正在显示的照片，长按保留"进设置"的原有语义
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }
        final String target = path;
        View content = getLayoutInflater().inflate(R.layout.dialog_photo_actions, null);
        TextView tvName = content.findViewById(R.id.tv_photo_name);
        tvName.setText(new java.io.File(target).getName());
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        dialog.setContentView(content);
        content.findViewById(R.id.act_share).setOnClickListener(v -> {
            dialog.dismiss();
            Intent i = new Intent(MainActivity.this, ShareActivity.class);
            ArrayList<String> paths = new ArrayList<>();
            paths.add(target);
            i.putStringArrayListExtra(ShareActivity.EXTRA_PATHS, paths);
            startActivity(i);
        });
        content.findViewById(R.id.act_delete).setOnClickListener(v -> {
            dialog.dismiss();
            confirmDelete(target);
        });
        content.findViewById(R.id.act_settings).setOnClickListener(v -> {
            dialog.dismiss();
            startActivity(new Intent(MainActivity.this, SettingsActivity.class));
        });
        dialog.show();
    }

    private void confirmDelete(final String path) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.delete_photo_title)
                .setMessage(R.string.delete_photo_msg)
                .setPositiveButton(R.string.delete, (d, w) -> deletePhoto(path))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** 删除照片：移入相册目录下的 .picshow_trash 回收站（可在文件管理器恢复） */
    private void deletePhoto(final String path) {
        loader.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = moveToTrash(path);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        Toast.makeText(MainActivity.this,
                                ok ? R.string.photo_deleted : R.string.photo_delete_failed,
                                Toast.LENGTH_SHORT).show();
                        slideshow.removePhoto(path);
                        tvEmpty.setVisibility(slideshow.hasPhotos() ? View.GONE : View.VISIBLE);
                        loadPhotosAsync(); // 与磁盘状态对齐
                    }
                });
            }
        });
    }

    private static boolean moveToTrash(String path) {
        try {
            java.io.File f = new java.io.File(path);
            if (!f.exists()) return true;
            java.io.File parent = f.getParentFile();
            if (parent == null) return false;
            java.io.File trash = new java.io.File(parent, ".picshow_trash");
            if (!trash.isDirectory() && !trash.mkdirs()) return false;
            java.io.File dst = new java.io.File(trash, f.getName());
            if (dst.exists()) {
                String name = f.getName();
                int dot = name.lastIndexOf('.');
                String base = dot > 0 ? name.substring(0, dot) : name;
                String ext = dot > 0 ? name.substring(dot) : "";
                dst = new java.io.File(trash,
                        base + "_" + System.currentTimeMillis() + ext);
            }
            return f.renameTo(dst);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    private void hideSystemUi() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }
}
