package com.zuk.picshow.engine;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.zuk.picshow.data.Prefs;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 音乐相册播放器：跟随播放会话启停（FrameService 驱动）。
 * 支持主流格式（MP3/M4A/AAC/FLAC/WAV/OGG/OPUS，含一层子目录）与
 * 四种播放模式：顺序（播完即停）/ 列表循环 / 随机 / 单曲循环。
 * 音量跟随系统媒体音量；prepare 在后台线程执行避免卡顿。
 */
public class MusicPlayer {

    private static final String TAG = "PicShow.Music";

    private static final Set<String> EXT = new HashSet<>(Arrays.asList(
            "mp3", "m4a", "aac", "flac", "wav", "ogg", "oga", "opus"));

    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Random rnd = new Random();
    private final ExecutorService prep = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "picshow-music");
        t.setDaemon(true);
        return t;
    });

    private MediaPlayer mp;
    private final List<String> playlist = new ArrayList<>();
    private final List<Integer> pool = new ArrayList<>();
    private int poolPos = 0;
    private int index = 0;
    /** 会话要求播放中 */
    private volatile boolean wanted = false;
    /** 上次 start 跳过原因（限频打点用，null=无跳过） */
    private String lastSkipLog;
    /** 顺序模式播完整轮后置位，本次会话不再自动重启 */
    private boolean finished = false;

    private AudioManager am;
    private AudioFocusRequest focusReq;
    private boolean focusHeld = false;

    public MusicPlayer(Context context) {
        this.ctx = context.getApplicationContext();
    }

    /**
     * 会话内幂等启动：FrameService 每次 tick 都会调用，
     * 已在播放/顺序模式已播完时直接返回。
     */
    public synchronized void start() {
        Prefs p = Prefs.get(ctx);
        if (!p.musicEnabled()) {
            // 开关关闭属常态（随每 tick 调用），仅状态变化时打点，避免刷屏
            if (wanted || lastSkipLog == null || !lastSkipLog.equals("off")) {
                lastSkipLog = "off";
                Log.i(TAG, "start skip: music switch off");
            }
            stop();
            return;
        }
        List<String> list = listMusic(p.musicDir());
        if (list.isEmpty()) {
            if (!"empty".equals(lastSkipLog)) {
                lastSkipLog = "empty";
                Log.w(TAG, "start skip: no music files, dir=" + p.musicDir()
                        + " (检查目录权限/扩展名)");
            }
            stop();
            return;
        }
        lastSkipLog = null;
        if (!wanted) {
            // 新会话：重置状态
            wanted = true;
            finished = false;
            playlist.clear();
            playlist.addAll(list);
            index = 0;
            pool.clear();
            poolPos = 0;
            Log.i(TAG, "start: " + list.size() + " tracks, mode=" + p.musicMode());
        }
        if (finished || mp != null) return;
        requestFocus();
        playIndex(index);
    }

    public synchronized void stop() {
        wanted = false;
        finished = false;
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        abandonFocus();
    }

    public boolean isPlaying() {
        try {
            return mp != null && mp.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------- 播放控制 ----------------

    private void playIndex(final int i) {
        if (!wanted || i < 0 || i >= playlist.size()) return;
        index = i;
        final String path = playlist.get(i);
        prep.execute(new Runnable() {
            @Override
            public void run() {
                MediaPlayer m = new MediaPlayer();
                try {
                    m.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build());
                    m.setDataSource(path);
                    m.prepare();
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!wanted) {
                                try { m.release(); } catch (Exception ignored) {}
                                return;
                            }
                            releasePlayer();
                            mp = m;
                            m.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                                @Override
                                public void onCompletion(MediaPlayer mp) {
                                    onTrackDone();
                                }
                            });
                            m.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                                @Override
                                public boolean onError(MediaPlayer mp, int what, int extra) {
                                    Log.w(TAG, "play error: what=" + what + " " + path);
                                    advance();
                                    return true;
                                }
                            });
                            m.start();
                            Log.i(TAG, "playing: " + new File(path).getName()
                                    + " (" + (index + 1) + "/" + playlist.size() + ")");
                        }
                    });
                } catch (Exception e) {
                    try { m.release(); } catch (Exception ignored) {}
                    Log.w(TAG, "prepare failed: " + path + " " + e);
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            advance(); // 坏文件跳下一首
                        }
                    });
                }
            }
        });
    }

    /** 一曲播放完成 / 出错后按模式推进 */
    private void advance() {
        if (!wanted) return;
        String mode = Prefs.get(ctx).musicMode();
        if (Prefs.MUSIC_REPEAT_ONE.equals(mode)) {
            if (mp != null) {
                try {
                    mp.seekTo(0);
                    mp.start();
                    return;
                } catch (Exception ignored) {
                }
            }
            playIndex(index);
            return;
        }
        if (Prefs.MUSIC_RANDOM.equals(mode)) {
            if (poolPos >= pool.size()) {
                pool.clear();
                for (int i = 0; i < playlist.size(); i++) pool.add(i);
                Collections.shuffle(pool, rnd);
                poolPos = 0;
            }
            playIndex(pool.get(poolPos++));
            return;
        }
        int next = index + 1;
        if (next >= playlist.size()) {
            if (Prefs.MUSIC_LOOP.equals(mode)) {
                next = 0;
            } else {
                // 顺序模式：播完即停，本会话不再重启
                finished = true;
                releasePlayer();
                Log.i(TAG, "sequential playlist finished");
                return;
            }
        }
        playIndex(next);
    }

    private void onTrackDone() {
        // 完成回调走 advance；单曲循环也在 advance 中统一处理
        advance();
    }

    private void releasePlayer() {
        if (mp != null) {
            try {
                mp.stop();
            } catch (Exception ignored) {
            }
            try {
                mp.release();
            } catch (Exception ignored) {
            }
            mp = null;
        }
    }

    // ---------------- 音频焦点（礼貌暂停其他播放器） ----------------

    private void requestFocus() {
        if (focusHeld) return;
        try {
            am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioAttributes attr = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            if (Build.VERSION.SDK_INT >= 26) {
                focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attr)
                        .build();
                focusHeld = am.requestAudioFocus(focusReq) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            } else {
                @SuppressWarnings("deprecation")
                int r = am.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
                focusHeld = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            }
        } catch (Exception ignored) {
        }
    }

    private void abandonFocus() {
        try {
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26 && focusReq != null) {
                am.abandonAudioFocusRequest(focusReq);
            } else {
                @SuppressWarnings("deprecation")
                int r = am.abandonAudioFocus(null);
                r = 0; // 老接口无返回值处理
            }
        } catch (Exception ignored) {
        }
        focusHeld = false;
    }

    // ---------------- 乐曲枚举 ----------------

    /** 枚举目录下（含一层子目录）的音乐文件，按文件名排序 */
    public static List<String> listMusic(String dirPath) {
        List<String> out = new ArrayList<>();
        if (dirPath == null || dirPath.isEmpty()) return out;
        File root = new File(dirPath);
        if (!root.isDirectory() || !root.canRead()) return out;

        File[] files = root.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    if (f.isHidden() || f.getName().startsWith(".")) continue;
                    File[] sub = f.listFiles();
                    if (sub != null) {
                        for (File sf : sub) {
                            if (sf.isFile() && isMusic(sf)) out.add(sf.getAbsolutePath());
                        }
                    }
                } else if (isMusic(f)) {
                    out.add(f.getAbsolutePath());
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    private static boolean isMusic(File f) {
        if (f.isHidden()) return false;
        String n = f.getName().toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        if (dot < 0) return false;
        return EXT.contains(n.substring(dot + 1));
    }
}
