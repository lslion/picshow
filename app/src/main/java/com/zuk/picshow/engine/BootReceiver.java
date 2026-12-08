package com.zuk.picshow.engine;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;

import androidx.core.content.ContextCompat;

/** 开机 / 应用更新后自动恢复常驻服务。 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            startIfUnlocked(context);
        }
    }

    private void startIfUnlocked(Context context) {
        try {
            UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
            if (um != null && !um.isUserUnlocked()) return; // 直接启动阶段暂不访问加密存储
            // 闹钟在重启后全部丢失，必须重新挂载，否则 Doze 下定时开始无人唤醒
            ScheduleAlarmReceiver.scheduleNext(context);
            ContextCompat.startForegroundService(context, new Intent(context, FrameService.class));
        } catch (Exception ignored) {
        }
    }
}
