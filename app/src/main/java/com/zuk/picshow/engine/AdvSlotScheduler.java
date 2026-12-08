package com.zuk.picshow.engine;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

/**
 * 广播/扫描固定分时调度器（步骤 3，实验特性，默认关闭）。
 *
 * 周期 6 秒 = 广播 3.5s + 保护间隔 250ms + 扫描 2.0s + 保护间隔 250ms。
 * 调度器只维护"当前相位"和两个允许位，具体广播/扫描由 Host 收敛：
 *  - ADV 相位：允许广播、关闭扫描窗口；
 *  - SCAN 相位：禁止广播、打开扫描窗口。
 * 优先级：
 *  P0 分享页前台 → 挂起调度（由分享页自己做全速扫描）；
 *  P1 传输/组网中 → 冻结当前相位（最多 30 秒）；
 *  P2 常态 → 按时隙轮转；
 *  P3 灭屏 → 挂起调度（广播由屏幕门全停，扫描按设置门继续）。
 * 所有延时回调都带代次校验，过期回调直接丢弃。
 */
public class AdvSlotScheduler {

    public static final String TAG = "PicShow.Slot";

    public interface Host {
        /** 进入广播相位 */
        void onAdvPhase(String cause);

        /** 进入扫描相位 */
        void onScanPhase(String cause);

        /**
         * 当前相位活动结束（随后是 250ms 保护间隔）：
         * advPhase=true 停广播，false 停扫描。只回收本相位，不起反向动作。
         */
        default void onPhaseEnd(boolean advPhase, String cause) {
        }

        /** 挂起调度：恢复常态（允许广播、扫描窗口开放） */
        void onSuspended(String cause);

        /** 传输/组网进行中：冻结当前相位，不切换 */
        boolean isBusy();
    }

    private static final long ADV_MS = 3500L;
    private static final long GUARD_MS = 250L;
    private static final long SCAN_MS = 2000L;
    private static final long FREEZE_STEP_MS = 1000L;
    private static final long FREEZE_MAX_MS = 30000L;

    private final Handler handler;
    private final Host host;

    private static final int PHASE_NONE = 0;
    private static final int PHASE_ADV = 1;
    private static final int PHASE_SCAN = 2;

    private boolean enabled = false;
    private boolean running = false;
    /** 广播连续启动失败达 3 次：跳过广播相位，持续扫描（不再为不存在的广播牺牲扫描） */
    private boolean advUnhealthy = false;
    private long gen = 0;
    private long frozenAt = 0L;
    private Runnable step;
    /** 当前相位（用于 ADV 窗口"广播不可用"时安全跳过） */
    private int phase = PHASE_NONE;

    // 分钟级汇总（避免每个时隙都打点刷屏）
    private int statAdv = 0;
    private int statScan = 0;
    private long statFirstMs = 0L;
    private int statFirstCount = 0;
    private long statSince = 0L;

    public AdvSlotScheduler(Handler handler, Host host) {
        this.handler = handler;
        this.host = host;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isRunning() {
        return running;
    }

    /** 灰度开关：关闭时先失能（清空在途回调），再由 Host 恢复常态广播 */
    public void setEnabled(boolean on) {
        if (enabled == on) return;
        enabled = on;
        if (!on) {
            suspend("switch off");
        } else {
            Log.i(TAG, "slot enter: phase=PREEMPTED cause=switch on gen=" + gen);
        }
    }

    public void setAdvUnhealthy(boolean unhealthy) {
        if (advUnhealthy == unhealthy) return;
        advUnhealthy = unhealthy;
        Log.w(TAG, "slot degrade: level=" + (unhealthy ? "adv-unhealthy" : "adv-ok"));
        if (enabled && running) {
            frozenAt = 0L;
            startCycle(unhealthy ? "adv unhealthy" : "adv recovered");
        }
    }

    /** 广播连续失败达 3 次：暂不安排 ADV 窗口，保持扫描连续 */
    public boolean isAdvUnhealthy() {
        return advUnhealthy;
    }

    /**
     * 状态收敛：canRun=false 时挂起并恢复常态；true 时启动（若未运行）。
     * 由 FrameService 每个 tick 及屏幕/分享页变化时调用。
     */
    public void update(boolean canRun, String cause) {
        if (!enabled) return;
        if (!canRun) {
            // 仅在真正运行时才挂起，避免每个 tick 都重复通知 Host 重新收敛
            if (running) suspend(cause);
            return;
        }
        if (!running) {
            running = true;
            gen++;
            frozenAt = 0L;
            startCycle("start");
        }
    }

    /**
     * 广播相位内广播不可用（无权限/适配器关闭/内容未就绪/启动失败）：
     * 直接跳过本窗口进入扫描，避免 3.5 秒空转。
     */
    public void skipToScan(String cause) {
        if (!running || phase != PHASE_ADV) return;
        if (step != null) handler.removeCallbacks(step);
        step = null;
        final long g = ++gen;
        Log.i(TAG, "slot skip: adv unavailable cause=" + cause + " gen=" + g);
        enterScan(g, "adv unavailable");
    }

    /** 扫描窗口结束上报（供分钟汇总，由 BleScanHub 调用） */
    public synchronized void noteScanResult(long firstMs, int reports) {
        statScan++;
        if (reports > 0) {
            statFirstMs += firstMs;
            statFirstCount++;
        }
        flushStats(false);
    }

    /** 分钟级汇总：slot summary: adv=.. scan=.. avgFirst=..ms */
    private synchronized void flushStats(boolean force) {
        long now = SystemClock.elapsedRealtime();
        if (statSince == 0L) {
            statSince = now;
            return;
        }
        if (!force && now - statSince < 60_000L) return;
        if (statAdv > 0 || statScan > 0) {
            long avg = statFirstCount > 0 ? statFirstMs / statFirstCount : -1;
            Log.i(TAG, "slot summary: adv=" + statAdv + " scan=" + statScan
                    + " avgFirst=" + avg + "ms gen=" + gen
                    + " degrade=" + (advUnhealthy ? "adv-unhealthy" : "ok"));
        }
        statAdv = 0;
        statScan = 0;
        statFirstMs = 0L;
        statFirstCount = 0;
        statSince = now;
    }

    /** 挂起：先失效（gen++、清回调），再通知 Host 恢复常态 */
    public void suspend(String cause) {
        boolean was = running;
        gen++;
        if (step != null) handler.removeCallbacks(step);
        step = null;
        running = false;
        phase = PHASE_NONE;
        frozenAt = 0L;
        if (was) {
            // 灭屏走 P3：广播由屏幕门全停，扫描按设置门继续（不参与分时）
            boolean screenOff = cause != null && cause.contains("screen");
            Log.i(TAG, "slot enter: phase=" + (screenOff ? "SCREEN_OFF" : "PREEMPTED")
                    + " cause=" + cause + " gen=" + gen);
            flushStats(true);
        }
        host.onSuspended(cause);
    }

    /** 服务销毁：只清回调，不通知 Host（避免销毁期反向拉起广播） */
    public void dispose() {
        enabled = false;
        running = false;
        phase = PHASE_NONE;
        gen++;
        if (step != null) handler.removeCallbacks(step);
        step = null;
        frozenAt = 0L;
    }

    // ---------------- 相位推进 ----------------

    private void startCycle(String cause) {
        final long g = ++gen;
        frozenAt = 0L;
        if (advUnhealthy) {
            enterScan(g, cause);
        } else {
            enterAdv(g, cause);
        }
    }

    private void enterAdv(final long g, String cause) {
        phase = PHASE_ADV;
        statAdv++;
        flushStats(false);
        Log.i(TAG, "slot enter: phase=ADV cause=" + cause + " gen=" + g);
        host.onAdvPhase(cause);
        final Runnable advance = new Runnable() {
            @Override
            public void run() {
                if (g != gen || !running) return;
                // 本相位活动结束：先回收广播，再留 250ms 保护间隔
                host.onPhaseEnd(true, "adv end");
                step = new Runnable() {
                    @Override
                    public void run() {
                        if (g != gen || !running) return;
                        enterScan(g, "guard");
                    }
                };
                handler.postDelayed(step, GUARD_MS);
            }
        };
        step = new Runnable() {
            @Override
            public void run() {
                if (g != gen || !running) return;
                // P1 传输/组网中：冻结当前相位（≤30s），不切换
                if (host.isBusy()) {
                    freeze(g, advance);
                    return;
                }
                advance.run();
            }
        };
        handler.postDelayed(step, ADV_MS);
    }

    private void enterScan(final long g, String cause) {
        phase = PHASE_SCAN;
        if (advUnhealthy) {
            Log.i(TAG, "slot enter: phase=SCAN cause=adv unhealthy gen=" + g);
        } else {
            Log.i(TAG, "slot enter: phase=SCAN cause=" + cause + " gen=" + g);
        }
        host.onScanPhase(cause);
        final Runnable advance = new Runnable() {
            @Override
            public void run() {
                if (g != gen || !running) return;
                // 本相位活动结束：先回收扫描，再留 250ms 保护间隔
                host.onPhaseEnd(false, "scan end");
                step = new Runnable() {
                    @Override
                    public void run() {
                        if (g != gen || !running) return;
                        nextFromScan(g);
                    }
                };
                handler.postDelayed(step, GUARD_MS);
            }
        };
        step = new Runnable() {
            @Override
            public void run() {
                if (g != gen || !running) return;
                // P1 传输/组网中：冻结当前相位（≤30s），不切换
                if (host.isBusy()) {
                    freeze(g, advance);
                    return;
                }
                advance.run();
            }
        };
        handler.postDelayed(step, SCAN_MS);
    }

    private void nextFromScan(final long g) {
        if (advUnhealthy) {
            // 广播不可用：保持扫描窗口连续轮转，不做空转的广播相位
            enterScan(g, "adv unhealthy");
            return;
        }
        enterAdv(g, "guard");
    }

    /**
     * P1 传输/组网：冻结当前相位，每秒复核一次，最多 30 秒后强制推进。
     * 超时后必须真正切换（不能无限冻结）。
     */
    private void freeze(final long g, final Runnable transition) {
        if (g != gen || !running) return;
        long now = SystemClock.elapsedRealtime();
        if (frozenAt == 0L) frozenAt = now;
        if (now - frozenAt >= FREEZE_MAX_MS) {
            Log.i(TAG, "slot freeze timeout, force next phase gen=" + g);
            frozenAt = 0L;
            transition.run();
            return;
        }
        step = new Runnable() {
            @Override
            public void run() {
                if (g != gen || !running) return;
                if (host.isBusy()) {
                    freeze(g, transition);
                    return;
                }
                frozenAt = 0L;
                transition.run();
            }
        };
        handler.postDelayed(step, FREEZE_STEP_MS);
    }
}
