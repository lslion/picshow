package com.zuk.picshow.data;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 从指定目录枚举图片文件。 */
public final class PhotoLoader {

    private static final Set<String> EXT = new HashSet<>(Arrays.asList(
            "jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif"));

    private PhotoLoader() {
    }

    /**
     * 枚举目录下（含一层子目录）的图片，按文件名排序。
     */
    public static List<String> listPhotos(String dirPath) {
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
                            if (sf.isFile() && isImage(sf)) out.add(sf.getAbsolutePath());
                        }
                    }
                } else if (isImage(f)) {
                    out.add(f.getAbsolutePath());
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    private static boolean isImage(File f) {
        if (f.isHidden()) return false;
        String n = f.getName().toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        if (dot < 0) return false;
        return EXT.contains(n.substring(dot + 1));
    }
}
