package com.zuk.picshow.share;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * WiFi P2P 持久组（Persistent Group）对端地址缓存。
 *
 * 首次连接成功后，两端 wpa_supplicant 均会保存该持久组的凭证
 * （removeGroup 只拆链路、不删除持久组记录）。下次连接同一设备时，
 * supplicant 命中凭证即自动走持久组邀请/重连（reinvoke）：
 * 跳过 GO Negotiation 的 WPS 配网环节，对端通常也免确认弹窗，
 * 建链显著加快。本类保存下次重连所需的对端信息：
 * 对端设备地址（用于跳过应用层 discovery 直接发起 connect）+
 * 本机上次的 GO/Client 角色（诊断用）。
 *
 * 仅本地 SharedPreferences，无敏感信息泄露面。
 */
public final class P2pGroupStore {

    public static final String TAG = "PicShow.P2pStore";

    /** 一条持久组记录（本机视角） */
    public static class Entry {
        /** 对端 P2P 设备地址 */
        public String peerMac;
        /** 对端 P2P 设备名（可能被系统截断到 32 字节；仅作查找辅助，可为 null） */
        public String peerName;
        /** 上次本机是否为 Group Owner（诊断用途；重连方向由 supplicant 依据凭证自动处理） */
        public boolean ownerMe;
        /** 该设备最近一次发送时使用的 BLE 蓝牙地址：对端启动初期 BLE 通告
         *  尚未带 P2P 名时（发送端拿不到 p2pName），仍可按蓝牙地址命中缓存 */
        public String bleMac;
        /** 保存时间（epoch ms，淘汰用） */
        public long savedAt;
    }

    private static final String PREF = "p2p_persist_groups";
    private static final String KEY_LIST = "entries";
    /** 最多缓存条数（超出淘汰最旧） */
    private static final int MAX_ENTRIES = 8;

    private P2pGroupStore() {
    }

    /**
     * 查找目标设备的持久组记录：MAC 精确匹配优先，无 MAC（v2 通告不携带）
     * 时按设备名匹配（完全相等，或存储名是目标名的前缀——系统会把长
     * 设备名截断到 32 字节）。
     */
    public static synchronized Entry find(Context ctx, String mac, String name) {
        try {
            JSONArray arr = read(ctx);
            Entry byName = null;
            for (int i = 0; i < arr.length(); i++) {
                Entry e = fromJson(arr.optJSONObject(i));
                if (e == null || !P2pHelper.validMac(e.peerMac)) continue;
                if (mac != null && e.peerMac.equalsIgnoreCase(mac)) return e;
                // 蓝牙地址命中：P2P 名缺失（对端启动初期通告无名）时的兜底
                if (mac != null && e.bleMac != null && e.bleMac.equalsIgnoreCase(mac)) return e;
                if (byName == null && name != null && !name.isEmpty()
                        && e.peerName != null && !e.peerName.isEmpty()) {
                    if (e.peerName.equalsIgnoreCase(name)
                            || (e.peerName.length() >= 8
                            && name.regionMatches(true, 0, e.peerName, 0, e.peerName.length()))) {
                        byName = e;
                    }
                }
            }
            return byName;
        } catch (Exception e) {
            Log.w(TAG, "find failed: " + e);
            return null;
        }
    }

    /** 保存/更新一条记录（同对端 MAC 覆盖，超量淘汰最旧） */
    public static synchronized void put(Context ctx, Entry entry) {
        if (entry == null || !P2pHelper.validMac(entry.peerMac)) return;
        try {
            JSONArray arr = read(ctx);
            JSONArray out = new JSONArray();
            out.put(toJson(entry));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Entry e = fromJson(o);
                if (e == null || e.peerMac.equalsIgnoreCase(entry.peerMac)) continue;
                out.put(o);
            }
            // 淘汰最旧
            while (out.length() > MAX_ENTRIES) {
                JSONArray trimmed = new JSONArray();
                long oldest = Long.MAX_VALUE;
                int oldestIdx = -1;
                for (int i = 0; i < out.length(); i++) {
                    JSONObject o = out.optJSONObject(i);
                    long t = o == null ? 0 : o.optLong("savedAt", 0);
                    if (t < oldest) {
                        oldest = t;
                        oldestIdx = i;
                    }
                }
                if (oldestIdx < 0) break;
                for (int i = 0; i < out.length(); i++) {
                    if (i != oldestIdx) trimmed.put(out.get(i));
                }
                out = trimmed;
            }
            prefs(ctx).edit().putString(KEY_LIST, out.toString()).apply();
            Log.i(TAG, "saved: peer=" + entry.peerMac
                    + " ownerMe=" + entry.ownerMe + " total=" + out.length());
        } catch (Exception e) {
            Log.w(TAG, "put failed: " + e);
        }
    }

    /** 删除记录（重连失败、凭证失效时调用，legacy 全流程成功后会重新保存） */
    public static synchronized void remove(Context ctx, String peerMac) {
        if (peerMac == null) return;
        try {
            JSONArray arr = read(ctx);
            JSONArray out = new JSONArray();
            boolean changed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                Entry e = fromJson(o);
                if (e != null && e.peerMac.equalsIgnoreCase(peerMac)) {
                    changed = true;
                    continue;
                }
                if (o != null) out.put(o);
            }
            if (changed) {
                prefs(ctx).edit().putString(KEY_LIST, out.toString()).apply();
                Log.i(TAG, "removed: " + peerMac);
            }
        } catch (Exception e) {
            Log.w(TAG, "remove failed: " + e);
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static JSONArray read(Context ctx) throws Exception {
        String s = prefs(ctx).getString(KEY_LIST, null);
        return s == null ? new JSONArray() : new JSONArray(s);
    }

    private static JSONObject toJson(Entry e) throws Exception {
        JSONObject o = new JSONObject();
        o.put("peerMac", e.peerMac);
        if (e.peerName != null) o.put("peerName", e.peerName);
        if (e.bleMac != null) o.put("bleMac", e.bleMac);
        o.put("ownerMe", e.ownerMe);
        o.put("savedAt", e.savedAt);
        return o;
    }

    private static Entry fromJson(JSONObject o) {
        if (o == null) return null;
        try {
            Entry e = new Entry();
            e.peerMac = o.optString("peerMac", null);
            e.peerName = o.has("peerName") ? o.optString("peerName", null) : null;
            e.bleMac = o.has("bleMac") ? o.optString("bleMac", null) : null;
            e.ownerMe = o.optBoolean("ownerMe", false);
            e.savedAt = o.optLong("savedAt", 0);
            return e;
        } catch (Exception ex) {
            return null;
        }
    }
}
