package com.zuk.picshow.data;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 从指定目录枚举视频文件（规则与 PhotoLoader 一致）。 */
public final class VideoLoader {

    /** 常见容器；能否真正解码由设备 MediaCodec 决定 */
    private static final Set<String> EXT = new HashSet<>(Arrays.asList(
            "mp4", "m4v", "mov", "mkv", "avi", "3gp", "3g2",
            "webm", "ts", "m2ts", "flv", "wmv", "mpg", "mpeg"));

    private VideoLoader() {
    }

    /**
     * 枚举目录下（含一层子目录）的视频，按文件名排序。
     */
    public static List<String> listVideos(String dirPath) {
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
                            if (sf.isFile() && isVideo(sf)) out.add(sf.getAbsolutePath());
                        }
                    }
                } else if (isVideo(f)) {
                    out.add(f.getAbsolutePath());
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    private static boolean isVideo(File f) {
        if (f.isHidden()) return false;
        String n = f.getName().toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        if (dot < 0) return false;
        return EXT.contains(n.substring(dot + 1));
    }

    /** 按扩展名判断某个路径是否是视频（分享接收后分流照片/视频池用） */
    public static boolean isVideoPath(String path) {
        if (path == null) return false;
        return isVideo(new File(path));
    }
}
