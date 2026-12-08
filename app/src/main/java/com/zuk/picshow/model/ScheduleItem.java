package com.zuk.picshow.model;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * 一条定时播放时间段。
 * daysMask: bit0=周一 ... bit5=周六, bit6=周日。
 * startMin/endMin: 当天分钟数（0..1439）。支持跨夜（start > end）。
 */
public class ScheduleItem {

    public int id;
    public boolean enabled = true;
    public int daysMask;      // 星期位掩码
    public int startMin;      // 开始分钟
    public int endMin;        // 结束分钟

    public ScheduleItem() {
    }

    public ScheduleItem(int id, boolean enabled, int daysMask, int startMin, int endMin) {
        this.id = id;
        this.enabled = enabled;
        this.daysMask = daysMask;
        this.startMin = startMin;
        this.endMin = endMin;
    }

    public boolean isOvernight() {
        return startMin > endMin;
    }

    /** 判断指定时刻是否处于该时间段内 */
    public boolean isActiveAt(Calendar c) {
        if (!enabled || daysMask == 0 || startMin == endMin) return false;
        // 转换为 bit0=周一 ... bit6=周日
        int dow = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7;
        int t = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        int todayBit = 1 << dow;
        int yesterdayBit = 1 << ((dow + 6) % 7);
        if (!isOvernight()) {
            return (daysMask & todayBit) != 0 && t >= startMin && t < endMin;
        } else {
            // 跨夜：开始日当日起，或前一日起延续
            return ((daysMask & todayBit) != 0 && t >= startMin)
                    || ((daysMask & yesterdayBit) != 0 && t < endMin);
        }
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("enabled", enabled);
        o.put("days", daysMask);
        o.put("start", startMin);
        o.put("end", endMin);
        return o;
    }

    public static ScheduleItem fromJson(JSONObject o) {
        ScheduleItem s = new ScheduleItem();
        s.id = o.optInt("id", 0);
        s.enabled = o.optBoolean("enabled", true);
        s.daysMask = o.optInt("days", 0x7F);
        s.startMin = o.optInt("start", 8 * 60);
        s.endMin = o.optInt("end", 22 * 60);
        return s;
    }

    public static String encodeList(List<ScheduleItem> list) {
        if (list == null) return "[]";
        JSONArray arr = new JSONArray();
        try {
            for (ScheduleItem s : list) arr.put(s.toJson());
        } catch (JSONException ignored) {
        }
        return arr.toString();
    }

    public static List<ScheduleItem> decodeList(String csv) {
        List<ScheduleItem> out = new ArrayList<>();
        if (TextUtils.isEmpty(csv)) return out;
        try {
            JSONArray arr = new JSONArray(csv);
            for (int i = 0; i < arr.length(); i++) {
                out.add(fromJson(arr.getJSONObject(i)));
            }
        } catch (JSONException ignored) {
        }
        return out;
    }
}
