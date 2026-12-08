package com.zuk.picshow;

import android.app.Application;
import android.content.Intent;

import androidx.core.content.ContextCompat;

import com.zuk.picshow.engine.FrameService;

/** 应用入口：负责启动常驻状态机服务。 */
public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        // 应用启动即拉起前台服务，保证定时/蓝牙逻辑常驻
        try {
            ContextCompat.startForegroundService(this, new Intent(this, FrameService.class));
        } catch (Exception ignored) {
        }
    }
}
