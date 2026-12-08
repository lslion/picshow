package com.zuk.picshow.engine;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.content.ContextCompat;

import com.zuk.picshow.data.Prefs;
import com.zuk.picshow.model.ScheduleItem;

import java.util.Calendar;
import java.util.List;

/**
 * 定时播放的时间边界闹钟。
 *
 * 服务内的 tick 是 15 秒一次的 Handler 轮询，在 Doze / 应用待机下会被系统
 * 批量推迟，导致"到达开始时间点却迟迟不播放"；而结束时间点因为播放页正在
 * 前台、进程是前台优先级，tick 不被冻结，所以总是准时。
 *
 * 这里用 setExactAndAllowWhileIdle(RTC_WAKEUP) 在每个时间段的开始/结束时刻
 * 各挂一个闹钟，到点直接唤醒服务立即评估，不再依赖 tick 是否被冻结。
 */
public class ScheduleAlarmReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.zuk.picshow.SCHEDULE_ALARM";
    private static final int REQ_CODE = 0x5C4ED;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!ACTION.equals(action)) return;
        // 闹钟只负责到点唤醒：拉起常驻服务，由它走正常的 evaluate/apply 决策
        try {
            ContextCompat.startForegroundService(context,
                    new Intent(context, FrameService.class));
        } catch (Exception ignored) {
        }
        // 重新挂下一个边界（本次已触发，需要递进到后续时间段）
        scheduleNext(context);
    }

    /**
     * 安排"下一个"时间段边界闹钟（开始或结束，取最近的一个）。
     * 每次只挂一个，触发后由本 Receiver 递进重挂，避免大量重复闹钟。
     */
    public static void scheduleNext(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = pending(ctx);
        am.cancel(pi);

        long triggerAt = nextBoundaryAfter(now(), Prefs.get(ctx).schedules());
        if (triggerAt == 0L) {
            am.cancel(pi); // 定时全部关闭/不可用：清掉旧闹钟
            android.util.Log.i("PicShow.Alarm", "schedule: no future boundary");
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && !am.canScheduleExactAlarms()) {
                // 未授予精确闹钟权限：退化为非精确闹钟（仍能在 Doze 下送达，
                // 只是时间点可能晚几分钟），保证功能不彻底失效
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
                android.util.Log.i("PicShow.Alarm", "schedule(inexact): no exact permission");
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
                android.util.Log.i("PicShow.Alarm", "schedule(exact): in "
                        + ((triggerAt - now()) / 60000L) + "min");
            }
        } catch (Exception e) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } catch (Exception ignored) {
            }
        }
    }

    /** 取消所有已挂的边界闹钟（定时全部关闭时调用） */
    public static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(pending(ctx));
    }

    private static PendingIntent pending(Context ctx) {
        Intent i = new Intent(ctx, ScheduleAlarmReceiver.class).setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags);
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    /**
     * 从 baseTime 之后最近的一个边界（开始或结束）时刻。
     * 逐天向后找，含跨夜时间段；找不到返回 0。
     */
    static long nextBoundaryAfter(long baseTime, List<ScheduleItem> list) {
        if (list == null || list.isEmpty()) return 0L;
        long best = 0L;
        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(baseTime);
        // 每天最多 2 个边界，找未来 8 天足够覆盖任何 daysMask 组合
        for (int dayOffset = 0; dayOffset <= 8; dayOffset++) {
            for (ScheduleItem s : list) {
                if (!s.enabled || s.daysMask == 0 || s.startMin == s.endMin) continue;
                long c1 = boundaryTime(base, dayOffset, s.startMin);
                long c2 = boundaryTime(base, dayOffset, s.endMin);
                best = pickAfter(best, c1, baseTime);
                best = pickAfter(best, c2, baseTime);
            }
            if (best != 0L) return best; // 找到最近的当天边界即可结束
        }
        return best;
    }

    private static long pickAfter(long best, long candidate, long after) {
        if (candidate <= after) return best;
        if (best == 0L || candidate < best) return candidate;
        return best;
    }

    /** base 日 + dayOffset 天、当天第 minOfDay 分钟对应的毫秒时间戳 */
    private static long boundaryTime(Calendar base, int dayOffset, int minOfDay) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(base.getTimeInMillis());
        c.add(Calendar.DAY_OF_YEAR, dayOffset);
        c.set(Calendar.HOUR_OF_DAY, minOfDay / 60);
        c.set(Calendar.MINUTE, minOfDay % 60);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }
}
