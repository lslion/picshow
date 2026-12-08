package com.zuk.picshow.slideshow;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.VideoView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;
import com.zuk.picshow.data.Prefs;
import com.zuk.picshow.data.VideoLoader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 幻灯片播放核心控件。
 * 每次 advance() 取 1~3 张照片组成一"页"，按布局排布后与上一页做动效切换；
 * 开启 Ken Burns 时，展示期间对每张图做缓慢平移缩放。
 */
public class SlideshowView extends FrameLayout {

    private static final long TRANSITION_MS = 900;
    private static final int GAP_DP = 8;
    /** 照片宽高比未知时的默认值（常见 4:3 横照） */
    private static final float DEFAULT_ASPECT = 4f / 3f;

    /** 照片宽高比缓存（path -> w/h），用于多图布局的等比例适配 */
    private static final Map<String, Float> ASPECT_CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService DIM_POOL = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "picshow-dim");
        t.setDaemon(true);
        return t;
    });
    /** 背景模糊线程：只在切页时跑一次，任务量大但单线程足够 */
    private static final ExecutorService BLUR_POOL = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "picshow-blur");
        t.setDaemon(true);
        return t;
    });

    private final Random rnd = new Random();

    /** 最近窗口上限（覆盖最近 1~2 页）：跨轮防首尾重复 + 单张模式避让都依赖它 */
    private static final int RECENT_CAP = 8;
    /** 单张模式避让时最多向后探测的池长度（避免每页全量扫描） */
    private static final int RECENT_SKIP_SCAN = 16;
    /** 上一轮未播余量保留上限（超出部分仍在整轮重洗里，不会丢照片） */
    private static final int CARRY_CAP = 128;

    private List<String> photos = new ArrayList<>();
    private boolean randomOrder = true;
    private String multiMode = Prefs.MULTI_AUTO;
    private int intervalSec = 10;
    private Set<String> effects;

    // 随机池
    private final List<Integer> pool = new ArrayList<>();
    private int poolPos = 0;
    private int seqIndex = 0;
    private String lastShownFirstPath = null;
    /** 最近看过的照片（路径，上限 RECENT_CAP） */
    private final List<String> recentShown = new ArrayList<>();

    // ---- 视频 / 混合播放 ----
    /** 视频/照片切换后的播放器状态回调（BGM 让位用） */
    public interface VideoStateListener {
        void onVideoActiveChanged(boolean active);
    }

    private static final int SEG_NONE = 0;
    private static final int SEG_VIDEO = 1;
    private static final int SEG_PHOTO = 2;

    /** 视频列表（与 photos 分开，各自独立池） */
    private List<String> videos = new ArrayList<>();
    private final List<Integer> videoPool = new ArrayList<>();
    private int videoPos = 0;
    private int videoSeqIndex = 0;
    private final List<String> videoRecent = new ArrayList<>();

    private VideoStateListener videoListener;
    private String playMode = Prefs.PLAY_PHOTOS;
    private int videoSegmentMin = 10;
    /** 混合模式当前段：视频段 / 照片段 */
    private int segment = SEG_NONE;
    /** 视频段累计时长（只在整条视频播完后累加） */
    private long videoSegMs = 0L;
    private long photoSegStartAt = 0L;
    private long photoSegTargetMs = 0L;
    /** 正在播放的视频（null=无） */
    private VideoView currentVideo;
    private long videoStartAt = 0L;
    private long videoExpectMs = 0L;
    private boolean videoActive = false;
    /** 是否已向监听者上报"视频占用中" */
    private boolean videoFlag = false;
    private int videoFailStreak = 0;
    /** 视频连续失败后本次会话停用视频（混合模式自动降级） */
    private boolean videoDisabled = false;
    private boolean focusHeld = false;
    private AudioFocusRequest focusRequest;
    /** 用户双击"暂停"中：视频层与播放器都保留（显示最后一帧），只是不进音频 */
    private boolean pausedVideo = false;
    /** 暂停时刻（uptimeMillis），恢复时把这段时长从超时看门狗里剔除 */
    private long videoPausedAt = 0L;
    /** 暂停时的播放位置（ms）：恢复时必须回到这里，防止部分 ROM 上 pause() 丢位置 */
    private int videoPausedPos = 0;
    /**
     * 本视频段内已经播过的视频。视频总量不足以填满"视频段时长"时，
     * 不再重复播放同一批视频，播完一遍就切到照片段。
     */
    private final HashSet<String> videoSegmentSeen = new HashSet<>();
    /** 本照片段内已经播过的照片（单张模式下多格分组会重复，用它避免重复） */
    private final HashSet<String> photoSegmentSeen = new HashSet<>();

    // ---- 优先播放队列（分享收到的照片先播，播完回到原播放列表） ----
    private final List<String> priorityPhotos = new ArrayList<>();
    /** 分享收到的视频：与照片同样优先播放，播完回到原视频池 */
    private final List<String> priorityVideos = new ArrayList<>();

    private FrameLayout currentLayer;
    private long lastAdvanceAt = 0;

    // ---- 磨砂背景（当前首张照片放大模糊 + 四周变暗，固定不随 Ken Burns 抖动）----
    private ImageView bgView;
    /** 背景代次：快速连播时丢弃过期模糊结果，避免背景错位 */
    private int bgToken = 0;
    private String bgPath;

    public SlideshowView(Context context) {
        super(context);
        initBackground();
    }

    public SlideshowView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        initBackground();
    }

    /** 背景层：磨砂图 + 暗角蒙层；无照片/加载失败时露出深色渐变兜底 */
    private void initBackground() {
        setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF1A1A1A, 0xFF050505}));
        bgView = new ImageView(getContext());
        bgView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // 背景只做装饰，允许裁切填满；前景照片仍由 FIT_CENTER 完整显示
        bgView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        addView(bgView);
        View vignette = new VignetteView(getContext());
        vignette.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        addView(vignette);
    }

    /** 从配置加载播放参数 */
    public void configure(Prefs p) {
        boolean wasRandom = randomOrder;
        String wasPlayMode = playMode;
        randomOrder = p.randomOrder();
        multiMode = p.multiPhotoMode();
        intervalSec = p.intervalSec();
        effects = p.effects();
        playMode = p.playMode();
        videoSegmentMin = p.videoSegmentMin();
        if (!wasPlayMode.equals(playMode)) resetSegment();
        if (wasRandom == randomOrder) return;
        if (randomOrder) {
            // 切到随机：池内索引与当前列表不一致就丢弃，下一轮按最近窗口重建
            if (!poolUsable()) {
                pool.clear();
                poolPos = 0;
            }
            if (!videoPoolUsable()) {
                videoPool.clear();
                videoPos = 0;
            }
        } else {
            // 切到有序：对齐到"当前显示照片"的下一位，避免从旧位置跳回
            alignSeqToCurrent();
            alignVideoSeqToCurrent();
        }
    }

    /** 混合段状态复位（切换播放内容/目录时） */
    private void resetSegment() {
        segment = SEG_NONE;
        videoSegMs = 0L;
        photoSegStartAt = 0L;
        photoSegTargetMs = 0L;
        videoFailStreak = 0;
        videoDisabled = false;
    }

    private boolean videoPoolUsable() {
        if (videos.isEmpty() || videoPool.isEmpty()) return false;
        for (int i = 0; i < videoPool.size(); i++) {
            int v = videoPool.get(i);
            if (v < 0 || v >= videos.size()) return false;
        }
        return true;
    }

    private void alignVideoSeqToCurrent() {
        if (videos.isEmpty()) {
            videoSeqIndex = 0;
            return;
        }
        String cur = lastShownFirstPath;
        int idx = cur == null ? -1 : videos.indexOf(cur);
        videoSeqIndex = idx < 0 ? 0 : (idx + 1) % videos.size();
    }

    public void setVideoListener(VideoStateListener l) {
        videoListener = l;
    }

    /** 池内索引是否都对当前 photos 有效（模式切换校验用） */
    private boolean poolUsable() {
        if (photos.isEmpty() || pool.isEmpty()) return false;
        for (int i = 0; i < pool.size(); i++) {
            int v = pool.get(i);
            if (v < 0 || v >= photos.size()) return false;
        }
        return true;
    }

    private void alignSeqToCurrent() {
        if (photos.isEmpty()) {
            seqIndex = 0;
            return;
        }
        String cur = lastShownFirstPath;
        int idx = cur == null ? -1 : photos.indexOf(cur);
        seqIndex = idx < 0 ? 0 : (idx + 1) % photos.size();
    }

    /**
     * 更新播放列表。随机轮次按"集合差异"增量维护：
     *  - 内容未变（onResume 反复刷新）→ 不重置，随机进度原样保留；
     *  - 纯追加 → 保留 pool/poolPos，新索引随机插入待播区；
     *  - 删除 → 只从池里摘除对应索引并修正 poolPos，其余不变。
     */
    public void setPhotos(List<String> list) {
        List<String> next = list == null ? new ArrayList<String>() : list;
        if (photos.isEmpty()) {
            photos = new ArrayList<>(next);
            pool.clear();
            poolPos = 0;
            seqIndex = 0;
            for (String p : photos) requestAspect(p);
            return;
        }
        applyPhotoDelta(next);
        // 预热照片宽高比缓存（异步，仅读 header 不解码像素；已缓存的直接跳过）
        for (String p : photos) requestAspect(p);
    }

    /** 按路径集合差异增量合并 photos，保持随机池与顺序指针可用 */
    private void applyPhotoDelta(List<String> next) {
        HashSet<String> nextSet = new HashSet<>(next);
        HashSet<String> oldSet = new HashSet<>(photos);
        // 保留仍存在的；优先队列里"已接收但扫描可能还没看到"的照片不能丢
        List<String> merged = new ArrayList<>(Math.max(photos.size(), next.size()));
        for (String p : photos) {
            if (nextSet.contains(p) || priorityPhotos.contains(p)) merged.add(p);
        }
        HashSet<String> kept = new HashSet<>(merged);
        for (String p : next) {
            if (!kept.contains(p)) {
                kept.add(p);
                merged.add(p);
            }
        }
        if (merged.equals(photos)) return; // 内容/顺序都没变：随机轮次原样保留

        // 旧索引 → 新索引映射（只算一次，不做每页全量扫描）
        HashMap<String, Integer> newIdx = new HashMap<>(merged.size() * 2);
        for (int i = 0; i < merged.size(); i++) newIdx.put(merged.get(i), i);

        List<Integer> mapped = new ArrayList<>(pool.size());
        int consumed = 0;
        for (int i = 0; i < pool.size(); i++) {
            Integer m = newIdx.get(photos.get(pool.get(i)));
            if (m != null) {
                mapped.add(m);
                if (i < poolPos) consumed++;
            }
        }
        if (consumed > mapped.size()) consumed = mapped.size();

        // 新增照片打乱后插到已播位置之后：收到/新放入的照片尽快进入随机轮次
        List<Integer> added = new ArrayList<>();
        for (int i = 0; i < merged.size(); i++) {
            if (!oldSet.contains(merged.get(i))) added.add(i);
        }
        Collections.shuffle(added, rnd);

        if (mapped.isEmpty()) {
            // 整个列表被换掉：交给下一次 refillPool 重建（带最近窗口保护）
            pool.clear();
            poolPos = 0;
        } else {
            pool.clear();
            pool.addAll(mapped.subList(0, consumed));
            pool.addAll(added);
            pool.addAll(mapped.subList(consumed, mapped.size()));
            poolPos = consumed;
        }

        // 顺序指针映射到新列表，保持有序播放位置连续
        if (seqIndex >= 0 && seqIndex < photos.size()) {
            Integer m = newIdx.get(photos.get(seqIndex));
            int oldSeq = seqIndex;
            seqIndex = m != null ? m : Math.min(oldSeq, Math.max(0, merged.size() - 1));
        } else {
            seqIndex = 0;
        }
        if (merged.isEmpty() || seqIndex >= merged.size()) seqIndex = 0;

        HashSet<String> dropped = new HashSet<>(oldSet);
        dropped.removeAll(kept);
        photos = merged;
        if (!dropped.isEmpty()) {
            recentShown.removeAll(dropped);
            priorityPhotos.removeAll(dropped);
            if (lastShownFirstPath != null && dropped.contains(lastShownFirstPath)) {
                lastShownFirstPath = null;
            }
        }
    }

    /**
     * 更新媒体列表：照片沿用既有增量维护，视频走独立的视频池。
     * 两个列表都按"集合差异"更新，列表未变化时不打断随机轮次。
     */
    public void setMedia(List<String> photoList, List<String> videoList) {
        setPhotos(photoList);
        applyVideoDelta(videoList == null ? new ArrayList<String>() : videoList);
        for (String v : videos) requestAspect(v);
    }

    /** 视频列表增量合并（与照片池同样的索引映射思路，互不干扰） */
    private void applyVideoDelta(List<String> next) {
        HashSet<String> nextSet = new HashSet<>(next);
        HashSet<String> oldSet = new HashSet<>(videos);
        List<String> merged = new ArrayList<>(Math.max(videos.size(), next.size()));
        for (String p : videos) {
            if (nextSet.contains(p)) merged.add(p);
        }
        HashSet<String> kept = new HashSet<>(merged);
        for (String p : next) {
            if (!kept.contains(p)) {
                kept.add(p);
                merged.add(p);
            }
        }
        if (merged.equals(videos)) return; // 视频列表未变化：保留视频轮次

        // 列表有变化：清掉"连续失败停用"状态，给新加入的视频一次机会
        videoFailStreak = 0;
        videoDisabled = false;

        HashMap<String, Integer> newIdx = new HashMap<>(merged.size() * 2);
        for (int i = 0; i < merged.size(); i++) newIdx.put(merged.get(i), i);

        List<Integer> mapped = new ArrayList<>(videoPool.size());
        int consumed = 0;
        for (int i = 0; i < videoPool.size(); i++) {
            Integer m = newIdx.get(videos.get(videoPool.get(i)));
            if (m != null) {
                mapped.add(m);
                if (i < videoPos) consumed++;
            }
        }
        if (consumed > mapped.size()) consumed = mapped.size();

        List<Integer> added = new ArrayList<>();
        for (int i = 0; i < merged.size(); i++) {
            if (!oldSet.contains(merged.get(i))) added.add(i);
        }
        Collections.shuffle(added, rnd);

        if (mapped.isEmpty()) {
            videoPool.clear();
            videoPos = 0;
        } else {
            videoPool.clear();
            videoPool.addAll(mapped.subList(0, consumed));
            videoPool.addAll(added);
            videoPool.addAll(mapped.subList(consumed, mapped.size()));
            videoPos = consumed;
        }

        if (videoSeqIndex >= 0 && videoSeqIndex < videos.size()) {
            Integer m = newIdx.get(videos.get(videoSeqIndex));
            int oldSeq = videoSeqIndex;
            videoSeqIndex = m != null ? m : Math.min(oldSeq, Math.max(0, merged.size() - 1));
        } else {
            videoSeqIndex = 0;
        }
        if (merged.isEmpty() || videoSeqIndex >= merged.size()) videoSeqIndex = 0;

        HashSet<String> dropped = new HashSet<>(oldSet);
        dropped.removeAll(kept);
        videos = merged;
        if (!dropped.isEmpty()) videoRecent.removeAll(dropped);
        if (videos.isEmpty()) {
            videoPool.clear();
            videoPos = 0;
        }
    }

    public boolean hasPhotos() {
        // 跟随播放内容设置：仅相片模式只看照片；其余模式看两类媒体是否可用
        if (Prefs.PLAY_VIDEOS.equals(playMode)) return !videos.isEmpty();
        if (Prefs.PLAY_MIXED.equals(playMode)) return !photos.isEmpty() || !videos.isEmpty();
        return !photos.isEmpty();
    }

    /**
     * 分享收到新照片：加入优先播放队列（按接收顺序），下一页起先播
     * 收到的照片，播完无缝回到原播放列表（随机池/顺序指针不动，原地
     * 续播）；照片同时并入主列表（不动池，正常轮播下一轮再纳入）。
     * 正在播放时立即切到收到的照片。
     */
    public void enqueuePriorityPhotos(List<String> list) {
        if (list == null || list.isEmpty()) return;
        boolean added = false;
        boolean videoAdded = false;
        for (String p : list) {
            if (p == null) continue;
            // 分享收到视频时不能塞进照片池：走照片渲染路径必然解码失败，
            // 需要进独立的视频池，并按"刚收到的优先播"插到优先队列
            if (VideoLoader.isVideoPath(p)) {
                if (!videos.contains(p)) videos.add(p);
                if (!priorityVideos.contains(p)) {
                    priorityVideos.add(p);
                    videoAdded = true;
                }
                requestAspect(p);
                continue;
            }
            if (priorityPhotos.contains(p)) continue;
            priorityPhotos.add(p);
            added = true;
            requestAspect(p);
            if (!photos.contains(p)) photos.add(p);
        }
        if (videoAdded) {
            videoFailStreak = 0;
            videoDisabled = false;
        }
        if (videoAdded && !videoActive) {
            // 收到视频：像照片一样立即插播。"仅相片"模式下视频本不该播，
            // 留在视频池等用户切到含视频的模式再轮播
            String m = effectiveMode(!photos.isEmpty(), !videos.isEmpty());
            if (Prefs.PLAY_VIDEOS.equals(m)) {
                lastAdvanceAt = 0L;
                advance();
                return;
            }
            if (Prefs.PLAY_MIXED.equals(m)) {
                // 照片段收到视频：立即插入一个视频段先播收到的视频
                enterVideoSegment();
                lastAdvanceAt = 0L;
                advance();
                return;
            }
        }
        if (added && currentLayer != null) {
            lastAdvanceAt = 0; // 绕过 500ms 连点保护，立即切到收到的照片
            advance();
        }
    }

    public int photoCount() {
        return photos.size();
    }

    /** 翻到下一页（UI 线程调用）；视频由播放完成回调驱动，不按间隔切断 */
    public void advance() {
        if (!hasPhotos()) {
            // 无任何可播媒体（含"仅视频"但目录无视频）：清掉残留画面，露出空态，避免停顿在旧帧
            if (currentLayer != null) {
                cancelLayer(currentLayer);
                removeView(currentLayer);
                currentLayer = null;
            }
            setVideoFlag(false);
            return;
        }
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) {
            post(new Runnable() {
                @Override
                public void run() {
                    advance();
                }
            });
            return;
        }
        long now = SystemClock.uptimeMillis();
        // 用户双击暂停中：任何 tick 都不许推进/看门狗，否则会直接把暂停的这一条
        // 当成"超时未完成"切到下一个视频（恢复时表现为直接跳条）
        if (pausedVideo) {
            android.util.Log.i("PicShow.Slide", "advance skipped: paused");
            return;
        }
        // 视频播放中：定时 tick 只做超时守护，不切页
        if (videoActive) {
            long limit = videoExpectMs > 0 ? videoExpectMs + 5000L : 30000L;
            if (currentVideo != null && now - videoStartAt > limit) {
                android.util.Log.i("PicShow.Slide", "video watchdog timeout: expect=" + videoExpectMs
                        + " elapsed=" + (now - videoStartAt));
                onVideoFinished(currentVideo, false);
            }
            return;
        }
        if (now - lastAdvanceAt < 500) return; // 防止连点

        boolean hasPhoto = !photos.isEmpty();
        boolean hasVideo = !videos.isEmpty();
        String mode = effectiveMode(hasPhoto, hasVideo);

        // 混合模式：先确定当前段；视频段/仅视频 → 取视频
        if (Prefs.PLAY_MIXED.equals(mode)) ensureSegment(hasPhoto, hasVideo);
        if (Prefs.PLAY_VIDEOS.equals(mode)
                || (Prefs.PLAY_MIXED.equals(mode) && segment == SEG_VIDEO)) {
            lastAdvanceAt = now;
            playNextVideo();
            return;
        }
        // 混合模式的照片段：按"视频段实际时长"到点切换回视频段。
        // 另外，照片总量不足以填满照片段时长时（全部播一遍的耗时 < 段时长），
        // 本轮播完一遍就切回视频段，不重复播放同一批照片。
        if (Prefs.PLAY_MIXED.equals(mode) && photoSegStartAt > 0) {
            boolean timeUp = now - photoSegStartAt >= photoSegTargetMs;
            boolean photosExhausted = !photos.isEmpty()
                    && photoSegmentSeen.size() >= photos.size()
                    && photoSegmentSeen.size() * intervalSec * 1000L < photoSegTargetMs;
            if (timeUp || photosExhausted) {
                if (photosExhausted && !timeUp) {
                    android.util.Log.i("PicShow.Slide", "photo segment finished early: seen="
                            + photoSegmentSeen.size() + "/" + photos.size()
                            + " elapsed=" + (now - photoSegStartAt));
                }
                enterVideoSegment();
                lastAdvanceAt = now;
                playNextVideo();
                return;
            }
        }

        lastAdvanceAt = now;
        setVideoFlag(false); // 回到照片：允许 BGM 恢复（视频期间已停）
        int n = pickGroupSize();
        List<String> group = nextGroup(n);
        if (group.isEmpty()) return;
        photoSegmentSeen.addAll(group); // 记录本轮已播照片
        updateBackground(group.get(0));

        FrameLayout layer = buildLayer(group, w, h);
        String effect = pickEffect();
        transition(currentLayer, layer, effect);
        currentLayer = layer;
    }

    /**
     * 用户点按屏幕：立即切下一项。
     * 视频播放中 advance() 只做超时看门狗、不切页（避免按间隔切断视频），
     * 所以这里先停掉当前视频（用户主动跳过，不计入视频段累计时长），
     * 再走既有池规则取下一项（下一个视频 / 下一张照片）。
     */
    public void userNext() {
        if (!hasPhotos()) return;
        if (videoActive) {
            releaseVideo(); // stopPlayback 不触发 onCompletion，本条时长不会计入视频段
            lastAdvanceAt = 0L;
        }
        advance();
    }

    /**
     * 用户双击"暂停"：只暂停解码，保留播放器、SurfaceView 与最后一帧。
     * 暂停位置单独记下来——部分 ROM 的 pause() 会丢失位置或让 start() 无效，
     * 恢复时用它兜底 seek。
     */
    public void pausePlayback() {
        if (!videoActive || currentVideo == null) return;
        videoPausedPos = safePosition(currentVideo);
        try {
            currentVideo.pause(); // VideoView.pause() 保留最后一帧
        } catch (Exception ignored) {
        }
        pausedVideo = true;
        videoPausedAt = SystemClock.uptimeMillis();
        abandonAudioFocus(); // 暂停期间无声、也让出焦点给别的应用
    }

    /**
     * 用户双击"继续"：从暂停位置续播当前视频（不换下一条、不从头）。
     * 返回 true 表示播放器仍在、已尝试续播（调用方不要再 advance()）；
     * 返回 false 表示当前不是暂停的视频（照片页 / 已被硬停止）。
     */
    public boolean resumePlayback() {
        if (!pausedVideo || currentVideo == null) {
            pausedVideo = false;
            return false;
        }
        pausedVideo = false;
        long pausedMs = SystemClock.uptimeMillis() - videoPausedAt;
        if (pausedMs > 0) videoStartAt += pausedMs; // 暂停时长不计入超时看门狗
        requestAudioFocus();
        VideoView vv = currentVideo;
        android.util.Log.i("PicShow.Slide", "resumePlayback: pos=" + videoPausedPos
                + " pausedMs=" + pausedMs + " tag=" + vv.getTag());
        try {
            vv.start(); // 从暂停位置继续
        } catch (Exception ignored) {
        }
        // 部分 ROM 上 pause() 后 start() 无效或回到 0：用记录的位置兜底
        if (!vv.isPlaying()) {
            android.util.Log.w("PicShow.Slide", "start() 未生效，seekTo(" + videoPausedPos
                    + ") 后重试，currentPos=" + safePosition(vv));
            if (videoPausedPos > 0) {
                try {
                    vv.seekTo(videoPausedPos);
                } catch (Exception ignored) {
                }
            }
            try {
                vv.start();
            } catch (Exception ignored) {
            }
        }
        android.util.Log.i("PicShow.Slide", "resumePlayback done: playing=" + vv.isPlaying());
        // 播放器仍在：即使 start() 无效也不切换条目，看门狗已被 pausedVideo 期间的
        // videoStartAt 平移保护，交给 OnCompletion 自然推进，避免"恢复=跳下一条"
        return true;
    }

    /** 当前是否正在播视频（MainActivity 用于区分暂停对象） */
    public boolean isVideoActive() {
        return videoActive;
    }

    /** 守屏状态查询（仅日志/诊断用） */
    public boolean keepScreenOn() {
        return getKeepScreenOn();
    }

    /** 当前视频路径（暂停/恢复校验用；null=未播视频） */
    public String currentVideoPath() {
        if (currentVideo == null) return null;
        Object tag = currentVideo.getTag();
        return tag instanceof String ? (String) tag : null;
    }

    private static int safePosition(VideoView vv) {
        try {
            int p = vv.getCurrentPosition();
            return p > 0 ? p : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 双击暂停时：只暂停解码，不释放播放器/SurfaceView（画面定格在最后一帧）。
     * 若此刻还没拿到 Prepared（start() 还没调用）就不必 pause，
     * OnPreparedListener 会因 pausedVideo=true 而不自动起播。
     */
    public void suspendVideo() {
        if (videoActive && currentVideo != null) {
            videoPausedPos = safePosition(currentVideo);
            if (currentVideo.isPlaying()) {
                try {
                    currentVideo.pause();
                } catch (Exception ignored) {
                }
            }
        }
        pausedVideo = true;
        videoPausedAt = SystemClock.uptimeMillis();
        abandonAudioFocus();
    }

    /** 停止并清理（页面退出/销毁） */
    public void stop() {
        releaseVideo();
        setVideoFlag(false);
        cancelLayer(currentLayer);
        removeView(currentLayer);
        currentLayer = null;
    }

    /**
     * 外部要求停止当前视频（灭屏/切后台/遥控停止/删除当前视频）：
     * 释放播放器与音频焦点并恢复 BGM 决策，保留当前画面。
     */
    public void stopVideo() {
        releaseVideo();
        setVideoFlag(false);
    }

    // ---------------- 视频播放 ----------------

    /** 按播放内容设置裁掉不存在的媒体类型，并在必要时降级 */
    private String effectiveMode(boolean hasPhoto, boolean hasVideo) {
        if (videoDisabled) hasVideo = false;
        if (Prefs.PLAY_VIDEOS.equals(playMode)) {
            if (hasVideo) return Prefs.PLAY_VIDEOS;
            return hasPhoto ? Prefs.PLAY_PHOTOS : Prefs.PLAY_VIDEOS; // 仅视频但无视频 → 降级
        }
        if (Prefs.PLAY_MIXED.equals(playMode)) {
            if (hasVideo && hasPhoto) return Prefs.PLAY_MIXED;
            if (hasVideo) return Prefs.PLAY_VIDEOS;
            return Prefs.PLAY_PHOTOS;
        }
        return Prefs.PLAY_PHOTOS;
    }

    private void ensureSegment(boolean hasPhoto, boolean hasVideo) {
        if (!hasVideo) {
            segment = SEG_PHOTO; // 只有照片：不空等视频段
            return;
        }
        if (!hasPhoto) {
            segment = SEG_VIDEO; // 只有视频：连续播视频
            return;
        }
        if (segment == SEG_NONE) {
            segment = SEG_VIDEO;
            photoSegStartAt = 0L;
        }
    }

    private void enterVideoSegment() {
        segment = SEG_VIDEO;
        videoSegMs = 0L;
        photoSegStartAt = 0L;
        videoSegmentSeen.clear(); // 新视频段：重置"本轮已播"集合
    }

    private void enterPhotoSegment() {
        segment = SEG_PHOTO;
        photoSegTargetMs = Math.max(1000L, videoSegMs); // 照片段与视频段实际时长一致
        videoSegMs = 0L;
        photoSegStartAt = SystemClock.uptimeMillis();
        photoSegmentSeen.clear(); // 新照片段：重置"本轮已播"集合
        setVideoFlag(false);
    }

    /** 播放下一段视频；池空则降级 */
    private void playNextVideo() {
        String path = nextVideoPath();
        if (path == null) {
            if (Prefs.PLAY_MIXED.equals(playMode) && !photos.isEmpty() && !videos.isEmpty()) {
                // 本轮视频已全部播完（视频总量不足以填满视频段时长）：
                // 正常结束视频段，直接切到照片段，不判为失败、不重复播放
                android.util.Log.i("PicShow.Slide", "video segment finished early: played="
                        + videoSegmentSeen.size() + "/" + videos.size()
                        + " segMs=" + videoSegMs);
                enterPhotoSegment();
                lastAdvanceAt = 0L;
                advance();
                return;
            }
            videoDisabled = true;
            segment = SEG_PHOTO;
            setVideoFlag(false);
            lastAdvanceAt = 0L;
            advance();
            return;
        }
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) {
            post(new Runnable() {
                @Override
                public void run() {
                    advance();
                }
            });
            return;
        }

        FrameLayout layer = new FrameLayout(getContext());
        layer.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        final VideoView vv = new VideoView(getContext());
        // VideoView.onMeasure 在 EXACT/EXACT 下会把自身测成"按视频宽高比缩放后"的尺寸
        //（宽或高小于父容器），必须显式 gravity=CENTER，否则 FrameLayout 默认按
        // left/top 摆放 → 画面贴上边、下方留大片空白。
        vv.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        vv.setTag(path);
        layer.addView(vv);

        currentVideo = vv;
        videoActive = true;
        videoStartAt = SystemClock.uptimeMillis();
        videoExpectMs = 0L;
        android.util.Log.i("PicShow.Slide", "playNextVideo: " + path);
        rememberVideoShown(path);
        requestAudioFocus();
        setVideoFlag(true); // 先停 BGM，再起视频

        vv.setOnPreparedListener(mp -> {
            if (vv != currentVideo) {
                try {
                    vv.stopPlayback();
                } catch (Exception ignored) {
                }
                return;
            }
            videoExpectMs = Math.max(0L, vv.getDuration());
            if (!pausedVideo) vv.start(); // 若在 prepare 期间被暂停，必须保持定格
        });
        vv.setOnCompletionListener(mp -> {
            if (pausedVideo) return; // 暂停期间不推进（部分 ROM pause 会误报 completion）
            onVideoFinished(vv, true);
        });
        vv.setOnErrorListener((mp, what, extra) -> {
            if (pausedVideo) return true; // 暂停引起的错误不换条，恢复时再判定
            onVideoFinished(vv, false);
            return true;
        });

        // 视频页不做 alpha 动效（SurfaceView 透明不可靠），直接硬切
        transition(currentLayer, layer, Effects.NONE);
        currentLayer = layer;
        vv.setVideoPath(path);
    }

    /** 视频播完/出错：累计时长、决定段切换并推进下一页 */
    private void onVideoFinished(VideoView vv, boolean completed) {
        if (vv != currentVideo) return;
        long now = SystemClock.uptimeMillis();
        long dur = 0L;
        try {
            dur = vv.getDuration();
        } catch (Exception ignored) {
        }
        if (dur <= 0) dur = now - videoStartAt; // 兜底用实际观看时长
        releaseVideo();

        if (completed) {
            videoFailStreak = 0;
            videoSegMs += dur; // 整条播完才累计（不切断视频）
            if (Prefs.PLAY_MIXED.equals(playMode) && !photos.isEmpty() && !videos.isEmpty()
                    && segment == SEG_VIDEO
                    && videoSegMs >= videoSegmentMin * 60000L) {
                enterPhotoSegment();
            }
        } else if (++videoFailStreak >= 3) {
            videoDisabled = true; // 连续 3 次失败：本次会话降级，避免死循环
        }
        lastAdvanceAt = 0L; // 视频结束立即换页，绕过 500ms 连点保护
        advance();
    }

    /** 取下一个视频（随机/有序各自独立池） */
    private String nextVideoPath() {
        if (videos.isEmpty()) return null;
        // 分享刚收到的视频优先播完（播完回落到原视频池，不打断既有轮次）
        while (!priorityVideos.isEmpty()) {
            String p = priorityVideos.remove(0);
            if (videos.contains(p)) {
                videoSegmentSeen.add(p);
                return p;
            }
        }
        // 混合模式：视频总量不足以填满视频段时长时，本轮把每个视频播一遍就结束，
        // 不重复播放（全部播完返回 null，由调用方切到照片段）。
        // 仅视频模式没有"段"的概念，按原规则循环。
        boolean noRepeat = Prefs.PLAY_MIXED.equals(playMode)
                && !photos.isEmpty() && videoSegmentSeen.size() >= videos.size();
        if (noRepeat) return null;

        String picked = null;
        for (int guard = 0; guard <= videos.size(); guard++) {
            String p;
            if (!randomOrder) {
                p = videos.get(videoSeqIndex);
                videoSeqIndex = (videoSeqIndex + 1) % videos.size();
            } else {
                if (videoPos >= videoPool.size()) refillVideoPool();
                if (videoPool.isEmpty()) return null;
                skipRecentInVideoPool();
                p = videos.get(videoPool.get(videoPos++));
            }
            if (!noRepeat || !videoSegmentSeen.contains(p)) {
                picked = p;
                break;
            }
            // 本轮已播过：继续取，直到找到一个没播过的或取尽
        }
        if (picked == null) return null;
        videoSegmentSeen.add(picked);
        return picked;
    }

    /** 视频池重建：未播余量优先 + 最近窗口推到池尾（与照片池规则一致） */
    private void refillVideoPool() {
        if (videos.isEmpty()) {
            videoPool.clear();
            videoPos = 0;
            return;
        }
        int from = Math.min(videoPos, videoPool.size());
        int to = Math.min(videoPool.size(), from + CARRY_CAP);
        List<Integer> carry = new ArrayList<>();
        for (int i = from; i < to; i++) carry.add(videoPool.get(i));
        HashSet<Integer> carrySet = new HashSet<>(carry);
        HashSet<String> recentSet = new HashSet<>(videoRecent);

        List<Integer> fresh = new ArrayList<>(videos.size());
        List<Integer> recent = new ArrayList<>();
        for (int i = 0; i < videos.size(); i++) {
            if (carrySet.contains(i)) continue;
            if (recentSet.contains(videos.get(i))) recent.add(i);
            else fresh.add(i);
        }
        Collections.shuffle(fresh, rnd);
        Collections.shuffle(recent, rnd);

        videoPool.clear();
        videoPool.addAll(carry);
        videoPool.addAll(fresh);
        videoPool.addAll(recent);
        videoPos = 0;
    }

    private void rememberVideoShown(String path) {
        videoRecent.remove(path);
        videoRecent.add(path);
        while (videoRecent.size() > RECENT_CAP) videoRecent.remove(0);
        lastShownFirstPath = path;
    }

    private void skipRecentInVideoPool() {
        if (videoRecent.isEmpty() || videoPool.size() < 2) return;
        if (!videoRecent.contains(videos.get(videoPool.get(videoPos)))) return;
        int limit = Math.min(videoPool.size(), videoPos + RECENT_SKIP_SCAN);
        for (int pos = videoPos + 1; pos < limit; pos++) {
            if (!videoRecent.contains(videos.get(videoPool.get(pos)))) {
                Collections.swap(videoPool, videoPos, pos);
                return;
            }
        }
    }

    private void releaseVideo() {
        VideoView vv = currentVideo;
        currentVideo = null;
        videoActive = false;
        videoExpectMs = 0L;
        pausedVideo = false; // 播放器已被释放，暂停态一并失效
        if (vv != null) {
            // VideoView 内部注册的 MediaPlayer.OnPreparedListener 会先于我们自己的
            // listener 调用 getVideoWidth()/getVideoHeight()。若此刻 MediaPlayer 已被
            // stopPlayback() 释放、而 MEDIA_PREPARED 消息还在主线程队列里，
            // 该回调就会抛 IllegalStateException（VideoView.java:504）导致进程崩溃，
            // 典型场景：设置页 onPause 释放视频 → 返回播放页立刻重新 prepare。
            // 用 post 推迟到当前消息队列尾部，让已排队的 prepared/error 先处理完。
            Runnable stop = new Runnable() {
                @Override
                public void run() {
                    try {
                        vv.setOnPreparedListener(null);
                        vv.stopPlayback();
                    } catch (Exception ignored) {
                    }
                }
            };
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                post(stop);
            } else {
                vv.post(stop);
            }
        }
        abandonAudioFocus();
    }

    private void setVideoFlag(boolean on) {
        if (videoFlag == on) return;
        videoFlag = on;
        if (videoListener != null) videoListener.onVideoActiveChanged(on);
    }

    @SuppressWarnings("deprecation")
    private void requestAudioFocus() {
        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        if (am == null || focusHeld) return;
        int r;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(focus -> {
                    })
                    .build();
            r = am.requestAudioFocus(focusRequest);
        } else {
            r = am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        focusHeld = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    @SuppressWarnings("deprecation")
    private void abandonAudioFocus() {
        if (!focusHeld) return;
        focusHeld = false;
        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest != null) am.abandonAudioFocusRequest(focusRequest);
            focusRequest = null;
        } else {
            am.abandonAudioFocus(null);
        }
    }

    // ---------------- 当前照片定位与移除 ----------------

    /** 返回当前显示页中命中 (x,y) 的照片路径（多图页按位置判定），未命中返回 null */
    public String photoAt(float x, float y) {
        if (currentLayer == null) return null;
        for (int i = currentLayer.getChildCount() - 1; i >= 0; i--) {
            View v = currentLayer.getChildAt(i);
            if (x >= v.getLeft() && x <= v.getRight()
                    && y >= v.getTop() && y <= v.getBottom()) {
                Object tag = v.getTag();
                if (tag instanceof String) return (String) tag;
            }
        }
        return null;
    }

    /** 当前页第一张照片路径（命中检测落空时兜底） */
    public String currentFirstPath() {
        return lastShownFirstPath;
    }

    /** 从播放列表移除一张媒体（照片或视频）；若正显示它则立即翻页 */
    public void removePhoto(String path) {
        if (path == null) return;
        boolean isVideo = videos.indexOf(path) >= 0;
        if (isVideo) {
            int vIdx = videos.indexOf(path);
            videos.remove(vIdx);
            adjustVideoPoolAfterRemove(vIdx);
            videoRecent.remove(path);
            priorityVideos.remove(path);
            videoSegmentSeen.remove(path);
            if (videos.isEmpty()) {
                videoPool.clear();
                videoPos = 0;
                videoSeqIndex = 0;
            }
        } else {
            int idx = photos.indexOf(path);
            if (idx < 0) return;
            photos.remove(idx);
            if (photos.isEmpty()) {
                pool.clear();
                poolPos = 0;
                seqIndex = 0;
            } else {
                // 只摘除被删索引，随机轮次其余进度保留（避免与随后的刷新双重清池）
                for (int i = pool.size() - 1; i >= 0; i--) {
                    int v = pool.get(i);
                    if (v == idx) {
                        pool.remove(i);
                        if (i < poolPos) poolPos--;
                    } else if (v > idx) {
                        pool.set(i, v - 1);
                    }
                }
                if (poolPos > pool.size()) poolPos = pool.size();
                if (idx < seqIndex) seqIndex--;
                if (seqIndex >= photos.size()) seqIndex = 0;
            }
            recentShown.remove(path);
            priorityPhotos.remove(path);
        }
        if (path.equals(lastShownFirstPath)) lastShownFirstPath = null;
        boolean showing = false;
        if (currentLayer != null) {
            for (int i = 0; i < currentLayer.getChildCount(); i++) {
                if (path.equals(currentLayer.getChildAt(i).getTag())) {
                    showing = true;
                    break;
                }
            }
        }
        if (showing) {
            // 正在播放的媒体被删：先释放视频播放器/音频焦点，再前进；
            // BGM 恢复交给 advance()（下一项是视频则继续保持静音）
            if (isVideo) releaseVideo();
            lastAdvanceAt = 0L;
            advance(); // 被删的是正在显示的媒体，立即换页
        }
    }

    /** 删除视频后修正视频池索引与指针 */
    private void adjustVideoPoolAfterRemove(int idx) {
        if (videos.isEmpty()) {
            videoPool.clear();
            videoPos = 0;
            videoSeqIndex = 0;
            return;
        }
        for (int i = videoPool.size() - 1; i >= 0; i--) {
            int v = videoPool.get(i);
            if (v == idx) {
                videoPool.remove(i);
                if (i < videoPos) videoPos--;
            } else if (v > idx) {
                videoPool.set(i, v - 1);
            }
        }
        if (videoPos > videoPool.size()) videoPos = videoPool.size();
        if (idx < videoSeqIndex) videoSeqIndex--;
        if (videoSeqIndex >= videos.size()) videoSeqIndex = 0;
    }

    // ---------------- 选片 ----------------

    private int pickGroupSize() {
        if (Prefs.MULTI_ONE.equals(multiMode)) return 1;
        if (Prefs.MULTI_TWO.equals(multiMode)) return 2;
        if (Prefs.MULTI_THREE.equals(multiMode)) return 3;
        if (Prefs.MULTI_FOUR.equals(multiMode)) return 4;
        // auto：1 张 40% / 2 张 25% / 3 张 20% / 4 张 15%
        float r = rnd.nextFloat();
        if (r < 0.40f) return 1;
        if (r < 0.65f) return 2;
        if (r < 0.85f) return 3;
        return 4;
    }

    private List<String> nextGroup(int n) {
        List<String> group = new ArrayList<>(n);
        // 优先播放队列：分享收到的照片先播——同朝向优先凑页（与主列表
        // 分组规则一致，避免横竖混排页），本页装不下的留在队列继续；
        // 播完回到原播放列表：随机池/顺序指针全程未动，原地续播；
        // 最近窗口内的照片（重复接收等）尽量排到后面
        if (!priorityPhotos.isEmpty()) {
            int pick = 0;
            for (int i = 0; i < priorityPhotos.size(); i++) {
                if (!recentShown.contains(priorityPhotos.get(i))) {
                    pick = i;
                    break;
                }
            }
            String first = priorityPhotos.remove(pick);
            group.add(first);
            if (n > 1 && !priorityPhotos.isEmpty()) {
                boolean land = aspectOf(first) > 1f;
                // 第一遍：同朝向且不在最近窗口
                for (int i = 0; i < priorityPhotos.size() && group.size() < n; ) {
                    String p = priorityPhotos.get(i);
                    if ((aspectOf(p) > 1f) == land && !recentShown.contains(p)) {
                        group.add(p);
                        priorityPhotos.remove(i);
                    } else {
                        i++;
                    }
                }
                // 第二遍：队列不够时允许最近窗口内的照片兜底
                for (int i = 0; i < priorityPhotos.size() && group.size() < n; ) {
                    String p = priorityPhotos.get(i);
                    if ((aspectOf(p) > 1f) == land) {
                        group.add(p);
                        priorityPhotos.remove(i);
                    } else {
                        i++;
                    }
                }
            }
            rememberShown(group);
            return group;
        }
        if (photos.isEmpty()) return group;
        if (randomOrder) {
            if (poolPos >= pool.size()) refillPool();
            // 第一张决定本页主朝向：优先凑同朝向页；三/四张页有概率做
            // "主图混排页"（同朝向 N-1 张 + 反向主图 1 张，主图独占满高/
            // 满宽列，另侧同向堆叠）——横竖同屏只保留这种有专用布局的
            // 形态；池内凑不齐才兜底混排
            if (poolPos < pool.size()) {
                // 单张模式：池首落在最近窗口内时往后换一张，避免"刚看过又出现"
                if (n == 1 && Prefs.MULTI_ONE.equals(multiMode)) skipRecentAtHead();
                group.add(photos.get(pool.get(poolPos++)));
            }
            if (n > 1 && group.size() == 1) {
                boolean land = aspectOf(group.get(0)) > 1f;
                boolean heroMix = n >= 3 && rnd.nextBoolean();
                int needSame = heroMix ? n - 1 : n;
                for (int scan = poolPos; scan < pool.size() && group.size() < needSame; ) {
                    int idx = pool.get(scan);
                    if ((aspectOf(photos.get(idx)) > 1f) == land) {
                        group.add(photos.get(idx));
                        pool.remove(scan); // 取走后不前移，继续看下一位置
                    } else {
                        scan++;
                    }
                }
                // 主图混排页再补 1 张反向主图
                if (heroMix && group.size() == needSame) {
                    for (int scan = poolPos; scan < pool.size(); ) {
                        int idx = pool.get(scan);
                        if ((aspectOf(photos.get(idx)) > 1f) != land) {
                            group.add(photos.get(idx));
                            pool.remove(scan);
                            break;
                        } else {
                            scan++;
                        }
                    }
                }
            }
            // 池尾不足时补一轮（任意朝向兜底）
            if (group.size() < n) {
                refillPool();
                while (group.size() < n && poolPos < pool.size()) {
                    String p = photos.get(pool.get(poolPos++));
                    if (!group.contains(p)) group.add(p);
                }
            }
        } else {
            for (int i = 0; i < n; i++) {
                group.add(photos.get(seqIndex));
                seqIndex = (seqIndex + 1) % photos.size();
            }
        }
        if (!group.isEmpty()) rememberShown(group);
        return group;
    }

    /**
     * 重建随机池（一轮播完，或池尾凑不齐提前重洗）。
     * 1) 旧池未播完的尾部先保留到新池头部，保证"上一轮没播的先播完"；
     * 2) 其余照片打乱；
     * 3) 最近看过的照片整体推到池尾，避免跨轮/相邻页立刻重复。
     */
    private void refillPool() {
        if (photos.isEmpty()) {
            pool.clear();
            poolPos = 0;
            return;
        }
        // 旧池里还没播的部分（正常整轮播完时 from == size，天然为空）
        int from = Math.min(poolPos, pool.size());
        int to = Math.min(pool.size(), from + CARRY_CAP);
        List<Integer> carry = new ArrayList<>();
        for (int i = from; i < to; i++) carry.add(pool.get(i)); // 索引此刻仍有效
        HashSet<Integer> carrySet = new HashSet<>(carry);
        HashSet<String> recentSet = new HashSet<>(recentShown);

        List<Integer> fresh = new ArrayList<>(photos.size());
        List<Integer> recent = new ArrayList<>();
        for (int i = 0; i < photos.size(); i++) {
            if (carrySet.contains(i)) continue;
            if (recentSet.contains(photos.get(i))) recent.add(i);
            else fresh.add(i);
        }
        Collections.shuffle(fresh, rnd);
        Collections.shuffle(recent, rnd);

        pool.clear();
        pool.addAll(carry);
        pool.addAll(fresh);
        pool.addAll(recent);
        poolPos = 0;
    }

    /** 记录本页写真：更新首张指针与最近窗口（窗口有上限，不会无限增长） */
    private void rememberShown(List<String> group) {
        if (group.isEmpty()) return;
        lastShownFirstPath = group.get(0);
        for (String p : group) {
            recentShown.remove(p);
            recentShown.add(p);
        }
        while (recentShown.size() > RECENT_CAP) recentShown.remove(0);
    }

    /** 单张模式：池首若在最近窗口内，往后找一张不在窗口内的交换（最多探测 RECENT_SKIP_SCAN 个） */
    private void skipRecentAtHead() {
        if (recentShown.isEmpty() || pool.size() < 2) return;
        if (!recentShown.contains(photos.get(pool.get(poolPos)))) return;
        int limit = Math.min(pool.size(), poolPos + RECENT_SKIP_SCAN);
        for (int pos = poolPos + 1; pos < limit; pos++) {
            if (!recentShown.contains(photos.get(pool.get(pos)))) {
                Collections.swap(pool, poolPos, pos);
                return;
            }
        }
    }

    private String pickEffect() {
        if (effects == null || effects.isEmpty()) return Effects.CROSSFADE;
        List<String> transitions = new ArrayList<>();
        for (String e : effects) {
            if (!Effects.KENBURNS.equals(e)) transitions.add(e);
        }
        if (transitions.isEmpty()) return Effects.NONE;
        return transitions.get(rnd.nextInt(transitions.size()));
    }

    // ---------------- 布局 ----------------

    private static class Rect {
        int x, y, w, h;

        Rect(int x, int y, int w, int h) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }
    }

    /** 候选布局及其适配得分 */
    private static class Candidate {
        final List<Rect> rects;
        float score;

        Candidate(List<Rect> rects) {
            this.rects = rects;
        }
    }

    /** 照片宽高比（未知时返回默认值并异步补齐缓存） */
    private static float aspectOf(String path) {
        Float a = ASPECT_CACHE.get(path);
        if (a != null) return a;
        requestAspect(path);
        return DEFAULT_ASPECT;
    }

    /** 异步读取照片尺寸（inJustDecodeBounds，不解码像素） */
    private static void requestAspect(final String path) {
        if (path == null || ASPECT_CACHE.containsKey(path)) return;
        DIM_POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(path, o);
                    if (o.outWidth > 0 && o.outHeight > 0) {
                        // 按 EXIF 方向修正宽高比：竖拍照片的像素宽高与显示方向
                        // 相反（90/270 度），不修正会按横图排版、看起来像被拉伸变形
                        int orientation = 0;
                        try {
                            orientation = new android.media.ExifInterface(path)
                                    .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,
                                            android.media.ExifInterface.ORIENTATION_NORMAL);
                        } catch (Throwable ignored) {
                        }
                        boolean rotated = orientation == 5 || orientation == 6
                                || orientation == 7 || orientation == 8;
                        ASPECT_CACHE.put(path, rotated
                                ? (float) o.outHeight / o.outWidth
                                : (float) o.outWidth / o.outHeight);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * 等比完整显示（FIT_CENTER）时，照片在格子里实际能占到的像素面积。
     * 照片不裁剪、不拉伸，因此可见宽 = min(格宽, 格高×照片宽高比)，
     * 高度按同一比例反推；用真实面积而不是“格子比例匹配度”评分，
     * 才能直接对应屏幕上还剩多少磨砂底色。
     */
    private static float fittedArea(int cellW, int cellH, float photoAspect) {
        if (cellW <= 0 || cellH <= 0 || photoAspect <= 0) return 0f;
        float w = Math.min(cellW, cellH * photoAspect);
        return w * (w / photoAspect);
    }

    /** 横竖混排惩罚系数：同一条带内一横一竖时每对乘一次。
     *  混排格子里必有一张严重留底（横图塞进半高格、竖图塞进半宽格），
     *  惩罚让同向堆叠的候选胜出；全部候选都混排时相对顺序不变 */
    private static final float MIX_PENALTY = 0.85f;

    private float scoreCandidate(Candidate c, List<String> group, int W, int H) {
        if (c.rects.size() < group.size()) return 0f;
        float total = (float) W * H;
        if (total <= 0) return 0f;
        float sum = 0f;
        for (int i = 0; i < group.size(); i++) {
            Rect r = c.rects.get(i);
            sum += fittedArea(r.w, r.h, aspectOf(group.get(i)));
        }
        // 面积覆盖率 × 混排惩罚：一张巨大的主图可以补偿窄列小照片的
        // 面积损失，纯面积评分会让"主图整列 + 侧列上横下竖"胜出
        // （0.895 > 同向堆叠 0.787），正是用户反感的布局
        return sum / total * mixPenalty(c, group, W, H);
    }

    /**
     * 统计候选拼贴中"同条带内横竖混排"的对数并返回惩罚乘子：
     *  - 同列上下两张（x、w 相同且纵向相邻）一横一竖 → 计一对；
     *  - 窄行带左右两张（y、h 相同、行高不足全屏且横向相邻）一横一竖 → 计一对。
     *  整屏高的左右并排（各自独立满高列）不算——那是横竖混排的最优形态。
     */
    private float mixPenalty(Candidate c, List<String> group, int W, int H) {
        int n = Math.min(c.rects.size(), group.size());
        int pairs = 0;
        for (int i = 0; i < n; i++) {
            Rect a = c.rects.get(i);
            boolean aLand = aspectOf(group.get(i)) > 1f;
            for (int j = i + 1; j < n; j++) {
                Rect b = c.rects.get(j);
                if ((aspectOf(group.get(j)) > 1f) == aLand) continue; // 同向不算
                boolean sameColumn = Math.abs(a.x - b.x) <= 2
                        && Math.abs(a.w - b.w) <= 2
                        && (Math.abs(a.y + a.h - b.y) <= 2
                            || Math.abs(b.y + b.h - a.y) <= 2);
                boolean sameNarrowRow = Math.abs(a.y - b.y) <= 2
                        && Math.abs(a.h - b.h) <= 2
                        && a.h < H * 0.9f
                        && (Math.abs(a.x + a.w - b.x) <= 2
                            || Math.abs(b.x + b.w - a.x) <= 2);
                if (sameColumn || sameNarrowRow) pairs++;
            }
        }
        return pairs == 0 ? 1f : (float) Math.pow(MIX_PENALTY, pairs);
    }

    /**
     * 依据本页照片的真实宽高比挑选最合适的布局：
     * 生成候选几何 → 枚举“格位→照片”分配 → 按照片实际覆盖屏幕的面积评分
     * → 在接近最优（差值 0.03 内）的候选中随机选择，兼顾覆盖率与多样性。
     * 换位让竖图优先落到竖格位、横图落到横格位，横竖混排时空白更少。
     */
    private List<Rect> pickLayout(int n, int W, int H, List<String> group) {
        int gap = (int) (GAP_DP * getResources().getDisplayMetrics().density);
        List<Candidate> cands = new ArrayList<>();
        if (n == 1) {
            List<Rect> out = new ArrayList<>(1);
            out.add(new Rect(0, 0, W, H));
            cands.add(new Candidate(out));
        } else if (n == 2) {
            addAssigned(cands, n, twoSideBySide(W, H, gap));  // 左右分屏
            addAssigned(cands, n, twoStacked(W, H, gap));     // 上下分屏
            // 自适应列宽/行高：两张照片各占一列（行），列宽（行高）按
            // 各自照片满幅所需分配（0.30~0.72 夹取，越界退化 50/50）。
            // 横竖混排时覆盖率显著高于固定 50/50（如 16:9 横屏
            // 1横+1竖 约 0.75 → 0.86），底色大幅减少
            for (int i = 0; i < n; i++) {
                float a = aspectOf(group.get(i));
                addAssigned(cands, n, twoHeroColumn(W, H, gap, a));
                addAssigned(cands, n, twoHeroRow(W, H, gap, a));
            }
        } else if (n == 4) {
            addAssigned(cands, n, fourGrid(W, H, gap));       // 2×2 四宫格
            addAssigned(cands, n, fourColumns(W, H, gap));    // 四列
            addAssigned(cands, n, fourRows(W, H, gap));       // 四行
            // 主图整列（行）铺满 + 另侧三张堆叠（并排）：主列宽/主行高按
            // 主照片比例贴近满幅（0.30~0.72 夹取，越界退化），同向三张
            // 堆叠/并排时覆盖率最高
            for (int i = 0; i < n; i++) {
                float a = aspectOf(group.get(i));
                addAssigned(cands, n, fourHeroColumn(W, H, gap, a));
                addAssigned(cands, n, fourHeroRow(W, H, gap, a));
            }
        } else {
            addAssigned(cands, n, threeBigTop(W, H, gap));    // 一大上 + 两小下
            addAssigned(cands, n, threeBigLeft(W, H, gap));   // 一大左 + 两小右
            addAssigned(cands, n, threeColumns(W, H, gap));   // 三列
            addAssigned(cands, n, threeRows(W, H, gap));      // 三行
            // “主图整列 + 另一列上下两张”：主列宽按照片比例贴近满高，
            // 弥补固定 62% 分栏在“1 竖 + 2 横”等混排下留边偏多的问题；
            // 行镜像同理（主图整行 + 下一行左右两张），竖屏相框
            // “2 竖 + 1 横”等组合覆盖率约 0.72 → 0.90
            for (int i = 0; i < n; i++) {
                float a = aspectOf(group.get(i));
                addAssigned(cands, n, threeHeroColumn(W, H, gap, a, true));
                addAssigned(cands, n, threeHeroColumn(W, H, gap, a, false));
                addAssigned(cands, n, threeHeroRow(W, H, gap, a));
            }
        }
        for (Candidate c : cands) c.score = scoreCandidate(c, group, W, H);

        float best = 0f;
        for (Candidate c : cands) best = Math.max(best, c.score);
        List<Candidate> good = new ArrayList<>();
        for (Candidate c : cands) {
            if (c.score >= best - 0.03f) good.add(c);
        }
        return good.get(rnd.nextInt(good.size())).rects;
    }

    /**
     * 为一个几何布局枚举全部“格位→照片”分配，并转成按照片顺序排列的
     * rects（rects[i] 对应 group[i]），供 buildLayer 原样使用。
     */
    private void addAssigned(List<Candidate> out, int n, List<Rect> geom) {
        if (geom.size() < n) return;
        int[] slotPhoto = new int[n];
        boolean[] used = new boolean[n];
        assign(out, n, geom, slotPhoto, used, 0);
    }

    private void assign(List<Candidate> out, int n, List<Rect> geom,
                        int[] slotPhoto, boolean[] used, int slot) {
        if (slot == n) {
            List<Rect> rects = new ArrayList<>(n);
            for (int photo = 0; photo < n; photo++) {
                for (int s = 0; s < n; s++) {
                    if (slotPhoto[s] == photo) {
                        rects.add(geom.get(s));
                        break;
                    }
                }
            }
            out.add(new Candidate(rects));
            return;
        }
        for (int p = 0; p < n; p++) {
            if (used[p]) continue;
            used[p] = true;
            slotPhoto[slot] = p;
            assign(out, n, geom, slotPhoto, used, slot + 1);
            used[p] = false;
        }
    }

    private List<Rect> twoSideBySide(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(2);
        int half = W / 2;
        out.add(new Rect(0, 0, half - gap / 2, H));
        out.add(new Rect(half + gap / 2, 0, W - half - gap / 2, H));
        return out;
    }

    private List<Rect> twoStacked(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(2);
        int half = H / 2;
        out.add(new Rect(0, 0, W, half - gap / 2));
        out.add(new Rect(0, half + gap / 2, W, H - half - gap / 2));
        return out;
    }

    private List<Rect> threeBigTop(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(3);
        int bigH = (int) (H * 0.62f);
        int smallH = H - bigH - gap;
        int halfW = W / 2;
        out.add(new Rect(0, 0, W, bigH));
        out.add(new Rect(0, bigH + gap, halfW - gap / 2, smallH));
        out.add(new Rect(halfW + gap / 2, bigH + gap, W - halfW - gap / 2, smallH));
        return out;
    }

    private List<Rect> threeBigLeft(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(3);
        int bigW = (int) (W * 0.62f);
        int smallW = W - bigW - gap;
        int halfH = H / 2;
        out.add(new Rect(0, 0, bigW, H));
        out.add(new Rect(bigW + gap, 0, smallW, halfH - gap / 2));
        out.add(new Rect(bigW + gap, halfH + gap / 2, smallW, H - halfH - gap / 2));
        return out;
    }

    private List<Rect> threeColumns(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(3);
        int colW = (W - 2 * gap) / 3;
        int lastX = 2 * (colW + gap);
        int lastW = W - lastX;
        out.add(new Rect(0, 0, colW, H));
        out.add(new Rect(colW + gap, 0, colW, H));
        out.add(new Rect(lastX, 0, lastW, H));
        return out;
    }

    private List<Rect> threeRows(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(3);
        int rowH = (H - 2 * gap) / 3;
        int lastY = 2 * (rowH + gap);
        int lastH = H - lastY;
        out.add(new Rect(0, 0, W, rowH));
        out.add(new Rect(0, rowH + gap, W, rowH));
        out.add(new Rect(0, lastY, W, lastH));
        return out;
    }

    /**
     * 一张“主图”整列铺满高度，另外两张在另一列上下叠放。
     * 主列宽取该照片满高所需宽度（H×宽高比），并夹在 0.30W~0.72W：
     * 太窄浪费高度，太宽会把另一列挤到不可用；越界时退化为 50/50 分栏。
     */
    private List<Rect> threeHeroColumn(int W, int H, int gap, float heroAspect, boolean heroLeft) {
        int heroW;
        if (heroAspect > 0) {
            heroW = Math.round(H * heroAspect);
            heroW = Math.max((int) (W * 0.30f), Math.min(heroW, (int) (W * 0.72f)));
        } else {
            heroW = W / 2;
        }
        int sideW = W - heroW - gap;
        if (sideW < (int) (W * 0.20f)) {
            heroW = W / 2 - gap / 2;
            sideW = W - heroW - gap;
        }
        int heroX = heroLeft ? 0 : W - heroW;
        int sideX = heroLeft ? heroW + gap : 0;
        int halfH = H / 2;
        List<Rect> out = new ArrayList<>(3);
        out.add(new Rect(heroX, 0, Math.max(1, heroW), H));
        out.add(new Rect(sideX, 0, Math.max(1, sideW), Math.max(1, halfH - gap / 2)));
        out.add(new Rect(sideX, halfH + gap / 2,
                Math.max(1, sideW), Math.max(1, H - halfH - gap / 2)));
        return out;
    }

    /**
     * 两张照片各占一列：主列宽按主照片满高所需宽度（H×宽高比）分配，
     * 夹在 0.30W~0.72W，另一列过窄（<0.20W）时退化 50/50 分栏。
     * 横竖混排的关键候选：竖图占窄列、横图占宽列，各自接近满幅，
     * 消除固定 50/50 下的大量底色。左右分配由 assign 换位枚举。
     */
    private List<Rect> twoHeroColumn(int W, int H, int gap, float heroAspect) {
        int heroW;
        if (heroAspect > 0) {
            heroW = Math.round(H * heroAspect);
            heroW = Math.max((int) (W * 0.30f), Math.min(heroW, (int) (W * 0.72f)));
        } else {
            heroW = W / 2;
        }
        int sideW = W - heroW - gap;
        if (sideW < (int) (W * 0.20f)) {
            heroW = W / 2 - gap / 2;
            sideW = W - heroW - gap;
        }
        List<Rect> out = new ArrayList<>(2);
        out.add(new Rect(0, 0, Math.max(1, heroW), H));
        out.add(new Rect(heroW + gap, 0, Math.max(1, sideW), H));
        return out;
    }

    /**
     * 两张照片各占一行（twoHeroColumn 的行镜像）：主行高按主照片满宽
     * 所需高度（W÷宽高比）分配，夹在 0.30H~0.72H，越界退化 50/50。
     * 竖屏相框上“1 横 + 1 竖”等混排的覆盖率远高于固定 50/50。
     */
    private List<Rect> twoHeroRow(int W, int H, int gap, float heroAspect) {
        int heroH;
        if (heroAspect > 0) {
            heroH = Math.round(W / heroAspect);
            heroH = Math.max((int) (H * 0.30f), Math.min(heroH, (int) (H * 0.72f)));
        } else {
            heroH = H / 2;
        }
        int sideH = H - heroH - gap;
        if (sideH < (int) (H * 0.20f)) {
            heroH = H / 2 - gap / 2;
            sideH = H - heroH - gap;
        }
        List<Rect> out = new ArrayList<>(2);
        out.add(new Rect(0, 0, W, Math.max(1, heroH)));
        out.add(new Rect(0, heroH + gap, W, Math.max(1, sideH)));
        return out;
    }

    /**
     * 三张照片的行版主图布局（threeHeroColumn 的镜像）：主图整行铺满
     * 宽度，行高按其照片满宽所需（W÷宽高比）夹在 0.30H~0.72H，另两张
     * 在下方一行左右并排。竖屏相框“2 竖 + 1 横”等组合的覆盖率显著
     * 高于固定 62% 的 threeBigTop（约 0.72 → 0.90）。
     */
    private List<Rect> threeHeroRow(int W, int H, int gap, float heroAspect) {
        int heroH;
        if (heroAspect > 0) {
            heroH = Math.round(W / heroAspect);
            heroH = Math.max((int) (H * 0.30f), Math.min(heroH, (int) (H * 0.72f)));
        } else {
            heroH = H / 2;
        }
        int sideH = H - heroH - gap;
        if (sideH < (int) (H * 0.20f)) {
            heroH = (int) (H * 0.62f);
            sideH = H - heroH - gap;
        }
        int halfW = W / 2;
        List<Rect> out = new ArrayList<>(3);
        out.add(new Rect(0, 0, W, Math.max(1, heroH)));
        out.add(new Rect(0, heroH + gap, Math.max(1, halfW - gap / 2), Math.max(1, sideH)));
        out.add(new Rect(halfW + gap / 2, heroH + gap,
                Math.max(1, W - halfW - gap / 2), Math.max(1, sideH)));
        return out;
    }

    /** 四张 2×2 四宫格 */
    private List<Rect> fourGrid(int W, int H, int gap) {
        int halfW = W / 2, halfH = H / 2;
        int w1 = halfW - gap / 2, w2 = W - halfW - gap / 2;
        int h1 = halfH - gap / 2, h2 = H - halfH - gap / 2;
        List<Rect> out = new ArrayList<>(4);
        out.add(new Rect(0, 0, w1, h1));
        out.add(new Rect(halfW + gap / 2, 0, w2, h1));
        out.add(new Rect(0, halfH + gap / 2, w1, h2));
        out.add(new Rect(halfW + gap / 2, halfH + gap / 2, w2, h2));
        return out;
    }

    /** 四张等宽四列（同向竖图并排用） */
    private List<Rect> fourColumns(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(4);
        int colW = (W - 3 * gap) / 4;
        for (int i = 0; i < 4; i++) {
            int x = i * (colW + gap);
            out.add(new Rect(x, 0, i == 3 ? W - x : colW, H));
        }
        return out;
    }

    /** 四张等高四行（同向横图堆叠用） */
    private List<Rect> fourRows(int W, int H, int gap) {
        List<Rect> out = new ArrayList<>(4);
        int rowH = (H - 3 * gap) / 4;
        for (int i = 0; i < 4; i++) {
            int y = i * (rowH + gap);
            out.add(new Rect(0, y, W, i == 3 ? H - y : rowH));
        }
        return out;
    }

    /**
     * 四张的主图布局：主图整列铺满高度（列宽按主照片满高所需
     * H×宽高比，0.30W~0.72W 夹取，另侧过窄退化），另三张在右侧
     * 一列上下堆叠（等分剩余高度）。
     */
    private List<Rect> fourHeroColumn(int W, int H, int gap, float heroAspect) {
        int heroW;
        if (heroAspect > 0) {
            heroW = Math.round(H * heroAspect);
            heroW = Math.max((int) (W * 0.30f), Math.min(heroW, (int) (W * 0.72f)));
        } else {
            heroW = W / 2;
        }
        int sideW = W - heroW - gap;
        if (sideW < (int) (W * 0.20f)) {
            heroW = W / 2 - gap / 2;
            sideW = W - heroW - gap;
        }
        int segH = (H - 2 * gap) / 3;
        List<Rect> out = new ArrayList<>(4);
        out.add(new Rect(0, 0, Math.max(1, heroW), H));
        for (int i = 0; i < 3; i++) {
            int y = i * (segH + gap);
            out.add(new Rect(heroW + gap, y, Math.max(1, sideW),
                    i == 2 ? H - y : segH));
        }
        return out;
    }

    /**
     * 四张的行版主图布局：主图整行铺满宽度（行高按主照片满宽所需
     * W÷宽高比，0.30H~0.72H 夹取，另侧过矮退化），另三张在下方
     * 一行左右并排（等分剩余宽度）。
     */
    private List<Rect> fourHeroRow(int W, int H, int gap, float heroAspect) {
        int heroH;
        if (heroAspect > 0) {
            heroH = Math.round(W / heroAspect);
            heroH = Math.max((int) (H * 0.30f), Math.min(heroH, (int) (H * 0.72f)));
        } else {
            heroH = H / 2;
        }
        int sideH = H - heroH - gap;
        if (sideH < (int) (H * 0.20f)) {
            heroH = H / 2 - gap / 2;
            sideH = H - heroH - gap;
        }
        int segW = (W - 2 * gap) / 3;
        List<Rect> out = new ArrayList<>(4);
        out.add(new Rect(0, 0, W, Math.max(1, heroH)));
        for (int i = 0; i < 3; i++) {
            int x = i * (segW + gap);
            out.add(new Rect(x, heroH + gap, i == 2 ? W - x : segW,
                    Math.max(1, sideH)));
        }
        return out;
    }

    private FrameLayout buildLayer(List<String> group, int W, int H) {
        FrameLayout layer = new FrameLayout(getContext());
        layer.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // 页层必须透明：否则会盖住下层的磨砂背景，留边处变成纯黑
        layer.setBackgroundColor(0x00000000);

        List<Rect> rects = pickLayout(group.size(), W, H, group);
        boolean kenburns = effects != null && effects.contains(Effects.KENBURNS);

        for (int i = 0; i < group.size() && i < rects.size(); i++) {
            Rect r = rects.get(i);
            ImageView iv = new ImageView(getContext());
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(r.w, r.h);
            lp.leftMargin = r.x;
            lp.topMargin = r.y;
            lp.gravity = Gravity.TOP | Gravity.START;
            iv.setLayoutParams(lp);
            // 格子透明：前景等比完整显示，留边处透出磨砂背景（不裁剪不变形）
            iv.setBackgroundColor(0x00000000);
            // 等比完整显示：绝不裁剪、绝不拉伸，必要时上下/左右留黑边
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setTag(group.get(i)); // 供长按命中检测定位照片路径
            try {
                // 显式指定解码尺寸与缩放变换：等比缩放到格子内（fitCenter），
                // 完整保留原始宽高比，同时显著降低内存占用（大图按格子尺寸降采样）
                RequestBuilder<Drawable> rb = Glide.with(getContext())
                        .load(new java.io.File(group.get(i)))
                        .override(r.w, r.h)
                        .fitCenter();
                rb.into(iv);
            } catch (Exception ignored) {
            }
            layer.addView(iv);

            if (kenburns) applyKenBurns(iv, r.w, r.h);
        }
        return layer;
    }

    /** 展示期间缓慢平移缩放（Ken Burns） */
    private void applyKenBurns(ImageView iv, int w, int h) {
        float[] pivots = {0f, 0.5f, 1f};
        iv.setPivotX(w * pivots[rnd.nextInt(pivots.length)]);
        iv.setPivotY(h * pivots[rnd.nextInt(pivots.length)]);
        // 只在 0.96~1.0 之间轻微缩放：放大到 1.0 以上必然裁掉画面边缘，
        // 与"照片完整显示、不裁剪"的诉求冲突
        boolean zoomIn = rnd.nextBoolean();
        float small = 0.96f;
        float target = 1.0f;
        if (zoomIn) {
            iv.setScaleX(small);
            iv.setScaleY(small);
        } else {
            iv.setScaleX(1.0f);
            iv.setScaleY(1.0f);
            target = small;
        }
        long dur = intervalSec * 1000L + 4000L;
        iv.animate().scaleX(target).scaleY(target)
                .setDuration(dur)
                .setInterpolator(new LinearInterpolator())
                .start();
    }

    // ---------------- 磨砂背景 ----------------

    /** 切页时更新背景：小图解码 + 离屏模糊，仅做一次；代次校验丢弃过期结果 */
    private void updateBackground(String path) {
        if (path == null || path.equals(bgPath)) return;
        bgPath = path;
        final int token = ++bgToken;
        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0) {
            vw = 960;
            vh = 540;
        }
        // 解码长边 160px 的小图（约 1/10 屏），模糊成本极低且不会 OOM
        int tw, th;
        if (vw >= vh) {
            tw = 160;
            th = Math.max(1, Math.round(160f * vh / vw));
        } else {
            th = 160;
            tw = Math.max(1, Math.round(160f * vw / vh));
        }
        try {
            Glide.with(getContext()).asBitmap()
                    .load(new java.io.File(path))
                    .override(tw, th)
                    .centerCrop()
                    .into(new CustomTarget<Bitmap>() {
                        @Override
                        public void onResourceReady(@NonNull Bitmap resource,
                                                    @Nullable Transition<? super Bitmap> transition) {
                            if (token != bgToken) return;
                            BLUR_POOL.execute(new Runnable() {
                                @Override
                                public void run() {
                                    final Bitmap blurred = boxBlur(resource);
                                    post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (token != bgToken || bgView == null) return;
                                            bgView.setImageBitmap(blurred);
                                        }
                                    });
                                }
                            });
                        }

                        @Override
                        public void onLoadFailed(@Nullable Drawable errorDrawable) {
                            // 加载失败回落深色渐变，不出现白屏/纯黑硬切
                            if (token == bgToken && bgView != null) {
                                bgView.setImageDrawable(null);
                            }
                        }

                        @Override
                        public void onLoadCleared(@Nullable Drawable placeholder) {
                            if (token == bgToken && bgView != null) {
                                bgView.setImageDrawable(null);
                            }
                        }
                    });
        } catch (Exception ignored) {
        }
    }

    /** 简易两轮横纵盒式模糊（输入已缩到小图，切页时执行一次，成本可忽略） */
    private static Bitmap boxBlur(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        if (w < 2 || h < 2) return src;
        int[] a = new int[w * h];
        int[] b = new int[w * h];
        src.getPixels(a, 0, w, 0, 0, w, h);
        int r = Math.max(2, Math.min(w, h) / 10);
        blurPass(a, b, w, h, r, true);
        blurPass(b, a, w, h, r, false);
        blurPass(a, b, w, h, r, true);
        blurPass(b, a, w, h, r, false);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(a, 0, w, 0, 0, w, h);
        return out;
    }

    /** 滑动窗口模糊：horizontal=true 按行、false 按列 */
    private static void blurPass(int[] src, int[] dst, int w, int h,
                                 int r, boolean horizontal) {
        int len = horizontal ? w : h;
        int lines = horizontal ? h : w;
        int div = 2 * r + 1;
        for (int line = 0; line < lines; line++) {
            int a = 0, rr = 0, gg = 0, bb = 0;
            for (int k = -r; k <= r; k++) {
                int c = pixelAt(src, w, line, clampIndex(k, len), horizontal);
                a += (c >>> 24) & 0xFF;
                rr += (c >> 16) & 0xFF;
                gg += (c >> 8) & 0xFF;
                bb += c & 0xFF;
            }
            for (int i = 0; i < len; i++) {
                int outIdx = horizontal ? line * w + i : i * w + line;
                dst[outIdx] = ((a / div) << 24) | ((rr / div) << 16)
                        | ((gg / div) << 8) | (bb / div);
                int cOut = pixelAt(src, w, line, clampIndex(i - r, len), horizontal);
                int cIn = pixelAt(src, w, line, clampIndex(i + r + 1, len), horizontal);
                a += ((cIn >>> 24) & 0xFF) - ((cOut >>> 24) & 0xFF);
                rr += ((cIn >> 16) & 0xFF) - ((cOut >> 16) & 0xFF);
                gg += ((cIn >> 8) & 0xFF) - ((cOut >> 8) & 0xFF);
                bb += (cIn & 0xFF) - (cOut & 0xFF);
            }
        }
    }

    private static int pixelAt(int[] src, int w, int line, int i, boolean horizontal) {
        return horizontal ? src[line * w + i] : src[i * w + line];
    }

    private static int clampIndex(int i, int len) {
        return i < 0 ? 0 : (i >= len ? len - 1 : i);
    }

    /** 中心透明、四周变暗的径向蒙层，保证前景清晰、磨砂背景不抢视觉 */
    private static class VignetteView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        VignetteView(Context context) {
            super(context);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0) return;
            float radius = (float) Math.sqrt((float) w * w + (float) h * h) / 2f;
            paint.setShader(new RadialGradient(w / 2f, h / 2f, Math.max(1f, radius),
                    new int[]{0x00000000, 0x30000000, 0xB8000000},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (paint.getShader() != null) {
                canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            }
        }
    }

    // ---------------- 切换动效 ----------------

    private void transition(final FrameLayout prev, final FrameLayout next, String effect) {
        addView(next); // 新页在上层
        final int W = getWidth();
        final int H = getHeight();
        next.setCameraDistance(W * 2f);
        if (prev != null) prev.setCameraDistance(W * 2f);

        if (prev != null) cancelLayer(prev);

        switch (effect) {
            case Effects.NONE:
                if (prev != null) removeLayer(prev);
                break;

            case Effects.SLIDE_LEFT:
                next.setTranslationX(W);
                next.animate().translationX(0).setDuration(TRANSITION_MS).start();
                if (prev != null) {
                    prev.animate().translationX(-W * 0.4f).alpha(0f)
                            .setDuration(TRANSITION_MS)
                            .withEndAction(new Runnable() {
                                @Override
                                public void run() {
                                    removeLayer(prev);
                                }
                            }).start();
                }
                break;

            case Effects.SLIDE_UP:
                next.setTranslationY(H);
                next.animate().translationY(0).setDuration(TRANSITION_MS).start();
                if (prev != null) {
                    prev.animate().translationY(-H * 0.4f).alpha(0f)
                            .setDuration(TRANSITION_MS)
                            .withEndAction(new Runnable() {
                                @Override
                                public void run() {
                                    removeLayer(prev);
                                }
                            }).start();
                }
                break;

            case Effects.ZOOM:
                next.setScaleX(0.55f);
                next.setScaleY(0.55f);
                next.setAlpha(0f);
                next.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(TRANSITION_MS).start();
                if (prev != null) {
                    prev.animate().scaleX(1.25f).scaleY(1.25f).alpha(0f)
                            .setDuration(TRANSITION_MS)
                            .withEndAction(new Runnable() {
                                @Override
                                public void run() {
                                    removeLayer(prev);
                                }
                            }).start();
                }
                break;

            case Effects.FLIP:
                next.setAlpha(0f);
                next.setRotationY(90f);
                next.animate().rotationY(0f).alpha(1f).setDuration(TRANSITION_MS).start();
                if (prev != null) {
                    prev.animate().rotationY(-90f).alpha(0f)
                            .setDuration(TRANSITION_MS)
                            .withEndAction(new Runnable() {
                                @Override
                                public void run() {
                                    removeLayer(prev);
                                }
                            }).start();
                }
                break;

            case Effects.CUBE:
                next.setPivotX(0f);
                next.setRotationY(-90f);
                next.animate().rotationY(0f).setDuration(TRANSITION_MS).start();
                if (prev != null) {
                    prev.setPivotX(W);
                    prev.animate().rotationY(90f)
                            .setDuration(TRANSITION_MS)
                            .withEndAction(new Runnable() {
                                @Override
                                public void run() {
                                    removeLayer(prev);
                                }
                            }).start();
                }
                break;

            case Effects.CROSSFADE:
            default:
                next.setAlpha(0f);
                next.animate().alpha(1f).setDuration(TRANSITION_MS).start();
                if (prev != null) {
                    prev.animate().alpha(0f).setDuration(TRANSITION_MS)
                            .withEndAction(new Runnable() {
                                @Override
                                public void run() {
                                    removeLayer(prev);
                                }
                            }).start();
                }
                break;
        }
    }

    private void cancelLayer(FrameLayout layer) {
        if (layer == null) return;
        for (int i = 0; i < layer.getChildCount(); i++) {
            View v = layer.getChildAt(i);
            // 离开视频页时立即释放播放器，避免残留解码器与音频
            if (v instanceof VideoView) {
                try {
                    ((VideoView) v).stopPlayback();
                } catch (Exception ignored) {
                }
            }
            v.animate().cancel();
        }
        layer.animate().cancel();
    }

    private void removeLayer(final FrameLayout layer) {
        if (layer == null) return;
        cancelLayer(layer);
        post(new Runnable() {
            @Override
            public void run() {
                removeView(layer);
            }
        });
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }
}
