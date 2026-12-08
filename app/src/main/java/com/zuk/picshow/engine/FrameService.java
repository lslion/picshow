package com.zuk.picshow.engine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import com.zuk.picshow.MainActivity;
import com.zuk.picshow.R;
import com.zuk.picshow.data.Prefs;
import com.zuk.picshow.screen.ScreenController;
import com.zuk.picshow.share.P2pHelper;
import com.zuk.picshow.share.ShareReceiver;

/**
 * 常驻状态机：每 15 秒评估一次期望状态。
 * 优先级：双击停止冷却 > 定时时间段（强制播放） > 遥控播放 > 停止并灭屏。
 * 每次亮屏开启一个播放会话，时长受"单次播放时长"设置限制，到期自动停止灭屏。
 */
public class FrameService extends Service {

    private static final String TAG = "PicShow.Frame";

    public static final String ACTION_STOP_PLAYER = "com.zuk.picshow.STOP_PLAYER";
    public static final String ACTION_START_PLAYER = "com.zuk.picshow.START_PLAYER";
    /** 播放页双击屏幕暂停：停 BGM 与播放会话，但不灭屏（画面由播放页保留） */
    public static final String ACTION_USER_PAUSE = "com.zuk.picshow.USER_PAUSE";
    /** 暂停后双击屏幕要求续播（从暂停位置继续当前项） */
    public static final String ACTION_USER_WAKE = "com.zuk.picshow.USER_WAKE";
    public static final String EXTRA_FROM_SERVICE = "from_service";
    public static final String CHANNEL_ID = "frame_service";
    private static final int NOTIF_ID = 1001;
    private static final long TICK_MS = 15000;
    /**
     * 双击恢复后"页面在前台继续播"的许可窗口：只用于让状态机不把 playing 复位，
     * 不构成自动亮屏权。页面转后台/用户锁屏后由 manualOffAt 免打扰压制。
     */
    private static final long FOREGROUND_RESUME_MS = 120_000L;
    /** 灭屏瞬间正在组网：最多保留 5 秒广播收尾，到期无条件停 */
    private static final long SCREEN_OFF_GROUP_GRACE_MS = 5_000L;

    // ---- 设置页"广播状态"档位：反映真实注册/门控状态，而不是用户意图 ----
    public static final int ADV_UI_IDLE = 0;
    public static final int ADV_UI_STARTING = 1;
    public static final int ADV_UI_ACTIVE = 2;
    public static final int ADV_UI_STOPPING = 3;
    public static final int ADV_UI_BLOCKED_SCREEN = 4;
    public static final int ADV_UI_BLOCKED_SHARE = 5;
    public static final int ADV_UI_FAILED = 6;

    private static volatile boolean playing = false;
    /** 服务实例（供播放页静态通知音乐跟随；onCreate 置位 / onDestroy 清除） */
    private static FrameService sInstance;

    /**
     * 播放页前台手动播放时驱动音乐跟随（MainActivity onResume/onPause 调用）。
     * 状态机 want 只覆盖定时/蓝牙/遥控等自动唤醒源，用户手动打开相册时
     * want=false，音乐若只挂靠会话就会漏播——这里补充前台播放驱动。
     * 播放页离开前台（进设置页/切后台/灭屏）**必须**停 BGM：
     * 应用不在播放页时继续出声是明显的体验缺陷。
     */
    public static void notifyPlayerUiActive(final boolean active) {
        sPlayerUiActive = active;
        final FrameService s = sInstance;
        if (s == null) return;
        s.handler.post(new Runnable() {
            @Override
            public void run() {
                if (s.music == null) return;
                if (active) {
                    if (!sVideoActive) s.music.start(); // 视频占用音频时不重启 BGM
                } else {
                    s.music.stop();
                }
            }
        });
    }

    /** 播放页是否在前台（手动打开相册时 BGM 由它驱动，与定时/遥控会话无关） */
    private static volatile boolean sPlayerUiActive = false;

    // ---- 视频播放期间让位 BGM ----
    /** 播放页正在播视频：true 时服务侧不重启背景音乐 */
    private static volatile boolean sVideoActive = false;

    /**
     * 播放页上报视频播放状态（SlideshowView → MainActivity 调用）。
     * true：立即停 BGM 并抑制服务 tick 重启；false：仅在会话仍在播放时恢复。
     */
    public static void setVideoActive(final boolean active) {
        sVideoActive = active;
        final FrameService s = sInstance;
        if (s == null) return;
        s.handler.post(new Runnable() {
            @Override
            public void run() {
                if (s.music == null) return;
                if (active) {
                    s.music.stop();
                } else if (sPlayerUiActive && MainActivity.sForeground) {
                    s.music.start(); // 只在播放页前台时才恢复；视频→照片切换调用
                }
            }
        });
    }

    /**
     * 静默清除"视频占用"标记：遥控停止/灭屏/退出等场景视频已停，
     * 但此时不应恢复 BGM（页面本来就不在播放），只解除抑制，
     * 避免下次前台播放时 BGM 永远起不来。
     */
    public static void clearVideoActive() {
        sVideoActive = false;
    }

    // ---- 手动灭屏免打扰相关时间戳（elapsedRealtime） ----
    /** 应用自身发起 lockScreen 的时间（用于区分手动灭屏） */
    private volatile long selfLockAt = 0L;
    /**
     * 应用自身发起的灭屏尚未被 ACTION_SCREEN_OFF 消费。
     * 只认"配对一次"：lockScreen() 之前置位，收到那次灭屏广播后立即清除。
     * 不能用"selfLockAt 后 5 秒内"这种时间窗——用户若恰在这期间自己按电源键，
     * 手动灭屏会被误判成应用灭屏，免打扰整个失效（实测灭屏后 13 秒被自动点亮）。
     */
    private volatile boolean selfLockPending = false;
    /** 应用自身发起 wakeUp 的时间（仅日志用，不再作为手动灭屏的排除依据） */
    private volatile long selfWakeAt = 0L;
    /** 检测到手动灭屏的时间，0=无免打扰期 */
    private volatile long manualOffAt = 0L;

    // ---- 播放会话 / 遥控 / 双击停止 状态 ----
    /** 本次播放会话开始时间，0=无会话 */
    private volatile long sessionStartAt = 0L;
    /** 会话因时长到期而结束：直到手动亮屏/新遥控指令才解除 */
    private volatile boolean sessionEnded = false;
    /** 最近一次收到"遥控播放"指令后进入的会话标志 */
    /** 遥控播放会话标志：CMD_PLAY 一次性指令触发（无心跳），由
     *  单次播放时长 / CMD_STOP / 双击停止 / 灭屏收敛 */
    private volatile boolean remotePlaySession = false;
    /** 双击停止冷却：直到下次亮屏才解除，期间抑制一切自动播放 */
    private volatile boolean stopCooldown = false;
    /** 用户双击"暂停"中：画面由播放页保留，服务不做锁屏（真灭屏会连暂停画面一起关掉） */
    private volatile boolean userPauseActive = false;
    /** 手动唤醒（伪灭屏双击恢复）的强制播放截止时间，0=无 */
    private volatile long manualWakeUntil = 0L;

    // ---- 定时播放：只管开始/结束两个边界，中间不干预 ----
    /**
     * 定时播放会话标志：进入某个时间段的开始边界时置位，到结束边界或
     * 用户手动灭屏/遥控停止/双击停止时清除。
     * 不用"当前是否落在时间段内"做判定——那样每个 tick 都会强制 want=true，
     * 用户在时间段内按电源键灭屏或按遥控停止后，15 秒内又被定时拉起来播放。
     */
    private volatile boolean scheduleSession = false;
    /** 上次判定时刻所处的"时间段内"状态（用于检测进入/退出边界） */
    private boolean lastScheduleInWindow = false;
    /** 本轮 evaluate 是否由"定时开始边界"触发（供 apply 决定是否豁免手动灭屏） */
    private boolean scheduleStartRound = false;

    /** 服务当前是否驱动播放（供设置页展示状态） */
    public static boolean isServicePlaying() {
        return playing;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BTManager bt;
    private MusicPlayer music;
    private BleAdvController adv;
    private P2pHelper p2p;
    /** 上次分享通告链路状态（日志用，状态变化时打点） */
    private int lastShareSig = -1;
    /** 照片分享开关上次状态（变化时打点，诊断接收端静默问题） */
    private boolean lastShareEnabled = false;
    private long lastShareTelemetryAt;
    /** 正在广播"停止"状态等待收尾（先广播 stop 指令数秒再停止广播） */
    private boolean advStopPending = false;
    /** 伪灭屏（MainActivity 纯黑覆盖层）上报：与真灭屏等效，灭屏期间不广播 */
    private static volatile boolean pseudoOff = false;
    /** 屏幕复核代次：屏幕变化后的延时复核只认最后一代，过期回调丢弃 */
    private long screenGen = 0;
    /** 灭屏组网宽限：0=未使用，>0=到期时间，<0=本轮灭屏已用过（不再给） */
    private long screenOffGraceUntil = 0L;
    /** onTaskRemoved 已同步拆组：onDestroy 不再重复拆（避免二次 removeGroup 误伤） */
    private boolean p2pReleasedByTaskRemoved = false;
    /** BLE 扫描统一注册中心（常态只有遥控接收一种需求） */
    private BleScanHub scanHub;
    /** 广播/扫描固定分时调度器（实验，默认关闭） */
    private AdvSlotScheduler slot;
    /** 广播启动连续失败次数（步骤 4 降级用） */
    private int advFailStreak = 0;
    /** 广播静默丢失重试已用次数（每次新启动清零） */
    private int advSilentRetries = 0;
    /** 已注册设置监听（onDestroy 注销） */
    private SharedPreferences.OnSharedPreferenceChangeListener prefListener;
    /** 分时扫描窗口代次：相位切换后在途的"延时开窗"回调按代次丢弃 */
    private long scanWindowGen = 0;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // 屏幕门兜底复核：ACTION_SCREEN_ON/OFF 可能延迟或丢失，Doze 下
            // Handler 也会被推迟，每个 tick 以 isInteractive() 重新校准一次。
            // 只影响本机 BLE 广播，不动遥控接收扫描
            applyScreenGate(false);
            evaluate();
            updateSlot(Prefs.get(FrameService.this));
            handler.postDelayed(this, TICK_MS);
        }
    };

    private final Runnable advStopDone = new Runnable() {
        @Override
        public void run() {
            advStopPending = false;
            if (adv != null) adv.stop();
        }
    };

    /** 点击"停止播放"后无条件补发 CMD_STOP 的标记（SettingsActivity 置位，
     *  syncAdvertising 消费；广播 5 秒由 advStopDone 收尾） */
    public static volatile boolean sStopBroadcastPending = false;

    /** 播放指令广播会话（开始播放一次性事件；时长由设置决定） */
    private boolean playBroadcastPending = false;
    private long playBroadcastUntil = 0L;
    /** 点击"开始播放"后无条件补发 CMD_PLAY 的标记（SettingsActivity 置位） */
    public static volatile boolean sPlayBroadcastPending = false;

    /** 播放页前台切换：立即收敛广播门控（分享通告只在播放页可见时发） */
    public static void pokeAdvertisingSync() {
        final FrameService s = sInstance;
        if (s == null) return;
        s.handler.post(new Runnable() {
            @Override
            public void run() {
                s.updateSlot(Prefs.get(s));
                s.syncAdvertising(Prefs.get(s));
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        music = new MusicPlayer(this);
        adv = new BleAdvController(this);
        p2p = new P2pHelper(this);
        // 本机 P2P 名晚于分享广播启动时（冷启动常见），名字一就绪立即重播
        // 通告：旧逻辑要等下一个 15 秒 tick 才带上名字，这期间发送端扫描到
        // p2pName=null 的目标，持久组快路径与按名匹配都会失效
        P2pHelper.sOnSelfNameReady = new Runnable() {
            @Override
            public void run() {
                syncAdvertising(Prefs.get(FrameService.this));
            }
        };
        // 照片分享接收服务（内部自判开关，幂等）
        ShareReceiver.start(this);
        bt = new BTManager(this, new BTManager.Callback() {
            @Override
            public void onRemoteCommand(boolean play) {
                handleRemoteCommand(play);
            }
        });
        // BLE 扫描统一注册：常态只有遥控接收一种需求
        scanHub = new BleScanHub(this);
        scanHub.setListener(new BleScanHub.Listener() {
            @Override
            public void onBleScanResult(ScanResult result) {
                if (bt != null) bt.handleBleScanResult(result);
            }
        });
        bt.setScanHub(scanHub);
        bt.start(); // 服务存活期间允许遥控接收（是否扫描由设置开关决定）
        // 扫描窗口统计接入分时调度器（分钟级汇总遥测）
        scanHub.setScanStats(new BleScanHub.ScanStats() {
            @Override
            public void onScanWindowEnd(long firstMs, int reports) {
                if (slot != null) slot.noteScanResult(firstMs, reports);
            }
        });
        // 广播/扫描固定分时调度（灰度关闭时行为等价旧版）
        slot = new AdvSlotScheduler(handler, slotHost);
        // 设置开关变化立即生效：不等下一个 15 秒 tick，广播/扫描门与需求并集
        // 在同一轮收敛（tick 仍保留兜底复核）
        prefListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
            @Override
            public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                handler.removeCallbacks(tick);
                handler.post(tick);
                // 定时时间段被修改：立即重挂边界闹钟，否则要等旧边界触发才更新
                if ("schedules".equals(key)) {
                    ScheduleAlarmReceiver.scheduleNext(FrameService.this);
                }
                // 只有 BLE 相关的 key 才重算扫描并集/清降级；其余设置走 tick 兜底
                if (isBlePref(key)) {
                    if (bt != null) bt.refreshScanDemand();
                    if (scanHub != null) scanHub.resetDegrade();
                }
            }
        };
        Prefs.get(this).raw().registerOnSharedPreferenceChangeListener(prefListener);
        // 监控手动开关屏：手动灭屏 → 进入免打扰期；手动开屏 → 立即恢复控制
        IntentFilter sf = new IntentFilter();
        sf.addAction(Intent.ACTION_SCREEN_ON);
        sf.addAction(Intent.ACTION_SCREEN_OFF);
        ContextCompat.registerReceiver(this, screenReceiver, sf, ContextCompat.RECEIVER_EXPORTED);
        // 蓝牙开关变化：打开/关闭立即收敛扫描需求与广播，不等 15 秒 tick
        IntentFilter bf = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        ContextCompat.registerReceiver(this, btStateReceiver, bf, ContextCompat.RECEIVER_EXPORTED);
        startForegroundCompat();
        // 定时播放边界闹钟：doze 下 tick 会被冻结，靠闹钟在开始/结束时刻唤醒
        ScheduleAlarmReceiver.scheduleNext(this);
        handler.post(tick);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        startForegroundCompat();
        if (intent != null && ACTION_USER_PAUSE.equals(intent.getAction())) {
            userPause();
            return START_STICKY;
        }
        if (intent != null && ACTION_USER_WAKE.equals(intent.getAction())) {
            resumePlayback();
            return START_STICKY;
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务划掉应用：START_STICKY 服务默认继续存活，这是唯一
        // 可靠的应用内收尾回调。先同步拆掉 P2P 组，再 stopSelf——否则服务
        // 存活期间下一轮 tick 仍会维护分享链路，B 端也会继续轮询/重连，
        // 从用户视角看就是"应用杀掉了 P2P 还连着"。
        // am force-stop / 低内存强杀不会回调任何方法，属于无法覆盖的边界，
        // 只能靠下次启动清理（见 P2pHelper.releaseOnTaskRemoved 注释）。
        android.util.Log.i(TAG, "task removed, release p2p and stop service");
        p2pReleasedByTaskRemoved = true;
        if (p2p != null) p2p.releaseOnTaskRemoved();
        handler.removeCallbacksAndMessages(null);
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        handler.removeCallbacksAndMessages(null);
        if (prefListener != null) {
            Prefs.get(this).raw().unregisterOnSharedPreferenceChangeListener(prefListener);
            prefListener = null;
        }
        if (slot != null) slot.dispose();
        if (scanHub != null) scanHub.shutdown();
        try {
            unregisterReceiver(screenReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(btStateReceiver);
        } catch (Exception ignored) {
        }
        if (bt != null) bt.stop();
        if (music != null) music.stop();
        if (adv != null) adv.stop();
        if (p2p != null) {
            // 任务被划掉时已在 onTaskRemoved 同步拆组，这里不再重复请求
            if (!p2pReleasedByTaskRemoved) p2p.destroyGroup(true);
            p2p.close();
        }
        ShareReceiver.stop();
        // 页面若未走 onDestroy，静态会话标志会残留：下次服务重启后
        // syncShare 会一直按"发送中"跳过发现，必须在这里兜底清掉
        com.zuk.picshow.share.P2pHelper.sP2pBusy = false;
        com.zuk.picshow.share.ShareReceiver.sSenderHook = null;
        com.zuk.picshow.share.P2pHelper.sOnSelfNameReady = null;
        playing = false;
        manualOffAt = 0L;
        selfLockPending = false;
        stopCooldown = false;
        manualWakeUntil = 0L;
        sessionEnded = false;
        remotePlaySession = false;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * 定时播放只在两个边界上起作用：进入时间段的开始时刻起播一次，
     * 到结束时刻停止。时间段**中间**不做任何干预——用户手动按电源键灭屏、
     * 遥控停止、双击停止之后，定时不会在每个 tick 里把设备重新点亮。
     *
     * 返回 true 表示"本轮是由开始边界触发的起播"，调用方可据此跳过
     * 手动灭屏免打扰的拦截（用户设置的时间点应当起播）。
     */
    private boolean updateScheduleSession(Prefs p) {
        boolean inWindow = p.anyScheduleActiveNow();
        boolean entered = inWindow && !lastScheduleInWindow;
        lastScheduleInWindow = inWindow;
        if (!inWindow) {
            // 结束边界（或时间段被删除/关闭）：收敛定时会话
            if (scheduleSession) {
                scheduleSession = false;
                // 定时结束必须照常灭屏：userPauseActive 是双击暂停的"定格"标志，
                // 残留为 true 会让 apply(false) 提前返回、跳过锁屏，导致
                // 播放停止了但屏幕一直亮着
                userPauseActive = false;
                android.util.Log.i(TAG, "schedule window ended -> stop scheduled playback");
            }
            return false;
        }
        if (!entered) return false; // 时间段中间：不做任何干预
        // 进入开始边界：允许起播一次（用户在时间段内改配置不会重新触发，
        // 否则中途灭屏后改个时间又会被拉起来）
        scheduleSession = true;
        android.util.Log.i(TAG, "schedule window started -> play once");
        return true;
    }

    /** 状态评估与决策核心 */
    private void evaluate() {
        Prefs p = Prefs.get(this);
        long now = SystemClock.elapsedRealtime();
        boolean scheduleStart = updateScheduleSession(p);
        scheduleStartRound = scheduleStart;
        boolean want;

        // 扫描需求兜底复核：蓝牙开关/权限变化最迟 15 秒内收敛
        if (bt != null) bt.refreshScanDemand();

        // 双击停止冷却：用户刚要求停止，抑制一切自动播放，直到下次亮屏。
        // 但定时开始边界优先级最高：到点即使处于冷却也必须起播，否则用户
        // 在开始时间点前后双击停止过，整段定时会被跳过（冷却依赖亮屏解除，
        // 而屏幕正灭着就永远等不到）。
        // 注意：仍要同步 BLE 通告——停止/伪灭屏状态下本机也必须持续广播
        // "可接收分享"，否则其他设备永远搜索不到本机
        if (stopCooldown && !scheduleStart) {
            android.util.Log.i("PicShow.Frame", "evaluate: stopCooldown, stay stopped");
            apply(false);
            syncAdvertising(p);
            return;
        }

        if (scheduleStart) {
            // 定时开始边界：只在本轮强制起播（解除冷却/会话到期）
            stopCooldown = false;
            sessionEnded = false;
            want = true;
        } else if (scheduleSession) {
            // 定时会话进行中：保持播放，但中途被手动灭屏/遥控停止/双击停止
            // 打断后不再自动恢复（这些操作会清掉 scheduleSession）
            want = true;
        } else {
            // 接近感应已删除：唯一的自动唤醒源是"遥控播放"指令——
            // CMD_PLAY 为一次性事件（无心跳），触发后进入会话，由
            // 单次播放时长 / CMD_STOP / 双击停止收敛
            want = remotePlaySession;
            // 单次播放时长：到期后强制停止（定时播放不受限制）
            if (want && !sessionEnded && sessionStartAt != 0L) {
                long durMin = p.playDurationMin();
                if (now - sessionStartAt >= durMin * 60_000L) {
                    sessionEnded = true;
                    // 播放时长到期同样必须照常灭屏：清掉双击暂停的定格标志，
                    // 否则 apply(false) 会提前返回跳过锁屏，屏幕一直亮着
                    userPauseActive = false;
                    android.util.Log.i("PicShow.Frame",
                            "play session expired: " + durMin + "min");
                }
            }
            if (sessionEnded) want = false;
        }

        // 手动灭屏免打扰：用户手动按电源键灭屏后的一段时间内，任何来源都不再
        // 自动点亮屏幕（定时开始边界这一轮除外：用户设定的时间点应当起播）。
        // 注意：时间段中间不豁免——用户中途主动灭屏后，定时不再把他拉起来。
        // 关键：这里必须先于 manualWakeUntil 判定，否则双击恢复遗留的唤醒权
        // （最长 2 分钟）会在用户按电源键后继续把屏幕点亮——实测灭屏 13 秒后
        // 被 picshow:wake 唤醒。
        boolean exempt = false;
        if (!scheduleStart && manualOffAt != 0L && p.manualOffPauseEnabled()) {
            long exemptMs = p.manualOffExemptHours() * 3600_000L;
            if (SystemClock.elapsedRealtime() - manualOffAt < exemptMs) {
                exempt = true;
            } else {
                manualOffAt = 0L; // 免打扰期已过，恢复正常控制
            }
        }

        // 手动唤醒（伪灭屏双击恢复）：优先级高于冷却/遥控保护，
        // 但**不得覆盖手动灭屏免打扰**——用户按了电源键就是明确要走开，
        // 不能被之前双击恢复遗留的唤醒权自动点亮播视频。
        if (manualWakeUntil != 0L) {
            if (now >= manualWakeUntil) {
                manualWakeUntil = 0L;
                sessionEnded = true;
            } else if (!exempt) {
                want = true;
            }
        }
        if (exempt) want = false;

        android.util.Log.i("PicShow.Frame", "evaluate: v=" + com.zuk.picshow.BuildConfig.VERSION_NAME
                + " share=" + p.shareEnabled()
                + " scheduleStart=" + scheduleStart
                + " scheduleSession=" + scheduleSession
                + " remoteReceive=" + p.remoteReceiveEnabled()
                + " remotePlay=" + remotePlaySession
                + " sessionEnded=" + sessionEnded
                + " exempt=" + exempt
                + " want=" + want);
        apply(want);
        syncAdvertising(p);
    }

    private void apply(boolean want) {
        // 定时开始边界：允许越过手动灭屏免打扰起播一次；时间段中间不豁免
        boolean scheduleStart = scheduleStartRound;
        android.util.Log.i("PicShow.Frame", "apply: want=" + want + " playing=" + playing
                + " scheduleStart=" + scheduleStart
                + " screenOn=" + ScreenController.isScreenOn(this));
        if (want) {
            // 首次进入播放，或"应该播放但屏幕却是灭的"（Doze 熄屏、
            // 状态机冷启动等）——重新唤醒并确保播放页在前台
            if (!playing || !ScreenController.isScreenOn(this)) {
                // 手动灭屏免打扰期内绝不主动亮屏（定时开始边界那一轮除外：
                // 这是用户设定的时间点，应当起播）。
                // 这里是最后一道闸：无论 want 从哪条路径算出来，只要用户手动
                // 灭屏且处于免打扰期，就绝不 acquire 亮屏 WakeLock。
                if (!scheduleStart && !ScreenController.isScreenOn(this)
                        && manualOffAt != 0L && Prefs.get(this).manualOffPauseEnabled()) {
                    android.util.Log.i("PicShow.Frame",
                            "skip wakeUp: manual screen-off exempt window");
                    return;
                }
                selfWakeAt = SystemClock.elapsedRealtime();
                sessionStartAt = selfWakeAt; // 新会话计时
                sessionEnded = false;
                ScreenController.wakeUp(this);
                // 播放页若仍存活（未 finish，只是暂停），广播即可让它恢复播放，不触发 BAL 限制
                Intent start = new Intent(ACTION_START_PLAYER).setPackage(getPackageName());
                sendBroadcast(start);
                // 页面已在前台（用户双击恢复）：绝不能 launchPlayer——singleTask 会重走
                // 一遍页面启动流程，VideoView 被重建，续播变成"从头/取下一条"
                if (!MainActivity.sForeground) {
                    // 播放页已被杀死时，用缓存的 PendingIntent / startActivity 兜底拉起
                    ScreenController.launchPlayer(this, true);
                }
            }
            playing = true;
            // BGM 只在播放页真正可见时播：播放页在设置页覆盖/退到后台/被遮挡时
            // 不能因为会话 want=true 就在后台放音乐
            if (music != null && !sVideoActive && MainActivity.sForeground) music.start();
        } else if (playing) {
            playing = false;
            sessionStartAt = 0L;
            if (music != null) music.stop();
            // 通知播放页暂停（不 finish，保留在任务栈中以便下次免 BAL 恢复）
            Intent i = new Intent(ACTION_STOP_PLAYER).setPackage(getPackageName());
            sendBroadcast(i);
            // 用户双击暂停中：不锁屏（否则真灭屏会把暂停画面一起关掉，
            // 用户看到的就是"双击后整屏黑"）
            if (userPauseActive) return;
            // 稍等播放页暂停后锁屏灭屏
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    // 600ms 内用户可能已双击恢复：执行前复核，避免把刚续播的画面锁掉
                    if (playing || userPauseActive || manualWakeUntil != 0L) {
                        Log.i(TAG, "skip lockScreen: resumed during delay");
                        return;
                    }
                    selfLockAt = SystemClock.elapsedRealtime();
                    selfLockPending = true;
                    ScreenController.lockScreen(FrameService.this);
                }
            }, 600);
        }
    }

    // ---------------- BLE 遥控指令（来自其他相框设备） ----------------

    /** 最近一次 CMD_STOP 处理时间（去抖：A 端 5 秒停止窗口内会到达多包，只执行一次） */
    private long lastRemoteStopAt = 0L;

    /** 在蓝牙线程被回调，切到主线程处理 */
    private void handleRemoteCommand(final boolean play) {
        long now = SystemClock.elapsedRealtime();
        if (play) {
            // 一次性指令：触发遥控播放会话（无心跳），重复包在播放中
            // 时由下方早退合并
            remotePlaySession = true;
            // 已在正常播放中时仅收敛标志，避免每包广播都重启评估
            if (playing && !sessionEnded && !stopCooldown && manualOffAt == 0L) return;
            stopCooldown = false;
            sessionEnded = false;
        } else {
            // CMD_STOP = 无条件停止显示并灭屏：不只服务会话——传输完照片
            // 后播放页可能处于"会话已结束、画面冻结"状态（实测点停止无
            // 响应），前台手动播放同样要停
            remotePlaySession = false;
            // 遥控停止同样结束定时会话：时间段中间不再自动恢复播放
            scheduleSession = false;
            if (now - lastRemoteStopAt < 2000L) return; // 多包停止广播去抖
            lastRemoteStopAt = now;
            userPauseActive = false; // 遥控停止是明确的"灭屏"指令，覆盖用户暂停态
            stopCooldown = true;
            manualWakeUntil = 0L;
            playing = false;
            sessionStartAt = 0L;
            sessionEnded = false;
            if (music != null) music.stop();
            Intent i = new Intent(ACTION_STOP_PLAYER).setPackage(getPackageName());
            sendBroadcast(i);
            // 与服务停止路径一致：给播放页 600ms 暂停时间再灭屏
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    selfLockAt = SystemClock.elapsedRealtime();
                    selfLockPending = true;
                    ScreenController.lockScreen(FrameService.this);
                }
            }, 600);
            handler.removeCallbacks(tick);
            handler.post(tick);
            return;
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    // ---------------- 双击暂停 / 双击续播 ----------------

    /**
     * 播放页双击屏幕暂停：结束播放会话、停 BGM，但**不灭屏、不锁屏、不广播停止**。
     * 画面由播放页保留（视频定格在最后一帧），恢复时从暂停位置续播。
     */
    private void userPause() {
        stopCooldown = true;
        userPauseActive = true;
        remotePlaySession = false;
        // 双击暂停同样结束定时会话：时间段中间不再自动恢复播放
        scheduleSession = false;
        manualWakeUntil = 0L;
        playing = false;
        sessionStartAt = 0L;
        if (music != null) music.stop();
        Log.i(TAG, "user pause (double tap)");
        handler.removeCallbacks(tick);
        handler.post(tick); // 复核状态：want=false 且 playing=false → 不锁屏、不广播
    }

    /**
     * 双击续播：清除冷却并恢复会话计时。
     * 页面通常就在前台（用户刚双击过），续播由播放页自己完成（从暂停位置继续），
     * 服务侧**不能**再走 apply(true) 的"唤醒 + 拉起页面 + 广播 START"那条路：
     * 那条路会重新启动 MainActivity，VideoView 被重建，表现为"恢复=跳到下一条"。
     */
    private void resumePlayback() {
        stopCooldown = false;
        userPauseActive = false;
        sessionEnded = false;
        remotePlaySession = false;
        manualOffAt = 0L;
        if (MainActivity.sForeground) {
            // 页面在前台：页面自己已续播，这里只需让状态机承认"应当播放"。
            // 必须设置 manualWakeUntil，否则下一个 tick 会算出 want=false 而
            // playing=true，走 apply 的停止分支并 600ms 后 lockNow()——
            // 表现就是"双击恢复后屏幕立刻黑掉"。
            // 时长只给一个短窗口：这是"页面在前台继续播"的许可，不是自动亮屏权。
            // 给整个单次播放时长会导致用户之后锁屏/退到后台时它仍强制 want=true，
            // 服务自己 wakeUp() 点亮屏幕播视频。
            playing = true;
            sessionStartAt = SystemClock.elapsedRealtime();
            manualWakeUntil = sessionStartAt + FOREGROUND_RESUME_MS;
            android.util.Log.i(TAG, "user wake (double tap) -> page in foreground, resumed in place"
                    + ", wakeForMs=" + FOREGROUND_RESUME_MS);
            if (music != null && !sVideoActive && MainActivity.sForeground) music.start();
            handler.removeCallbacks(tick);
            handler.post(tick);
            return;
        }
        // 页面不在前台（已被系统回收等）：才需要唤醒并拉起
        manualWakeUntil = SystemClock.elapsedRealtime()
                + Prefs.get(this).playDurationMin() * 60_000L;
        android.util.Log.i("PicShow.Frame", "user wake (double tap) -> resume playback");
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    // ---------------- A 端 BLE 遥控 / 分享通告广播 ----------------

    /** 同步照片分享接收能力（接收服务 + P2P 建组），每次 tick 调用 */
    private void syncShare(Prefs p) {
        boolean on = p.shareEnabled();
        if (on != lastShareEnabled) {
            lastShareEnabled = on;
            Log.i(TAG, "share sync: enabled=" + on);
        }
        // 每 60 秒强制打一条分享状态（含 discovery 遥测），避免稳态盲区
        long now = SystemClock.elapsedRealtime();
        if (on && now - lastShareTelemetryAt > 60_000L) {
            lastShareTelemetryAt = now;
            boolean p2pPermOk = com.zuk.picshow.share.P2pHelper.hasP2pPermission(this);
            Log.i(TAG, "share status: receiver=" + ShareReceiver.isReady()
                    + " discovering=" + (p2p != null && p2p.isDiscovering())
                    + " p2pPermOk=" + p2pPermOk
                    + " p2pName=" + (p2p != null ? p2p.selfName() : null)
                    // 组状态遥测：对端杀进程后用于区分"活链路/空组/无组"
                    + " group=" + (P2pHelper.sGroupFormed
                            ? (P2pHelper.sGroupOwner ? "go" : "client") : "none")
                    + " clients=" + P2pHelper.sGroupClientCount);
        }
        if (on) {
            ShareReceiver.start(this);          // 幂等
            if (p2p != null) {
                // 接收端不预建自主 GO 组：空挂的自主 GO 无法被发送端 discovery
                // 发现（P2P 通病）。保持无组 + 可发现状态，发送端按名匹配后
                // 发起 connect，本机作为被动方在协商中成为 GO，client 直连本机。
                // 本机正作为发送端连接对端时（sP2pBusy）也不做任何 P2P 动作。
                if (!com.zuk.picshow.share.P2pHelper.sP2pBusy) {
                    p2p.keepDiscoverable(true);
                    // 活组保活窗口（最后一次传输/建组后 5 分钟）到期自动
                    // 解散，回到可发现状态，空闲功耗归零
                    p2p.releaseIdleGroup(P2pHelper.LIVE_GROUP_KEEP_MS);
                }
            }
        } else {
            // 会话进行中不得拆组，也不得停接收端口：
            //  - sP2pBusy 覆盖 startSend → 成功/失败/超时全程，含"组刚建立、
            //    READY 尚未到达"的窗口；
            //  - isTransferring 覆盖"关闭分享开关瞬间仍在接收"的收尾。
            // 否则纯发送端（分享开关关、本机为 GO）会被 tick 拆掉刚建的组，
            // 并停掉对端 READY 要连入的端口（本次超时失败的根因）。
            boolean sessionActive = slotHost.isBusy();
            if (sessionActive) {
                ShareReceiver.start(this); // 幂等：会话期间保持/恢复监听
            } else if (p2p != null
                    && p2p.releaseIdleGroup(P2pHelper.LIVE_GROUP_KEEP_MS)) {
                // 纯发送端也保留 5 分钟活组：只留组不够，必须同时保持接收
                // 端口，对端 READY 轮询才能连入（无发送钩子时走 IDLE 挂起，
                // 下一次 startSend 由 takePendingReadySocket() 复用）；
                // 窗口到期后本分支返回 false，下一 tick 拆组并停端口。
                ShareReceiver.start(this);
            } else {
                // 无活组或窗口已到期：恢复原有回收行为（拆组 + 停端口）
                if (p2p != null) p2p.destroyGroup();
                ShareReceiver.stop();
            }
        }
    }

    /**
     * 使本机的 BLE 广播与设置一致（每次 tick 同步）。
     * 广播内容 = 遥控状态位 + 可选的分享通告（ip/port），
     * 扫描响应携带本机 P2P 设备名供发送端按名匹配。
     * IP 等信息变化时 BleAdvController 会自动重广播。
     */
    private void syncAdvertising(Prefs p) {
        if (adv == null) return;
        syncShare(p);
        // 分享通告只在播放页前台（MainActivity 可见）时生效：打开设置页
        // 等其它页面时 MainActivity 已 onPause，广播自动停止避免与页内
        // 扫描冲突；退出设置回到播放页即恢复
        boolean share = p.shareEnabled() && ShareReceiver.isReady()
                && MainActivity.sForeground;
        byte[] ip = share ? ShareReceiver.lanIpBytes() : null;
        int port = share ? ShareReceiver.port() : 0;
        String p2pName = share && p2p != null ? p2p.selfName() : null;
        // IP/端口未就绪时先不发通告（下个 tick 重试）。
        // P2P 名未就绪不阻塞通告：先带 ip/port 发出（LAN 路径可用，
        // BLE 列表可见），名字就绪后 payload 变化自动升级重广播
        if (share && (ip == null || port == 0)) share = false;

        // 分享通告链路状态变化时打点（诊断"搜不到设备"类问题）：
        // bit0=开关开 bit1=接收服务就绪 bit2=拿到本机 IP
        // bit3=BLE 广播启动 bit4=P2P 设备名就绪
        int sig = (p.shareEnabled() ? 1 : 0)
                | (ShareReceiver.isReady() ? 2 : 0)
                | (ShareReceiver.lanIpBytes() != null ? 4 : 0)
                | (share && adv.isAdvertising() ? 8 : 0)
                | (p2pName != null ? 16 : 0);
        if (sig != lastShareSig) {
            lastShareSig = sig;
            android.util.Log.i("PicShow.Frame", "share announce state: enabled="
                    + p.shareEnabled() + " receiverReady=" + ShareReceiver.isReady()
                    + " ipOk=" + (ShareReceiver.lanIpBytes() != null)
                    + " p2pNameOk=" + (p2pName != null)
                    + " advertising=" + (share && adv.isAdvertising()));
        }

        // 播放指令广播会话：点击"开始播放"无条件补发 CMD_PLAY（时长由
        // 设置决定，默认 5 秒，最长 30 秒）——一次性事件，不驱动持续
        // 广播/心跳；到达可靠性由几何保证（窗口 > B 扫描周期空窗）
        if (sPlayBroadcastPending) {
            sPlayBroadcastPending = false;
            playBroadcastPending = true;
            playBroadcastUntil = SystemClock.elapsedRealtime()
                    + Prefs.get(this).remoteAdvDurationSec() * 1000L;
            handler.removeCallbacks(advStopDone);
        }
        // 停止指令广播会话：点击"停止播放"（stopRemotePlay）无条件补发
        // CMD_STOP 5 秒，不依赖点击时刻广播是否在跑——Slot 扫描相位里
        // isAdvertising() 为 false，旧逻辑把指令直接丢掉（实测 B 端三次
        // 点停止零响应）。期间关闭扫描槽，把射频完整留给这 5 秒窗口
        if (sStopBroadcastPending) {
            sStopBroadcastPending = false;
            advStopPending = true;
            playBroadcastPending = false; // 停止优先：取消未完成的播放广播
            handler.removeCallbacks(advStopDone);
            handler.postDelayed(advStopDone, 5000);
        }
        if (advStopPending) {
            if (scanHub != null) scanHub.setSlotOpen(false);
            noteAdvStart(adv.start(BleAdvController.CMD_STOP, false, null, 0, null));
            return;
        }
        if (playBroadcastPending) {
            if (SystemClock.elapsedRealtime() >= playBroadcastUntil) {
                playBroadcastPending = false;
                adv.stop();
            } else {
                if (scanHub != null) scanHub.setSlotOpen(false);
                noteAdvStart(adv.start(BleAdvController.CMD_PLAY, share, ip, port, p2pName));
                return;
            }
        }
        if (share) {
            // 仅分享通告（遥控位保持"停止"）：不干扰其他相框的遥控解析
            handler.removeCallbacks(advStopDone);
            advStopPending = false;
            noteAdvStart(adv.start(BleAdvController.CMD_STOP, true, ip, port, p2pName));
        } else if (adv.isAdvertising() && adv.isShareAnnounce()) {
            // 之前在发纯分享通告、现在条件不再成立：直接停止
            handler.removeCallbacks(advStopDone);
            advStopPending = false;
            adv.stop();
        }
    }

    /**
     * 设置页"广播状态"快照：优先看真实注册位与门控位，用户意图只用于区分
     * "已停止"与"播放指令已发送完毕"。设置页每秒轮询一次。
     */
    public static int advUiState() {
        FrameService s = sInstance;
        boolean stopTail = sStopBroadcastPending || (s != null && s.advStopPending);
        if (stopTail) return ADV_UI_STOPPING;
        if (!BleAdvController.screenAllowed) return ADV_UI_BLOCKED_SCREEN;
        if (BleAdvController.paused) return ADV_UI_BLOCKED_SHARE;
        if (s != null && s.slot != null && s.slot.isAdvUnhealthy()) return ADV_UI_FAILED;
        if (BleAdvController.isRegistered()) return ADV_UI_ACTIVE;
        if (BleAdvController.isStarting()) return ADV_UI_STARTING;
        // 指令窗口已排队但还没开始注册（等待 tick/相位收敛）
        if (sPlayBroadcastPending || (s != null && s.playBroadcastPending)) {
            return ADV_UI_STARTING;
        }
        return ADV_UI_IDLE;
    }

    // ---------------- 屏幕门控（只停本机 BLE 广播） ----------------

    /** 伪灭屏上报（MainActivity 进入/退出纯黑覆盖层时调用），与真灭屏等效 */
    public static void setPseudoOff(boolean off) {
        if (pseudoOff == off) return;
        pseudoOff = off;
        FrameService s = sInstance;
        if (s != null) {
            s.handler.post(new Runnable() {
                @Override
                public void run() {
                    s.onScreenStateChanged();
                }
            });
        }
    }

    /**
     * 屏幕状态变化（真灭屏/亮屏广播、伪灭屏切换）：
     * ACTION_* 只作触发时机，状态以 PowerManager.isInteractive() 为准立即收敛；
     * 300ms / 1.5s 再复核两次（屏幕广播可能延迟丢失、Doze 会推迟 Handler）。
     */
    private void onScreenStateChanged() {
        screenGen++;
        final long gen = screenGen;
        screenOffGraceUntil = 0L; // 新的一次屏幕变化，组网宽限重新判定
        applyScreenGate(true);
        scheduleScreenRecheck(gen, 300);
        scheduleScreenRecheck(gen, 1500);
    }

    private void scheduleScreenRecheck(final long gen, long delayMs) {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen != screenGen) return; // 期间又有新的屏幕变化：过期回调直接丢弃
                applyScreenGate(true);
            }
        }, delayMs);
    }

    /** 灭屏瞬间是否正在组网（P2P 会话已开始但组尚未建立） */
    private boolean isP2pForming() {
        return P2pHelper.sP2pBusy && !P2pHelper.sGroupFormed;
    }

    /**
     * 应用统一屏幕门：isInteractive() 与伪灭屏标记做逻辑或。
     * 门控只作用于本机 BLE 广播（BleAdvController.screenAllowed）；
     * BLE 遥控接收扫描灭屏期间必须照常运行，
     * 因此这里绝不动 bt.start()/bt.stop()，也不拆 P2P 组/挂起 socket。
     */
    private void applyScreenGate(boolean fromScreenEvent) {
        boolean interactive = ScreenController.isScreenOn(this);
        boolean allowed = interactive && !pseudoOff;
        long now = SystemClock.elapsedRealtime();

        if (allowed) {
            screenOffGraceUntil = 0L; // 亮屏即结束组网宽限
        } else {
            if (screenOffGraceUntil == 0L && BleAdvController.screenAllowed && isP2pForming()) {
                // 灭屏瞬间正在组网：先保留广播最多 5 秒收尾，到期无条件停
                screenOffGraceUntil = now + SCREEN_OFF_GROUP_GRACE_MS;
                final long gen = screenGen;
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != screenGen) return; // 过期回调丢弃
                        screenOffGraceUntil = -1L;    // 本轮灭屏宽限已用完，不再重新计时
                        applyScreenGate(true);
                    }
                }, SCREEN_OFF_GROUP_GRACE_MS);
                android.util.Log.i(TAG, "screen gate: p2p forming, defer adv stop "
                        + SCREEN_OFF_GROUP_GRACE_MS + "ms");
            }
            if (screenOffGraceUntil > 0L) {
                if (now < screenOffGraceUntil) {
                    allowed = true; // 宽限期内保持广播
                } else {
                    screenOffGraceUntil = -1L;
                }
            }
        }

        boolean changed = BleAdvController.screenAllowed != allowed;
        if (changed) {
            BleAdvController.setScreenAllowed(allowed);
            android.util.Log.i(TAG, "screen gate: interactive=" + interactive
                    + " pseudoOff=" + pseudoOff + " -> adv=" + allowed);
            if (allowed) {
                android.util.Log.i(TAG, "advertising resumed: screen on");
            } else {
                // 灭屏清掉"停止指令 5 秒尾巴"：灭屏后不再起新一轮广播
                handler.removeCallbacks(advStopDone);
                advStopPending = false;
                playBroadcastPending = false;
                sPlayBroadcastPending = false;
                sStopBroadcastPending = false;
                android.util.Log.i(TAG, "advertising suppressed: screen off");
                // 灭屏且无活组：取消发现预热；有活组保留，不拆组、不动挂起 socket
                if (p2p != null && !P2pHelper.sGroupFormed) p2p.cancelPrewarm();
            }
        }
        if (changed || fromScreenEvent) {
            // 灭屏常驻扫描切 LOW_POWER（支持时叠加批量上报），亮屏恢复 BALANCED：
            // 灭屏后扫描不停，BALANCED 的约 50% 占空比是待机功耗主要来源
            if (scanHub != null) scanHub.setScreenOn(interactive);
            // P3 灭屏：立即挂起分时调度（广播由屏幕门全停、扫描按设置门继续），
            // 不等下一个 15 秒 tick
            updateSlot(Prefs.get(this));
            // 立即收敛广播：灭屏立即停、亮屏 ≤1s 恢复，不等 15 秒 tick
            syncAdvertising(Prefs.get(this));
        }
    }

    // ---------------- 广播失败统计 / 分时调度（步骤 3、4） ----------------

    /** 广播启动结果统计：连续失败达 3 次跳过广播相位，改为持续扫描 */
    private void noteAdvStart(boolean ok) {
        // 门控主动拒绝（灭屏/分享页/扫描窗口）不算广播失败
        if (!BleAdvController.screenAllowed
                || !BleAdvController.advSlotAllowed
                || BleAdvController.paused) {
            return;
        }
        advSilentRetries = 0;
        if (ok) {
            if (advFailStreak > 0) {
                advFailStreak = 0;
                if (slot != null) slot.setAdvUnhealthy(false);
            }
            // 静默丢失检测：注册"成功"但 2s 内 sAdvActive 仍为 false
            handler.removeCallbacks(advSilentCheck);
            handler.postDelayed(advSilentCheck, 2000);
        } else {
            advFailStreak++;
            Log.w(TAG, "adv start failed: consecutive=" + advFailStreak);
            if (advFailStreak >= 3 && slot != null) slot.setAdvUnhealthy(true);
        }
    }

    /** 广播静默丢失：forceStop 重来一次，仍失败则计入降级 */
    private final Runnable advSilentCheck = new Runnable() {
        @Override
        public void run() {
            if (adv == null || !adv.isAdvertising() || BleAdvController.sAdvActive) return;
            if (advSilentRetries >= 1) {
                advFailStreak++;
                Log.w(TAG, "adv silent loss: retry failed, consecutive=" + advFailStreak);
                if (advFailStreak >= 3 && slot != null) slot.setAdvUnhealthy(true);
                return;
            }
            advSilentRetries++;
            Log.w(TAG, "adv silent loss: forceStop and retry once");
            adv.stop(); // 注册未完成时走 pendingStop + forceStop 补刀
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    syncAdvertising(Prefs.get(FrameService.this));
                }
            }, 600);
        }
    };

    /** 分时调度 Host：只切"允许位"，具体广播/扫描仍由 syncAdvertising/BleScanHub 收敛 */
    private final AdvSlotScheduler.Host slotHost = new AdvSlotScheduler.Host() {
        @Override
        public void onPhaseEnd(boolean advPhase, String cause) {
            scanWindowGen++; // 作废在途的开窗/跳过回调
            if (advPhase) {
                // 广播相位结束：先停广播，留 250ms 保护间隔再开扫描窗口
                BleAdvController.setAdvSlotAllowed(false);
            } else if (scanHub != null) {
                // 扫描相位结束：先停扫描，留 250ms 保护间隔再起广播
                scanHub.setSlotOpen(false);
            }
        }

        @Override
        public void onAdvPhase(String cause) {
            scanWindowGen++;
            if (scanHub != null) scanHub.setSlotOpen(false);
            BleAdvController.setAdvSlotAllowed(true);
            syncAdvertising(Prefs.get(FrameService.this));
            // 广播不可用（无权限/适配器关/内容未就绪/启动失败）：跳过本窗口进入扫描，
            // 不做 3.5 秒空转。延后一拍执行，避免与 enterAdv 的计时器赋值交错
            final long g = scanWindowGen;
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (g != scanWindowGen) return; // 相位已变化，过期丢弃
                    if (adv != null && !adv.isAdvertising() && slot != null) {
                        slot.skipToScan("adv unavailable");
                    }
                }
            });
        }

        @Override
        public void onScanPhase(String cause) {
            scanWindowGen++;
            final long g = scanWindowGen;
            // 双保险：确保扫描相位内广播门关闭（广播通常已在相位结束时停止）
            BleAdvController.setAdvSlotAllowed(false);
            // 串行：等广播注册真正回收后再开扫描窗口
            openScanWindow(g, 0);
        }

        @Override
        public void onSuspended(String cause) {
            scanWindowGen++;
            final long g = scanWindowGen;
            boolean wasScanning = scanHub != null && scanHub.isScanning();
            // 挂起 = 扫描回常驻形态：立即解武装静默看门狗，避免 2s 无设备被误回收
            if (scanHub != null) scanHub.setSlotSuspended(true);
            // 串行切换：先回收当前相位活动（扫描），留给系统回收注册位
            if (scanHub != null) scanHub.setSlotOpen(false);
            final Runnable resume = new Runnable() {
                @Override
                public void run() {
                    if (g != scanWindowGen) return; // 期间状态又变了，过期丢弃
                    BleAdvController.setAdvSlotAllowed(true);
                    syncAdvertising(Prefs.get(FrameService.this));
                    if (scanHub == null) return;
                    final Runnable open = new Runnable() {
                        @Override
                        public void run() {
                            if (g != scanWindowGen) return;
                            // 分享页前台时全应用扫描交给分享页独占
                            scanHub.setSlotOpen(!com.zuk.picshow.ui.ShareActivity.sUiSharing);
                        }
                    };
                    // 广播刚注册：再等一拍让注册落地，避免与扫描同刻抢注册位
                    if (adv != null && adv.isAdvertising()) {
                        handler.postDelayed(open, 250);
                    } else {
                        open.run();
                    }
                }
            };
            // 扫描刚被停止：留 250ms 保护间隔再起广播
            if (wasScanning) {
                handler.postDelayed(resume, 250);
            } else {
                resume.run();
            }
        }

        @Override
        public boolean isBusy() {
            return P2pHelper.sP2pBusy || ShareReceiver.isTransferring();
        }
    };

    /** 等广播注册回收后再打开扫描窗口（最多重试 ~1.6s） */
    private void openScanWindow(final long g, int attempt) {
        if (g != scanWindowGen) return; // 相位已切换，过期回调丢弃
        if (adv != null && adv.isAdvBusy() && attempt < 8) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    openScanWindow(g, attempt + 1);
                }
            }, 200);
            return;
        }
        if (scanHub != null) scanHub.setSlotOpen(true);
        // 开窗成功后再同步广播门控（避免提前抢注册位）
        syncAdvertising(Prefs.get(FrameService.this));
    }

    /** 与 BLE 广播/扫描门控相关的设置 key（变化时需立即重算需求、清降级） */
    private static boolean isBlePref(String key) {
        if (key == null) return false;
        switch (key) {
            case "share_enabled":
            case "remote_advertising":
            case "remote_receive_enabled":
            case "adv_slot_enabled":
                return true;
            default:
                return false;
        }
    }

    /** 灰度开关 + P0/P1/P3 条件收敛（tick 与状态变化时调用，兜底） */
    private void updateSlot(Prefs p) {
        if (slot == null) return;
        // 常态广播模式：灰度关闭时保持旧版 LOW_LATENCY；开启后按评审用 BALANCED
        BleAdvController.setAdvBalanced(p.advSlotEnabled());
        boolean wasRunning = slot.isRunning();
        // 关闭灰度：先让调度器失能（清空定时器与相位），再恢复常态广播/扫描
        slot.setEnabled(p.advSlotEnabled());
        if (scanHub != null) scanHub.setScheduled(p.advSlotEnabled());
        if (!p.advSlotEnabled()) {
            // 分时调度关闭 = 扫描永远处于常驻形态，必须告知 ScanHub 不要用
            // slotOpen 当必要条件，否则灭屏后的 converge 会被 needScan 挡住，
            // 扫描再也起不来（灭屏遥控彻底失效）
            if (scanHub != null) scanHub.setSlotSuspended(true);
            // 运行中被关闭时 onSuspended 已负责串行恢复（含 250ms 保护间隔），
            // 此处不能再抢先开扫描窗口，否则会与刚起的广播抢注册位
            if (!wasRunning && scanHub != null) {
                scanHub.setSlotOpen(!com.zuk.picshow.ui.ShareActivity.sUiSharing);
            }
            return;
        }
        // 广播侧可用性（与 syncAdvertising 的载荷就绪判断保持一致）
        // 分享广播需求与 syncAdvertising 同口径：只在播放页前台时成立；
        // 停止广播会话期间也视为广播需求（Slot 为 5 秒窗口让路）
        boolean shareReady = p.shareEnabled() && ShareReceiver.isReady()
                && ShareReceiver.lanIpBytes() != null && ShareReceiver.port() != 0
                && MainActivity.sForeground;
        boolean advOk = (shareReady || p.remoteAdvertising()
                || advStopPending || sStopBroadcastPending
                || playBroadcastPending || sPlayBroadcastPending)
                && BleAdvController.screenAllowed
                && !com.zuk.picshow.ui.ShareActivity.sUiSharing
                && !BleAdvController.paused
                && !slot.isAdvUnhealthy();
        // 扫描侧需求：只剩遥控接收一种（开关/权限/蓝牙可用性已在 BTManager 计算）
        boolean scanOk = scanHub != null && scanHub.hasDemand();
        if (advOk && scanOk) {
            slot.update(true, "state");
            // 调度器在跑 = 分时窗口态，允许 2s 静默看门狗
            if (scanHub != null) scanHub.setSlotSuspended(false);
            return;
        }
        // 任一侧不可用就不安排时隙：缺广播→扫描连续；缺扫描→广播连续；都缺→全停挂起
        slot.update(false, advOk ? "scan idle" : (scanOk ? "adv unavailable" : "both idle"));
        // 与实际形态联动：调度器已挂起/未运行 → 扫描是常驻形态，不武装静默看门狗
        if (scanHub != null) scanHub.setSlotSuspended(!slot.isRunning());
    }

    /** 分享页打开/退出：P0 抢占立即挂起调度器并独占扫描（不等 tick） */
    public static void setSharePageActive(boolean active) {
        final FrameService s = sInstance;
        if (s == null) return;
        s.handler.post(new Runnable() {
            @Override
            public void run() {
                if (s.slot != null && active) s.slot.suspend("share page");
                if (s.scanHub != null) s.scanHub.setSlotOpen(!active);
                if (!active) s.updateSlot(Prefs.get(s));
            }
        });
    }

    /** 区分手动灭屏与应用自身灭屏：手动灭屏进入免打扰期，手动开屏立即恢复 */
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            long now = SystemClock.elapsedRealtime();
            if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_SCREEN_ON.equals(action)) {
                // 屏幕门立即生效（动作只作时机，状态以 isInteractive 复核）
                onScreenStateChanged();
            }
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                // 应用自身发起的那一次灭屏（只配对一次，消费后立即清除）。
                // 注意：不能用时间窗判定——用户在窗口内自己按电源键会被误判。
                boolean selfLock = selfLockPending;
                selfLockPending = false;
                if (selfLock) {
                    android.util.Log.i("PicShow.Frame",
                            "screen off by app lockNow -> not manual");
                    return;
                }
                // 只要不是应用自己 lockNow 造成的灭屏，就一律按"用户手动灭屏"处理，
                // 不能再用 playing 前置判定：实测 B 端处于"会话已结束、playing=false"
                // 时按电源键灭屏会漏记，7 秒后 remotePlaySession 又把 want 拉成 true，
                // 直接 wakeUp 点亮屏幕并起播。
                if (Prefs.get(FrameService.this).manualOffPauseEnabled()) {
                    manualOffAt = now;
                    // 被动接收方的遥控会话必须随手动灭屏失效：CMD_PLAY 是无心跳的
                    // 一次性指令，会话标志不清除会在之后任意 tick 里重新点亮屏幕。
                    remotePlaySession = false;
                    // 定时会话同样失效：时间段只管开始/结束，用户中途手动灭屏后
                    // 定时不得再把他拉起来（原实现在时间段内每 tick 强制 want=true）
                    scheduleSession = false;
                    sessionEnded = true;
                    stopCooldown = false;
                    manualWakeUntil = 0L;
                    android.util.Log.i("PicShow.Frame", "manual screen off detected -> pause auto wake");
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                if (manualOffAt != 0L) {
                    android.util.Log.i("PicShow.Frame", "manual screen on -> resume control immediately");
                }
                manualOffAt = 0L; // 手动开屏 = 用户回来了，立即恢复正常控制
                // 亮屏解除双击停止冷却与会话到期：继续播放受单次时长重新控制
                // （暂停态由播放页自己续播，页面已在前台时不要再来一轮 START 广播）
                stopCooldown = false;
                sessionEnded = false;
                // 亮屏不代表"双击暂停定格"：原先按 sForeground 置 true，
                // 会让之后定时结束/时长到期的 apply(false) 提前返回跳过锁屏
                userPauseActive = false;
                handler.removeCallbacks(tick);
                handler.post(tick);
            }
        }
    };

    /**
     * 蓝牙开关变化：立即收敛扫描需求与广播（tick 仍保留兜底）。
     * 关闭：先落 btPowered=false 撤销需求（BleScanHub 无需求即 stopScan 回收注册），
     *      再停广播；不使用 syncAdvertising，避免关闭过程中再次尝试启动广播。
     * 打开：需求重算 + 时隙收敛 + 广播重建，遥控开关仍为开时数秒内恢复。
     */
    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null
                    || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            Prefs p = Prefs.get(FrameService.this);
            if (state == BluetoothAdapter.STATE_ON) {
                if (bt != null) bt.setBtPowered(true);
                updateSlot(p);
                syncAdvertising(p);
            } else if (state == BluetoothAdapter.STATE_TURNING_OFF
                    || state == BluetoothAdapter.STATE_OFF) {
                if (bt != null) bt.setBtPowered(false);
                updateSlot(p);
                if (adv != null) adv.stop();
            } else {
                return; // TURNING_ON 等中间态，等 ON/OFF 终态再收敛
            }
            Log.i(TAG, "bt state changed: " + (state == BluetoothAdapter.STATE_ON ? "ON" : "OFF")
                    + " -> scan=" + (scanHub != null && scanHub.hasDemand())
                    + ", adv=" + BleAdvController.sAdvActive);
        }
    };

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification notif = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(R.string.notif_text))
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ServiceCompat.startForeground(this, NOTIF_ID, notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception e) {
            // 未授予蓝牙权限时 connectedDevice 类型可能被拒绝，降级为无类型
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, notif, 0);
            } catch (Exception ignored) {
            }
        }
    }
}
