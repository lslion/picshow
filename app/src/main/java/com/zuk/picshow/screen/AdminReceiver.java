package com.zuk.picshow.screen;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

import com.zuk.picshow.R;

/** 设备管理员：仅用于 lockNow() 自动灭屏。 */
public class AdminReceiver extends DeviceAdminReceiver {

    @Override
    public void onEnabled(Context context, Intent intent) {
        Toast.makeText(context, R.string.screen_admin_on, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        Toast.makeText(context, R.string.screen_admin_off, Toast.LENGTH_SHORT).show();
    }
}
