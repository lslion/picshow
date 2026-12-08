package com.zuk.picshow.slideshow;

import java.util.Arrays;
import java.util.List;

/** 切换动效常量。 */
public final class Effects {

    public static final String NONE = "none";
    public static final String CROSSFADE = "crossfade";
    public static final String SLIDE_LEFT = "slide_left";
    public static final String SLIDE_UP = "slide_up";
    public static final String ZOOM = "zoom";
    public static final String FLIP = "flip";
    public static final String CUBE = "cube";
    public static final String KENBURNS = "kenburns"; // 显示期间的缓慢平移缩放

    /** 全部可选项（前 7 个为切换动效，kenburns 为显示动效） */
    public static final String[] ALL = {
            NONE, CROSSFADE, SLIDE_LEFT, SLIDE_UP, ZOOM, FLIP, CUBE, KENBURNS
    };

    /** 默认启用 */
    public static final List<String> DEFAULTS = Arrays.asList(
            CROSSFADE, SLIDE_LEFT, SLIDE_UP, ZOOM, FLIP, CUBE, KENBURNS
    );

    private Effects() {
    }
}
