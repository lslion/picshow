package com.zuk.picshow.screen;

import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

import com.zuk.picshow.MainActivity;

/** 屏幕唤醒 / 熄灭控制。 */
public final class ScreenController {

    /**
     * 播放页在前台时缓存的自启动 PendingIntent（带 ALLOW_BACKGROUND_ACTIVITY_STARTS）。
     * 用于播放页被系统杀死后，服务仍可从后台合法拉起。
     */
    private static volatile PendingIntent sPlayerLaunchPi;

    private ScreenController() {
    }

    public static void setPlayerLaunchPi(PendingIntent pi) {
        sPlayerLaunchPi = pi;
    }

    /** 屏幕当前是否点亮（interactive） */
    public static boolean isScreenOn(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isInteractive();
    }

    /** 若屏幕处于熄灭状态，则点亮屏幕 */
    @SuppressWarnings("deprecation")
    public static void wakeUp(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm == null || pm.isInteractive()) return;
        android.util.Log.i("PicShow.Screen", "wakeUp: play expected but screen off");
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "picshow:wake");
            wl.acquire(15000);
        } catch (Exception ignored) {
        }
    }

    /** 启动播放页（服务在后台调用时优先使用已缓存的 PendingIntent） */
    public static void launchPlayer(Context ctx, boolean fromService) {
        if (fromService && sPlayerLaunchPi != null) {
            try {
                sPlayerLaunchPi.send(ctx, 0, null);
                return;
            } catch (Exception ignored) {
            }
        }
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (fromService) i.putExtra(MainActivity.EXTRA_FROM_SERVICE, true);
        try {
            ctx.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    public static boolean isAdminActive(Context ctx) {
        DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm == null) return false;
        return dpm.isAdminActive(new ComponentName(ctx, AdminReceiver.class));
    }

    /** 通过设备管理员锁定屏幕（灭屏） */
    public static void lockScreen(Context ctx) {
        DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm == null || !isAdminActive(ctx)) return;
        try {
            dpm.lockNow();
        } catch (Exception ignored) {
        }
    }
}
