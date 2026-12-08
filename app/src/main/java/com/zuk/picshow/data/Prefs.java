package com.zuk.picshow.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import com.zuk.picshow.model.ScheduleItem;
import com.zuk.picshow.slideshow.Effects;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 全局配置（SharedPreferences 封装）。 */
public class Prefs {

    private static Prefs sInstance;
    private final SharedPreferences sp;

    public static final String MULTI_ONE = "1";
    public static final String MULTI_TWO = "2";
    public static final String MULTI_THREE = "3";
    public static final String MULTI_FOUR = "4";
    public static final String MULTI_AUTO = "auto";

    private Prefs(Context c) {
        sp = c.getApplicationContext().getSharedPreferences("picshow", Context.MODE_PRIVATE);
    }

    public static synchronized Prefs get(Context c) {
        if (sInstance == null) sInstance = new Prefs(c);
        return sInstance;
    }

    /** 底层 SharedPreferences（仅供服务注册/注销设置变更监听） */
    public SharedPreferences raw() {
        return sp;
    }

    // ---------- 照片 ----------

    public String photoDir() {
        return sp.getString("photo_dir", "");
    }

    public void setPhotoDir(String v) {
        sp.edit().putString("photo_dir", v).apply();
    }

    // ---------- 播放 ----------

    public boolean randomOrder() {
        return sp.getBoolean("random_order", true);
    }

    public void setRandomOrder(boolean v) {
        sp.edit().putBoolean("random_order", v).apply();
    }

    /** 每张停留秒数，范围 5..120 */
    public int intervalSec() {
        return clamp(sp.getInt("interval_sec", 10), 5, 120);
    }

    public void setIntervalSec(int v) {
        sp.edit().putInt("interval_sec", clamp(v, 5, 120)).apply();
    }

    /** 启用的切换动效（含 kenburns 显示动效），csv 存储 */
    public Set<String> effects() {
        String csv = sp.getString("effects", null);
        Set<String> out = new LinkedHashSet<>();
        if (!TextUtils.isEmpty(csv)) {
            out.addAll(Arrays.asList(csv.split(",")));
        } else {
            out.addAll(Effects.DEFAULTS);
        }
        // 过滤非法值
        out.retainAll(new LinkedHashSet<>(Arrays.asList(Effects.ALL)));
        if (out.isEmpty()) out.add(Effects.CROSSFADE);
        return out;
    }

    public void setEffects(Set<String> set) {
        if (set == null || set.isEmpty()) {
            set = new LinkedHashSet<>(Effects.DEFAULTS);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        sp.edit().putString("effects", sb.toString()).apply();
    }

    /** 多图模式：1 / 2 / 3 / auto */
    public String multiPhotoMode() {
        return sp.getString("multi_photo", MULTI_AUTO);
    }

    public void setMultiPhotoMode(String v) {
        sp.edit().putString("multi_photo", v).apply();
    }

    // ---------- 播放内容（相片 / 视频 / 混合） ----------

    public static final String PLAY_PHOTOS = "photos";
    public static final String PLAY_VIDEOS = "videos";
    public static final String PLAY_MIXED = "mixed";

    /** 播放内容：默认仅相片（保持既有用户行为） */
    public String playMode() {
        String v = sp.getString("play_mode", PLAY_PHOTOS);
        if (PLAY_VIDEOS.equals(v) || PLAY_MIXED.equals(v)) return v;
        return PLAY_PHOTOS;
    }

    public void setPlayMode(String v) {
        sp.edit().putString("play_mode", v).apply();
    }

    /** 混合模式视频段累计时长阈值（分钟），范围 1..60，默认 10 */
    public int videoSegmentMin() {
        return clamp(sp.getInt("video_segment_min", 10), 1, 60);
    }

    public void setVideoSegmentMin(int v) {
        sp.edit().putInt("video_segment_min", clamp(v, 1, 60)).apply();
    }

    // ---------- 定时 ----------

    public List<ScheduleItem> schedules() {
        return ScheduleItem.decodeList(sp.getString("schedules", "[]"));
    }

    public void saveSchedules(List<ScheduleItem> list) {
        sp.edit().putString("schedules", ScheduleItem.encodeList(list)).apply();
    }

    /** 当前是否有启用的时间段处于生效中 */
    public boolean anyScheduleActiveNow() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        for (ScheduleItem s : schedules()) {
            if (s.isActiveAt(c)) return true;
        }
        return false;
    }

    // ---------- 手动灭屏免打扰 ----------

    /** 手动按电源键灭屏后，暂停自动唤醒（免打扰） */
    public boolean manualOffPauseEnabled() {
        return sp.getBoolean("manual_off_pause", true);
    }

    public void setManualOffPauseEnabled(boolean v) {
        sp.edit().putBoolean("manual_off_pause", v).apply();
    }

    /** 免打扰时长（小时），范围 1..12，默认 4 */
    public int manualOffExemptHours() {
        return clamp(sp.getInt("manual_off_hours", 4), 1, 12);
    }

    public void setManualOffExemptHours(int v) {
        sp.edit().putInt("manual_off_hours", clamp(v, 1, 12)).apply();
    }

    // ---------- 单次播放时长 ----------

    /** 每次亮屏后播放的时长（分钟），范围 5..720，默认 60 */
    public int playDurationMin() {
        return clamp(sp.getInt("play_duration_min", 60), 5, 720);
    }

    public void setPlayDurationMin(int v) {
        sp.edit().putInt("play_duration_min", clamp(v, 5, 720)).apply();
    }

    // ---------- 音乐相册 ----------

    public static final String MUSIC_SEQ = "sequential";     // 顺序播放（播完即停）
    public static final String MUSIC_LOOP = "loop_all";      // 列表循环
    public static final String MUSIC_RANDOM = "random";      // 随机播放
    public static final String MUSIC_REPEAT_ONE = "repeat_one"; // 单曲循环

    public boolean musicEnabled() {
        return sp.getBoolean("music_enabled", false);
    }

    public void setMusicEnabled(boolean v) {
        sp.edit().putBoolean("music_enabled", v).apply();
    }

    public String musicDir() {
        return sp.getString("music_dir", "");
    }

    public void setMusicDir(String v) {
        sp.edit().putString("music_dir", v == null ? "" : v).apply();
    }

    /** 音乐播放模式，默认列表循环 */
    public String musicMode() {
        String v = sp.getString("music_mode", MUSIC_LOOP);
        if (!MUSIC_SEQ.equals(v) && !MUSIC_RANDOM.equals(v)
                && !MUSIC_REPEAT_ONE.equals(v)) return MUSIC_LOOP;
        return v;
    }

    public void setMusicMode(String v) {
        sp.edit().putString("music_mode", v).apply();
    }

    // ---------- 伪灭屏 ----------

    /**
     * 双击暂停时是否改用"伪灭屏"（纯黑 + 最低亮度覆盖层）：
     * 默认 false —— 双击只做暂停，画面定格可见；开启后该分支画面必然不可见，
     * 但播放器仍保留，再次双击仍从暂停位置续播。
     * 键名带 v3：旧版本该键默认 true 且已被写入过，继续沿用会让升级后
     * 仍然黑屏（读不到用户新设置的真实意图），因此换键重来。
     */
    public boolean fakeScreenOff() {
        return sp.getBoolean("fake_screen_off_v3", false);
    }

    public void setFakeScreenOff(boolean v) {
        sp.edit().putBoolean("fake_screen_off_v3", v).apply();
    }

    // ---------- 照片分享 ----------

    /** 是否开启照片分享（开启后监听接收端口并通过 BLE 通告本机可接收） */
    public boolean shareEnabled() {
        return sp.getBoolean("share_enabled", true);
    }

    public void setShareEnabled(boolean v) {
        sp.edit().putBoolean("share_enabled", v).apply();
    }

    /**
     * 是否已弹出过 BLE 广播（BLUETOOTH_ADVERTISE）权限申请：
     * 分享通告与遥控广播都依赖该权限，播放页首次启动时静默申请一次，
     * 避免每次 onResume 反复骚扰
     */
    public boolean advPermAsked() {
        return sp.getBoolean("adv_perm_asked", false);
    }

    public void setAdvPermAsked(boolean v) {
        sp.edit().putBoolean("adv_perm_asked", v).apply();
    }

    // ---------- BLE 遥控播放 ----------

    /** 本机是否正在对外广播"播放中"遥控指令 */
    public boolean remoteAdvertising() {
        return sp.getBoolean("remote_advertising", false);
    }

    public void setRemoteAdvertising(boolean v) {
        sp.edit().putBoolean("remote_advertising", v).apply();
    }

    /**
     * BLE 遥控"接收"开关（默认开启）：关闭后不再启动遥控接收扫描。
     */
    public boolean remoteReceiveEnabled() {
        return sp.getBoolean("remote_receive_enabled", true);
    }

    public void setRemoteReceiveEnabled(boolean v) {
        sp.edit().putBoolean("remote_receive_enabled", v).apply();
    }

    /** 播放/停止指令广播时长（秒，1~30，默认 5） */
    public int remoteAdvDurationSec() {
        return sp.getInt("remote_adv_duration_sec", 5);
    }

    public void setRemoteAdvDurationSec(int sec) {
        sp.edit().putInt("remote_adv_duration_sec",
                Math.max(1, Math.min(30, sec))).apply();
    }

    /** 广播/扫描固定分时复用（实验特性，默认关闭；关闭时行为等价于旧版） */
    public boolean advSlotEnabled() {
        return sp.getBoolean("adv_slot_enabled", false);
    }

    public void setAdvSlotEnabled(boolean v) {
        sp.edit().putBoolean("adv_slot_enabled", v).apply();
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
