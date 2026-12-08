package com.zuk.picshow.ui;

import android.Manifest;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.switchmaterial.SwitchMaterial;
import com.zuk.picshow.R;
import com.zuk.picshow.data.PhotoLoader;
import com.zuk.picshow.data.Prefs;
import com.zuk.picshow.engine.BleAdvController;
import com.zuk.picshow.engine.FrameService;
import com.zuk.picshow.engine.MusicPlayer;
import com.zuk.picshow.model.ScheduleItem;
import com.zuk.picshow.screen.AdminReceiver;
import com.zuk.picshow.slideshow.Effects;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 设置主页：照片来源 / 播放设置 / 定时播放 / BLE 遥控接收 / 音乐相册 / 屏幕与权限。 */
public class SettingsActivity extends AppCompatActivity {

    private Prefs prefs;

    private TextView tvDir, tvCount, tvRandomDesc, tvIntervalLabel, tvEffectsValue, tvMultiValue;
    private TextView tvPlayModeValue, tvVideoSegLabel, tvVideoSegValue;
    private TextView tvManualHours;
    private TextView tvAdmin, tvBattery, tvStorageAll, tvOverlay;
    private TextView tvDurationLabel, tvRemoteState, tvRemoteDuration, tvMusicDir, tvMusicCount, tvMusicMode;
    private TextView tvShareState;
    private SwitchMaterial swRandom, swManualPause, swMusic, swFakeOff, swShare, swAdvSlot,
            swRemoteReceive;

    /** 等待权限授予后自动开启分享（期间开关保持关闭） */
    private boolean pendingShareEnable = false;
    /** 抑制权限校验回拨开关时再次触发监听 */
    private boolean suppressShareToggle = false;

    /** 照片分享开关打开时补申请 BLE 广播 / WiFi 直连权限（通告与 P2P 兜底依赖） */
    private final androidx.activity.result.ActivityResultLauncher<String[]> advPermLauncher =
            registerForActivityResult(
                    new androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(),
                    granted -> {
                        if (!pendingShareEnable) return;
                        pendingShareEnable = false;
                        // 权限齐全才真正开启分享；仍缺失则保持关闭并明确提示，
                        // 避免接收服务/P2P 发现"带病运行"（脚本日志里表现为
                        // 搜不到设备、PEERS_CHANGED 被静默拒收）
                        if (sharePermsNeeded().isEmpty()) {
                            applyShareEnabled(true);
                        } else {
                            // 仍缺失：连续拒绝后系统不再弹申请框，必须给出
                            // 可操作入口（应用详情页 → 权限），否则用户只看到
                            // 开关被弹回、不知道还能去哪授权
                            showSharePermGuide();
                            refreshShare();
                        }
                    });

    private SeekBar sbInterval, sbManualHours, sbDuration, sbVideoSeg;
    private ScheduleAdapter scheduleAdapter;

    private ActivityResultLauncher<Intent> dirPicker;
    private ActivityResultLauncher<Intent> musicDirPicker;
    private ActivityResultLauncher<Intent> adminLauncher;
    /** 授权弹窗关闭后是否自动继续启动 BLE 遥控广播 */
    private boolean pendingRemoteStart = false;
    /** 授权弹窗关闭后是否自动开启遥控接收（期间开关保持关闭） */
    private boolean pendingRemoteReceiveEnable = false;
    private final ActivityResultLauncher<String[]> permLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
                    result -> {
                        refreshAll();
                        if (pendingRemoteReceiveEnable) {
                            pendingRemoteReceiveEnable = false;
                            if (hasBtPermissions()) {
                                prefs.setRemoteReceiveEnabled(true);
                                kickService();
                            } else {
                                Toast.makeText(this, R.string.bt_need_connect_perm,
                                        Toast.LENGTH_LONG).show();
                            }
                            refreshBt();
                        }
                        if (pendingRemoteStart) {
                            pendingRemoteStart = false;
                            Boolean granted = result.get(Manifest.permission.BLUETOOTH_ADVERTISE);
                            if (Build.VERSION.SDK_INT < 31 || Boolean.TRUE.equals(granted)) {
                                startRemotePlay(); // 授权完成，自动继续启动广播
                            }
                        }
                    });

    private boolean askedBasePerms = false;

    /** 广播状态轮询：页面可见期间每秒按真实注册/门控状态刷新，不可见时移除 */
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable remoteStateTicker = new Runnable() {
        @Override
        public void run() {
            refreshRemote();
            uiHandler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = Prefs.get(this);
        setContentView(R.layout.activity_settings);
        // 标题栏显示版本号：排查多设备问题时肉眼确认各端版本一致
        setTitle(getString(R.string.app_name) + "  v" + com.zuk.picshow.BuildConfig.VERSION_NAME);

        dirPicker = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), r -> refreshAll());
        musicDirPicker = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), r -> refreshAll());
        adminLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), r -> refreshAll());

        bindViews();
        setupActions();

        RecyclerView rv = findViewById(R.id.rv_schedules);
        rv.setLayoutManager(new LinearLayoutManager(this));
        scheduleAdapter = new ScheduleAdapter(new ScheduleAdapter.Listener() {
            @Override
            public void onToggle(ScheduleItem item, boolean enabled) {
                List<ScheduleItem> list = prefs.schedules();
                for (ScheduleItem s : list) {
                    if (s.id == item.id) s.enabled = enabled;
                }
                prefs.saveSchedules(list);
                kickService();
            }

            @Override
            public void onOpen(ScheduleItem item) {
                Intent i = new Intent(SettingsActivity.this, ScheduleEditActivity.class);
                i.putExtra("id", item.id);
                startActivity(i);
            }
        });
        rv.setAdapter(scheduleAdapter);
    }

    private void bindViews() {
        tvDir = findViewById(R.id.tv_dir);
        tvCount = findViewById(R.id.tv_count);
        swRandom = findViewById(R.id.sw_random);
        tvRandomDesc = findViewById(R.id.tv_random_desc);
        tvIntervalLabel = findViewById(R.id.tv_interval_label);
        sbInterval = findViewById(R.id.sb_interval);
        tvEffectsValue = findViewById(R.id.tv_effects_value);
        tvMultiValue = findViewById(R.id.tv_multi_value);
        tvPlayModeValue = findViewById(R.id.tv_play_mode_value);
        tvVideoSegLabel = findViewById(R.id.tv_video_seg_label);
        tvVideoSegValue = findViewById(R.id.tv_video_seg_value);
        sbVideoSeg = findViewById(R.id.sb_video_seg);
        swRemoteReceive = findViewById(R.id.sw_remote_receive);
        swManualPause = findViewById(R.id.sw_manual_pause);
        swAdvSlot = findViewById(R.id.sw_adv_slot);
        tvManualHours = findViewById(R.id.tv_manual_hours);
        sbManualHours = findViewById(R.id.sb_manual_hours);
        tvAdmin = findViewById(R.id.tv_admin);
        tvBattery = findViewById(R.id.tv_battery);
        tvStorageAll = findViewById(R.id.tv_storage_all);
        tvOverlay = findViewById(R.id.tv_overlay);
        tvDurationLabel = findViewById(R.id.tv_duration_label);
        sbDuration = findViewById(R.id.sb_duration);
        tvRemoteState = findViewById(R.id.tv_remote_state);
        tvRemoteDuration = findViewById(R.id.tv_remote_duration);
        tvRemoteDuration.setOnClickListener(v -> showRemoteDurationDialog());
        refreshRemoteDuration();
        swMusic = findViewById(R.id.sw_music);
        tvMusicDir = findViewById(R.id.tv_music_dir);
        tvMusicCount = findViewById(R.id.tv_music_count);
        tvMusicMode = findViewById(R.id.tv_music_mode);
        swFakeOff = findViewById(R.id.sw_fake_off);
        swShare = findViewById(R.id.sw_share);
        tvShareState = findViewById(R.id.tv_share_state);
    }

    private void setupActions() {
        // 照片目录
        findViewById(R.id.btn_pick_dir).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dirPicker.launch(new Intent(SettingsActivity.this, DirectoryPickerActivity.class));
            }
        });

        // 播放顺序
        swRandom.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.setRandomOrder(isChecked);
            refreshPlayback();
            kickService();
        });

        // 停留时间 5..120s
        sbInterval.setMax(115);
        sbInterval.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    prefs.setIntervalSec(progress + 5);
                    refreshPlayback();
                }
            }
        });

        // 动效多选
        findViewById(R.id.tv_effects).setOnClickListener(v -> showEffectsDialog());

        // 多图模式
        findViewById(R.id.tv_multi).setOnClickListener(v -> showMultiDialog());

        // 播放内容：仅相片 / 仅视频 / 混合
        findViewById(R.id.tv_play_mode).setOnClickListener(v -> showPlayModeDialog());

        // 混合模式视频段时长 1..60 分钟
        sbVideoSeg.setMax(59);
        sbVideoSeg.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    prefs.setVideoSegmentMin(progress + 1);
                    refreshPlayback();
                }
            }
        });

        // 单次播放时长 5..720 分钟
        sbDuration.setMax(715);
        sbDuration.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    prefs.setPlayDurationMin(progress + 5);
                    refreshPlayback();
                }
            }
        });

        // 定时：新增
        findViewById(R.id.btn_add_schedule).setOnClickListener(v -> {
            List<ScheduleItem> list = prefs.schedules();
            if (list.size() >= 5) {
                Toast.makeText(this, R.string.schedule_full, Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(this, ScheduleEditActivity.class);
            i.putExtra("id", -1);
            startActivity(i);
        });

        // 遥控接收开关：变更立即生效（kickService 立刻重算扫描需求）
        swRemoteReceive.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked && !hasBtPermissions()) {
                swRemoteReceive.setChecked(false);
                pendingRemoteReceiveEnable = true;
                requestBtPermissions();
                return;
            }
            prefs.setRemoteReceiveEnabled(isChecked);
            kickService();
        });

        // 手动灭屏免打扰：开关 + 时长 1..12h
        swManualPause.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.setManualOffPauseEnabled(isChecked);
            refreshBt();
            kickService();
        });
        // 分时复用实验开关：变更立即生效（kickService 会立刻跑一轮 tick，
        // 调度器与广播/扫描门在同一轮里串行收敛）
        swAdvSlot.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.setAdvSlotEnabled(isChecked);
            kickService();
        });
        sbManualHours.setMax(11);
        sbManualHours.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    prefs.setManualOffExemptHours(progress + 1);
                    refreshBt();
                }
            }
        });

        // 屏幕与权限
        tvAdmin.setOnClickListener(v -> openAdmin());
        tvBattery.setOnClickListener(v -> openBattery());
        tvStorageAll.setOnClickListener(v -> openAllFiles());
        tvOverlay.setOnClickListener(v -> openOverlay());

        // ===== BLE 遥控播放 =====
        findViewById(R.id.btn_remote_play).setOnClickListener(v -> startRemotePlay());
        findViewById(R.id.btn_remote_stop).setOnClickListener(v -> stopRemotePlay());

        // ===== 伪灭屏（双击停止后的纯黑覆盖层） =====
        swFakeOff.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.setFakeScreenOff(isChecked);
            kickService();
        });

        // ===== 音乐相册 =====
        swMusic.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked) {
                if (prefs.musicDir().isEmpty()) {
                    swMusic.setChecked(false);
                    Toast.makeText(this, R.string.music_no_dir, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!hasMusicPermission()) {
                    swMusic.setChecked(false);
                    requestMusicPermission();
                    return;
                }
            }
            prefs.setMusicEnabled(isChecked);
            kickService(); // 立即启停音乐（服务 evaluate → apply → music.start/stop）
        });
        tvMusicDir.setOnClickListener(v ->
                musicDirPicker.launch(musicPickerIntent()));
        tvMusicMode.setOnClickListener(v -> showMusicModeDialog());

        // ===== 照片分享（接收端开关） =====
        swShare.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressShareToggle) return;
            if (isChecked) {
                // 开启前校验：BLE 广播 + P2P 发现权限缺失时不带病运行，
                // 先把开关拨回关闭并申请；授权成功后由回调自动开启
                java.util.List<String> need = sharePermsNeeded();
                if (!need.isEmpty()) {
                    pendingShareEnable = true;
                    suppressShareToggle = true;
                    swShare.setChecked(false);
                    suppressShareToggle = false;
                    Toast.makeText(this,
                            com.zuk.picshow.share.P2pHelper.hasP2pBroadcastPermission(this)
                                    ? R.string.share_need_perm
                                    : R.string.share_need_location_perm,
                            Toast.LENGTH_LONG).show();
                    advPermLauncher.launch(need.toArray(new String[0]));
                    refreshShare();
                    return;
                }
            }
            prefs.setShareEnabled(isChecked);
            kickService(); // 服务 tick 同步接收服务 / P2P 建组 / BLE 通告
            refreshShare();
        });
    }

    /** 分享真正生效（权限已校验通过） */
    private void applyShareEnabled(boolean on) {
        prefs.setShareEnabled(on);
        kickService(); // 服务 tick 同步接收服务 / P2P 建组 / BLE 通告
        refreshShare();
    }

    /**
     * 分享权限被拒后的可操作提示：连续拒绝（或勾选"不再询问"）后系统
     * 不再弹申请框，只能引导到应用详情页手动开启，避免用户以为开关坏了。
     */
    private void showSharePermGuide() {
        if (isFinishing() || isDestroyed()) return;
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.share_perm_denied)
                .setMessage(R.string.share_perm_denied_desc)
                .setPositiveButton(R.string.photo_action_settings, (d, w) -> {
                    try {
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * 分享能力所需但尚未授予的运行时权限：
     * 31+ 需要 BLE 广播/扫描（附近设备）；WiFi P2P 额外要求——
     * 33+ 需要 NEARBY_WIFI_DEVICES + ACCESS_FINE_LOCATION（系统在 33+ 仍用
     * "定位"限定 P2P 四类广播，只有附近设备权限时广播会被静默 SKIPPED，
     * 表现为 P2P 组状态/邻居事件全收不到），32 及以下只需 ACCESS_FINE_LOCATION。
     */
    private java.util.List<String> sharePermsNeeded() {
        java.util.List<String> need = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (ContextCompat.checkSelfPermission(this,
                    Manifest.permission.BLUETOOTH_ADVERTISE)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            }
            // BLUETOOTH_SCAN：分享页扫描发现的接收端必需
            if (ContextCompat.checkSelfPermission(this,
                    Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this,
                Manifest.permission.NEARBY_WIFI_DEVICES)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        }
        // 定位权限与 SDK 无关：33+ 的 P2P 系统广播仍由它限定
        if (!com.zuk.picshow.share.P2pHelper.hasP2pBroadcastPermission(this)) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        return need;
    }

    // ---------------- BLE 遥控播放 ----------------

    private void startRemotePlay() {
        android.util.Log.i("PicShow.BleAdv", "user taps remote play");
        // API 31+ 需要"附近设备"广播权限；未授权先请求，授权后自动继续
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(this,
                Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            pendingRemoteStart = true;
            permLauncher.launch(new String[]{Manifest.permission.BLUETOOTH_ADVERTISE});
            Toast.makeText(this, R.string.bt_need_connect_perm, Toast.LENGTH_LONG).show();
            return;
        }
        android.bluetooth.BluetoothManager bm =
                (android.bluetooth.BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm == null || bm.getAdapter() == null || !bm.getAdapter().isEnabled()) {
            android.util.Log.w("PicShow.BleAdv", "remote play aborted: bluetooth off");
            Toast.makeText(this, R.string.remote_need_bt_on, Toast.LENGTH_LONG).show();
            return;
        }
        prefs.setRemoteAdvertising(true);
        // 一次性播放指令广播（时长见"指令广播时长"设置），不再持续广播
        FrameService.sStopBroadcastPending = false;
        FrameService.sPlayBroadcastPending = true;
        kickService();
        refreshRemote();
        Toast.makeText(this, R.string.remote_started, Toast.LENGTH_SHORT).show();
    }

    private void stopRemotePlay() {
        android.util.Log.i("PicShow.BleAdv", "user taps remote stop");
        prefs.setRemoteAdvertising(false);
        // 无条件补发停止广播：旧逻辑依赖点击时刻广播在跑（Slot 扫描相位
        // 里不成立），实测 CMD_STOP 被丢、B 端三次点停止零响应
        FrameService.sPlayBroadcastPending = false;
        FrameService.sStopBroadcastPending = true;
        kickService();
        refreshRemote();
        Toast.makeText(this, R.string.remote_stopped, Toast.LENGTH_SHORT).show();
    }

    // ---------------- 音乐相册 ----------------

    private Intent musicPickerIntent() {
        Intent i = new Intent(this, DirectoryPickerActivity.class);
        i.putExtra("target", "music");
        return i;
    }

    private boolean hasMusicPermission() {
        if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) return true;
        if (Build.VERSION.SDK_INT >= 33) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestMusicPermission() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            need.add(Manifest.permission.READ_MEDIA_AUDIO);
        } else {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        permLauncher.launch(need.toArray(new String[0]));
    }

    private void showMusicModeDialog() {
        final String[] values = {Prefs.MUSIC_SEQ, Prefs.MUSIC_LOOP,
                Prefs.MUSIC_RANDOM, Prefs.MUSIC_REPEAT_ONE};
        String[] names = {
                getString(R.string.music_mode_seq),
                getString(R.string.music_mode_loop),
                getString(R.string.music_mode_random),
                getString(R.string.music_mode_repeat_one)};
        int sel = 1;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(prefs.musicMode())) sel = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.music_mode)
                .setSingleChoiceItems(names, sel, (dialog, which) -> {
                    prefs.setMusicMode(values[which]);
                    refreshMusic();
                    kickService();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private String musicModeName(String mode) {
        switch (mode) {
            case Prefs.MUSIC_SEQ: return getString(R.string.music_mode_seq);
            case Prefs.MUSIC_RANDOM: return getString(R.string.music_mode_random);
            case Prefs.MUSIC_REPEAT_ONE: return getString(R.string.music_mode_repeat_one);
            default: return getString(R.string.music_mode_loop);
        }
    }

    // ---------------- 刷新显示 ----------------

    private void refreshAll() {
        refreshSource();
        refreshPlayback();
        refreshSchedules();
        refreshBt();
        refreshRemote();
        refreshMusic();
        refreshShare();
        refreshScreen();
    }

    private void refreshSource() {
        String dir = prefs.photoDir();
        tvDir.setText(dir.isEmpty() ? getString(R.string.photo_dir_empty) : dir);
        List<String> photos = PhotoLoader.listPhotos(dir);
        tvCount.setText(dir.isEmpty() ? "" : getString(R.string.photo_count, photos.size()));
    }

    private void refreshPlayback() {
        swRandom.setChecked(prefs.randomOrder());
        tvRandomDesc.setText(getString(R.string.order_now,
                getString(prefs.randomOrder() ? R.string.order_random : R.string.order_sequential)));
        sbInterval.setProgress(prefs.intervalSec() - 5);
        tvIntervalLabel.setText(getString(R.string.interval) + "：" +
                getString(R.string.interval_fmt, prefs.intervalSec()));
        tvEffectsValue.setText(effectsText(prefs.effects()));
        tvMultiValue.setText(multiText(prefs.multiPhotoMode()));
        tvPlayModeValue.setText(playModeText(prefs.playMode()));
        boolean mixedMode = Prefs.PLAY_MIXED.equals(prefs.playMode());
        int vis = mixedMode ? View.VISIBLE : View.GONE;
        tvVideoSegLabel.setVisibility(vis);
        sbVideoSeg.setVisibility(vis);
        tvVideoSegValue.setVisibility(vis);
        sbVideoSeg.setProgress(prefs.videoSegmentMin() - 1);
        tvVideoSegLabel.setText(getString(R.string.video_seg) + "：" +
                getString(R.string.video_seg_fmt, prefs.videoSegmentMin()));
        sbDuration.setProgress(prefs.playDurationMin() - 5);
        tvDurationLabel.setText(getString(R.string.play_duration) + "：" +
                getString(R.string.play_duration_fmt, prefs.playDurationMin()));
        swFakeOff.setChecked(prefs.fakeScreenOff());
    }

    /** 刷新"伪灭屏"开关：其它路径（如播放页）改了同一设置时同步显示真实值 */
    private void refreshFakeOffSwitch() {
        boolean v = prefs.fakeScreenOff();
        if (swFakeOff.isChecked() != v) swFakeOff.setChecked(v);
    }

    private void refreshSchedules() {
        scheduleAdapter.setItems(prefs.schedules());
    }

    /** 指令广播时长选择（开始/停止播放共用，默认 5 秒，最长 30 秒） */
    private void showRemoteDurationDialog() {
        final int[] values = {5, 10, 15, 20, 30};
        String[] names = new String[values.length];
        int cur = prefs.remoteAdvDurationSec();
        int sel = 0;
        for (int i = 0; i < values.length; i++) {
            names[i] = values[i] + " 秒";
            if (values[i] == cur) sel = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.remote_duration)
                .setSingleChoiceItems(names, sel, (dialog, which) -> {
                    prefs.setRemoteAdvDurationSec(values[which]);
                    refreshRemoteDuration();
                    kickService();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void refreshRemoteDuration() {
        tvRemoteDuration.setText(getString(R.string.remote_duration) + "："
                + prefs.remoteAdvDurationSec() + " 秒");
    }

    private void refreshRemote() {
        String state;
        switch (FrameService.advUiState()) {
            case FrameService.ADV_UI_STOPPING:
                state = getString(R.string.remote_state_stopping);
                break;
            case FrameService.ADV_UI_ACTIVE:
                state = getString(R.string.remote_state_on);
                break;
            case FrameService.ADV_UI_STARTING:
                state = getString(R.string.remote_state_starting);
                break;
            case FrameService.ADV_UI_BLOCKED_SCREEN:
                state = getString(R.string.remote_state_blocked_screen);
                break;
            case FrameService.ADV_UI_BLOCKED_SHARE:
                state = getString(R.string.remote_state_blocked_share);
                break;
            case FrameService.ADV_UI_FAILED:
                state = getString(R.string.remote_state_failed);
                break;
            default:
                // 一次性指令模型：广播已结束，但"播放指令已发出"的事实仍可展示
                state = prefs.remoteAdvertising()
                        ? getString(R.string.remote_state_stopped_sent)
                        : getString(R.string.remote_state_off);
                break;
        }
        tvRemoteState.setText(getString(R.string.remote_state) + "：" + state);
    }

    private void refreshMusic() {
        swMusic.setChecked(prefs.musicEnabled());
        String dir = prefs.musicDir();
        tvMusicDir.setText(getString(R.string.music_dir) + "：" +
                (dir.isEmpty() ? getString(R.string.music_dir_none) : dir));
        if (dir.isEmpty()) {
            tvMusicCount.setText("");
        } else {
            int n = MusicPlayer.listMusic(dir).size();
            tvMusicCount.setText(getString(R.string.music_count, n));
        }
        tvMusicMode.setText(getString(R.string.music_mode) + "：" +
                musicModeName(prefs.musicMode()));
    }

    private void refreshShare() {
        boolean on = prefs.shareEnabled();
        swShare.setChecked(on);
        if (!on) {
            tvShareState.setText(getString(R.string.share_state) + "：" +
                    getString(R.string.share_state_off));
        } else if (com.zuk.picshow.share.ShareReceiver.isReady()) {
            java.net.InetAddress ip = com.zuk.picshow.share.ShareReceiver.lanIp();
            tvShareState.setText(getString(R.string.share_state) + "：" +
                    getString(R.string.share_state_on)
                    + (ip == null ? "" : "（" + ip.getHostAddress() + ":" +
                    com.zuk.picshow.share.ShareReceiver.PORT + "）"));
        } else {
            tvShareState.setText(getString(R.string.share_state) + "：" +
                    getString(R.string.share_state_starting));
        }
    }

    private void refreshBt() {
        swRemoteReceive.setChecked(prefs.remoteReceiveEnabled());
        swManualPause.setChecked(prefs.manualOffPauseEnabled());
        swAdvSlot.setChecked(prefs.advSlotEnabled());
        sbManualHours.setProgress(prefs.manualOffExemptHours() - 1);
        sbManualHours.setEnabled(prefs.manualOffPauseEnabled());
        tvManualHours.setText(getString(R.string.manual_hours_fmt, prefs.manualOffExemptHours()));
        tvManualHours.setEnabled(prefs.manualOffPauseEnabled());
    }

    private void refreshScreen() {
        boolean admin = ScreenAdminActive();
        tvAdmin.setText(getString(R.string.screen_admin) + "：" + getString(
                admin ? R.string.screen_admin_on : R.string.screen_admin_off));

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean ignorable = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        tvBattery.setText(getString(R.string.battery_whitelist) + "：" + getString(
                ignorable ? R.string.battery_whitelist_on : R.string.battery_whitelist_off));

        if (Build.VERSION.SDK_INT >= 30) {
            boolean all = Environment.isExternalStorageManager();
            tvStorageAll.setText(getString(R.string.storage_all) + "：" + getString(
                    all ? R.string.storage_all_on : R.string.storage_all_off));
        } else {
            boolean read = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            tvStorageAll.setText(getString(R.string.storage_all) + "：" + getString(
                    read ? R.string.storage_all_on : R.string.storage_all_off));
        }

        boolean overlay = Settings.canDrawOverlays(this);
        tvOverlay.setText(getString(R.string.overlay_perm) + "：" + getString(
                overlay ? R.string.overlay_on : R.string.overlay_off));
    }

    private void openOverlay() {
        if (Settings.canDrawOverlays(this)) return;
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Exception ignored) {
            }
        }
    }

    private boolean ScreenAdminActive() {
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        return dpm != null && dpm.isAdminActive(new ComponentName(this, AdminReceiver.class));
    }

    // ---------------- 动效选择 ----------------

    private void showEffectsDialog() {
        String[] keys = Effects.ALL;
        String[] names = new String[keys.length];
        for (int i = 0; i < keys.length; i++) names[i] = effectName(keys[i]);
        Set<String> cur = prefs.effects();
        boolean[] checked = new boolean[keys.length];
        for (int i = 0; i < keys.length; i++) checked[i] = cur.contains(keys[i]);

        new AlertDialog.Builder(this)
                .setTitle(R.string.effects)
                .setMultiChoiceItems(names, checked, (dialog, which, isChecked) ->
                        checked[which] = isChecked)
                .setPositiveButton(R.string.ok, (dialog, which) -> {
                    Set<String> sel = new LinkedHashSet<>();
                    for (int i = 0; i < keys.length; i++) {
                        if (checked[i]) sel.add(keys[i]);
                    }
                    prefs.setEffects(sel);
                    refreshPlayback();
                    kickService();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private String effectName(String key) {
        switch (key) {
            case Effects.NONE: return getString(R.string.effect_none);
            case Effects.CROSSFADE: return getString(R.string.effect_crossfade);
            case Effects.SLIDE_LEFT: return getString(R.string.effect_slide_left);
            case Effects.SLIDE_UP: return getString(R.string.effect_slide_up);
            case Effects.ZOOM: return getString(R.string.effect_zoom);
            case Effects.FLIP: return getString(R.string.effect_flip);
            case Effects.CUBE: return getString(R.string.effect_cube);
            case Effects.KENBURNS: return getString(R.string.effect_kenburns);
            default: return key;
        }
    }

    private String effectsText(Set<String> set) {
        StringBuilder sb = new StringBuilder();
        for (String k : Effects.ALL) {
            if (set.contains(k)) {
                if (sb.length() > 0) sb.append("、");
                sb.append(effectName(k));
            }
        }
        if (sb.length() == 0) sb.append(getString(R.string.effect_crossfade));
        return sb.toString();
    }

    // ---------------- 多图模式 ----------------

    private void showMultiDialog() {
        final String[] values = {Prefs.MULTI_ONE, Prefs.MULTI_TWO, Prefs.MULTI_THREE,
                Prefs.MULTI_FOUR, Prefs.MULTI_AUTO};
        String[] names = {
                getString(R.string.multi_one_label),
                getString(R.string.multi_two_label),
                getString(R.string.multi_three_label),
                getString(R.string.multi_four_label),
                getString(R.string.multi_auto_label)};
        int sel = 3;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(prefs.multiPhotoMode())) sel = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.multi_photo)
                .setSingleChoiceItems(names, sel, (dialog, which) -> {
                    prefs.setMultiPhotoMode(values[which]);
                    refreshPlayback();
                    kickService();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private String playModeText(String mode) {
        if (Prefs.PLAY_VIDEOS.equals(mode)) return getString(R.string.play_mode_videos);
        if (Prefs.PLAY_MIXED.equals(mode)) return getString(R.string.play_mode_mixed);
        return getString(R.string.play_mode_photos);
    }

    /** 播放内容：仅相片（默认）/ 仅视频 / 混合 */
    private void showPlayModeDialog() {
        final String[] values = {Prefs.PLAY_PHOTOS, Prefs.PLAY_VIDEOS, Prefs.PLAY_MIXED};
        String[] names = {
                getString(R.string.play_mode_photos),
                getString(R.string.play_mode_videos),
                getString(R.string.play_mode_mixed)};
        int sel = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(prefs.playMode())) sel = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.play_mode)
                .setSingleChoiceItems(names, sel, (dialog, which) -> {
                    prefs.setPlayMode(values[which]);
                    refreshPlayback();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private String multiText(String mode) {
        switch (mode) {
            case Prefs.MULTI_ONE: return getString(R.string.multi_one_label);
            case Prefs.MULTI_TWO: return getString(R.string.multi_two_label);
            case Prefs.MULTI_THREE: return getString(R.string.multi_three_label);
            case Prefs.MULTI_FOUR: return getString(R.string.multi_four_label);
            default: return getString(R.string.multi_auto_label);
        }
    }

    // ---------------- 权限与系统入口 ----------------

    private boolean hasBtPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBtPermissions() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            need.add(Manifest.permission.BLUETOOTH_SCAN);
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
            // 部分协议栈投递 BLE 扫描结果仍检查定位权限（location deny list）
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        } else {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        permLauncher.launch(need.toArray(new String[0]));
        Toast.makeText(this, "扫描设备还需打开系统\"位置信息\"开关", Toast.LENGTH_LONG).show();
    }

    private void openAdmin() {
        if (ScreenAdminActive()) return;
        ComponentName admin = new ComponentName(this, AdminReceiver.class);
        Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin);
        i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_desc));
        try {
            adminLauncher.launch(i);
        } catch (Exception e) {
            Toast.makeText(this, R.string.admin_explain, Toast.LENGTH_SHORT).show();
        }
    }

    private void openBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            @SuppressWarnings("BatteryLife")
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    private void openAllFiles() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) return;
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception ignored) {
                }
            }
        } else {
            permLauncher.launch(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE});
        }
    }

    private void kickService() {
        Intent i = new Intent(this, FrameService.class);
        startService(i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
        refreshFakeOffSwitch(); // 播放页可能刚把它关掉，这里同步显示真实值
        requestBasePermissionsOnce();
        // 进入页面立即刷一次，并在可见期间每秒兜底刷新（回调丢失/门控变化都能反映）
        uiHandler.removeCallbacks(remoteStateTicker);
        uiHandler.post(remoteStateTicker);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(remoteStateTicker);
        super.onPause();
    }

    /** 首次进入时请求基础权限（媒体读取、通知） */
    private void requestBasePermissionsOnce() {
        if (askedBasePerms) return;
        askedBasePerms = true;
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.READ_MEDIA_IMAGES);
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (!need.isEmpty()) permLauncher.launch(need.toArray(new String[0]));
    }

    /** SeekBar 简化基类 */
    private abstract static class SimpleSeek implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        }

        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
        }
    }
}
